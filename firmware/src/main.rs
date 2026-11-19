#![no_std]
#![no_main]

mod battery;
mod ble;
mod gnss;
mod indicator;
mod status;
mod storage;
mod transfer;
mod ubx;
mod usb;

use embassy_executor::{InterruptExecutor, Spawner};
use embassy_nrf::{
    config::{Config, Debug, HfclkSource, LfclkSource},
    gpio::{Level, Output, OutputDrive},
    interrupt::{self, InterruptExt, Priority},
};
use panic_halt as _;

static APP_EXECUTOR: InterruptExecutor = InterruptExecutor::new();

#[embassy_nrf::interrupt]
unsafe fn EGU1_SWI1() {
    // SAFETY: Only this interrupt polls the executor, after start enables it.
    unsafe { APP_EXECUTOR.on_interrupt() };
}

#[embassy_executor::main]
async fn main(_spawner: Spawner) {
    usb::clean_start();
    let mut config = Config::default();
    // MPSL owns HFXO requests; keep its USB clock guard for the whole application.
    config.hfclk_source = HfclkSource::Internal;
    config.lfclk_source = LfclkSource::InternalRC;
    config.time_interrupt_priority = Priority::P6;
    config.debug = Debug::NotConfigured;
    let p = embassy_nrf::init(config);
    interrupt::UARTE0.set_priority(Priority::P6);
    interrupt::TWISPI0.set_priority(Priority::P6);
    interrupt::USBD.set_priority(Priority::P6);
    interrupt::RNG.set_priority(Priority::P6);
    interrupt::EGU1_SWI1.set_priority(Priority::P6);
    APP_EXECUTOR
        .start(interrupt::EGU1_SWI1)
        .spawn(run(p).expect("application task is spawned once"));
}

#[embassy_executor::task]
async fn run(p: embassy_nrf::Peripherals) {
    // SAFETY: This task is polled only by the Embassy interrupt executor.
    let spawner = unsafe { Spawner::for_current_executor() }.await;

    let mpsl =
        nrf_mpsl::Peripherals::new(p.RTC0, p.TIMER0, p.TEMP, p.PPI_CH19, p.PPI_CH30, p.PPI_CH31);
    let controller = nrf_sdc::Peripherals::new(
        p.PPI_CH17, p.PPI_CH18, p.PPI_CH20, p.PPI_CH21, p.PPI_CH22, p.PPI_CH23, p.PPI_CH24,
        p.PPI_CH25, p.PPI_CH26, p.PPI_CH27, p.PPI_CH28, p.PPI_CH29,
    );
    let _usb_clock = ble::start(spawner, mpsl, controller, p.RNG, p.NVMC).await;

    // D1 DIN is wired directly to NINA IO34 (P1.08), with D1 powered from the 3.3 V rail.
    spawner.spawn(indicator::run(p.PWM0, p.PPI_CH2, p.P1_08).expect("RGB task is spawned once"));

    spawner.spawn(usb::run(p.USBD).expect("USB task is spawned once"));
    spawner.spawn(battery::run(p.TWISPI0, p.P0_26, p.P0_06).expect("battery task is spawned once"));
    spawner.spawn(
        gnss::run(
            p.UARTE0,
            p.TIMER1,
            p.PPI_CH0,
            p.PPI_CH1,
            p.PPI_GROUP0,
            p.P0_24,
            p.P0_25,
        )
        .expect("GNSS task is spawned once"),
    );
    storage::start(
        p.SPI2,
        p.P0_19,
        p.P0_21,
        p.P0_20,
        p.P0_17,
        p.P1_03,
        (p.P0_13, p.P1_01),
    );

    // The blue STAT LED is active high on P1.14 (NINA IO41).
    let led = Output::new(p.P1_14, Level::Low, OutputDrive::Standard);
    gnss::indicate_records(led).await;
}
