# Locus firmware

The Thing Plus records GNSS data from the DAN-F10N to microSD at 5 Hz. Follow the [wiring guide](../reference/wiring.md) before applying power. Use the [Android guide](../client/android/README.md) to view status and download logs.

## Build

From the project root:

```sh
nix develop path:.
build-uf2
```

The image is `firmware/build/locus-firmware.uf2`.

## Flash through the stock USB bootloader

Connect a USB data cable to the **Thing Plus**, not the GNSS carrier. On the first upload, or if the application is unresponsive, reset the board twice quickly to open `TPNINABOOT`. If there is no reset button, briefly connect `RST` to `GND` twice. Never connect `RST` to a power pin.

Close any serial terminals. In the Nix shell on Linux, run:

```sh
flash
```

`flash` builds the image, checks the Thing Plus board ID and S140 6.1.1 layout, then copies the UF2. The host needs `lsblk`, `udisksctl` and permission to mount removable media. Later uploads enter the bootloader automatically by dropping DTR at 1200 baud on the debug port.

This image replaces only the application. Do not erase the chip or flash the image at address zero. It starts at `0x26000` in the [stock SparkFun layout](https://raw.githubusercontent.com/sparkfun/Arduino_Boards/main/IDE_Board_Manager/sparkfun-nrf52-1.0.0.tar.bz2). The bundled Nordic radio libraries have [Nordic-specific license terms](https://docs.rs/crate/nrf-sdc-sys/0.3.0/source/third_party/nordic/nrfxlib/LICENSE).

## Read debug output

The board has two USB serial ports. Use `tio --list` to identify them; `/dev/ttyACM` numbers can change.

- `if00` is the debug port. Run `watch` in the Linux Nix shell to open it with `tio`. It prints warnings and pairing codes and is normally quiet. Avoid 1200 baud except to enter the bootloader.
- `if02` is the data port for status and log access. The client must assert DTR. USB does not require a Bluetooth bond.

## Pair for Bluetooth sync

On a trusted computer, open the debug port before pairing. Connect to `Locus` in the Android client, tap **Pair for sync**, and enter the six digits printed on USB, including leading zeros. If the code expires, start pairing again.

The board remembers one phone across restarts. Pairing a replacement requires USB again. If Android has an old bond, forget `Locus` in Bluetooth settings and repeat pairing. Protect the board and do not share flash dumps: they can contain bond keys.

**Live position is not private.** A nearby Bluetooth client can connect and read status, coordinates and altitude without pairing. Only stored logs require a bonded phone or physical USB access.

## SD segment recording

Insert a FAT32 microSD card in the **Thing Plus** socket with power off. Normal firmware does not format the card. Recording needs no phone or USB connection.

A new `.UBX` file needs fully resolved UTC later than the last filename on the card. The logger records complete NAV-PVT frames even without a position fix. It preallocates 102,400 bytes per file: 1,024 records, about 3 minutes 25 seconds at 5 Hz. After a restart it resumes the last partial file. For downloads, use the byte count from `LIST`, not the preallocated file size.

USB and paired Bluetooth clients can delete closed segments. The board rejects deletion of the newest file or a file whose size has changed.

The blue **STAT** LED pulses when a record arrives, not when it gets a fix or reaches the card. Check the recorder state and written count in the Android client. A red **RGB** LED signals an active fault or recent warning; check device status or open the debug port for details.

Do not remove the card or cut power during a write. There is no safe-eject command. Power loss can corrupt the FAT filesystem; if the last segment is damaged, the logger stops rather than truncating it. Power off before removing the card and copy it before attempting repairs.
