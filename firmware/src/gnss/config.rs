use snafu::{ResultExt, Snafu};

use crate::{
    status::errors::Code,
    ubx::{self, config_values, encode_get, encode_poll, encode_set},
};

pub(crate) const PACKET_CAPACITY: usize = 128;
const RESPONSE_MS: u64 = 3_000;
const STARTUP_MS: u64 = 1_500;
const STARTUP_POLLS: u8 = 5;
const SIGNAL_PAUSE_MS: u64 = 500;
const PVT_WAIT_MS: u64 = 15_000;
const PVT_STALE_MS: u64 = 2_000;
const PVT_STEPS: u8 = 5;
const WEEK_MS: u32 = 604_800_000;
const SIGNAL_MASK: u32 = ((1 << 9) - 1) << 9;
#[cfg(test)]
const HEALTH: usize = 18;
const NMEA: usize = 19;
const SAT: usize = 20;

#[derive(Clone, Copy)]
struct Setting {
    key: u32,
    desired: u32,
}

impl Setting {
    const fn new(key: u32, value: u32) -> Self {
        Self {
            key,
            desired: value,
        }
    }
}

// F10 SPG 6.00 interface description, sections 4.9.10, 4.9.12, 4.9.16,
// 4.9.20 and 4.9.26-28. Values use the storage width encoded in each key.
// DAN-F10N integration manual 2.1.2 requires both bands of each constellation.
// No other constellation, satellite mask or navigation filter is changed.
const SETTINGS: [Setting; 21] = [
    Setting::new(0x20110021, 0),      // Portable dynamics.
    Setting::new(0x20110011, 3),      // Automatic 2D/3D fix.
    Setting::new(0x30210001, 200),    // Measurement interval in milliseconds.
    Setting::new(0x30210002, 1),      // One measurement per navigation epoch.
    Setting::new(0x40520001, 38_400), // UART1 baud rate.
    Setting::new(0x10730001, 1),      // UART1 UBX input.
    Setting::new(0x10740001, 1),      // UART1 UBX output.
    Setting::new(0x20910007, 1),      // NAV-PVT every epoch on UART1.
    Setting::new(0x20910346, 0),      // NAV-SIG only when polled.
    Setting::new(0x1031001f, 1),      // GPS.
    Setting::new(0x10310001, 1),      // GPS L1C/A.
    Setting::new(0x10310004, 1),      // GPS L5.
    Setting::new(0x10310021, 1),      // Galileo.
    Setting::new(0x10310007, 1),      // Galileo E1.
    Setting::new(0x10310009, 1),      // Galileo E5a.
    Setting::new(0x10310022, 1),      // BeiDou.
    Setting::new(0x1031000f, 1),      // BeiDou B1C.
    Setting::new(0x10310028, 1),      // BeiDou B2a.
    // Respect GPS L5 health, integration manual 2.1.3, table 4.
    Setting::new(0x10320001, 0),
    Setting::new(0x10740002, 0), // UART1 NMEA output, changed only after 5 Hz proof.
    // One NAV-SAT per five 200 ms epochs. Disable NMEA in the same RAM transaction.
    // 8N1 at 38,400 gives 3,840 bytes/s. PVT + SAT uses 500 + 16 + 12*numSvs.
    Setting::new(0x20910016, 5),
];

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Stage {
    PollVersion,
    Version,
    ReadInitial,
    Initial,
    SetProfile,
    ProfileAck,
    SignalPause,
    ReadProfile,
    ProfileReadback,
    Pvt,
    SetOutputs,
    OutputsAck,
    ReadFinal,
    FinalReadback,
    Ready,
}

impl Stage {
    fn label(self) -> &'static str {
        match self {
            Self::PollVersion | Self::Version => "MON-VER",
            Self::ReadInitial | Self::Initial => "read-current",
            Self::SetProfile | Self::ProfileAck => "profile-ACK",
            Self::SignalPause => "signal-pause",
            Self::ReadProfile | Self::ProfileReadback => "profile-readback",
            Self::Pvt => "verify-5Hz",
            Self::SetOutputs | Self::OutputsAck => "outputs-ACK",
            Self::ReadFinal | Self::FinalReadback => "final-readback",
            Self::Ready => "ready",
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Snafu)]
pub(super) enum Failure {
    #[snafu(display("timeout"))]
    Timeout,

    #[snafu(display("NAK-unsupported-or-invalid"))]
    Rejected,

    #[snafu(display("malformed-reply"))]
    Malformed,

    #[snafu(display("encode: {source}"))]
    Encoding { source: ubx::Error },

    #[snafu(display("decode: {source}"))]
    Decode { source: ubx::Error },

    #[snafu(display("missing-key={key:08X}"))]
    Missing { key: u32 },

    #[snafu(display("unexpected-key={key:08X}"))]
    Unexpected { key: u32 },

    #[snafu(display("duplicate-key={key:08X}"))]
    Duplicate { key: u32 },

    #[snafu(display("mismatch key={key:08X} want={expected} got={actual}"))]
    Mismatch {
        key: u32,
        expected: u32,
        actual: u32,
    },

    #[snafu(display("UART-RX-data-loss"))]
    Receive,

    #[snafu(display("UART-TX-error"))]
    Transmit,
}

impl Failure {
    fn code(self, stage: Stage) -> Code {
        match self {
            // Once setup is verified, the deadline and payload checks watch the PVT stream.
            Self::Timeout | Self::Malformed if stage == Stage::Ready => Code::GnssReceive,
            Self::Timeout => Code::GnssTimeout,
            Self::Rejected => Code::GnssRejected,
            Self::Receive => Code::GnssReceive,
            Self::Transmit => Code::GnssTransmit,
            Self::Malformed
            | Self::Encoding { .. }
            | Self::Decode { .. }
            | Self::Missing { .. }
            | Self::Unexpected { .. }
            | Self::Duplicate { .. }
            | Self::Mismatch { .. } => Code::GnssConfig,
        }
    }
}

pub(crate) struct Profile {
    stage: Stage,
    failure: Option<Failure>,
    reported: bool,
    deadline: u64,
    polls: u8,
    changed: u32,
    outputs: u32,
    nmea: u32,
    sat: u32,
    last_pvt: Option<u32>,
    steps: u8,
}

impl Profile {
    pub(crate) const fn new() -> Self {
        Self {
            stage: Stage::PollVersion,
            failure: None,
            reported: false,
            deadline: 0,
            polls: 0,
            changed: 0,
            outputs: 0,
            nmea: 0,
            sat: 0,
            last_pvt: None,
            steps: 0,
        }
    }

    pub(crate) fn deadline(&self) -> Option<u64> {
        if self.failure.is_some() {
            return None;
        }
        match self.stage {
            Stage::Version
            | Stage::Initial
            | Stage::ProfileAck
            | Stage::SignalPause
            | Stage::ProfileReadback
            | Stage::Pvt
            | Stage::OutputsAck
            | Stage::FinalReadback
            | Stage::Ready => Some(self.deadline),
            _ => None,
        }
    }

    pub(crate) fn tick(&mut self, now: u64) {
        let Some(deadline) = self.deadline() else {
            return;
        };
        if now < deadline {
            return;
        }
        if self.stage == Stage::SignalPause {
            self.stage = Stage::ReadProfile;
            return;
        }
        if self.stage == Stage::Version && self.polls < STARTUP_POLLS {
            self.stage = Stage::PollVersion;
            return;
        }
        self.fail(Failure::Timeout);
    }

    // Only one request is in flight. The caller drains this entire packet before
    // asking for another. All VALSET packets select RAM alone, never BBR or flash.
    pub(crate) fn command(&mut self, now: u64, output: &mut [u8; PACKET_CAPACITY]) -> usize {
        if self.failure.is_some() {
            return 0;
        }
        let next = match self.stage {
            Stage::PollVersion => Stage::Version,
            Stage::ReadInitial => Stage::Initial,
            Stage::SetProfile => Stage::ProfileAck,
            Stage::ReadProfile => Stage::ProfileReadback,
            Stage::SetOutputs => Stage::OutputsAck,
            Stage::ReadFinal => Stage::FinalReadback,
            _ => return 0,
        };
        let encoded = if next == Stage::Version {
            encode_poll(output)
        } else if matches!(
            next,
            Stage::Initial | Stage::ProfileReadback | Stage::FinalReadback
        ) {
            let mut keys = [0; SETTINGS.len()];
            for (key, setting) in keys.iter_mut().zip(&SETTINGS) {
                *key = setting.key;
            }
            encode_get(&keys, output)
        } else {
            let final_outputs = next == Stage::OutputsAck;
            let selected = if final_outputs { self.outputs } else { self.changed };
            let mut values = [(0, 0); SETTINGS.len()];
            let mut count = 0;
            for (index, setting) in SETTINGS.iter().enumerate() {
                if selected & (1 << index) == 0 {
                    continue;
                }
                let value = if final_outputs { setting.desired } else { self.proof_value(index) };
                values[count] = (setting.key, value);
                count += 1;
            }
            encode_set(&values[..count], output)
        };
        let len = match encoded.context(EncodingSnafu) {
            Ok(len) => len,
            Err(error) => {
                self.fail(error);
                return 0;
            }
        };
        self.stage = next;
        self.deadline = now + RESPONSE_MS;
        if next == Stage::Version {
            self.polls += 1;
            self.deadline = now + STARTUP_MS;
        }
        len
    }

    fn proof_value(&self, index: usize) -> u32 {
        match index {
            NMEA => self.nmea,
            SAT => self.sat,
            _ => SETTINGS[index].desired,
        }
    }

    pub(crate) fn version(&mut self, now: u64) -> bool {
        if self.failure.is_some() || self.stage != Stage::Version || now >= self.deadline {
            return false;
        }
        self.stage = Stage::ReadInitial;
        true
    }

    pub(crate) fn frame(&mut self, now: u64, class: u8, id: u8, payload: &[u8]) {
        if self.failure.is_some() || self.deadline().is_some_and(|limit| now >= limit) {
            return;
        }
        if class == 0x05 && id <= 1 {
            self.acknowledge(now, id, payload);
            return;
        }
        if class != 0x06 || id != 0x8b {
            return;
        }
        if !matches!(
            self.stage,
            Stage::Initial | Stage::ProfileReadback | Stage::FinalReadback
        ) {
            return;
        }
        let values = match read_values(payload) {
            Ok(values) => values,
            Err(error) => {
                self.fail(error);
                return;
            }
        };
        if self.stage == Stage::Initial {
            self.nmea = values[NMEA];
            // Do not add SAT traffic while proving the PVT stream with NMEA on.
            // A warm receiver already at the safe final rate needs no write.
            self.sat = if self.nmea == 0 && values[SAT] == SETTINGS[SAT].desired {
                values[SAT]
            } else {
                0
            };
            for (index, setting) in SETTINGS.iter().enumerate() {
                let proof = self.proof_value(index);
                if proof != setting.desired {
                    self.outputs |= 1 << index;
                }
                if values[index] != proof {
                    self.changed |= 1 << index;
                }
            }
            if self.changed != 0 {
                self.stage = Stage::SetProfile;
                return;
            }
            self.wait_for_pvt(now);
            return;
        }
        for (index, setting) in SETTINGS.iter().enumerate() {
            let expected = if self.stage == Stage::ProfileReadback {
                self.proof_value(index)
            } else {
                setting.desired
            };
            if values[index] != expected {
                self.fail(Failure::Mismatch {
                    key: setting.key,
                    expected,
                    actual: values[index],
                });
                return;
            }
        }
        if self.stage == Stage::ProfileReadback {
            self.wait_for_pvt(now);
            return;
        }
        self.stage = Stage::Ready;
        self.deadline = now + PVT_STALE_MS;
    }

    fn acknowledge(&mut self, now: u64, id: u8, payload: &[u8]) {
        let expected = match self.stage {
            Stage::Initial | Stage::ProfileReadback | Stage::FinalReadback => 0x8b,
            Stage::ProfileAck | Stage::OutputsAck => 0x8a,
            _ => return,
        };
        if payload.len() != 2 {
            self.fail(Failure::Malformed);
            return;
        }
        if payload != [0x06, expected] {
            return;
        }
        if id == 0 {
            self.fail(Failure::Rejected);
            return;
        }
        if self.stage == Stage::ProfileAck {
            if self.changed & SIGNAL_MASK != 0 {
                self.stage = Stage::SignalPause;
                self.deadline = now + SIGNAL_PAUSE_MS;
                return;
            }
            self.stage = Stage::ReadProfile;
            return;
        }
        if self.stage == Stage::OutputsAck {
            self.stage = Stage::ReadFinal;
        }
    }

    fn wait_for_pvt(&mut self, now: u64) {
        self.stage = Stage::Pvt;
        self.deadline = now + PVT_WAIT_MS;
        self.last_pvt = None;
        self.steps = 0;
    }

    // Position validity is separate from frame/timing validity: indoor no-fix
    // epochs must still prove the UART and the configured navigation rate.
    // Return true only when a complete PVT clears a reported, post-setup receive fault.
    pub(crate) fn pvt(&mut self, now: u64, i_tow: u32) -> bool {
        if self.stage == Stage::Ready
            && self.failure.is_none_or(|error| error.code(self.stage) == Code::GnssReceive)
        {
            self.deadline = now + PVT_STALE_MS;
            self.failure = None;
            return core::mem::take(&mut self.reported);
        }
        if self.stage != Stage::Pvt || self.failure.is_some() || now >= self.deadline {
            return false;
        }
        let step = self.last_pvt.and_then(|last| epoch_delta(last, i_tow));
        self.last_pvt = (i_tow < WEEK_MS).then_some(i_tow);
        self.steps = if step == Some(200) { self.steps + 1 } else { 0 };
        if self.steps >= PVT_STEPS {
            self.stage = if self.outputs == 0 {
                Stage::ReadFinal
            } else {
                Stage::SetOutputs
            };
        }
        false
    }

    pub(crate) fn bad_payload(&mut self, class: u8, id: u8) {
        let relevant = match self.stage {
            Stage::Version => (class, id) == (0x0a, 0x04),
            Stage::Initial | Stage::ProfileReadback | Stage::FinalReadback => {
                (class, id) == (0x06, 0x8b) || (class == 0x05 && id <= 1)
            }
            Stage::ProfileAck | Stage::OutputsAck => class == 0x05 && id <= 1,
            Stage::Pvt | Stage::Ready => (class, id) == (0x01, 0x07),
            _ => false,
        };
        if relevant {
            self.fail(Failure::Malformed);
        }
    }

    pub(crate) fn receive_error(&mut self) {
        self.fail(Failure::Receive);
    }

    pub(crate) fn transmit_error(&mut self) {
        self.fail(Failure::Transmit);
    }

    fn fail(&mut self, error: Failure) {
        if self.failure.is_none() {
            self.failure = Some(error);
        }
    }

    pub(super) fn take_warning(&mut self) -> Option<(&'static str, Failure, Code)> {
        let error = self.failure?;
        if self.reported {
            return None;
        }
        self.reported = true;
        Some((self.stage.label(), error, error.code(self.stage)))
    }
}

pub(crate) fn epoch_delta(previous: u32, current: u32) -> Option<u32> {
    if previous >= WEEK_MS || current >= WEEK_MS {
        return None;
    }
    if current >= previous {
        return Some(current - previous);
    }
    Some(WEEK_MS - previous + current)
}

#[cfg(test)]
fn width(key: u32) -> usize {
    match (key >> 28) & 7 {
        1 | 2 => 1,
        3 => 2,
        4 => 4,
        _ => unreachable!("the profile only contains one-, two- and four-byte keys"),
    }
}

fn read_values(payload: &[u8]) -> Result<[u32; SETTINGS.len()], Failure> {
    if !payload.starts_with(&[1, 0, 0, 0]) {
        return Err(Failure::Malformed);
    }
    let items = config_values(payload).context(DecodeSnafu)?;
    let mut values = [0; SETTINGS.len()];
    let mut seen = 0u32;
    for (key, value) in items {
        let Some(index) = SETTINGS.iter().position(|setting| setting.key == key) else {
            return Err(Failure::Unexpected { key });
        };
        if seen & (1 << index) != 0 {
            return Err(Failure::Duplicate { key });
        }
        let Ok(value) = u32::try_from(value) else {
            return Err(Failure::Malformed);
        };
        if key >> 28 == 1 && value > 1 {
            return Err(Failure::Malformed);
        }
        values[index] = value;
        seen |= 1 << index;
    }
    for (index, setting) in SETTINGS.iter().enumerate() {
        if seen & (1 << index) == 0 {
            return Err(Failure::Missing { key: setting.key });
        }
    }
    Ok(values)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn values(nmea: u32) -> [u32; SETTINGS.len()] {
        let mut values = SETTINGS.map(|setting| setting.desired);
        values[NMEA] = nmea;
        if nmea != 0 {
            values[SAT] = 0;
        }
        values
    }

    fn reply(values: &[u32; SETTINGS.len()]) -> Vec<u8> {
        let mut payload = vec![1, 0, 0, 0];
        for (setting, value) in SETTINGS.iter().zip(values) {
            payload.extend_from_slice(&setting.key.to_le_bytes());
            payload.extend_from_slice(&value.to_le_bytes()[..width(setting.key)]);
        }
        payload
    }

    fn initial(profile: &mut Profile, values: &[u32; SETTINGS.len()]) {
        let mut output = [0; PACKET_CAPACITY];
        assert_eq!(profile.command(0, &mut output), 8);
        assert!(profile.version(1));
        assert_eq!(profile.command(2, &mut output), 96);
        profile.frame(3, 0x06, 0x8b, &reply(values));
    }

    fn prove_rate(profile: &mut Profile, now: u64) {
        for step in 0..=PVT_STEPS {
            profile.pvt(now + u64::from(step) * 200, u32::from(step) * 200);
        }
    }

    #[test]
    fn poll_encoding_and_startup_are_bounded() {
        let mut profile = Profile::new();
        let mut output = [0; PACKET_CAPACITY];
        for attempt in 0..STARTUP_POLLS {
            let now = u64::from(attempt) * STARTUP_MS;
            let len = profile.command(now, &mut output);
            assert_eq!(&output[..len], &[0xb5, 0x62, 0x0a, 0x04, 0, 0, 0x0e, 0x34]);
            assert_eq!(profile.command(now, &mut output), 0);
            profile.tick(now + STARTUP_MS);
        }
        assert_eq!(profile.take_warning(), Some(("MON-VER", Failure::Timeout, Code::GnssTimeout)));
        assert!(profile.take_warning().is_none());
        assert_eq!(profile.command(100_000, &mut output), 0);
        assert!(!profile.version(100_000));
    }

    #[test]
    fn sends_only_changed_keys_to_ram_and_restores_health_checks() {
        let mut profile = Profile::new();
        let mut current = values(1);
        current[2] = 1_000;
        current[HEALTH] = 1;
        initial(&mut profile, &current);
        let mut output = [0; PACKET_CAPACITY];
        let len = profile.command(4, &mut output);
        assert_eq!(&output[..6], &[0xb5, 0x62, 0x06, 0x8a, 15, 0]);
        assert_eq!(&output[6..10], &[0, 1, 0, 0]);
        assert_eq!(
            &output[10..len - 2],
            &[1, 0, 0x21, 0x30, 200, 0, 1, 0, 0x32, 0x10, 0]
        );
        profile.frame(5, 0x05, 1, &[0x06, 0x8b]);
        assert_eq!(profile.stage, Stage::ProfileAck);
        profile.frame(6, 0x05, 1, &[0x06, 0x8a]);
        assert_eq!(profile.stage, Stage::ReadProfile);
        profile.command(7, &mut output);
        current[2] = 200;
        current[HEALTH] = 0;
        profile.frame(8, 0x06, 0x8b, &reply(&current));
        assert_eq!(profile.stage, Stage::Pvt);
    }

    #[test]
    fn signal_change_waits_for_ack_then_full_pause() {
        let mut profile = Profile::new();
        let mut current = values(1);
        current[9] = 0;
        initial(&mut profile, &current);
        let mut output = [0; PACKET_CAPACITY];
        profile.command(4, &mut output);
        assert_eq!(profile.command(100, &mut output), 0);
        profile.frame(100, 0x05, 1, &[0x06, 0x8a]);
        assert_eq!(profile.stage, Stage::SignalPause);
        profile.tick(599);
        assert_eq!(profile.command(599, &mut output), 0);
        profile.tick(600);
        assert_eq!(profile.stage, Stage::ReadProfile);
        assert_ne!(profile.command(600, &mut output), 0);
    }

    #[test]
    fn nmea_and_sat_change_only_after_consecutive_epochs_then_readback() {
        let mut profile = Profile::new();
        initial(&mut profile, &values(1));
        let mut output = [0; PACKET_CAPACITY];
        assert_eq!(profile.stage, Stage::Pvt);
        profile.pvt(10, 0);
        profile.pvt(210, 200);
        profile.pvt(410, 600);
        assert_eq!(profile.steps, 0);
        assert_eq!(profile.command(411, &mut output), 0);
        prove_rate(&mut profile, 500);
        assert_eq!(profile.stage, Stage::SetOutputs);
        let len = profile.command(1_501, &mut output);
        assert_eq!(&output[6..len - 2], &[0, 1, 0, 0, 2, 0, 0x74, 0x10, 0, 0x16, 0, 0x91, 0x20, 5]);
        profile.frame(1_502, 0x05, 1, &[0x06, 0x8a]);
        assert_eq!(profile.stage, Stage::ReadFinal);
        profile.command(1_503, &mut output);
        profile.frame(1_504, 0x06, 0x8b, &reply(&values(0)));
        assert_eq!(profile.stage, Stage::Ready);
        assert!(profile.take_warning().is_none());
    }

    #[test]
    fn unsafe_sat_rate_is_muted_and_checked_before_proof() {
        let mut profile = Profile::new();
        let mut current = values(1);
        current[SAT] = 1;
        initial(&mut profile, &current);
        let mut output = [0; PACKET_CAPACITY];
        let len = profile.command(4, &mut output);
        assert_eq!(&output[6..len - 2], &[0, 1, 0, 0, 0x16, 0, 0x91, 0x20, 0]);
        profile.frame(5, 0x05, 1, &[0x06, 0x8a]);
        profile.command(6, &mut output);
        profile.frame(7, 0x06, 0x8b, &reply(&current));
        assert_eq!(profile.failure, Some(Failure::Mismatch {
            key: 0x20910016, expected: 0, actual: 1,
        }));
    }

    #[test]
    fn previously_quiet_sat_starts_after_proof_even_if_nmea_was_already_off() {
        let mut profile = Profile::new();
        let mut current = values(0);
        current[SAT] = 0;
        initial(&mut profile, &current);
        assert_eq!(profile.stage, Stage::Pvt);
        prove_rate(&mut profile, 10);
        let mut output = [0; PACKET_CAPACITY];
        let len = profile.command(1_011, &mut output);
        assert_eq!(&output[6..len - 2], &[0, 1, 0, 0, 0x16, 0, 0x91, 0x20, 5]);
    }

    #[test]
    fn warm_start_never_writes_or_restarts_signals() {
        let mut profile = Profile::new();
        initial(&mut profile, &values(0));
        assert_eq!(profile.changed, 0);
        prove_rate(&mut profile, 10);
        assert_eq!(profile.stage, Stage::ReadFinal);
        let mut output = [0; PACKET_CAPACITY];
        profile.command(1_011, &mut output);
        assert_eq!(output[3], 0x8b);
        profile.frame(1_012, 0x06, 0x8b, &reply(&values(0)));
        assert_eq!(profile.stage, Stage::Ready);
    }

    #[test]
    fn rejected_and_mismatched_configuration_stop_writes() {
        let mut profile = Profile::new();
        let mut output = [0; PACKET_CAPACITY];
        profile.command(0, &mut output);
        profile.version(1);
        profile.command(2, &mut output);
        profile.frame(3, 0x05, 0, &[0x06, 0x8b]);
        assert_eq!(profile.failure, Some(Failure::Rejected));
        assert_eq!(profile.take_warning(), Some(("read-current", Failure::Rejected, Code::GnssRejected)));
        assert_eq!(profile.command(4, &mut output), 0);

        let mut profile = Profile::new();
        initial(&mut profile, &values(0));
        prove_rate(&mut profile, 10);
        profile.command(1_011, &mut output);
        let mut wrong = values(0);
        wrong[HEALTH] = 1;
        profile.frame(1_012, 0x06, 0x8b, &reply(&wrong));
        assert_eq!(
            profile.failure,
            Some(Failure::Mismatch {
                key: SETTINGS[HEALTH].key,
                expected: 0,
                actual: 1,
            })
        );
        assert_eq!(profile.take_warning().map(|(_, _, code)| code), Some(Code::GnssConfig));
    }

    #[test]
    fn valget_rejects_wrong_layer_missing_duplicate_and_truncated_values() {
        let mut payload = reply(&values(0));
        payload[1] = 1;
        assert_eq!(read_values(&payload), Err(Failure::Malformed));
        let mut payload = reply(&values(0));
        payload.truncate(payload.len() - 5);
        assert_eq!(
            read_values(&payload),
            Err(Failure::Missing {
                key: SETTINGS[SAT].key
            })
        );
        let mut payload = reply(&values(0));
        payload.extend_from_slice(&SETTINGS[0].key.to_le_bytes());
        payload.push(0);
        assert_eq!(
            read_values(&payload),
            Err(Failure::Duplicate {
                key: SETTINGS[0].key
            })
        );
        let mut payload = reply(&values(0));
        payload.pop();
        assert!(matches!(read_values(&payload), Err(Failure::Decode { .. })));
    }

    #[test]
    fn all_changed_settings_fit_and_include_health_but_not_nmea() {
        let mut profile = Profile::new();
        let current = SETTINGS.map(|setting| u32::from(setting.desired == 0));
        initial(&mut profile, &current);
        let mut output = [0; PACKET_CAPACITY];
        let len = profile.command(4, &mut output);
        assert!(len <= PACKET_CAPACITY);
        assert_eq!(len, 112);
        assert_ne!(profile.changed & (1 << HEALTH), 0);
        let mut a = 0u8;
        let mut b = 0u8;
        for &byte in &output[2..len - 2] {
            a = a.wrapping_add(byte);
            b = b.wrapping_add(a);
        }
        assert_eq!(&output[len - 2..len], &[a, b]);
    }

    #[test]
    fn pvt_timeout_cannot_disable_nmea_and_ready_can_expire() {
        let mut profile = Profile::new();
        initial(&mut profile, &values(1));
        profile.tick(3 + PVT_WAIT_MS);
        assert_eq!(profile.failure, Some(Failure::Timeout));
        let mut output = [0; PACKET_CAPACITY];
        assert_eq!(profile.command(20_000, &mut output), 0);

        let mut profile = Profile::new();
        initial(&mut profile, &values(0));
        prove_rate(&mut profile, 10);
        profile.command(1_011, &mut output);
        profile.frame(1_012, 0x06, 0x8b, &reply(&values(0)));
        profile.pvt(1_212, 1_200);
        profile.tick(1_212 + PVT_STALE_MS);
        assert_eq!(profile.failure, Some(Failure::Timeout));
        assert_eq!(profile.take_warning(), Some(("ready", Failure::Timeout, Code::GnssReceive)));
        assert!(profile.pvt(3_400, 3_400));
        assert_eq!(profile.deadline(), Some(3_400 + PVT_STALE_MS));
        assert!(!profile.pvt(3_600, 3_600));
        profile.receive_error();
        assert_eq!(profile.take_warning(), Some(("ready", Failure::Receive, Code::GnssReceive)));
        assert!(profile.pvt(3_800, 3_800));
    }

    #[test]
    fn pvt_does_not_clear_failed_setup_after_uart_loss() {
        for (error, code) in [
            (Failure::Receive, Code::GnssReceive),
            (Failure::Transmit, Code::GnssTransmit),
        ] {
            let mut profile = Profile::new();
            if error == Failure::Receive {
                profile.receive_error();
            } else {
                profile.transmit_error();
            }
            assert_eq!(profile.take_warning(), Some(("MON-VER", error, code)));
            assert!(!profile.pvt(200, 200));
            assert_eq!(profile.failure, Some(error));
        }
    }

    #[test]
    fn epoch_deltas_handle_week_rollover_but_not_invalid_timestamps() {
        assert_eq!(epoch_delta(WEEK_MS - 200, 0), Some(200));
        assert_eq!(epoch_delta(200, 200), Some(0));
        assert_eq!(epoch_delta(WEEK_MS, 0), None);
        assert_eq!(epoch_delta(0, WEEK_MS), None);
    }
}
