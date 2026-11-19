use core::cell::RefCell;

use embassy_sync::blocking_mutex::{Mutex, raw::CriticalSectionRawMutex};
use embassy_time::Instant;
use heapless::String;

use super::{Code, Fault, State};

static LIVE: Mutex<CriticalSectionRawMutex, RefCell<State<String<128>>>> =
    Mutex::new(RefCell::new(State::new()));

fn update(change: impl FnOnce(&mut State<String<128>>) -> bool) {
    if LIVE.lock(|state| change(&mut state.borrow_mut())) {
        crate::indicator::fault_changed();
    }
}

pub(crate) fn set(fault: Fault, code: Code, detail: String<128>) {
    update(|state| state.set(fault, code, detail));
}

pub(crate) fn clear(fault: Fault) {
    update(|state| state.clear(fault));
}

pub(crate) fn warn(code: Code) {
    update(|state| state.warn(code, Instant::now().as_millis()));
}

pub(crate) fn replay(emit: impl FnMut(&String<128>)) {
    LIVE.lock(|state| state.borrow().details().for_each(emit));
}

pub(crate) fn packet() -> [u8; 12] {
    LIVE.lock(|state| state.borrow().packet(Instant::now().as_millis()))
}

pub(crate) fn red() -> bool {
    LIVE.lock(|state| state.borrow().red(Instant::now().as_millis()))
}

pub(crate) fn red_deadline() -> Option<Instant> {
    LIVE.lock(|state| state.borrow().red_deadline(Instant::now().as_millis()).map(Instant::from_millis))
}
