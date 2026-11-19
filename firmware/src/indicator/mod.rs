cfg_select! {
    target_os = "none" => {
        mod device;
        pub(crate) use device::{fault_changed, run};
    }
    _ => {}
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum Color {
    Green,
    Red,
}

// At 16 MHz each 20-tick period is 1.25 us. Bit 15 selects a falling edge:
// start high for 5 ticks (312.5 ns) or 14 ticks (875 ns), then drive low.
const PERIOD: u16 = 20;
const LOW: u16 = 0x8000;
const ZERO: u16 = LOW | 5;
const ONE: u16 = LOW | 14;

// EasyDMA reads this frame in place. The final word holds DIN low until STOP.
#[repr(C, align(4))]
struct Frame([u16; 25]);

impl Frame {
    fn new() -> Self {
        let mut words = [ZERO; 25];
        words[24] = LOW;
        Self(words)
    }

    fn encode(&mut self, color: Color) -> &[u16] {
        // GRB, most significant bit first. Bit 3 alone lights a channel at 8/255.
        self.0[4] = if color == Color::Green { ONE } else { ZERO };
        self.0[12] = if color == Color::Red { ONE } else { ZERO };
        &self.0
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pixel_receives_dim_grb_msb_first_then_reset_low() {
        assert_eq!(PERIOD, 20);
        let mut frame = Frame::new();
        for (color, expected) in [
            (Color::Green, [8, 0, 0]),
            (Color::Red, [0, 8, 0]),
            (Color::Green, [8, 0, 0]),
        ] {
            let words = frame.encode(color);
            let mut grb = [0u8; 3];
            for (channel, bits) in grb.iter_mut().zip(words[..24].chunks_exact(8)) {
                for &word in bits {
                    *channel = (*channel << 1)
                        | match word {
                            0x8005 => 0,
                            0x800e => 1,
                            _ => panic!("unexpected PWM word {word:#06x}"),
                        };
                }
            }
            assert_eq!(grb, expected);
            assert_eq!(&words[24..], &[0x8000]);
        }
    }
}
