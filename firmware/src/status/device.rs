use core::cell::RefCell;

use embassy_sync::blocking_mutex::{Mutex, raw::CriticalSectionRawMutex};
use embassy_time::Instant;

use super::{Battery, Capacity, Card, Fix, Snapshot};

static LIVE: Mutex<CriticalSectionRawMutex, RefCell<Snapshot>> =
    Mutex::new(RefCell::new(Snapshot::EMPTY));

pub(crate) fn battery(sample: Option<Battery>) {
    let sample = sample.map(|b| (Instant::now().as_millis(), b));
    LIVE.lock(|s| s.borrow_mut().battery = sample);
}

pub(crate) fn pvt(now_ms: u64, fix: Fix) {
    LIVE.lock(|s| s.borrow_mut().pvt = Some((now_ms, fix)));
}

pub(crate) fn signal(now_ms: u64, mean: Option<u8>) {
    let sample = mean.map(|cno| (now_ms, cno));
    LIVE.lock(|s| s.borrow_mut().signal = sample);
}

pub(crate) fn card(state: Card) {
    LIVE.lock(|s| s.borrow_mut().card = state);
}

pub(crate) fn capacity(value: Capacity) {
    LIVE.lock(|s| s.borrow_mut().capacity = value);
}

pub(crate) fn recorded(verified: u32) {
    let now = Instant::now().as_millis();
    LIVE.lock(|s| {
        let mut s = s.borrow_mut();
        s.card = Card::Recording(now);
        s.verified = verified;
    });
}

fn snapshot() -> (Snapshot, u64) {
    // Copy the sample under the lock. Read the clock and encode after interrupts resume.
    let snapshot = LIVE.lock(|s| *s.borrow());
    (snapshot, Instant::now().as_millis())
}

pub(crate) fn packet() -> [u8; 20] {
    let (sample, now) = snapshot();
    sample.encode(now)
}

pub(crate) fn position_packet() -> [u8; 16] {
    let (sample, now) = snapshot();
    sample.encode_position(sample.pvt_age_ds(now))
}

pub(crate) fn capacity_packet() -> [u8; 9] {
    LIVE.lock(|s| s.borrow().mounted_capacity()).packet()
}

pub(crate) fn packets() -> ([u8; 20], [u8; 16]) {
    let (sample, now) = snapshot();
    sample.packets(now)
}
