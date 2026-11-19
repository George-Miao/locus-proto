use core::fmt;

use chrono::{DateTime, Datelike, NaiveDate, Timelike, Utc};
use snafu::Snafu;
use ublox::{
    UbxProtocol,
    nav_pvt::common::NavPvtValidFlags,
    proto33::{PacketRef, Proto33},
};

pub(crate) const CHUNK: usize = 1024;
pub(crate) const FRAME_LEN: usize = 100;
pub(crate) const SEGMENT_BYTES: u32 = 1024 * FRAME_LEN as u32;

/// A canonical UTC filename. Byte order is chronological order.
#[derive(Clone, Copy, Debug, Eq, Ord, PartialEq, PartialOrd)]
pub(crate) struct SegmentName([u8; 20]);

impl SegmentName {
    pub(crate) fn parse(bytes: &[u8]) -> Option<Self> {
        let name: &[u8; 20] = bytes.try_into().ok()?;
        if name[8] != b'T' || &name[15..] != b"Z.UBX" {
            return None;
        }
        fn digits(bytes: &[u8]) -> Option<u32> {
            bytes.iter().try_fold(0, |n, &b| {
                b.is_ascii_digit().then(|| n * 10 + u32::from(b - b'0'))
            })
        }
        let year = digits(&name[..4])? as i32;
        if !(1980..=2099).contains(&year) {
            return None;
        }
        NaiveDate::from_ymd_opt(year, digits(&name[4..6])?, digits(&name[6..8])?)?.and_hms_opt(
            digits(&name[9..11])?,
            digits(&name[11..13])?,
            digits(&name[13..15])?,
        )?;
        Some(Self(*name))
    }

    pub(crate) fn from_pvt(payload: &[u8; 92]) -> Option<Self> {
        let PacketRef::NavPvt(pvt) = Proto33::match_packet(1, 7, payload).ok()? else {
            return None;
        };
        let required = NavPvtValidFlags::VALID_DATE
            | NavPvtValidFlags::VALID_TIME
            | NavPvtValidFlags::FULLY_RESOLVED;
        if !pvt.valid().contains(required) {
            return None;
        }
        // The receiver's signed fraction can place the UTC instant in the previous second.
        let utc = DateTime::<Utc>::try_from(&pvt).ok()?;
        if !(1980..=2099).contains(&utc.year()) {
            return None;
        }
        fn pair(dst: &mut [u8], value: u32) {
            dst[0] = b'0' + (value / 10) as u8;
            dst[1] = b'0' + (value % 10) as u8;
        }
        let mut name = *b"00000000T000000Z.UBX";
        let year = utc.year() as u32;
        pair(&mut name[0..2], year / 100);
        pair(&mut name[2..4], year % 100);
        pair(&mut name[4..6], utc.month());
        pair(&mut name[6..8], utc.day());
        pair(&mut name[9..11], utc.hour());
        pair(&mut name[11..13], utc.minute());
        pair(&mut name[13..15], utc.second());
        Some(Self(name))
    }

    pub(crate) fn as_str(&self) -> &str {
        core::str::from_utf8(&self.0).expect("segment names contain only ASCII")
    }
}

impl fmt::Display for SegmentName {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum Request {
    Catalog,
    List {
        after: Option<SegmentName>,
    },
    Read {
        name: SegmentName,
        offset: u32,
        len: u16,
    },
    Delete {
        name: SegmentName,
        committed: u32,
    },
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum StatusRequest {
    Basic,
    Extended,
    Capacity,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum Command {
    Status(StatusRequest),
    Storage(Request),
}

// One bounded chunk travels from the SD owner to the selected transport.
#[allow(clippy::large_enum_variant)]
pub(crate) enum Reply {
    Catalog(u32),
    Segment { name: SegmentName, committed: u32 },
    End,
    Data { len: u16, bytes: [u8; CHUNK] },
    Deleted(SegmentName),
    Error(Fault),
}

impl Reply {
    pub(crate) fn write_header(&self, line: &mut impl fmt::Write) -> fmt::Result {
        match self {
            Self::Catalog(revision) => writeln!(line, "CATALOG {revision}"),
            Self::Segment { name, committed } => writeln!(line, "SEGMENT {name} {committed}"),
            Self::End => line.write_str("END\n"),
            Self::Data { len, .. } => writeln!(line, "DATA {len}"),
            Self::Deleted(name) => writeln!(line, "DELETED {name}"),
            Self::Error(error) => writeln!(line, "ERR {error}"),
        }
    }

    pub(crate) fn data(&self) -> &[u8] {
        match self {
            Self::Data { bytes, len } => &bytes[..usize::from(*len)],
            _ => &[],
        }
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq, Snafu)]
pub(crate) enum Fault {
    #[snafu(display("INVALID"))]
    Invalid,

    #[snafu(display("NOT_FOUND"))]
    NotFound,

    #[snafu(display("ACTIVE"))]
    Active,

    #[snafu(display("CHANGED"))]
    Changed,

    #[snafu(display("UNAVAILABLE"))]
    Unavailable,

    #[snafu(display("RANGE"))]
    Range,

    #[snafu(display("IO"))]
    Io,
}

pub(crate) struct Decoder {
    line: [u8; 48],
    len: usize,
}

impl Default for Decoder {
    fn default() -> Self {
        Self {
            line: [0; 48],
            len: 0,
        }
    }
}

impl Decoder {
    pub(crate) fn push(&mut self, byte: u8) -> Option<Result<Command, Fault>> {
        if byte != b'\n' {
            if let Some(slot) = self.line.get_mut(self.len) {
                *slot = byte;
                self.len += 1;
            } else {
                // Discard the entire long line, not just the bytes that did not fit.
                self.len = self.line.len() + 1;
            }
            return None;
        }
        let len = core::mem::take(&mut self.len);
        Some(self.line.get(..len).ok_or(Fault::Invalid).and_then(|line| {
            let line = line.strip_suffix(b"\r").unwrap_or(line);
            match line {
                b"STATUS" => Ok(Command::Status(StatusRequest::Basic)),
                b"STATUS2" => Ok(Command::Status(StatusRequest::Extended)),
                b"STATUS3" => Ok(Command::Status(StatusRequest::Capacity)),
                _ => parse(line).map(Command::Storage),
            }
        }))
    }

    // A BLE write is a fragment of exactly one log command. Reject pipelining
    // rather than acknowledge a prefix and lose the remainder of that write.
    pub(crate) fn log_fragment(&mut self, bytes: &[u8]) -> Option<Result<Request, Fault>> {
        for (i, &byte) in bytes.iter().enumerate() {
            if let Some(command) = self.push(byte) {
                return Some(match command {
                    Ok(Command::Storage(request)) if i + 1 == bytes.len() => Ok(request),
                    Err(fault) => Err(fault),
                    _ => Err(Fault::Invalid),
                });
            }
        }
        None
    }
}

fn parse(line: &[u8]) -> Result<Request, Fault> {
    let mut fields = line.split(|byte| *byte == b' ');
    let op = fields.next().ok_or(Fault::Invalid)?;
    let name = |token: &[u8]| SegmentName::parse(token).ok_or(Fault::Invalid);
    let number = |token: &[u8]| {
        if token.is_empty() || !token.iter().all(u8::is_ascii_digit) {
            return Err(Fault::Invalid);
        }
        core::str::from_utf8(token)
            .ok()
            .and_then(|value| value.parse::<u32>().ok())
            .ok_or(Fault::Range)
    };
    let request = match op {
        b"CATALOG" => Request::Catalog,
        b"LIST" => Request::List {
            after: fields.next().map(name).transpose()?,
        },
        b"READ" => {
            let name = name(fields.next().ok_or(Fault::Invalid)?)?;
            let offset = number(fields.next().ok_or(Fault::Invalid)?)?;
            let len = number(fields.next().ok_or(Fault::Invalid)?)?;
            if len > CHUNK as u32 || offset > SEGMENT_BYTES - len {
                return Err(Fault::Range);
            }
            Request::Read {
                name,
                offset,
                len: len as u16,
            }
        }
        b"DELETE" => {
            let name = name(fields.next().ok_or(Fault::Invalid)?)?;
            let committed = number(fields.next().ok_or(Fault::Invalid)?)?;
            if committed > SEGMENT_BYTES || !committed.is_multiple_of(FRAME_LEN as u32) {
                return Err(Fault::Range);
            }
            Request::Delete { name, committed }
        }
        _ => return Err(Fault::Invalid),
    };
    if fields.next().is_some() {
        return Err(Fault::Invalid);
    }
    Ok(request)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn log_fragments_at_the_default_mtu_form_one_command_and_reject_pipelining() {
        let mut decoder = Decoder::default();
        let mut fragments = b"READ 20240229T235959Z.UBX 1234 1024\r\n".chunks(20);
        assert_eq!(decoder.log_fragment(fragments.next().unwrap()), None);
        assert_eq!(
            decoder.log_fragment(fragments.next().unwrap()),
            Some(Ok(Request::Read {
                name: SegmentName::parse(b"20240229T235959Z.UBX").unwrap(),
                offset: 1234,
                len: 1024,
            }))
        );
        assert_eq!(decoder.log_fragment(b"LIST\nREAD"), Some(Err(Fault::Invalid)));
        assert_eq!(decoder.log_fragment(b"STATUS\n"), Some(Err(Fault::Invalid)));
        assert_eq!(decoder.log_fragment(b"LIST\n"), Some(Ok(Request::List { after: None })));
    }

    #[test]
    fn catalog_and_delete_use_the_same_bounded_command_stream() {
        let name = SegmentName::parse(b"20240229T235959Z.UBX").unwrap();
        let mut decoder = Decoder::default();
        assert_eq!(decoder.log_fragment(b"CATALOG\n"), Some(Ok(Request::Catalog)));
        let (head, tail) = b"DELETE 20240229T235959Z.UBX 102400\r\n".split_at(20);
        assert_eq!(decoder.log_fragment(head), None);
        assert_eq!(
            decoder.log_fragment(tail),
            Some(Ok(Request::Delete { name, committed: 102400 }))
        );
        for line in [
            b"CATALOG now\n".as_slice(),
            b"DELETE 20240229T235959Z.UBX\n",
            b"DELETE 20240229T235959Z.UBX -1\n",
            b"DELETE 20240229T235959Z.UBX 100 extra\n",
            b"DELETE ../20240229T235959Z.UBX 0\n",
            b"DELETE 202402~1.UBX 0\n",
            b"DELETE 20240229t235959z.ubx 0\n",
            b"DELETE 20230229T235959Z.UBX 0\n",
            b"DELETE 20240229T235959Z.UBX 0\nCATALOG\n",
        ] {
            assert_eq!(decoder.log_fragment(line), Some(Err(Fault::Invalid)));
        }
        for line in [
            b"DELETE 20240229T235959Z.UBX 101\n".as_slice(),
            b"DELETE 20240229T235959Z.UBX 102500\n",
            b"DELETE 20240229T235959Z.UBX 4294967296\n",
        ] {
            assert_eq!(decoder.log_fragment(line), Some(Err(Fault::Range)));
        }
        assert_eq!(
            decoder.log_fragment(b"DELETE 20240229T235959Z.UBX 0\n"),
            Some(Ok(Request::Delete { name, committed: 0 }))
        );
    }

    #[test]
    fn catalog_and_delete_replies_terminate_at_the_newline() {
        let name = SegmentName::parse(b"20240229T235959Z.UBX").unwrap();
        let header = |reply: Reply, expected: &str| {
            let mut line = std::string::String::new();
            reply.write_header(&mut line).unwrap();
            assert_eq!(line, expected);
            assert!(reply.data().is_empty());
        };
        header(Reply::Catalog(u32::MAX), "CATALOG 4294967295\n");
        header(Reply::Deleted(name), "DELETED 20240229T235959Z.UBX\n");
        header(Reply::Error(Fault::Active), "ERR ACTIVE\n");
        header(Reply::Error(Fault::Changed), "ERR CHANGED\n");
        header(Reply::Error(Fault::NotFound), "ERR NOT_FOUND\n");
        header(Reply::Error(Fault::Invalid), "ERR INVALID\n");
    }

    #[test]
    fn reply_header_and_payload_do_not_frame_or_pad_binary_bytes() {
        let mut bytes = [0xaa; CHUNK];
        bytes[..4].copy_from_slice(b"\n\0\xff\r");
        let reply = Reply::Data { len: 4, bytes };
        let mut header = std::string::String::new();
        reply.write_header(&mut header).unwrap();
        assert_eq!(header, "DATA 4\n");
        assert_eq!(reply.data(), b"\n\0\xff\r");
    }

    #[test]
    fn long_line_does_not_turn_its_suffix_into_a_command() {
        let mut decoder = Decoder::default();
        for &byte in b"000000000000000000000000000000000000000000000000000000LIST" {
            assert_eq!(decoder.push(byte), None);
        }
        assert_eq!(decoder.push(b'\n'), Some(Err(Fault::Invalid)));
        assert_eq!(
            b"LIST\r\n".iter().find_map(|&b| decoder.push(b)),
            Some(Ok(Command::Storage(Request::List { after: None })))
        );
    }

    #[test]
    fn status_has_no_arguments_and_does_not_consume_the_next_request() {
        let mut decoder = Decoder::default();
        let mut commands = b"STATUS now\nSTATUS\r\nSTATUS2\r\nSTATUS3\r\nLIST\n"
            .iter()
            .filter_map(|&byte| decoder.push(byte));
        assert_eq!(commands.next(), Some(Err(Fault::Invalid)));
        assert_eq!(commands.next(), Some(Ok(Command::Status(StatusRequest::Basic))));
        assert_eq!(commands.next(), Some(Ok(Command::Status(StatusRequest::Extended))));
        assert_eq!(commands.next(), Some(Ok(Command::Status(StatusRequest::Capacity))));
        assert_eq!(
            commands.next(),
            Some(Ok(Command::Storage(Request::List { after: None })))
        );
        assert_eq!(commands.next(), None);
    }

    #[test]
    fn read_is_bounded_by_segment_capacity_even_for_unaligned_ranges() {
        let name = SegmentName::parse(b"20240229T235959Z.UBX").unwrap();
        assert_eq!(
            parse(b"LIST 20240229T235959Z.UBX"),
            Ok(Request::List { after: Some(name) })
        );
        assert_eq!(
            parse(b"READ 20240229T235959Z.UBX 102399 1"),
            Ok(Request::Read {
                name,
                offset: 102399,
                len: 1
            })
        );
        assert_eq!(
            parse(b"READ 20240229T235959Z.UBX 102400 0"),
            Ok(Request::Read {
                name,
                offset: 102400,
                len: 0
            })
        );
        for line in [
            b"READ 20240229T235959Z.UBX 4294967296 1".as_slice(),
            b"READ 20240229T235959Z.UBX 0 1025",
            b"READ 20240229T235959Z.UBX 102400 1",
        ] {
            assert_eq!(parse(line), Err(Fault::Range));
        }
        for line in [
            b"LIST 0".as_slice(),
            b"LIST 20230229T235959Z.UBX",
            b"LIST 20250201T120060Z.UBX",
            b"READ ../20240101T120000Z.UBX 0 100",
            b"READ 20240101T120000Z.UBX 0 100 extra",
        ] {
            assert_eq!(parse(line), Err(Fault::Invalid));
        }
    }

    #[test]
    fn filename_uses_resolved_receiver_time_even_without_a_position_fix() {
        let mut payload = [0; 92];
        payload[4..6].copy_from_slice(&2024u16.to_le_bytes());
        payload[6..8].copy_from_slice(&[3, 1]);
        payload[11] = 3;
        assert_eq!(SegmentName::from_pvt(&payload), None);
        payload[11] = 7;
        payload[16..20].copy_from_slice(&(-1i32).to_le_bytes());
        assert_eq!(
            SegmentName::from_pvt(&payload).unwrap().as_str(),
            "20240229T235959Z.UBX"
        );
        payload[8] = 24;
        assert_eq!(SegmentName::from_pvt(&payload), None);
    }
}
