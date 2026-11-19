mod download;

use core::fmt::{self, Write};

use embassy_futures::{
    join::join5,
    select::{Either, select},
};
use embassy_nrf::{
    Peri, bind_interrupts, pac,
    peripherals::USBD,
    usb::{Driver, InterruptHandler, vbus_detect::HardwareVbusDetect},
};
use embassy_sync::{
    blocking_mutex::raw::{CriticalSectionRawMutex, RawMutex},
    channel::Channel,
    signal::Signal,
    watch::{self, Watch},
};
use embassy_time::Timer;
use embassy_usb::{
    Builder, Config, Handler,
    class::cdc_acm::{CdcAcmClass, LineCoding, Receiver, Sender, State},
    control::{OutResponse, Recipient, Request, RequestType},
    driver::EndpointError,
};
use heapless::String;

pub(crate) use crate::status::errors::Fault;
use crate::status::errors::{self, Code};

bind_interrupts!(struct Irqs {
    USBD => InterruptHandler<USBD>;
});

type UsbDriver<'d> = Driver<'d, HardwareVbusDetect>;
type Open = Watch<CriticalSectionRawMutex, bool, 1>;
type OpenReceiver<'a> = watch::Receiver<'a, CriticalSectionRawMutex, bool, 1>;

const PACKET_SIZE: usize = 64;
const SET_LINE_CODING: u8 = 0x20;
const SET_CONTROL_LINE_STATE: u8 = 0x22;

static OUTPUT: Channel<CriticalSectionRawMutex, String<128>, 8> = Channel::new();
static OPEN: Open = Open::new_with(false);
static DEBUG_GATE: CriticalSectionRawMutex = CriticalSectionRawMutex::new();
static RESET: Signal<CriticalSectionRawMutex, ()> = Signal::new();

pub(crate) fn clean_start() {
    let power = pac::POWER;
    // The stock bootloader jumps to the application without resetting hardware.
    // GPREGRET2 is our one-reset marker; GPREGRET asks the bootloader to skip DFU.
    if power.gpregret2().read().gpregret() != 0x4c {
        power.gpregret2().write(|w| w.set_gpregret(0x4c));
        power.gpregret().write(|w| w.set_gpregret(0x6d));
        cortex_m::peripheral::SCB::sys_reset();
    }
    power.gpregret2().write(|w| w.set_gpregret(0));

    // Before Embassy owns CLOCK, stop clocks left running by the bootloader.
    // Embassy clears STARTED and waits for a fresh event when starting each clock.
    let clock = pac::CLOCK;
    clock.tasks_lfclkstop().write_value(1);
    while clock.lfclkstat().read().state() {
        core::hint::spin_loop();
    }
    clock.tasks_hfclkstop().write_value(1);
    while {
        let status = clock.hfclkstat().read();
        status.state() && status.src() == pac::clock::vals::HfclkstatSrc::Xtal
    } {
        core::hint::spin_loop();
    }
}

fn warning(message: fmt::Arguments<'_>) -> String<128> {
    let mut line = String::new();
    let _ = write!(line, "WARN {message}");
    while line.len() > 126 {
        line.pop();
    }
    line.push_str("\r\n").expect("two bytes reserved");
    line
}

pub(crate) fn warn(code: Code, message: fmt::Arguments<'_>) {
    warn_burst(code, false, message);
}

// Each observed warning counts and refreshes its red window. Keep the existing
// one-line-per-burst debug output without hiding subsequent events from status.
pub(crate) fn warn_burst(code: Code, repeated: bool, message: fmt::Arguments<'_>) {
    errors::warn(code);
    if repeated || OPEN.try_get() != Some(true) {
        return;
    }
    let line = warning(message);
    with_open(|open| {
        if open {
            let _ = OUTPUT.try_send(line);
        }
    });
}

// Never retain or replay a passkey as a warning/fault; only the currently
// open physical debug session may see the SMP display challenge.
pub(crate) fn pairing_code(key: impl fmt::Display) -> bool {
    with_open(|open| {
        if !open {
            return false;
        }
        let mut line = String::new();
        write!(line, "Bluetooth pairing code: {key}\r\n").expect("six-digit pairing code fits");
        OUTPUT.try_send(line).is_ok()
    })
}

impl Fault {
    // A fault can stop a task before USB opens. Keep its cause for the next open.
    pub(crate) fn set(self, code: Code, message: fmt::Arguments<'_>) {
        let line = warning(message);
        with_open(|open| {
            if open {
                let _ = OUTPUT.try_send(line.clone());
            }
            errors::set(self, code, line);
        });
    }

    pub(crate) fn clear(self) {
        errors::clear(self);
    }
}

// Both executors can report faults. Keep queue admission, clearing and fault
// replay atomic with the port transition, not just with the read of its level.
fn with_open<R>(action: impl FnOnce(bool) -> R) -> R {
    DEBUG_GATE.lock(|| action(OPEN.try_get() == Some(true)))
}

fn set_open(open: bool) {
    with_open(|was_open| {
        if was_open == open {
            return;
        }
        if open {
            errors::replay(|fault| {
                let _ = OUTPUT.try_send(fault.clone());
            });
        } else {
            OUTPUT.clear();
        }
        OPEN.sender().send(open);
    });
}

struct Control {
    configured: bool,
    dtr: bool,
    rate: u32,
}

impl Handler for Control {
    fn enabled(&mut self, enabled: bool) {
        if !enabled {
            self.reset();
        }
    }

    fn reset(&mut self) {
        self.configured = false;
        self.dtr = false;
        self.rate = LineCoding::default().data_rate();
        set_open(false);
        download::set_open(false);
    }

    fn configured(&mut self, configured: bool) {
        self.configured = configured;
        set_open(configured && self.dtr);
        if !configured {
            download::set_open(false);
        }
    }

    fn control_out(&mut self, req: Request, data: &[u8]) -> Option<OutResponse> {
        if (req.request_type, req.recipient) != (RequestType::Class, Recipient::Interface) {
            return None;
        }
        // The second CDC control interface is 2. Its DTR never resets the board.
        if req.index == 2 && req.request == SET_CONTROL_LINE_STATE {
            download::set_open(self.configured && req.value & 1 != 0);
            return None;
        }
        if req.index != 0 {
            return None;
        }
        match req.request {
            SET_LINE_CODING if data.len() >= 7 => {
                self.rate = u32::from_le_bytes([data[0], data[1], data[2], data[3]]);
            }
            SET_CONTROL_LINE_STATE => {
                let dtr = req.value & 1 != 0;
                if self.configured && self.dtr && !dtr && self.rate == 1200 {
                    RESET.signal(());
                }
                self.dtr = dtr;
                set_open(self.configured && dtr);
            }
            _ => {}
        }
        // Observe each edge before the CDC handler accepts the request. Its
        // ControlChanged future coalesces changes and exposes no line coding.
        None
    }
}

#[embassy_executor::task]
pub(crate) async fn run(usbd: Peri<'static, USBD>) {
    let driver = Driver::new(usbd, Irqs, HardwareVbusDetect::new(crate::ble::Irqs));
    // Use the board's USB ID for this local test, not for another product.
    let mut config = Config::new(0x1b4f, 0x0030);
    config.manufacturer = Some("Locus");
    config.product = Some("Locus debug");
    config.serial_number = Some("locus-test");
    // Keep the composite/IAD defaults so each control/data pair forms a port.

    let mut config_descriptor = [0; 192];
    let mut bos_descriptor = [0; 32];
    let mut msos_descriptor = [];
    let mut control_buf = [0; 64];
    let mut state = State::new();
    let mut data_state = State::new();
    let mut control = Control {
        configured: false,
        dtr: false,
        rate: LineCoding::default().data_rate(),
    };
    let mut builder = Builder::new(
        driver,
        config,
        &mut config_descriptor,
        &mut bos_descriptor,
        &mut msos_descriptor,
        &mut control_buf,
    );
    // The observer must precede CDC, which consumes its own control requests.
    builder.handler(&mut control);
    let class = CdcAcmClass::new(&mut builder, &mut state, PACKET_SIZE as u16);
    let data = CdcAcmClass::new(&mut builder, &mut data_state, PACKET_SIZE as u16);
    let mut device = builder.build();
    let (sender, receiver) = class.split();

    join5(
        device.run(),
        send(sender),
        discard(receiver),
        reset_on_close(),
        download::run(data),
    )
    .await;
}

async fn send<'d>(mut sender: Sender<'d, UsbDriver<'d>>) {
    let mut open = OPEN.receiver().expect("one debug output task");
    loop {
        open.get_and(|open| *open).await;
        let _ = while_open(&mut open, send_session(&mut sender)).await;
    }
}

// A Watch revision denotes a DTR edge, even when a close and reopen coalesce
// to the same level. Check it before polling I/O for the previous client.
async fn while_open<T>(
    open: &mut OpenReceiver<'_>,
    io: impl Future<Output = Result<T, EndpointError>>,
) -> Option<T> {
    match select(open.changed(), io).await {
        Either::First(_) => None,
        Either::Second(Ok(value)) => Some(value),
        Either::Second(Err(_)) => {
            // A disabled endpoint must not create a hot retry loop.
            open.changed().await;
            None
        }
    }
}

async fn send_session<'d>(sender: &mut Sender<'d, UsbDriver<'d>>) -> Result<(), EndpointError> {
    loop {
        let line = OUTPUT.receive().await;
        send_line(sender, line.as_bytes()).await?;
    }
}

async fn send_line<'d>(
    sender: &mut Sender<'d, UsbDriver<'d>>,
    line: &[u8],
) -> Result<(), EndpointError> {
    for packet in line.chunks(PACKET_SIZE) {
        sender.write_packet(packet).await?;
    }
    // A short packet terminates the bulk transfer, including exact 64/128-byte lines.
    if line.len().is_multiple_of(PACKET_SIZE) {
        sender.write_packet(&[]).await?;
    }
    Ok(())
}

async fn discard<'d>(mut receiver: Receiver<'d, UsbDriver<'d>>) {
    let mut input = [0; PACKET_SIZE];
    loop {
        receiver.wait_connection().await;
        while receiver.read_packet(&mut input).await.is_ok() {}
    }
}

async fn reset_on_close() {
    RESET.wait().await;
    // USB keeps running during this delay so the host receives the control reply.
    Timer::after_millis(100).await;
    // The stock bootloader uses 0x57 in GPREGRET to select USB UF2 mode.
    pac::POWER.gpregret().write(|w| w.set_gpregret(0x57));
    cortex_m::peripheral::SCB::sys_reset();
}
