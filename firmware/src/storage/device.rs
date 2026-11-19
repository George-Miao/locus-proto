use core::{
    cell::Cell,
    fmt,
    future::{Future, poll_fn},
    pin::pin,
    task::Poll,
};

use embassy_embedded_hal::SetConfig;
use embassy_executor::InterruptExecutor;
use embassy_futures::{
    block_on,
    select::{Either3, select3},
};
use embassy_nrf::{
    Peri, bind_interrupts,
    gpio::{Input, Level, Output, OutputDrive, Pull},
    interrupt::{self, InterruptExt, Priority},
    peripherals::{P0_13, P0_17, P0_19, P0_20, P0_21, P1_01, P1_03, SPI2},
    spim::{self, Frequency, Spim},
};
use embassy_sync::{blocking_mutex::raw::CriticalSectionRawMutex, channel::Channel};
use embassy_time::{Delay, Duration, Instant, Timer};
use embedded_hal::spi::{ErrorType, SpiBus};
use embedded_hal_bus::spi::ExclusiveDevice;
use embedded_sdmmc::{Block, BlockCount, BlockDevice, BlockIdx, SdCard, SdCardError};
#[cfg(feature = "format-sd")]
use snafu::IntoError;
use snafu::{ResultExt, Snafu};

use super::*;
use crate::{
    status::{self, Card as CardState, errors::Code},
    transfer::{Fault, Reply, Request, SEGMENT_BYTES},
    usb,
};

const QUEUE_LEN: usize = 64;
const FLUSH_PERIOD: Duration = Duration::from_secs(1);
const IO_LIMIT: Duration = Duration::from_secs(5);

static QUEUE: Channel<CriticalSectionRawMutex, [u8; PAYLOAD_LEN], QUEUE_LEN> = Channel::new();
static DOWNLOADS: download::Downloads<CriticalSectionRawMutex> = download::Downloads::new();
static EXECUTOR: InterruptExecutor = InterruptExecutor::new();

bind_interrupts!(struct Irqs {
    SPI2 => spim::InterruptHandler<SPI2>;
});

#[embassy_nrf::interrupt]
unsafe fn EGU2_SWI2() {
    // SAFETY: Only this IRQ polls EXECUTOR, and start initializes it before unmasking it.
    unsafe { EXECUTOR.on_interrupt() };
}

/// The caller runs GNSS, USB, battery and BLE on EGU1_SWI1 at P6 or higher.
/// Only this P7 executor owns the SPI bus. Display/SRAM selects stay inactive.
pub(crate) fn start(
    spi: Peri<'static, SPI2>,
    sck: Peri<'static, P0_19>,
    miso: Peri<'static, P0_21>,
    mosi: Peri<'static, P0_20>,
    cs: Peri<'static, P0_17>,
    detect: Peri<'static, P1_03>,
    other_selects: (Peri<'static, P0_13>, Peri<'static, P1_01>),
) {
    interrupt::SPI2.set_priority(Priority::P6);
    interrupt::EGU2_SWI2.set_priority(Priority::P7);
    EXECUTOR.start(interrupt::EGU2_SWI2).spawn(
        run(spi, sck, miso, mosi, cs, detect, other_selects).expect("storage task is spawned once"),
    );
}

/// Copies the complete payload without waiting for the card or for queue space.
/// Acceptance means queued, not yet committed to the card.
pub(crate) fn try_record(payload: &[u8; PAYLOAD_LEN]) -> bool {
    DOWNLOADS.when_ready(|| QUEUE.try_send(*payload).is_ok())
}

pub(crate) async fn request(request: Request) -> Reply {
    DOWNLOADS.request(request).await
}

fn fail(state: CardState, code: Code, phase: &'static str, error: impl fmt::Display) {
    DOWNLOADS.stop();
    status::card(state);
    QUEUE.clear();
    usb::Fault::Storage.set(code, format_args!("storage: {phase}: {error}"));
}

#[derive(Debug, Snafu)]
#[snafu(module)]
enum SpiError {
    #[snafu(display("SPI transfer: {source:?}"))]
    Hardware {
        // Embassy's SPI error does not implement core::error::Error.
        #[snafu(source(false))]
        source: spim::Error,
    },

    #[snafu(display("SPI transfer timed out"))]
    Timeout,
}

impl embedded_hal::spi::Error for SpiError {
    fn kind(&self) -> embedded_hal::spi::ErrorKind {
        embedded_hal::spi::ErrorKind::Other
    }
}

struct Spi {
    inner: Spim<'static>,
    deadline: Instant,
}

impl Spi {
    fn check(&self) -> Result<(), SpiError> {
        if Instant::now() >= self.deadline {
            return Err(SpiError::Timeout);
        }
        Ok(())
    }
}

fn transfer(future: impl Future<Output = Result<(), spim::Error>>) -> Result<(), SpiError> {
    // SPI and RTC1 IRQs are P6 and can preempt this P7 task. Do not put an
    // Embassy Timer in block_on: its no-op waker is not an Embassy task waker.
    // Reading the monotonic clock directly still bounds a stalled DMA transfer.
    let deadline = Instant::now() + Duration::from_millis(50);
    let mut future = pin!(future);
    block_on(poll_fn(|context| {
        if Instant::now() >= deadline {
            return Poll::Ready(Err(SpiError::Timeout));
        }
        future
            .as_mut()
            .poll(context)
            .map(|result| result.map_err(|source| spi_error::HardwareSnafu { source }.build()))
    }))
}

impl ErrorType for Spi {
    type Error = SpiError;
}

impl SpiBus for Spi {
    fn read(&mut self, bytes: &mut [u8]) -> Result<(), SpiError> {
        self.check()?;
        transfer(self.inner.read(bytes))
    }

    fn write(&mut self, bytes: &[u8]) -> Result<(), SpiError> {
        self.check()?;
        transfer(self.inner.write(bytes))
    }

    fn transfer(&mut self, read: &mut [u8], write: &[u8]) -> Result<(), SpiError> {
        self.check()?;
        transfer(self.inner.transfer(read, write))
    }

    fn transfer_in_place(&mut self, bytes: &mut [u8]) -> Result<(), SpiError> {
        self.check()?;
        transfer(self.inner.transfer_in_place(bytes))
    }

    fn flush(&mut self) -> Result<(), SpiError> {
        self.check()
    }
}

type Card = SdCard<ExclusiveDevice<Spi, Output<'static>, Delay>, Delay>;

fn card_code(error: SdCardError) -> Code {
    match error {
        SdCardError::CardNotFound => Code::SdUnavailable,
        _ => Code::SdIo,
    }
}

#[derive(Debug, Snafu)]
#[snafu(module)]
enum MediaError {
    #[snafu(display("SD {operation} block {block}: {source}"))]
    Card {
        operation: &'static str,
        block: u32,
        source: SdCardError,
    },

    #[snafu(display("card removed"))]
    Removed,

    #[snafu(display("card stopped after an I/O error"))]
    Stopped,

    #[snafu(display("block outside card capacity"))]
    Bounds,
}

struct Media {
    card: Card,
    detect: Input<'static>,
    present_high: bool,
    blocks: u32,

    // A FAT census or format can exceed IO_LIMIT. Each physical sector stays bounded.
    per_sector_deadline: Cell<bool>,

    failure: Cell<Option<Code>>,
}

impl Media {
    fn begin(&self) {
        self.card
            .spi(|device| device.bus_mut().deadline = Instant::now() + IO_LIMIT);
    }

    fn with_sector_deadlines<T>(&self, op: impl FnOnce() -> T) -> T {
        self.per_sector_deadline.set(true);
        let result = op();
        self.per_sector_deadline.set(false);
        result
    }

    fn check(&self) -> Result<(), MediaError> {
        if self.failure.get().is_some() {
            return Err(MediaError::Stopped);
        }
        if self.detect.is_high() != self.present_high {
            self.failure.set(Some(Code::SdUnavailable));
            return Err(MediaError::Removed);
        }
        Ok(())
    }

    fn check_io(&self, start: BlockIdx, count: usize) -> Result<(), MediaError> {
        self.check()?;
        if start.0 > self.blocks || count > (self.blocks - start.0) as usize {
            self.failure.set(Some(Code::SdLayout));
            return Err(MediaError::Bounds);
        }
        if self.per_sector_deadline.get() {
            self.begin();
        }
        Ok(())
    }

    fn stop(&self, fallback: Code, phase: &'static str, error: impl fmt::Display) {
        // File and filesystem destructors may try to flush. No further physical writes
        // are allowed after an I/O or readback failure, including during cleanup.
        let code = if self.detect.is_high() != self.present_high {
            Code::SdUnavailable
        } else {
            self.failure.get().unwrap_or(fallback)
        };
        self.failure.set(Some(code));
        let state = if code == Code::SdUnavailable {
            CardState::Unavailable
        } else {
            CardState::Error
        };
        fail(state, code, phase, error);
    }
}

impl BlockDevice for Media {
    type Error = MediaError;

    fn read(&self, blocks: &mut [Block], start: BlockIdx) -> Result<(), MediaError> {
        self.check_io(start, blocks.len())?;
        if blocks.is_empty() {
            return Ok(());
        }
        self.card
            .read(blocks, start)
            .inspect_err(|&error| self.failure.set(Some(card_code(error))))
            .context(media_error::CardSnafu {
                operation: "read",
                block: start.0,
            })
    }

    fn write(&self, blocks: &[Block], start: BlockIdx) -> Result<(), MediaError> {
        self.check_io(start, blocks.len())?;
        if blocks.is_empty() {
            return Ok(());
        }
        self.card
            .write(blocks, start)
            .inspect_err(|&error| self.failure.set(Some(card_code(error))))
            .context(media_error::CardSnafu {
                operation: "write",
                block: start.0,
            })
    }

    fn num_blocks(&self) -> Result<BlockCount, MediaError> {
        Ok(BlockCount(self.blocks))
    }
}

#[derive(Debug)]
struct Clock;

impl fatfs::TimeProvider for Clock {
    fn get_current_date(&self) -> fatfs::Date {
        fatfs::Date::new(1980, 1, 1)
    }

    fn get_current_date_time(&self) -> fatfs::DateTime {
        fatfs::DateTime::new(self.get_current_date(), fatfs::Time::new(0, 0, 0, 0))
    }
}

#[embassy_executor::task]
async fn run(
    spi: Peri<'static, SPI2>,
    sck: Peri<'static, P0_19>,
    miso: Peri<'static, P0_21>,
    mosi: Peri<'static, P0_20>,
    cs: Peri<'static, P0_17>,
    detect: Peri<'static, P1_03>,
    other_selects: (Peri<'static, P0_13>, Peri<'static, P1_01>),
) {
    // SparkFun schematic IO52/48/50/51/37 and NINA-B30 pin table:
    // SCK=P0.19, MISO=P0.21, MOSI=P0.20, SDCS=P0.17, SDDET=P1.03.
    // Existing eInk wiring uses IO1=P0.13 and IO35=P1.01 for its selects.
    let (display_cs, sram_cs) = other_selects;
    let _display_cs = Output::new(display_cs, Level::High, OutputDrive::Standard);
    let _sram_cs = Output::new(sram_cs, Level::High, OutputDrive::Standard);
    let cs = Output::new(cs, Level::High, OutputDrive::Standard);
    let detect = Input::new(detect, Pull::Up);
    Timer::after_millis(10).await;
    let mut config = spim::Config::default();
    config.frequency = Frequency::K250;
    config.orc = 0xff;
    let mut spi = Spi {
        inner: Spim::new(spi, Irqs, sck, miso, mosi, config.clone()),
        deadline: Instant::now() + IO_LIMIT,
    };
    // SD SPI mode requires at least 74 clocks below 400kHz with every CS high.
    if let Err(error) = SpiBus::write(&mut spi, &[0xff; 10]) {
        fail(CardState::Error, Code::SdIo, "initial-clocks", error);
        return;
    }
    let device = ExclusiveDevice::new(spi, cs, Delay).expect("GPIO output is infallible");
    let card = SdCard::new(device, Delay);
    let blocks = match card.num_blocks() {
        Ok(blocks) => blocks.0,
        Err(error) => {
            // Before identification the switch polarity is unknown. We have no usable card.
            fail(CardState::Unavailable, card_code(error), "card-init", error);
            return;
        }
    };
    config.frequency = Frequency::M4;
    card.spi(|device| device.bus_mut().inner.set_config(&config))
        .expect("SPIM accepts its own configuration");
    // A successful SD identification establishes the inserted switch level.
    // The schematic specifies the detect net, not the switch's polarity.
    let present_high = detect.is_high();
    let media = Media {
        card,
        detect,
        present_high,
        blocks,

        per_sector_deadline: Cell::new(false),

        failure: Cell::new(None),
    };
    media.begin();
    let layout = match probe(&media) {
        Ok(layout) => layout,
        Err(error) => {
            media.stop(Code::SdLayout, "probe", error);
            return;
        }
    };
    let volume = match layout.fat {
        Some(partition) => partition,
        None => {
            #[cfg(not(feature = "format-sd"))]
            {
                status::card(CardState::Error);
                usb::Fault::Storage.set(
                    Code::SdFormat,
                    format_args!(
                        "storage: needs-format card_blocks={blocks} format_token={:08x}",
                        layout.format_token
                    ),
                );
                return;
            }
            #[cfg(feature = "format-sd")]
            {
                match format_card(&media, layout.format_token) {
                    Ok(partition) => partition,
                    Err(error) => {
                        media.stop(Code::SdFormat, "format-refused", error);
                        return;
                    }
                }
            }
        }
    };
    media.begin();
    let fs = match fatfs::FileSystem::new(
        Disk::new(&media, volume),
        fatfs::FsOptions::new().time_provider(Clock),
    ) {
        Ok(fs) => fs,
        Err(error) => {
            media.stop(Code::SdLayout, "mount", error);
            return;
        }
    };
    if fs.fat_type() == fatfs::FatType::Fat12 {
        media.stop(Code::SdLayout, "mount", ProbeError::<MediaError>::Unsupported);
        return;
    }
    // A clean FAT32 volume can supply its free count immediately. If the count is
    // unknown, fatfs reads the allocation table once here, never in a status request.
    let capacity = match media.with_sector_deadlines(|| fs.stats()) {
        Ok(stats) => stats.into(),
        Err(error) => {
            media.stop(Code::SdLayout, "capacity", error);
            return;
        }
    };
    media.begin();
    let mut segments = match segments::Segments::open(&fs) {
        Ok(segments) => segments,
        Err(error) => {
            media.stop(Code::SdRecord, "recover", error);
            return;
        }
    };
    if let Err(error) = media.check() {
        media.stop(Code::SdIo, "recover-card", error);
        return;
    }
    // No timestamp is needed to admit GNSS records or read existing logs.
    DOWNLOADS.start();
    status::capacity(capacity);
    status::card(CardState::Ready);
    let mut awaiting_utc = false;
    let mut last_tow = None;
    let mut cadence_loss = false;
    let mut next_flush = Instant::now() + FLUSH_PERIOD;
    loop {
        // select3 polls left to right. Writes and a due flush win over another download.
        match select3(QUEUE.receive(), Timer::at(next_flush), DOWNLOADS.next()).await {
            Either3::First(payload) => {
                media.begin();
                let before = segments.verified();
                let appended = segments.append(&payload);
                // Append can commit a previous batch before it tries to rotate.
                if segments.verified() != before {
                    status::recorded(segments.verified());
                }
                match appended {
                    Ok(true) => {
                        if let Some(capacity) = segments.take_capacity() {
                            status::capacity(capacity);
                        }
                        if awaiting_utc {
                            usb::Fault::Storage.clear();
                            awaiting_utc = false;
                        }
                        let tow = le32(&payload, 0);
                        let gap = last_tow.is_some_and(|last| tow_step(last, tow) != Some(200));
                        if gap {
                            usb::warn_burst(
                                Code::RecordInterval,
                                cadence_loss,
                                format_args!("storage: GNSS record interval is not 200 ms"),
                            );
                        }
                        cadence_loss = gap;
                        last_tow = Some(tow);
                    }
                    Ok(false) => {
                        if !awaiting_utc {
                            status::card(CardState::Ready);
                            usb::Fault::Storage.set(
                                Code::SdUtc,
                                format_args!("storage: dropped record, need a new valid UTC segment time"),
                            );
                            awaiting_utc = true;
                        }
                    }
                    Err(error) => {
                        media.stop(Code::SdRecord, "append", error);
                        return;
                    }
                }
                if let Err(error) = media.check() {
                    media.stop(Code::SdIo, "append-card", error);
                    return;
                }
            }
            Either3::Second(_) => {
                if let Err(error) = media.check() {
                    media.stop(Code::SdIo, "card", error);
                    return;
                }
            }
            Either3::Third(request) => {
                media.begin();
                if let Err(error) = media.check() {
                    media.stop(Code::SdIo, "download-card", error);
                    DOWNLOADS.finish(Reply::Error(Fault::Unavailable));
                    return;
                }
                let reply = match segments.serve(request) {
                    Ok(reply) => reply,
                    Err(error) => {
                        media.stop(Code::SdDownload, "download", error);
                        DOWNLOADS.finish(Reply::Error(Fault::Io));
                        return;
                    }
                };
                if let Err(error) = media.check() {
                    media.stop(Code::SdIo, "download-card", error);
                    DOWNLOADS.finish(Reply::Error(Fault::Io));
                    return;
                }
                if let Some(capacity) = segments.take_capacity() {
                    status::capacity(capacity);
                }
                DOWNLOADS.finish(reply);
            }
        }
        let pending = segments.pending();
        let full = segments
            .active()
            .is_some_and(|(_, committed)| committed + pending * FRAME_LEN as u32 == SEGMENT_BYTES);
        if pending != 0
            && (pending >= segments::BATCH_RECORDS || full || Instant::now() >= next_flush)
        {
            media.begin();
            if let Err(error) = segments.flush() {
                media.stop(Code::SdRecord, "flush-readback", error);
                return;
            }
            status::recorded(segments.verified());
            if let Err(error) = media.check() {
                media.stop(Code::SdIo, "flush-card", error);
                return;
            }
        }
        if Instant::now() >= next_flush || segments.pending() == 0 {
            next_flush = Instant::now() + FLUSH_PERIOD;
        }
        // A queued burst must not monopolize the low-priority executor either.
        Timer::after_millis(1).await;
    }
}

#[cfg(feature = "format-sd")]
const FORMAT_MARKER: &[u8; 16] = b"LOCUS-FORMAT-001";

#[cfg(feature = "format-sd")]
#[derive(Debug, Snafu)]
#[snafu(module)]
enum FormatError {
    #[snafu(display("invalid {field}: {source}"))]
    Permission {
        field: &'static str,
        source: core::num::ParseIntError,
    },

    #[snafu(display("card {blocks}/{expected_blocks}, layout {token:08x}/{expected_token:08x}"))]
    Identity {
        blocks: u32,
        expected_blocks: u32,
        token: u32,
        expected_token: u32,
    },

    #[snafu(display("one-time format permission already consumed"))]
    Consumed,

    #[snafu(display("format media: {source}"))]
    #[snafu(context(false))]
    Media { source: MediaError },

    #[snafu(display("format I/O: {source}"))]
    Io { source: DiskError<MediaError> },

    #[snafu(display("FAT format: {error:?}"))]
    Fat {
        // fatfs exposes core::error::Error only with its std feature. I/O
        // failures are extracted into Io above so their source chain is kept.
        error: fatfs::Error<DiskError<MediaError>>,
    },

    #[snafu(display("format metadata readback mismatch"))]
    Verify,
}

#[cfg(feature = "format-sd")]
fn format_card(media: &Media, token: u32) -> Result<Partition, FormatError> {
    let expected_blocks = env!(
        "LOCUS_FORMAT_CARD_BLOCKS",
        "identify onboard card with normal firmware first"
    )
    .parse::<u32>()
    .context(format_error::PermissionSnafu {
        field: "card blocks",
    })?;
    let expected_token = u32::from_str_radix(
        env!(
            "LOCUS_FORMAT_CARD_TOKEN",
            "copy format_token from normal firmware"
        ),
        16,
    )
    .context(format_error::PermissionSnafu {
        field: "card token",
    })?;
    // This opt-in firmware is only authorized for the identified 32GB socket
    // card. The token binds the observed incompatible layout as well.
    if media.blocks != expected_blocks
        || token != expected_token
        || !(30_000_000_000..=34_500_000_000).contains(&(u64::from(media.blocks) * 512))
    {
        return format_error::IdentitySnafu {
            blocks: media.blocks,
            expected_blocks,
            token,
            expected_token,
        }
        .fail();
    }
    media.begin();
    let marker_index = BlockIdx(media.blocks - 1);
    let mut marker = [Block::new()];
    media.read(&mut marker, marker_index)?;
    if &marker[0].contents[..16] == FORMAT_MARKER {
        return Err(FormatError::Consumed);
    }
    marker[0].contents.fill(0);
    marker[0].contents[..16].copy_from_slice(FORMAT_MARKER);
    marker[0].contents[16..20].copy_from_slice(&media.blocks.to_le_bytes());
    marker[0].contents[20..24].copy_from_slice(&token.to_le_bytes());
    media.write(&marker, marker_index)?;
    let expected = marker[0].contents;
    media.read(&mut marker, marker_index)?;
    if marker[0].contents != expected {
        return Err(FormatError::Verify);
    }
    // Consume the one-time permission before formatting. The final sector is
    // outside the new partition. An interrupted format requires manual recovery,
    // never an automatic destructive retry on the next boot.
    let start = 2048;
    let blocks = media.blocks - start - 1;
    let partition = Partition {
        slot: 0,
        start,
        blocks,
    };
    let mut disk = Disk::new(media, partition);
    let options = fatfs::FormatVolumeOptions::new()
        .fat_type(fatfs::FatType::Fat32)
        .bytes_per_cluster(32 * 1024)
        .reserved_sectors(32)
        .total_sectors(blocks)
        .volume_label(*b"LOCUS      ");
    media.with_sector_deadlines(|| {
        fatfs::format_volume(&mut disk, options).map_err(|error| match error {
            fatfs::Error::Io(source) => format_error::IoSnafu.into_error(source),
            error => format_error::FatSnafu { error }.build(),
        })?;
        fatfs::Write::flush(&mut disk).context(format_error::IoSnafu)
    })?;
    let mut mbr = [Block::new()];
    mbr[0].contents = partition_table(start, blocks);
    media.begin();
    media.write(&mbr, BlockIdx(0))?;
    let expected = mbr[0].contents;
    media.read(&mut mbr, BlockIdx(0))?;
    if mbr[0].contents != expected {
        return Err(FormatError::Verify);
    }
    Ok(partition)
}
