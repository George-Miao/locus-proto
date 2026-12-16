pub(crate) mod errors;

use crate::ubx::Fix;

const UNAVAILABLE: u8 = u8::MAX;
const BATTERY_FRESH_MS: u64 = 3_000;
const PVT_FRESH_DS: u16 = 30;
const SIGNAL_FRESH_MS: u64 = 5_000;
const RECORDING_MS: u64 = 3_000;

#[derive(Clone, Copy)]
pub(crate) struct Battery {
    percent: u8,
    millivolts: u16,
    rate: i16,
}

impl Battery {
    pub(crate) fn percent(soc: [u8; 2]) -> u8 {
        // SOC is unsigned 8.8. Keep the whole percent used by the BLE Battery Service.
        soc[0].min(100)
    }

    pub(crate) fn from_gauge(percent: u8, vcell: [u8; 2], crate_reg: [u8; 2]) -> Self {
        // MAX17048 VCELL is 78.125 uV per LSB. Round 5/64 mV to the nearest mV.
        let raw = u32::from(u16::from_be_bytes(vcell));
        Self {
            percent,
            millivolts: ((raw * 5 + 32) / 64) as u16,
            rate: i16::from_be_bytes(crate_reg),
        }
    }
}

#[derive(Clone, Copy)]
pub(crate) enum Card {
    Starting,
    Unavailable,
    Ready,
    Recording(u64),
    Error,
}

#[derive(Clone, Copy)]
pub(crate) struct Capacity {
    used: u32,
    total: u32,
}

impl Capacity {
    const UNAVAILABLE: Self = Self { used: 0, total: 0 };

    fn from_clusters(total: u32, free: u32, sectors: u32) -> Self {
        let Some(used) = total.checked_sub(free) else {
            return Self::UNAVAILABLE;
        };
        let Some(total) = total.checked_mul(sectors) else {
            return Self::UNAVAILABLE;
        };
        Self {
            used: used * sectors,
            total,
        }
    }

    pub(crate) fn packet(self) -> [u8; 9] {
        let mut bytes = [0; 9];
        bytes[0] = 1;
        bytes[1..5].copy_from_slice(&self.used.to_le_bytes());
        bytes[5..9].copy_from_slice(&self.total.to_le_bytes());
        bytes
    }
}

impl From<fatfs::FileSystemStats> for Capacity {
    fn from(stats: fatfs::FileSystemStats) -> Self {
        // The mounted volume has 512-byte sectors. Convert before multiplying:
        // a byte count can overflow u32 on an ordinary SD card.
        Self::from_clusters(
            stats.total_clusters(),
            stats.free_clusters(),
            stats.cluster_size() / 512,
        )
    }
}

#[derive(Clone, Copy)]
struct Snapshot {
    battery: Option<(u64, Battery)>,
    pvt: Option<(u64, Fix)>,
    signal: Option<(u64, u8)>,
    card: Card,
    capacity: Capacity,
    verified: u32,
}

fn valid_position(fix: &Fix) -> bool {
    fix.position_valid
        && (-900_000_000..=900_000_000).contains(&fix.latitude_e7)
        && (-1_800_000_000..=1_800_000_000).contains(&fix.longitude_e7)
}

impl Snapshot {
    const EMPTY: Self = Self {
        battery: None,
        pvt: None,
        signal: None,
        card: Card::Starting,
        capacity: Capacity::UNAVAILABLE,
        verified: 0,
    };

    fn mounted_capacity(&self) -> Capacity {
        match self.card {
            Card::Ready | Card::Recording(_) => self.capacity,
            Card::Starting | Card::Unavailable | Card::Error => Capacity::UNAVAILABLE,
        }
    }

    fn pvt_age_ds(&self, now_ms: u64) -> u16 {
        self.pvt.as_ref().map_or(u16::MAX, |(at, _)| {
            (now_ms.saturating_sub(*at) / 100).min(u64::from(u16::MAX - 1)) as u16
        })
    }

    fn encode(&self, now_ms: u64) -> [u8; 20] {
        self.encode_status(now_ms, self.pvt_age_ds(now_ms))
    }

    fn packets(&self, now_ms: u64) -> ([u8; 20], [u8; 16]) {
        let age = self.pvt_age_ds(now_ms);
        (self.encode_status(now_ms, age), self.encode_position(age))
    }

    fn encode_position(&self, age: u16) -> [u8; 16] {
        let mut bytes = [0; 16];
        bytes[0] = 1;
        bytes[2..4].copy_from_slice(&age.to_le_bytes());
        let Some((_, fix)) = &self.pvt else { return bytes };
        if age >= PVT_FRESH_DS || !valid_position(fix) {
            return bytes;
        }
        bytes[1] = 1;
        bytes[4..8].copy_from_slice(&fix.latitude_e7.to_le_bytes());
        bytes[8..12].copy_from_slice(&fix.longitude_e7.to_le_bytes());
        if matches!(fix.kind, 3 | 4) {
            bytes[1] |= 2;
            bytes[12..16].copy_from_slice(&fix.altitude_msl_mm.to_le_bytes());
        }
        bytes
    }

    fn encode_status(&self, now_ms: u64, age: u16) -> [u8; 20] {
        let mut bytes = [0; 20];
        bytes[0] = 1;
        bytes[1] = UNAVAILABLE;
        if let Some((at, battery)) = self.battery
            && now_ms.saturating_sub(at) < BATTERY_FRESH_MS
        {
            bytes[1] = battery.percent;
            bytes[2..4].copy_from_slice(&battery.millivolts.to_le_bytes());
            bytes[4..6].copy_from_slice(&battery.rate.to_le_bytes());
        }
        bytes[6] = UNAVAILABLE;
        if let Some((_, fix)) = &self.pvt
            && age < PVT_FRESH_DS
            && fix.kind <= 5
        {
            bytes[6] = fix.kind | if valid_position(fix) { 0x80 } else { 0 };
            bytes[7] = fix.satellites;
            bytes[8..12].copy_from_slice(&fix.accuracy_mm.to_le_bytes());
        }
        bytes[12] = match self.signal {
            Some((at, mean)) if now_ms.saturating_sub(at) < SIGNAL_FRESH_MS => mean,
            _ => UNAVAILABLE,
        };
        bytes[13] = match self.card {
            Card::Starting => 0,
            Card::Unavailable => 1,
            Card::Recording(at) if now_ms.saturating_sub(at) < RECORDING_MS => 3,
            Card::Ready | Card::Recording(_) => 2,
            Card::Error => 4,
        };
        bytes[14..18].copy_from_slice(&self.verified.to_le_bytes());
        bytes[18..20].copy_from_slice(&age.to_le_bytes());
        bytes
    }
}

cfg_select! {
    target_os = "none" => {
        mod device;
        pub(crate) use device::{
            battery, capacity, capacity_packet, card, packet, packets, position_packet, pvt, recorded,
            signal,
        };
    }
    _ => {}
}

#[cfg(test)]
mod tests {
    use super::*;

    fn samples() -> Snapshot {
        Snapshot {
            battery: Some((500, Battery::from_gauge(
                Battery::percent([73, 128]), [0xc2, 0x80], [0xff, 0xfb],
            ))),
            pvt: Some((1_000, Fix {
                kind: 3, position_valid: true, satellites: 9, accuracy_mm: 1_250,
                latitude_e7: -335_678_901, longitude_e7: -1_223_344_556, altitude_msl_mm: -9_876,
            })),
            signal: Some((1_000, 38)),
            card: Card::Recording(1_000),
            capacity: Capacity::UNAVAILABLE,
            verified: 1_234_567,
        }
    }

    #[test]
    fn v1_packet_matches_the_golden_vector_and_startup_sentinels() {
        assert_eq!(samples().encode(1_250), [
            1, 73, 0x32, 0x0f, 0xfb, 0xff, 0x83, 9, 0xe2, 4, 0, 0, 38, 3, 0x87, 0xd6, 0x12, 0, 2, 0,
        ]);
        assert_eq!(Snapshot::EMPTY.encode(0), [
            1, 255, 0, 0, 0, 0, 255, 0, 0, 0, 0, 0, 255, 0, 0, 0, 0, 0, 255, 255,
        ]);
    }

    #[test]
    fn fresh_position_packets_preserve_signed_msl_and_share_the_status_age() {
        let mut s = samples();
        for kind in [1, 2, 3, 4] {
            s.pvt.as_mut().unwrap().1.kind = kind;
            let (status, position) = s.packets(3_999);
            assert_eq!(&position[2..4], &status[18..20]);
            let mut expected = [
                1, 3, 29, 0, 0x4b, 0xf2, 0xfd, 0xeb, 0x54, 0x3e, 0x15, 0xb7,
                0x6c, 0xd9, 0xff, 0xff,
            ];
            if kind < 3 {
                expected[1] = 1;
                expected[12..].fill(0);
            }
            assert_eq!(position, expected);
        }
    }

    #[test]
    fn unavailable_positions_keep_the_sample_age_but_clear_all_fields() {
        let mut s = samples();
        for (snapshot, now, age) in [
            (Snapshot::EMPTY, 0, u16::MAX),
            (s, 4_000, 30),
            (s, u64::MAX, u16::MAX - 1),
        ] {
            let (status, position) = snapshot.packets(now);
            assert_eq!(&position[..2], &[1, 0]);
            assert_eq!(&position[2..4], &age.to_le_bytes());
            assert_eq!(&position[2..4], &status[18..20]);
            assert_eq!(&position[4..], &[0; 12]);
        }
        s.pvt.as_mut().unwrap().1.position_valid = false;
        assert_eq!(s.packets(1_250).1, [1, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]);
    }

    #[test]
    fn position_accepts_zero_and_geographic_limits_but_not_out_of_range_coordinates() {
        let mut s = samples();
        for (lat, lon, flags) in [
            (0, 0, 3),
            (900_000_000, -1_800_000_000, 3),
            (-900_000_000, 1_800_000_000, 3),
            (900_000_001, 0, 0),
            (-900_000_001, 0, 0),
            (0, 1_800_000_001, 0),
            (0, -1_800_000_001, 0),
        ] {
            let fix = &mut s.pvt.as_mut().unwrap().1;
            fix.latitude_e7 = lat;
            fix.longitude_e7 = lon;
            fix.altitude_msl_mm = 0;
            let (status, position) = s.packets(1_000);
            assert_eq!(status[6], if flags == 0 { 3 } else { 0x83 });
            assert_eq!(&position[..4], &[1, flags, 0, 0]);
            if flags == 0 {
                assert_eq!(&position[4..], &[0; 12]);
            } else {
                assert_eq!(&position[4..8], &lat.to_le_bytes());
                assert_eq!(&position[8..12], &lon.to_le_bytes());
                assert_eq!(&position[12..], &[0; 4]);
            }
        }
    }

    #[test]
    fn gauge_words_use_the_full_voltage_and_signed_rate() {
        assert_eq!(Battery::percent([128, 10]), 100);
        let sample = Battery::from_gauge(0, [0xa0, 0x20], [0x80, 0x01]);
        assert_eq!(sample.millivolts, 3_203); // 3202.5 mV, rounded up.
        assert_eq!(sample.rate, -32_767);
    }

    #[test]
    fn gauge_pvt_signal_and_verified_writes_expire_independently() {
        let s = samples();
        assert_eq!(s.encode(3_499)[1], 73);
        assert_eq!(&s.encode(3_500)[1..7], &[255, 0, 0, 0, 0, 0x83]);
        assert_eq!(s.encode(3_999)[6], 0x83);
        let waiting = s.encode(4_000);
        assert_eq!(&waiting[6..14], &[255, 0, 0, 0, 0, 0, 38, 2]);
        assert_eq!(&waiting[14..20], &[0x87, 0xd6, 0x12, 0, 30, 0]);
        assert_eq!(s.encode(5_999)[12], 38);
        assert_eq!(s.encode(6_000)[12], 255);
        assert_eq!(&s.encode(u64::MAX)[18..20], &[0xfe, 0xff]);
    }

    #[test]
    fn card_fault_or_absence_does_not_erase_the_boot_count() {
        let mut s = samples();
        for (card, code) in [(Card::Unavailable, 1), (Card::Ready, 2), (Card::Error, 4)] {
            s.card = card;
            assert_eq!(&s.encode(1_250)[13..18], &[code, 0x87, 0xd6, 0x12, 0]);
        }
    }

    #[test]
    fn capacity_keeps_sector_precision_above_32_gib_and_clears_when_offline() {
        let mut s = samples();
        s.capacity = Capacity::from_clusters(2_097_152, 1_048_575, 64);
        // 32 GiB + 64 sectors allocated on a 64 GiB volume.
        let expected = [1, 0x40, 0, 0, 4, 0, 0, 0, 8];
        for card in [Card::Ready, Card::Recording(1_000)] {
            s.card = card;
            assert_eq!(s.mounted_capacity().packet(), expected);
        }
        for card in [Card::Starting, Card::Unavailable, Card::Error] {
            s.card = card;
            assert_eq!(s.mounted_capacity().packet(), [1, 0, 0, 0, 0, 0, 0, 0, 0]);
        }
    }
}
