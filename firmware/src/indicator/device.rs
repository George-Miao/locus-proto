use embassy_nrf::{
    Peri,
    peripherals::{P1_08, PPI_CH2, PWM0},
    ppi::Ppi,
    pwm::{Config, Prescaler, SequenceConfig, SequencePwm, SingleSequenceMode, SingleSequencer},
};
use embassy_sync::{blocking_mutex::raw::CriticalSectionRawMutex, signal::Signal};
use embassy_time::{Timer, with_deadline};

use super::{Color, Frame, PERIOD};
use crate::status::errors;

static FAULT_CHANGED: Signal<CriticalSectionRawMutex, ()> = Signal::new();

// The WS2812-2020 requires more than 280 us low. Leave margin for the RTC tick.
const RESET_US: u64 = 350;

pub(crate) fn fault_changed() {
    FAULT_CHANGED.signal(());
}

#[embassy_executor::task]
pub(crate) async fn run(
    pwm: Peri<'static, PWM0>,
    ppi: Peri<'static, PPI_CH2>,
    pin: Peri<'static, P1_08>,
) {
    // Up counter, common sequence load, standard push-pull drive and low idle.
    let mut config = Config::default();
    config.prescaler = Prescaler::Div1;
    config.max_duty = PERIOD;
    let mut pwm = SequencePwm::new_1ch(pwm, pin, config).expect("one channel drives D1");

    // SAFETY: Only this PWM's LOOPSDONE event can stop it, after the final low word.
    let stop = unsafe { pwm.task_stop() };
    let mut auto_stop = Ppi::new_one_to_one(ppi, pwm.event_loops_done(), stop);
    auto_stop.enable();

    Timer::after_micros(RESET_US).await;
    let mut frame = Frame::new();
    let mut latched = None;
    loop {
        // Read expiry first: a warning that expires between reads must not leave red on.
        let red_until = errors::red_deadline();
        let color = if errors::red() {
            Color::Red
        } else {
            Color::Green
        };
        if latched != Some(color) {
            latch(&mut pwm, &mut frame, color).await;
            latched = Some(color);
        }
        match red_until {
            Some(at) => {
                let _ = with_deadline(at, FAULT_CHANGED.wait()).await;
            }
            None => FAULT_CHANGED.wait().await,
        }
    }
}

async fn latch(pwm: &mut SequencePwm<'_>, frame: &mut Frame, color: Color) {
    let mut done = pwm.event_loops_done();
    done.clear();
    {
        // The task owns the RAM frame, and the sequencer borrows it until DMA is done.
        let seq = SingleSequencer::new(pwm, frame.encode(color), SequenceConfig::default());
        seq.start(SingleSequenceMode::Times(1))
            .expect("one short PWM sequence in task RAM");
        while !done.is_triggered() {
            Timer::after_micros(40).await;
        }
    }
    // PPI already stopped the waveform; dropping the sequencer disables PWM.
    Timer::after_micros(RESET_US).await;
}
