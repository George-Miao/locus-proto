# GNSS wiring

Disconnect USB and the battery. Connect the first two rows. Power the Thing Plus and check for 5 V between converter `5V` and `GND`. Disconnect power again before you fit the DAN-F10N Flex module and connect the carrier.

| From | To |
| --- | --- |
| Thing Plus `3V3` | TPS61023 `Vin` and `En` |
| Thing Plus `GND` | TPS61023 `GND` |
| TPS61023 `5V` | Carrier `VIN` |
| Thing Plus `GND` | Carrier `GND` |
| Carrier `TX1` | Thing Plus `RXI` |
| Thing Plus `TXO` | Carrier `RX1` |
| Carrier `CH342 EN` | Carrier `GND` (disables the USB-to-UART bridge) |

Power the Thing Plus by USB or battery. Leave both carrier USB ports, `3V3`, and `3V3 EN` disconnected. Never apply 5 V to a UART pin.

Use UART1 (38400 baud, 8N1), not Qwiic. Put the microSD card in the Thing Plus. Point the antenna up.

## Optional display

The firmware does not drive the [Adafruit 4224 adapter](https://www.adafruit.com/product/4224) and [6392 panel](https://www.adafruit.com/product/6392). Proposed connections from the Thing Plus to the adapter:

- Power: `3V3` to `VIN`, `GND` to `GND`. Leave adapter `3V3` and `ENA` open.
- Shared SD SPI bus: `SCK` to `SCK`, `PICO` to `MOSI`, `POCI` to `MISO`.
- Control: `1` to `ECS`, `2` to `D/C`, `3` to `RST`, `4` to `BUSY`, `35` to `SRCS`.
