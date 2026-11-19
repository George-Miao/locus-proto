//! Bounded `ublox` adapter for the DAN-F10N SPG 6.00 receiver.
//!
//! The library owns streaming sync, checksums, mixed NMEA framing and the common
//! MON-VER, ACK, NAV-SAT and 92-byte NAV-PVT layouts. Protocol 33's common layouts match
//! the local protocol 40 reference, but this is not full protocol 40 support.
//! F10 configuration keys absent from the library's closed key enum are
//! validated here. Storage keeps the whole PVT payload, including F10 fields.
//! The library has no public raw-packet encoder or checksum helper. A small
//! shared encoder covers these F10 commands and raw NAV-PVT storage records.

use snafu::{OptionExt, Snafu};
use ublox::{
    AnyPacketRef, FixedBuffer, Parser, ParserError, UbxPacket, UbxPacketRequest, UbxProtocol,
    UbxUnknownPacketRef,
    nav_pvt::{common::NavPvtFlags, proto33::NavPvtRef},
    nav_sat::{NavSatQualityIndicator, NavSatRef},
    proto33::{PacketRef, Proto33},
};

// F10 NAV-SAT v1: eight header bytes and one 12-byte entry per SV (U1 count).
const MAX_PAYLOAD: usize = 8 + 12 * u8::MAX as usize;
const MAX_KEYS: usize = 64;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Snafu)]
pub(crate) enum Error {
    #[snafu(display("UBX buffer needs {needed} bytes"))]
    BufferTooSmall { needed: usize },

    #[snafu(display("UBX key count {count} exceeds 64"))]
    TooManyKeys { count: usize },

    #[snafu(display("UBX key {key:#010x} has invalid width"))]
    InvalidKey { key: u32 },

    #[snafu(display("UBX value {value} is too wide for key {key:#010x}"))]
    ValueTooWide { key: u32, value: u32 },

    #[snafu(display("invalid CFG-VALGET header"))]
    InvalidConfigHeader,

    #[snafu(display("truncated CFG-VALGET entry"))]
    TruncatedConfig,
}

#[derive(Debug)]
pub(crate) struct Frame<'a> {
    pub(crate) class: u8,
    pub(crate) id: u8,
    pub(crate) payload: &'a [u8],
    pvt: Option<NavPvtRef<'a>>,
}

impl<'a> Frame<'a> {
    pub(crate) fn nav_pvt(&self) -> Option<NavPvt<'a>> {
        let pvt = self.pvt.as_ref()?;
        let raw: &[u8; 92] = self.payload.try_into().ok()?;
        let kind = pvt.fix_type_raw();
        Some(NavPvt {
            raw,
            i_tow: pvt.itow(),
            fix: Fix {
                kind,
                position_valid: (1..=4).contains(&kind)
                    && pvt.flags().contains(NavPvtFlags::GPS_FIX_OK)
                    && !pvt.flags3().invalid_llh(),
                satellites: pvt.num_satellites(),
                accuracy_mm: pvt.horizontal_accuracy_raw(),
                latitude_e7: pvt.latitude_raw(),
                longitude_e7: pvt.longitude_raw(),
                altitude_msl_mm: pvt.height_msl_raw(),
            },
        })
    }
}

/// Preserve the original payload even when the position or UTC time is invalid.
#[derive(Debug, PartialEq, Eq)]
pub(crate) struct NavPvt<'a> {
    pub(crate) raw: &'a [u8; 92],
    pub(crate) i_tow: u32,
    pub(crate) fix: Fix,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct Fix {
    pub(crate) kind: u8,
    pub(crate) position_valid: bool,
    pub(crate) satellites: u8,
    pub(crate) accuracy_mm: u32,
    pub(crate) latitude_e7: i32,
    pub(crate) longitude_e7: i32,
    pub(crate) altitude_msl_mm: i32,
}

#[derive(Debug)]
pub(crate) enum Event<'a> {
    Version,
    Signal(Option<u8>),
    Frame(Frame<'a>),
    BadFrame,
    BadPayload { class: u8, id: u8 },
}

// Keep raw payloads until common library layouts or the F10 extension validate
// them. In particular, the upstream CFG iterator stops at unknown F10 keys.
struct Wire;

impl UbxProtocol for Wire {
    type PacketRef<'a> = PacketRef<'a>;
    const MAX_PAYLOAD_LEN: u16 = MAX_PAYLOAD as u16;

    fn match_packet(
        class: u8,
        msg_id: u8,
        payload: &[u8],
    ) -> Result<Self::PacketRef<'_>, ParserError> {
        Ok(PacketRef::Unknown(UbxUnknownPacketRef {
            payload,
            class,
            msg_id,
        }))
    }
}

pub(crate) struct Decoder {
    parser: Parser<FixedBuffer<{ MAX_PAYLOAD + 8 }>, Wire>,
}

impl Decoder {
    pub(crate) const fn new() -> Self {
        Self {
            parser: Parser::with_fixed_buffer(),
        }
    }

    pub(crate) fn reset(&mut self) {
        self.parser = Parser::with_fixed_buffer();
    }

    pub(crate) fn consume(&mut self, bytes: &[u8], mut handle: impl FnMut(Event<'_>)) {
        let mut packets = self.parser.consume_ubx_rtcm_nmea(bytes);
        while let Some(packet) = packets.next() {
            match packet {
                Ok(AnyPacketRef::Ubx(UbxPacket::Proto33(PacketRef::Unknown(raw)))) => {
                    receive_frame(raw, &mut handle);
                }
                Ok(AnyPacketRef::Nmea(nmea)) => {
                    if nmea.data.iter().any(|byte| {
                        !(b' '..=b'~').contains(byte) && !matches!(*byte, b'\r' | b'\n')
                    }) {
                        handle(Event::BadFrame);
                    }
                }
                Err(_) => handle(Event::BadFrame),
                // RTCM and other library protocol variants are not configured.
                _ => {}
            }
        }
    }
}

fn receive_frame(raw: UbxUnknownPacketRef<'_>, handle: &mut impl FnMut(Event<'_>)) {
    let class = raw.class;
    let id = raw.msg_id;
    let payload = raw.payload;
    let mut frame = Frame {
        class,
        id,
        payload,
        pvt: None,
    };
    match (class, id) {
        (0x0a, 0x04) | (0x01, 0x07 | 0x35) | (0x05, 0x00 | 0x01) => {
            match Proto33::match_packet(class, id, payload) {
                Ok(PacketRef::MonVer(_)) => {
                    handle(Event::Version);
                    return;
                }
                Ok(PacketRef::NavPvt(pvt)) => frame.pvt = Some(pvt),
                Ok(PacketRef::NavSat(sat))
                    if sat.version() == 1 && payload.len() == 8 + 12 * usize::from(sat.num_svs()) =>
                {
                    handle(Event::Signal(mean_cno(&sat)));
                    return;
                }
                Ok(PacketRef::AckAck(_) | PacketRef::AckNak(_)) => {}
                _ => {
                    handle(Event::BadPayload { class, id });
                    return;
                }
            }
        }
        (0x06, 0x8b) if config_values(payload).is_err() => {
            handle(Event::BadPayload { class, id });
            return;
        }
        _ => {}
    }
    handle(Event::Frame(frame));
}

fn mean_cno(sat: &NavSatRef<'_>) -> Option<u8> {
    let mut sum = 0u16;
    let mut count = 0u16;
    for sv in sat.svs() {
        // F10 sec. 3.14.13: qualityInd 4-7 has code or carrier lock. A tracked
        // SV need not be used for navigation. Zero C/N0 is not a measurement.
        if sv.cno() != 0 && matches!(sv.flags().quality_ind(),
            NavSatQualityIndicator::CodeLock | NavSatQualityIndicator::CarrierLock)
        {
            sum += u16::from(sv.cno());
            count += 1;
        }
    }
    (count != 0).then(|| ((sum + count / 2) / count) as u8)
}

pub(crate) struct ConfigValues<'a> {
    bytes: &'a [u8],
}

impl Iterator for ConfigValues<'_> {
    type Item = (u32, u64);

    fn next(&mut self) -> Option<Self::Item> {
        let (key, value, rest) = config_entry(self.bytes)?;
        self.bytes = rest;
        Some((key, value))
    }
}

/// Validate the complete reply first; iteration cannot silently hide a bad tail.
/// Unknown F10 keys retain their numeric IDs and full integer value width.
pub(crate) fn config_values(payload: &[u8]) -> Result<ConfigValues<'_>, Error> {
    if payload.len() < 4 || payload[0] != 1 || !matches!(payload[1], 0 | 1 | 2 | 7) {
        return InvalidConfigHeaderSnafu.fail();
    }
    let mut bytes = &payload[4..];
    let mut count = 0;
    while !bytes.is_empty() {
        if count == MAX_KEYS {
            return TooManyKeysSnafu { count: count + 1 }.fail();
        }
        let key_bytes = bytes
            .get(..4)
            .and_then(|bytes| bytes.try_into().ok())
            .context(TruncatedConfigSnafu)?;
        let key = u32::from_le_bytes(key_bytes);
        let width = key_width(key).context(InvalidKeySnafu { key })?;
        bytes = bytes.get(4 + width..).context(TruncatedConfigSnafu)?;
        count += 1;
    }
    Ok(ConfigValues {
        bytes: &payload[4..],
    })
}

fn config_entry(bytes: &[u8]) -> Option<(u32, u64, &[u8])> {
    let key = u32::from_le_bytes(bytes.get(..4)?.try_into().ok()?);
    let width = key_width(key)?;
    let value_bytes = bytes.get(4..4 + width)?;
    let mut value = [0; 8];
    value[..width].copy_from_slice(value_bytes);
    Some((key, u64::from_le_bytes(value), &bytes[4 + width..]))
}

fn key_width(key: u32) -> Option<usize> {
    match (key >> 28) & 7 {
        1 | 2 => Some(1),
        3 => Some(2),
        4 => Some(4),
        5 => Some(8),
        _ => None,
    }
}

pub(crate) fn encode_poll(out: &mut [u8]) -> Result<usize, Error> {
    let packet = UbxPacketRequest::request_for_unknown(0x0a, 0x04).into_packet_bytes();
    out.get_mut(..packet.len())
        .context(BufferTooSmallSnafu {
            needed: packet.len(),
        })?
        .copy_from_slice(&packet);
    Ok(packet.len())
}

pub(crate) fn encode_get(keys: &[u32], out: &mut [u8]) -> Result<usize, Error> {
    if keys.len() > MAX_KEYS {
        return TooManyKeysSnafu { count: keys.len() }.fail();
    }
    let payload_len = 4 + keys.len() * 4;
    let len = payload_len + 8;
    let out = out
        .get_mut(..len)
        .context(BufferTooSmallSnafu { needed: len })?;
    out[6..10].copy_from_slice(&[0, 0, 0, 0]);
    for (bytes, key) in out[10..len - 2].as_chunks_mut::<4>().0.iter_mut().zip(keys) {
        bytes.copy_from_slice(&key.to_le_bytes());
    }
    finish_packet(0x06, 0x8b, payload_len as u16, out);
    Ok(len)
}

pub(crate) fn encode_set(values: &[(u32, u32)], out: &mut [u8]) -> Result<usize, Error> {
    if values.len() > MAX_KEYS {
        return TooManyKeysSnafu {
            count: values.len(),
        }
        .fail();
    }
    let mut payload_len = 4;
    for &(key, value) in values {
        let width = key_width(key).context(InvalidKeySnafu { key })?;
        if width < 4 && value >= (1u32 << (width * 8)) {
            return ValueTooWideSnafu { key, value }.fail();
        }
        payload_len += 4 + width;
    }
    let len = payload_len + 8;
    let out = out
        .get_mut(..len)
        .context(BufferTooSmallSnafu { needed: len })?;
    // Version 0, RAM layer only, no transaction or persistent layer writes.
    out[6..10].copy_from_slice(&[0, 1, 0, 0]);
    let mut offset = 10;
    for &(key, value) in values {
        let width = key_width(key).context(InvalidKeySnafu { key })?;
        out[offset..offset + 4].copy_from_slice(&key.to_le_bytes());
        out[offset + 4..offset + 4 + width]
            .copy_from_slice(&u64::from(value).to_le_bytes()[..width]);
        offset += 4 + width;
    }
    finish_packet(0x06, 0x8a, payload_len as u16, out);
    Ok(len)
}

pub(crate) fn encode_pvt(raw: &[u8; 92], out: &mut [u8; 100]) {
    out[6..98].copy_from_slice(raw);
    finish_packet(0x01, 0x07, 92, out);
}

pub(crate) fn pvt_frame_tow(frame: &[u8; 100]) -> Option<u32> {
    let mut parser = Parser::<FixedBuffer<100>, Proto33>::with_fixed_buffer();
    let mut packets = parser.consume_ubx(frame);
    let UbxPacket::Proto33(PacketRef::NavPvt(pvt)) = packets.next()?.ok()? else {
        return None;
    };
    Some(pvt.itow())
}

// Only the outbound raw-packet gap is implemented locally. Incoming checksum
// validation and PVT decoding always go through ublox, including SD readback.
fn finish_packet(class: u8, id: u8, payload_len: u16, packet: &mut [u8]) {
    let length = payload_len.to_le_bytes();
    packet[..6].copy_from_slice(&[
        ublox::constants::UBX_SYNC_CHAR_1,
        ublox::constants::UBX_SYNC_CHAR_2,
        class,
        id,
        length[0],
        length[1],
    ]);
    let end = packet.len() - 2;
    let mut a = 0u8;
    let mut b = 0u8;
    for &byte in &packet[2..end] {
        a = a.wrapping_add(byte);
        b = b.wrapping_add(a);
    }
    packet[end..].copy_from_slice(&[a, b]);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[derive(Debug, PartialEq, Eq)]
    enum Output {
        Version,
        Signal(Option<u8>),
        Frame { class: u8, id: u8, payload: Vec<u8> },
        BadFrame,
        BadPayload { class: u8, id: u8 },
    }

    fn feed(decoder: &mut Decoder, bytes: &[u8]) -> Vec<Output> {
        let mut events = Vec::new();
        decoder.consume(bytes, |event| {
            events.push(match event {
                Event::Version => Output::Version,
                Event::Signal(mean) => Output::Signal(mean),
                Event::Frame(frame) => Output::Frame {
                    class: frame.class,
                    id: frame.id,
                    payload: frame.payload.to_vec(),
                },
                Event::BadFrame => Output::BadFrame,
                Event::BadPayload { class, id } => Output::BadPayload { class, id },
            });
        });
        events
    }

    fn packet(class: u8, id: u8, payload: &[u8]) -> Vec<u8> {
        let mut packet = vec![0; payload.len() + 8];
        packet[6..6 + payload.len()].copy_from_slice(payload);
        finish_packet(class, id, payload.len() as u16, &mut packet);
        packet
    }

    fn version_payload() -> [u8; 70] {
        let mut payload = [0; 70];
        payload[..8].copy_from_slice(b"EXT 6.00");
        payload[30..38].copy_from_slice(b"000A0000");
        payload[40..53].copy_from_slice(b"PROTVER=40.00");
        payload
    }

    fn nav_payload() -> [u8; 92] {
        let mut bytes = [0; 92];
        bytes[..4].copy_from_slice(&345_678_800u32.to_le_bytes());
        bytes[4..6].copy_from_slice(&2026u16.to_le_bytes());
        bytes[6..12].copy_from_slice(&[11, 17, 12, 34, 60, 0x0f]);
        bytes[12..16].copy_from_slice(&123_456u32.to_le_bytes());
        bytes[16..20].copy_from_slice(&(-42_000_000i32).to_le_bytes());
        bytes[20..24].copy_from_slice(&[3, 0xa3, 0xe0, 18]);
        bytes[24..28].copy_from_slice(&(-1_223_344_556i32).to_le_bytes());
        bytes[28..32].copy_from_slice(&(-335_678_901i32).to_le_bytes());
        bytes[32..36].copy_from_slice(&(-4_321i32).to_le_bytes());
        bytes[36..40].copy_from_slice(&(-9_876i32).to_le_bytes());
        bytes[40..44].copy_from_slice(&321u32.to_le_bytes());
        bytes[44..48].copy_from_slice(&654u32.to_le_bytes());
        bytes[48..52].copy_from_slice(&(-567i32).to_le_bytes());
        bytes[52..56].copy_from_slice(&890i32.to_le_bytes());
        bytes[56..60].copy_from_slice(&(-123i32).to_le_bytes());
        bytes[60..64].copy_from_slice(&1_055i32.to_le_bytes());
        bytes[64..68].copy_from_slice(&(-1_234_567i32).to_le_bytes());
        bytes[68..72].copy_from_slice(&45u32.to_le_bytes());
        bytes[72..76].copy_from_slice(&89_012u32.to_le_bytes());
        bytes[76..78].copy_from_slice(&123u16.to_le_bytes());
        bytes[78..80].copy_from_slice(&0x6014u16.to_le_bytes());
        bytes[80..84].copy_from_slice(&[0xb5, 0x62, b'$', 0xff]);
        bytes[84..88].copy_from_slice(&(-2_345_678i32).to_le_bytes());
        bytes[88..90].copy_from_slice(&(-1_234i16).to_le_bytes());
        bytes[90..92].copy_from_slice(&5_678u16.to_le_bytes());
        bytes
    }

    fn config_payload() -> Vec<u8> {
        let mut payload = vec![1, 0, 0, 0];
        for (key, value, width) in [
            (0x1031_0004u32, 1u64, 1),
            (0x2011_0021, 0, 1),
            (0x3021_0001, 200, 2),
            (0x4052_0001, 38_400, 4),
            (0x5011_0062, 0x0123_4567_89ab_cdef, 8),
        ] {
            payload.extend_from_slice(&key.to_le_bytes());
            payload.extend_from_slice(&value.to_le_bytes()[..width]);
        }
        payload
    }

    #[test]
    fn accepts_independent_ack_checksum_vector() {
        let bytes = [0xb5, 0x62, 0x05, 0x01, 2, 0, 0x06, 0x8a, 0x98, 0xc1];
        assert_eq!(
            feed(&mut Decoder::new(), &bytes),
            [Output::Frame {
                class: 0x05,
                id: 0x01,
                payload: vec![0x06, 0x8a],
            }]
        );
    }

    #[test]
    fn mixed_nmea_and_ubx_survive_every_fragment_boundary() {
        for (class, id, payload) in [
            (0x05, 0x00, vec![0x06, 0x8a]),
            (0x05, 0x01, vec![0x06, 0x8a]),
            (0x06, 0x8b, config_payload()),
            (0x01, 0x07, nav_payload().to_vec()),
        ] {
            let frame = packet(class, id, &payload);
            let mut stream = b"$GNRMC,before\r\n".to_vec();
            stream.extend_from_slice(&frame);
            stream.extend_from_slice(b"$GNGGA,after\r\n");
            for split in 0..=stream.len() {
                let mut decoder = Decoder::new();
                let mut events = feed(&mut decoder, &stream[..split]);
                events.extend(feed(&mut decoder, &stream[split..]));
                assert_eq!(
                    events,
                    [Output::Frame {
                        class,
                        id,
                        payload: payload.clone(),
                    }],
                    "split {split}"
                );
            }
        }
    }

    #[test]
    fn library_checksums_gate_all_binary_output_and_recover() {
        let good = packet(0x01, 0x07, &[0; 92]);
        for index in [6, good.len() - 2, good.len() - 1] {
            let mut bad = good.clone();
            bad[index] ^= 1;
            let mut decoder = Decoder::new();
            for &byte in &bad[..bad.len() - 1] {
                assert!(feed(&mut decoder, &[byte]).is_empty());
            }
            assert_eq!(
                feed(&mut decoder, &bad[bad.len() - 1..]),
                [Output::BadFrame]
            );
            assert_eq!(
                feed(&mut decoder, &good),
                [Output::Frame {
                    class: 1,
                    id: 7,
                    payload: vec![0; 92],
                }]
            );
        }
    }

    #[test]
    fn library_validates_monver_strings_and_extensions() {
        let payload = version_payload();
        let bytes = packet(0x0a, 0x04, &payload);
        for split in 0..=bytes.len() {
            let mut decoder = Decoder::new();
            let mut events = feed(&mut decoder, &bytes[..split]);
            events.extend(feed(&mut decoder, &bytes[split..]));
            assert_eq!(events, [Output::Version]);
        }
        for payload in [vec![b'A'; 40], vec![0; 39], vec![0; 41]] {
            assert_eq!(
                feed(&mut Decoder::new(), &packet(0x0a, 0x04, &payload)),
                [Output::BadPayload { class: 0x0a, id: 4 }]
            );
        }
    }

    #[test]
    fn malformed_ack_and_pvt_lengths_are_not_exposed() {
        for (class, id, lengths) in [
            (0x05, 0x00, [0, 1, 3]),
            (0x05, 0x01, [0, 1, 3]),
            (0x01, 0x07, [84, 91, 93]),
        ] {
            for length in lengths {
                let bytes = packet(class, id, &vec![0; length]);
                let mut decoder = Decoder::new();
                assert!(feed(&mut decoder, &bytes[..bytes.len() - 1]).is_empty());
                assert_eq!(
                    feed(&mut decoder, &bytes[bytes.len() - 1..]),
                    [Output::BadPayload { class, id }]
                );
            }
        }
    }

    #[test]
    fn oversized_headers_and_reset_recover_without_a_declared_payload() {
        let good = packet(0x05, 0x01, &[0x06, 0x8a]);
        let mut decoder = Decoder::new();
        let mut bytes = vec![0xb5, 0x62, 0x01, 0x07, 0xff, 0xff, 0xb5];
        bytes.extend_from_slice(&good);
        assert_eq!(feed(&mut decoder, &bytes), feed(&mut Decoder::new(), &good));
        for split in 1..good.len() {
            assert!(feed(&mut decoder, &good[..split]).is_empty());
            decoder.reset();
            assert_eq!(feed(&mut decoder, &good), feed(&mut Decoder::new(), &good));
        }
    }

    #[test]
    fn unknown_frames_are_bounded_and_borrowed() {
        let payload = vec![0; MAX_PAYLOAD];
        let bytes = packet(0xff, 0xfe, &payload);
        let mut decoder = Decoder::new();
        assert!(feed(&mut decoder, &bytes[..600]).is_empty());
        assert_eq!(
            feed(&mut decoder, &bytes[600..]),
            [Output::Frame {
                class: 0xff,
                id: 0xfe,
                payload
            }]
        );
        assert!(core::mem::size_of::<Event<'_>>() <= 64);
    }

    #[test]
    fn pvt_borrows_the_complete_unmodified_payload() {
        let payload = nav_payload();
        let bytes = packet(0x01, 0x07, &payload);
        let mut seen = false;
        Decoder::new().consume(&bytes, |event| {
            let Event::Frame(frame) = event else {
                panic!("Expected PVT")
            };
            let pvt = frame.nav_pvt().unwrap();
            assert_eq!(pvt.raw, &payload);
            assert_eq!(pvt.raw.as_ptr(), frame.payload.as_ptr());
            assert_eq!(pvt.i_tow, 345_678_800);
            assert_eq!(pvt.fix, Fix {
                kind: 3, position_valid: true, satellites: 18, accuracy_mm: 321,
                latitude_e7: -335_678_901, longitude_e7: -1_223_344_556, altitude_msl_mm: -9_876,
            });
            seen = true;
        });
        assert!(seen);
    }

    #[test]
    fn invalid_fixes_and_unresolved_time_do_not_block_recording() {
        for valid in [0xf8, 1, 2, 4] {
            let mut payload = nav_payload();
            payload[11] = valid;
            payload[20] = 0;
            payload[21] = 0xfe;
            payload[78..80].copy_from_slice(&0xe015u16.to_le_bytes());
            let bytes = packet(1, 7, &payload);
            let mut seen = false;
            Decoder::new().consume(&bytes, |event| {
                let Event::Frame(frame) = event else {
                    panic!("Expected PVT")
                };
                let pvt = frame.nav_pvt().unwrap();
                assert_eq!(pvt.raw, &payload);
                seen = true;
            });
            assert!(seen);
        }
    }

    #[test]
    fn only_a_position_fix_with_fix_ok_and_valid_llh_marks_position_valid() {
        for (kind, flags, invalid_llh, valid) in [
            (0, 1, false, false), (1, 1, false, true), (2, 1, false, true),
            (3, 1, false, true), (4, 1, false, true), (5, 1, false, false),
            (6, 1, false, false), (3, 0, false, false), (3, 1, true, false),
        ] {
            let mut payload = nav_payload();
            payload[20] = kind;
            payload[21] = flags;
            payload[78] = 0x14 | u8::from(invalid_llh);
            let mut fix = None;
            Decoder::new().consume(&packet(1, 7, &payload), |event| {
                if let Event::Frame(frame) = event {
                    fix = frame.nav_pvt().map(|p| (p.fix.kind, p.fix.position_valid));
                }
            });
            assert_eq!(fix, Some((kind, valid)));
        }
    }

    // First four SV records from pyubx2/tests/pygpsdata-NAV.log (blob cc1ed230).
    // The shortened NAV-SAT header and checksum are independent of our encoder.
    const NAV_SAT: &[u8] = &[
        0xb5, 0x62, 0x01, 0x35, 0x38, 0x00, 0x08, 0xb5, 0x62, 0x21, 1, 4, 0, 0,
        0, 2, 31, 18, 221, 0, 17, 0, 0x5f, 0x59, 0x51, 0,
        0, 5, 17, 61, 27, 1, 9, 0, 0x5c, 0x59, 0x51, 0,
        0, 7, 40, 51, 67, 0, 3, 0, 0x5f, 0x59, 0x51, 0,
        0, 9, 0, 15, 89, 0, 0, 0, 0x10, 0x59, 0, 0,
        0xe6, 0xe0,
    ];

    #[test]
    fn nav_sat_measures_nonzero_locked_signals_not_the_pvt_satellite_count() {
        for split in 0..=NAV_SAT.len() {
            let mut decoder = Decoder::new();
            let mut events = feed(&mut decoder, &NAV_SAT[..split]);
            events.extend(feed(&mut decoder, &NAV_SAT[split..]));
            assert_eq!(events, [Output::Signal(Some(29))]); // (31 + 17 + 40) / 3.
        }
        let mut payload = NAV_SAT[6..NAV_SAT.len() - 2].to_vec();
        payload[16] &= !8; // Still locked, no longer used for the solution.
        payload[28] = 3; // Detected but unusable, despite nonzero C/N0.
        payload[52] = 4; // Locked but zero C/N0.
        assert_eq!(feed(&mut Decoder::new(), &packet(1, 0x35, &payload)), [Output::Signal(Some(36))]);
        payload[16] = 1;
        payload[40] = 0;
        assert_eq!(feed(&mut Decoder::new(), &packet(1, 0x35, &payload)), [Output::Signal(None)]);
    }

    #[test]
    fn malformed_sat_messages_cannot_supply_a_signal_measurement() {
        let good = &NAV_SAT[6..NAV_SAT.len() - 2];
        for (version, count, len) in [(2, 4, 56), (1, 3, 56), (1, 5, 56), (1, 4, 55), (1, 0, 7)] {
            let mut payload = good[..len].to_vec();
            payload[4] = version;
            payload[5] = count;
            assert_eq!(
                feed(&mut Decoder::new(), &packet(1, 0x35, &payload)),
                [Output::BadPayload { class: 1, id: 0x35 }]
            );
        }
        let mut corrupt = NAV_SAT.to_vec();
        corrupt[NAV_SAT.len() - 1] ^= 1;
        assert!(matches!(feed(&mut Decoder::new(), &corrupt).first(), Some(Output::BadFrame)));
    }

    #[test]
    fn largest_sat_report_can_span_several_uart_reads() {
        let mut payload = vec![0; MAX_PAYLOAD];
        payload[4..6].copy_from_slice(&[1, 255]);
        for block in payload[8..].chunks_exact_mut(12) {
            block[2] = 38;
            block[8] = 4;
        }
        let mut decoder = Decoder::new();
        let mut events = Vec::new();
        for chunk in packet(1, 0x35, &payload).chunks(512) {
            events.extend(feed(&mut decoder, chunk));
        }
        assert_eq!(events, [Output::Signal(Some(38))]);
    }

    #[test]
    fn config_extension_keeps_unknown_keys_and_all_value_widths() {
        let payload = config_payload();
        assert_eq!(
            config_values(&payload).unwrap().collect::<Vec<_>>(),
            [
                (0x1031_0004, 1),
                (0x2011_0021, 0),
                (0x3021_0001, 200),
                (0x4052_0001, 38_400),
                (0x5011_0062, 0x0123_4567_89ab_cdef),
            ]
        );
        for length in 0..4 {
            assert!(config_values(&payload[..length]).is_err());
        }
        for tail in [vec![0], vec![0; 3], vec![1, 0, 0x21, 0x30, 0]] {
            let mut truncated = payload.clone();
            truncated.extend_from_slice(&tail);
            assert!(config_values(&truncated).is_err());
        }
        for header in [[0, 0, 0, 0], [1, 3, 0, 0], [2, 0, 0, 0]] {
            assert!(config_values(&header).is_err());
        }
        for size in [0u32, 6, 7] {
            let mut bad = vec![1, 0, 0, 0];
            bad.extend_from_slice(&((size << 28) | 1).to_le_bytes());
            bad.extend_from_slice(&[0; 8]);
            assert!(config_values(&bad).is_err());
        }
    }

    #[test]
    fn config_extension_checks_all_truncated_values_and_count_limit() {
        for (size, width) in [(1u32, 1), (2, 1), (3, 2), (4, 4), (5, 8)] {
            for value_len in 0..width {
                let mut bad = vec![1, 0, 0, 0];
                bad.extend_from_slice(&((size << 28) | 1).to_le_bytes());
                bad.extend_from_slice(&[0; 8][..value_len]);
                assert!(config_values(&bad).is_err());
                assert_eq!(
                    feed(&mut Decoder::new(), &packet(6, 0x8b, &bad)),
                    [Output::BadPayload { class: 6, id: 0x8b }]
                );
            }
        }
        let mut payload = vec![1, 0, 0, 0];
        for _ in 0..64 {
            payload.extend_from_slice(&[4, 0, 0x31, 0x10, 1]);
        }
        assert_eq!(config_values(&payload).unwrap().count(), 64);
        payload.extend_from_slice(&[4, 0, 0x31, 0x10, 1]);
        assert!(config_values(&payload).is_err());
    }

    #[test]
    fn commands_are_bounded_and_only_target_ram() {
        let mut out = [0; 128];
        assert_eq!(encode_poll(&mut out), Ok(8));
        assert_eq!(&out[..8], &[0xb5, 0x62, 0x0a, 4, 0, 0, 0x0e, 0x34]);
        assert_eq!(
            encode_poll(&mut [0; 7]),
            Err(Error::BufferTooSmall { needed: 8 })
        );
        let keys = [0x1031_0004, 0x3021_0001];
        let len = encode_get(&keys, &mut out).unwrap();
        assert_eq!(&out[6..10], &[0, 0, 0, 0]);
        assert_eq!(&out[10..len - 2], &[4, 0, 0x31, 0x10, 1, 0, 0x21, 0x30]);
        let values = [(keys[0], 1), (keys[1], 200)];
        let len = encode_set(&values, &mut out).unwrap();
        assert_eq!(&out[6..10], &[0, 1, 0, 0]);
        assert_eq!(
            &out[10..len - 2],
            &[4, 0, 0x31, 0x10, 1, 1, 0, 0x21, 0x30, 200, 0]
        );
        let mut parser = Parser::<FixedBuffer<128>, Wire>::with_fixed_buffer();
        let mut packets = parser.consume_ubx(&out[..len]);
        assert!(matches!(
            packets.next(),
            Some(Ok(UbxPacket::Proto33(PacketRef::Unknown(_))))
        ));
        drop(packets);
        assert_eq!(
            encode_set(&values, &mut [0; 10]),
            Err(Error::BufferTooSmall { needed: 23 })
        );
        assert_eq!(
            encode_set(&[(0x2031_0004, 256)], &mut out),
            Err(Error::ValueTooWide {
                key: 0x2031_0004,
                value: 256,
            })
        );
        assert_eq!(
            encode_get(&[0x1031_0004; 65], &mut [0; 512]),
            Err(Error::TooManyKeys { count: 65 })
        );
    }

    #[test]
    fn storage_frames_round_trip_through_library_validation() {
        let payload = nav_payload();
        let mut frame = [0; 100];
        encode_pvt(&payload, &mut frame);
        assert_eq!(&frame[6..98], &payload);
        assert_eq!(pvt_frame_tow(&frame), Some(345_678_800));
        for index in [6, 98, 99] {
            let mut corrupt = frame;
            corrupt[index] ^= 1;
            assert_eq!(pvt_frame_tow(&corrupt), None);
        }
        finish_packet(0xff, 0xfe, 92, &mut frame);
        assert_eq!(pvt_frame_tow(&frame), None);
    }
}
