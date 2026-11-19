const WARNING_MS: u64 = 5_000;

// These values are shared by USB STATUS2 and the BLE diagnostic characteristic.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
#[repr(u8)]
pub(crate) enum Code {
    GnssTimeout = 1,
    GnssRejected = 2,
    GnssConfig = 3,
    GnssReceive = 4,
    GnssTransmit = 5,
    SdUnavailable = 8,
    SdIo = 9,
    SdLayout = 10,
    SdRecord = 11,
    SdUtc = 12,
    SdDownload = 13,
    SdFormat = 14,
    BatteryRead = 16,
    BleController = 20,
    BleHost = 21,
    BleAdvertising = 22,
    BleStopped = 23,
    InvalidFrame = 25,
    RecordDropped = 26,
    RecordInterval = 27,
    BleNotify = 28,
    BleGatt = 29,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum Fault {
    Gnss,
    Storage,
    Battery,
    Ble,
}

// Keep the original debug detail with its active code so replay cannot disagree
// with the phone. Warnings need only their expiry time, not a text backlog.
struct State<T> {
    faults: [Option<(Code, T)>; 4],
    until: [u64; 5],
    last: u8,
    count: u32,
}

impl<T> State<T> {
    const fn new() -> Self {
        Self { faults: [const { None }; 4], until: [0; 5], last: 0, count: 0 }
    }

    fn note(&mut self, code: Code) {
        self.last = code as u8;
        self.count = self.count.saturating_add(1);
    }

    fn set(&mut self, fault: Fault, code: Code, detail: T) -> bool {
        let slot = &mut self.faults[fault as usize];
        let previous = slot.as_ref().map(|(code, _)| *code);
        *slot = Some((code, detail));
        if previous != Some(code) {
            self.note(code);
        }
        previous.is_none()
    }

    fn clear(&mut self, fault: Fault) -> bool {
        let slot = &mut self.faults[fault as usize];
        let was_active = slot.is_some();
        *slot = None;
        was_active
    }

    fn details(&self) -> impl Iterator<Item = &T> {
        self.faults.iter().flatten().map(|(_, detail)| detail)
    }

    fn warn(&mut self, code: Code, now: u64) -> bool {
        let bit = code as usize - Code::InvalidFrame as usize;
        let until = now.saturating_add(WARNING_MS);
        let extended = until > self.until[bit];
        self.until[bit] = self.until[bit].max(until);
        self.note(code);
        extended && !self.has_fault()
    }

    fn has_fault(&self) -> bool {
        self.faults.iter().any(Option::is_some)
    }

    fn red(&self, now: u64) -> bool {
        self.has_fault() || self.until.iter().any(|&until| now < until)
    }

    fn red_deadline(&self, now: u64) -> Option<u64> {
        if self.has_fault() {
            return None;
        }
        self.until.iter().copied().max().filter(|&until| now < until)
    }

    fn packet(&self, now: u64) -> [u8; 12] {
        let mut bytes = [0; 12];
        bytes[0] = 1;
        for (out, fault) in bytes[1..5].iter_mut().zip(&self.faults) {
            *out = fault.as_ref().map_or(0, |(code, _)| *code as u8);
        }
        for (bit, &until) in self.until.iter().enumerate() {
            bytes[5] |= u8::from(now < until) << bit;
        }
        bytes[6] = self.last;
        bytes[8..12].copy_from_slice(&self.count.to_le_bytes());
        bytes
    }
}

cfg_select! {
    target_os = "none" => {
        mod device;
        pub(crate) use device::{clear, packet, red, red_deadline, replay, set, warn};
    }
    _ => {}
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn independent_fault_transitions_keep_the_last_error_after_recovery() {
        let mut state = State::new();
        assert_eq!(state.packet(0), [1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]);
        assert!(!state.red(0));
        state.set(Fault::Gnss, Code::GnssRejected, "NAK");
        state.set(Fault::Storage, Code::SdUtc, "UTC");
        state.set(Fault::Battery, Code::BatteryRead, "gauge");
        state.set(Fault::Ble, Code::BleHost, "host");
        state.set(Fault::Ble, Code::BleHost, "host detail");
        assert_eq!(state.packet(10), [1, 2, 12, 16, 21, 0, 21, 0, 4, 0, 0, 0]);
        assert!(state.red(10));
        assert_eq!(state.red_deadline(10), None);
        state.clear(Fault::Storage);
        state.clear(Fault::Storage);
        state.set(Fault::Gnss, Code::GnssReceive, "RX");
        assert_eq!(state.packet(10), [1, 4, 0, 16, 21, 0, 4, 0, 5, 0, 0, 0]);
        assert!(state.details().copied().eq(["RX", "gauge", "host detail"]));
        state.clear(Fault::Battery);
        state.clear(Fault::Ble);
        state.clear(Fault::Gnss);
        assert!(!state.red(10));
        assert_eq!(state.packet(10), [1, 0, 0, 0, 0, 0, 4, 0, 5, 0, 0, 0]);
        state.set(Fault::Gnss, Code::GnssReceive, "RX again");
        assert_eq!(state.packet(10)[8], 6);
    }

    #[test]
    fn every_warning_has_its_own_five_second_window_including_at_boot() {
        let mut state = State::<()>::new();
        state.warn(Code::InvalidFrame, 0);
        state.warn(Code::RecordDropped, 0);
        state.warn(Code::RecordInterval, 100);
        state.warn(Code::BleNotify, 200);
        state.warn(Code::BleGatt, 300);
        state.warn(Code::InvalidFrame, 1_000);
        assert_eq!(state.packet(4_999), [1, 0, 0, 0, 0, 31, 25, 0, 6, 0, 0, 0]);
        assert_eq!(state.packet(5_000)[5], 0b1_1101);
        assert_eq!(state.packet(5_100)[5], 0b1_1001);
        assert_eq!(state.packet(5_200)[5], 0b1_0001);
        assert_eq!(state.packet(5_300)[5], 1);
        assert_eq!(state.red_deadline(5_300), Some(6_000));
        state.set(Fault::Battery, Code::BatteryRead, ());
        assert_eq!(state.red_deadline(5_300), None);
        state.clear(Fault::Battery);
        assert!(state.red(5_999));
        assert!(!state.red(6_000));
        assert_eq!(state.red_deadline(6_000), None);
        assert_eq!(state.packet(6_000), [1, 0, 0, 0, 0, 0, 16, 0, 7, 0, 0, 0]);
    }

    #[test]
    fn the_boot_count_is_little_endian_and_saturates_without_freezing_the_last_code() {
        let mut state = State::<()>::new();
        for _ in 0..260 {
            state.warn(Code::RecordDropped, 100);
        }
        assert_eq!(&state.packet(100)[8..], &[4, 1, 0, 0]);
        state.count = u32::MAX - 1;
        state.warn(Code::BleGatt, 101);
        state.set(Fault::Gnss, Code::GnssTimeout, ());
        assert_eq!(state.packet(102), [1, 1, 0, 0, 0, 18, 1, 0, 255, 255, 255, 255]);
    }
}
