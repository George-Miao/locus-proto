mod config;

use core::{
    future::{Future, poll_fn},
    pin::{Pin, pin},
    task::{Context, Poll},
};
use embassy_nrf::{
    Peri, bind_interrupts,
    buffered_uarte::{self, BufferedUarte, BufferedUarteTx},
    gpio::Output,
    peripherals::{P0_24, P0_25, PPI_CH0, PPI_CH1, PPI_GROUP0, TIMER1, UARTE0},
    uarte::{Baudrate, Config},
};
use embassy_sync::{blocking_mutex::raw::CriticalSectionRawMutex, signal::Signal};
use embassy_time::{Duration, Instant, Timer, with_timeout};

use self::config::{PACKET_CAPACITY, Profile};
use crate::{
    status::{self, errors::Code},
    storage,
    ubx::{Decoder, Event},
    usb,
};

bind_interrupts!(struct Irqs {
    UARTE0 => buffered_uarte::InterruptHandler<UARTE0>;
});

static RECORD_RECEIVED: Signal<CriticalSectionRawMutex, ()> = Signal::new();

pub(crate) async fn indicate_records(mut led: Output<'_>) -> ! {
    loop {
        RECORD_RECEIVED.wait().await;
        led.set_high();
        // If records arrive in a burst, keep the LED on until 50 ms after the last one.
        while with_timeout(Duration::from_millis(50), RECORD_RECEIVED.wait())
            .await
            .is_ok()
        {}
        led.set_low();
    }
}

struct Link {
    profile: Profile,
    packet: [u8; PACKET_CAPACITY],
    len: usize,
    written: usize,
    alarm: Option<(u64, Timer)>,
}

#[embassy_executor::task]
pub(crate) async fn run(
    uarte: Peri<'static, UARTE0>,
    timer: Peri<'static, TIMER1>,
    ppi_ch0: Peri<'static, PPI_CH0>,
    ppi_ch1: Peri<'static, PPI_CH1>,
    ppi_group: Peri<'static, PPI_GROUP0>,
    rx_pin: Peri<'static, P0_24>,
    tx_pin: Peri<'static, P0_25>,
) {
    let mut rx_buffer = [0; 1024];
    let mut tx_buffer = [0; 256];
    let mut config = Config::default();
    config.baudrate = Baudrate::Baud38400;
    let uart = BufferedUarte::new(
        uarte,
        timer,
        ppi_ch0,
        ppi_ch1,
        ppi_group,
        rx_pin,
        tx_pin,
        Irqs,
        config,
        &mut rx_buffer,
        &mut tx_buffer,
    );
    let (mut rx, mut tx) = uart.split();
    let mut recovering = false;
    let mut bad_frame = false;
    let mut storage_loss = false;
    let mut decoder = Decoder::new();
    let mut link = Link::new();

    loop {
        let result = {
            // Poll TX and its deadline without cancelling the DMA-backed RX operation.
            let mut read = pin!(rx.fill_buf());
            poll_fn(|cx| {
                let result = read.as_mut().poll(cx);
                link.poll(&mut tx, cx);
                if result.is_pending() {
                    // The stale backlog has been drained. New bytes can be parsed.
                    recovering = false;
                }
                result
            })
            .await
        };
        let bytes = match result {
            Ok(bytes) => bytes,
            Err(_) => {
                recovering = true;
                decoder.reset();
                link.profile.receive_error();
                continue;
            }
        };
        let len = bytes.len();
        if recovering {
            rx.consume(len);
            continue;
        }
        decoder.consume(bytes, |event| {
            match event {
                Event::Version => {
                    link.profile.version(Instant::now().as_millis());
                }
                Event::Signal(mean) => {
                    bad_frame = false;
                    status::signal(Instant::now().as_millis(), mean);
                }
                Event::Frame(frame) => {
                    bad_frame = false;
                    let now = Instant::now().as_millis();
                    link.profile
                        .frame(now, frame.class, frame.id, frame.payload);
                    if let Some(pvt) = frame.nav_pvt() {
                        status::pvt(now, pvt.fix);
                        RECORD_RECEIVED.signal(());
                        // Logging is independent of USB, fix validity and setup state.
                        let lost = !storage::try_record(pvt.raw);
                        if lost {
                            usb::warn_burst(
                                Code::RecordDropped,
                                storage_loss,
                                format_args!("storage: dropped GNSS record"),
                            );
                        }
                        storage_loss = lost;
                        if link.profile.pvt(now, pvt.i_tow) {
                            usb::Fault::Gnss.clear();
                        }
                    }
                }
                Event::BadPayload { .. } | Event::BadFrame => {
                    if let Event::BadPayload { class, id } = event {
                        link.profile.bad_payload(class, id);
                        if (class, id) == (0x01, 0x35) {
                            status::signal(Instant::now().as_millis(), None);
                        }
                    }
                    usb::warn_burst(
                        Code::InvalidFrame,
                        bad_frame,
                        format_args!("gnss: invalid frame"),
                    );
                    bad_frame = true;
                    // A complete PVT later in this buffer can recover a post-setup RX fault.
                    link.report_fault();
                }
            }
        });
        rx.consume(len);
    }
}

impl Link {
    fn new() -> Self {
        Self {
            profile: Profile::new(),
            packet: [0; PACKET_CAPACITY],
            len: 0,
            written: 0,
            alarm: None,
        }
    }

    fn poll(&mut self, tx: &mut BufferedUarteTx<'_>, cx: &mut Context<'_>) {
        let now = Instant::now().as_millis();
        self.profile.tick(now);
        if self.len != 0 {
            self.transmit(tx, cx);
        }
        if self.len == 0 {
            self.len = self.profile.command(now, &mut self.packet);
            self.written = 0;
            if self.len != 0 {
                self.transmit(tx, cx);
            }
        }
        let Some(deadline) = self.profile.deadline() else {
            self.alarm = None;
            self.report_fault();
            return;
        };
        if self.alarm.as_ref().map(|(at, _)| *at) != Some(deadline) {
            self.alarm = Some((deadline, Timer::at(Instant::from_millis(deadline))));
        }
        if let Some((_, timer)) = &mut self.alarm {
            let _ = Pin::new(timer).poll(cx);
        }
    }

    fn report_fault(&mut self) {
        if let Some((stage, error, code)) = self.profile.take_warning() {
            usb::Fault::Gnss.set(code, format_args!("gnss-config: failed stage={stage} {error}"));
        }
    }

    fn transmit(&mut self, tx: &mut BufferedUarteTx<'_>, cx: &mut Context<'_>) {
        // Even an empty ring can split a packet at its wrap point. Queue the
        // remaining suffix rather than dropping or resending a partial packet.
        while self.written < self.len {
            match tx.try_write(&self.packet[self.written..self.len]) {
                Ok(0) => break,
                Ok(len) => self.written += len,
                Err(_) => {
                    self.profile.transmit_error();
                    self.len = 0;
                    return;
                }
            }
        }
        // This driver's flush only observes the ring and registers a waker.
        // ENDTX drains the ring; repolling cannot restart a DMA transfer.
        match pin!(tx.flush()).poll(cx) {
            Poll::Ready(Ok(())) if self.written == self.len => self.len = 0,
            Poll::Ready(Err(_)) => {
                self.profile.transmit_error();
                self.len = 0;
            }
            _ => {}
        }
    }
}
