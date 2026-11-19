use embassy_nrf::{
    Peri, bind_interrupts,
    peripherals::{P0_06, P0_26, TWISPI0},
    twim::{self, Twim},
};
use embassy_time::{Duration, Ticker};

use crate::{
    ble,
    status::{self, Battery, errors::Code},
    usb,
};

bind_interrupts!(struct Irqs {
    TWISPI0 => twim::InterruptHandler<TWISPI0>;
});

#[embassy_executor::task]
pub(crate) async fn run(
    peripheral: Peri<'static, TWISPI0>,
    scl: Peri<'static, P0_26>,
    sda: Peri<'static, P0_06>,
) {
    let mut config = twim::Config::default();
    config.frequency = twim::Frequency::K100;
    // Embassy copies flash-backed register bytes here before EasyDMA.
    let mut tx_ram = [0; 1];
    let mut bus = Twim::new(peripheral, Irqs, sda, scl, config, &mut tx_ram);
    let mut ticker = Ticker::every(Duration::from_secs(1));
    let mut failed = false;

    loop {
        ticker.next().await;
        let sample = async {
            let mut word = [0; 2];
            bus.write_read(0x36, &[0x04], &mut word).await?;
            let level = Battery::percent(word);
            // BAS retains its last good level even if another instrument cannot be read.
            ble::set_battery(level);
            let mut vcell = [0; 2];
            bus.write_read(0x36, &[0x02], &mut vcell).await?;
            bus.write_read(0x36, &[0x16], &mut word).await?;
            Ok::<_, twim::Error>(Battery::from_gauge(level, vcell, word))
        }
        .await;
        status::battery(sample.as_ref().ok().copied());
        if let Err(error) = sample {
            if !failed {
                usb::Fault::Battery.set(
                    Code::BatteryRead,
                    format_args!("battery: read error {error:?}"),
                );
                failed = true;
            }
            continue;
        }
        if failed {
            usb::Fault::Battery.clear();
            failed = false;
        }
    }
}
