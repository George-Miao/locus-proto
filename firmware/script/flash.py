#!/usr/bin/env python3
"""Build and flash the Thing Plus through its USB bootloader on Linux."""

import array
import fcntl
import json
import os
import shutil
import subprocess
import sys
import termios
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PORT = Path("/dev/serial/by-id/usb-Locus_Locus_debug_locus-test-if00")
DISK = Path("/dev/disk/by-label/TPNINABOOT")


def wait_for(path, present=True):
    deadline = time.monotonic() + 15
    while path.exists() != present:
        if time.monotonic() >= deadline:
            raise RuntimeError(
                f"Timed out waiting for {path}. Close serial terminals. "
                "For the first upload, reset the board twice and run again."
            )
        time.sleep(0.1)


def enter_bootloader():
    fd = os.open(PORT, os.O_RDWR | os.O_NOCTTY | os.O_NONBLOCK)
    try:
        fcntl.ioctl(fd, termios.TIOCEXCL)
        attrs = termios.tcgetattr(fd)
        attrs[4] = attrs[5] = termios.B1200
        attrs[2] |= termios.CLOCAL | termios.CREAD | termios.HUPCL
        termios.tcsetattr(fd, termios.TCSANOW, attrs)
        dtr = array.array("i", [termios.TIOCM_DTR])
        fcntl.ioctl(fd, termios.TIOCMBIS, dtr)
        time.sleep(0.1)
        fcntl.ioctl(fd, termios.TIOCMBIC, dtr)
    finally:
        os.close(fd)


def mountpoints(device):
    result = subprocess.check_output(
        ["lsblk", "--json", "--output", "MOUNTPOINTS", str(device)], text=True
    )
    return [Path(p) for p in json.loads(result)["blockdevices"][0]["mountpoints"] if p]


def main():
    for command in ("udisksctl", "lsblk"):
        if shutil.which(command) is None:
            raise RuntimeError(f"{command} is required on the Linux host.")
    subprocess.run(["build-uf2"], cwd=ROOT, check=True)
    if not DISK.exists():
        enter_bootloader()
        wait_for(DISK)
    device = DISK.resolve(strict=True)
    if not mountpoints(device):
        subprocess.run(["udisksctl", "mount", "-b", str(device)], check=True)
    mounts = mountpoints(device)
    if len(mounts) != 1:
        raise RuntimeError("Expected one bootloader mount point.")
    mount = mounts[0]
    info = (mount / "INFO_UF2.TXT").read_text()
    if "Board-ID: nRF52840-thingplusninab306-v10" not in info.splitlines():
        raise RuntimeError("The mounted board ID does not match the Thing Plus.")
    if "SoftDevice: S140 6.1.1" not in info.splitlines():
        raise RuntimeError("The SoftDevice does not match the firmware memory layout.")
    subprocess.run(
        ["cp", str(ROOT / "build/locus-firmware.uf2"), str(mount / "CURRENT.UF2")],
        check=True,
    )
    # The bootloader can disconnect as soon as it receives the full image.
    if device.exists() and mountpoints(device):
        result = subprocess.run(["udisksctl", "unmount", "-b", str(device)])
        if result.returncode and device.exists():
            result.check_returncode()
    wait_for(PORT)
    print(f"Firmware uploaded. USB serial is available at {PORT}")


if __name__ == "__main__":
    try:
        (ROOT / "build").mkdir(exist_ok=True)
        with (ROOT / "build/.flash.lock").open("w") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            main()
    except (OSError, RuntimeError, subprocess.SubprocessError) as error:
        print(f"Flash failed: {error}", file=sys.stderr)
        sys.exit(1)
