mod download;
mod segments;

use embedded_sdmmc::{Block, BlockDevice, BlockIdx};
use snafu::Snafu;

use crate::transfer::FRAME_LEN;

const PAYLOAD_LEN: usize = 92;
const GPS_WEEK_MS: u32 = 604_800_000;

cfg_select! {
    target_os = "none" => {
        mod device;
        pub(crate) use device::{request, start, try_record};
    }
    _ => {}
}

fn tow_step(previous: u32, current: u32) -> Option<u32> {
    if previous >= GPS_WEEK_MS || current >= GPS_WEEK_MS {
        return None;
    }
    Some((current + GPS_WEEK_MS - previous) % GPS_WEEK_MS)
}

fn hash(mut hash: u32, bytes: &[u8]) -> u32 {
    for byte in bytes {
        hash = (hash ^ u32::from(*byte)).wrapping_mul(16_777_619);
    }
    hash
}

const HASH_START: u32 = 2_166_136_261;

fn le32(bytes: &[u8], offset: usize) -> u32 {
    u32::from_le_bytes([
        bytes[offset],
        bytes[offset + 1],
        bytes[offset + 2],
        bytes[offset + 3],
    ])
}

fn fat_boot(block: &[u8; 512]) -> bool {
    block[510..] == [0x55, 0xaa]
        && block[11..13] == [0, 2]
        && (block[82..90] == *b"FAT32   " || block[54..62] == *b"FAT16   ")
}

#[cfg_attr(not(test), cfg(feature = "format-sd"))]
fn partition_table(start: u32, blocks: u32) -> [u8; 512] {
    let mut block = [0; 512];
    block[447..450].copy_from_slice(&[0xfe, 0xff, 0xff]);
    block[450] = 0x0c;
    block[451..454].copy_from_slice(&[0xfe, 0xff, 0xff]);
    block[454..458].copy_from_slice(&start.to_le_bytes());
    block[458..462].copy_from_slice(&blocks.to_le_bytes());
    block[510..].copy_from_slice(&[0x55, 0xaa]);
    block
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
struct Partition {
    slot: u8,
    start: u32,
    blocks: u32,
}

// FAT sector addresses are relative to the BPB volume, which can be smaller than its
// enclosing partition. Check the extent before the filesystem can issue its first write.
fn fat_blocks(boot: &[u8; 512], available: u32) -> Option<u32> {
    let short = u16::from_le_bytes([boot[19], boot[20]]);
    let blocks = if short == 0 {
        le32(boot, 32)
    } else {
        u32::from(short)
    };
    (boot[11..13] == [0, 2] && (1..=available).contains(&blocks)).then_some(blocks)
}

struct Layout {
    // Only blank media or a positively identified exFAT volume returns None.
    fat: Option<Partition>,
    format_token: u32,
}

#[derive(Debug, Snafu)]
#[snafu(module)]
enum ProbeError<E: core::error::Error + 'static> {
    #[snafu(display("layout read: {source}"))]
    #[snafu(context(false))]
    Media { source: E },

    #[snafu(display("unsupported card layout"))]
    Unsupported,

    #[snafu(display("invalid partition bounds"))]
    InvalidPartition,
}

fn probe<D: BlockDevice>(media: &D) -> Result<Layout, ProbeError<D::Error>> {
    let capacity = media.num_blocks()?.0;
    let mut sector = Block::new();
    media.read(core::slice::from_mut(&mut sector), BlockIdx(0))?;
    let boot = &sector.contents;
    let mut token = hash(HASH_START, boot);
    if fat_boot(boot) {
        return Ok(Layout {
            fat: Some(Partition {
                slot: 0,
                start: 0,
                blocks: fat_blocks(boot, capacity).ok_or(ProbeError::InvalidPartition)?,
            }),
            format_token: token,
        });
    }
    if boot.iter().all(|&b| b == 0)
        || boot.iter().all(|&b| b == 0xff)
        || boot[3..11] == *b"EXFAT   "
    {
        return Ok(Layout {
            fat: None,
            format_token: token,
        });
    }
    if boot[510..] != [0x55, 0xaa] {
        return Err(ProbeError::Unsupported);
    }
    let table = &boot[446..510];
    let mut fat = None;
    let mut possible_exfat = None;
    let mut occupied = 0;
    for (slot, entry) in table.chunks_exact(16).enumerate() {
        let kind = entry[4];
        if kind == 0 {
            continue;
        }
        if kind == 0xee {
            return Err(ProbeError::Unsupported);
        }
        let start = le32(entry, 8);
        let blocks = le32(entry, 12);
        let end = start
            .checked_add(blocks)
            .filter(|&end| start != 0 && blocks != 0 && end <= capacity)
            .ok_or(ProbeError::InvalidPartition)?;
        // Reject overlapping entries before granting write access to either partition.
        for previous in table[..slot * 16].chunks_exact(16).filter(|p| p[4] != 0) {
            let first = le32(previous, 8);
            if start < first + le32(previous, 12) && first < end {
                return Err(ProbeError::InvalidPartition);
            }
        }
        occupied += 1;
        if fat.is_none() && matches!(kind, 0x04 | 0x06 | 0x0e | 0x0b | 0x0c) {
            fat = Some(Partition {
                slot: slot as u8,
                start,
                blocks,
            });
        } else if kind == 0x07 {
            possible_exfat = Some(start);
        }
    }
    if let Some(partition) = fat.as_mut() {
        media.read(
            core::slice::from_mut(&mut sector),
            BlockIdx(partition.start),
        )?;
        partition.blocks =
            fat_blocks(&sector.contents, partition.blocks).ok_or(ProbeError::InvalidPartition)?;
    } else {
        let Some(start) = possible_exfat.filter(|_| occupied == 1) else {
            return Err(ProbeError::Unsupported);
        };
        media.read(core::slice::from_mut(&mut sector), BlockIdx(start))?;
        if sector.contents[3..11] != *b"EXFAT   " {
            return Err(ProbeError::Unsupported);
        }
        token = hash(token, &sector.contents);
    }
    Ok(Layout {
        fat,
        format_token: token,
    })
}

#[derive(Debug, Snafu)]
#[snafu(module)]
enum DiskError<E: core::error::Error + 'static> {
    #[snafu(display("FAT sector I/O: {source}"))]
    #[snafu(context(false))]
    Media { source: E },

    #[snafu(display("offset outside FAT volume"))]
    Bounds,
}

impl<E: core::error::Error + 'static> fatfs::IoError for DiskError<E> {
    fn is_interrupted(&self) -> bool {
        false
    }

    fn new_unexpected_eof_error() -> Self {
        Self::Bounds
    }

    fn new_write_zero_error() -> Self {
        Self::Bounds
    }
}

// One FAT stream maps to one bounded partition. A partial write, including a one-byte
// metadata update, preserves the rest of the physical sector. Never cache across a flush.
struct Disk<'a, D> {
    media: &'a D,
    partition: Partition,
    position: u64,
    cached: Option<BlockIdx>,
    dirty: bool,
    block: Block,
}

impl<'a, D: BlockDevice> Disk<'a, D> {
    fn new(media: &'a D, partition: Partition) -> Self {
        Self {
            media,
            partition,
            position: 0,
            cached: None,
            dirty: false,
            block: Block::new(),
        }
    }

    fn len(&self) -> u64 {
        u64::from(self.partition.blocks) * Block::LEN as u64
    }

    fn write_back(&mut self) -> Result<(), DiskError<D::Error>> {
        if self.dirty {
            let index = self.cached.ok_or(DiskError::Bounds)?;
            self.media
                .write(core::slice::from_ref(&self.block), index)?;
            self.dirty = false;
        }
        Ok(())
    }

    fn load(&mut self, overwrite: usize) -> Result<usize, DiskError<D::Error>> {
        if self.position >= self.len() {
            return Err(DiskError::Bounds);
        }
        let relative = (self.position / Block::LEN as u64) as u32;
        let index = BlockIdx(
            self.partition
                .start
                .checked_add(relative)
                .ok_or(DiskError::Bounds)?,
        );
        let offset = (self.position % Block::LEN as u64) as usize;
        if self.cached != Some(index) {
            self.write_back()?;
            self.cached = None;
            if offset != 0 || overwrite < Block::LEN {
                self.media
                    .read(core::slice::from_mut(&mut self.block), index)?;
            }
            self.cached = Some(index);
        }
        Ok(offset)
    }
}

impl<D: BlockDevice> fatfs::IoBase for Disk<'_, D> {
    type Error = DiskError<D::Error>;
}

impl<D: BlockDevice> fatfs::Read for Disk<'_, D> {
    fn read(&mut self, bytes: &mut [u8]) -> Result<usize, Self::Error> {
        if bytes.is_empty() || self.position == self.len() {
            return Ok(0);
        }
        let offset = self.load(0)?;
        let len = bytes.len().min(Block::LEN - offset);
        bytes[..len].copy_from_slice(&self.block.contents[offset..offset + len]);
        self.position += len as u64;
        Ok(len)
    }
}

impl<D: BlockDevice> fatfs::Write for Disk<'_, D> {
    fn write(&mut self, bytes: &[u8]) -> Result<usize, Self::Error> {
        if bytes.is_empty() {
            return Ok(0);
        }
        let offset = self.load(bytes.len())?;
        let len = bytes.len().min(Block::LEN - offset);
        self.block.contents[offset..offset + len].copy_from_slice(&bytes[..len]);
        self.dirty = true;
        self.position += len as u64;
        Ok(len)
    }

    fn flush(&mut self) -> Result<(), Self::Error> {
        self.write_back()?;
        // Readback must fetch the SD sector even if it is the last one we wrote.
        self.cached = None;
        Ok(())
    }
}

impl<D: BlockDevice> fatfs::Seek for Disk<'_, D> {
    fn seek(&mut self, from: fatfs::SeekFrom) -> Result<u64, Self::Error> {
        let len = self.len();
        let position = match from {
            fatfs::SeekFrom::Start(position) => Some(position),
            fatfs::SeekFrom::Current(offset) => self.position.checked_add_signed(offset),
            fatfs::SeekFrom::End(offset) => len.checked_add_signed(offset),
        }
        .filter(|&position| position <= len)
        .ok_or(DiskError::Bounds)?;
        self.position = position;
        Ok(position)
    }
}

#[cfg(test)]
mod tests {
    use core::cell::{Cell, RefCell};

    use embedded_sdmmc::BlockCount;
    use fatfs::{Read as _, Seek as _, SeekFrom, Write as _};

    use super::*;

    #[test]
    fn five_hertz_timing_handles_week_rollover_and_reports_gaps() {
        assert_eq!(tow_step(1000, 1200), Some(200));
        assert_eq!(tow_step(GPS_WEEK_MS - 200, 0), Some(200));
        assert_eq!(tow_step(1000, 1400), Some(400));
        assert_eq!(tow_step(1000, 1000), Some(0));
        assert_eq!(tow_step(GPS_WEEK_MS, 0), None);
    }

    struct Card {
        sectors: RefCell<[Block; 8]>,
        reject_writes: Cell<bool>,
    }

    impl Card {
        fn new() -> Self {
            Self {
                sectors: RefCell::new(core::array::from_fn(|_| Block::new())),
                reject_writes: Cell::new(false),
            }
        }
    }

    impl BlockDevice for Card {
        type Error = std::io::Error;

        fn read(&self, blocks: &mut [Block], index: BlockIdx) -> Result<(), Self::Error> {
            let first = index.0 as usize;
            blocks.clone_from_slice(&self.sectors.borrow()[first..first + blocks.len()]);
            Ok(())
        }

        fn write(&self, blocks: &[Block], index: BlockIdx) -> Result<(), Self::Error> {
            if self.reject_writes.get() {
                return Err(std::io::Error::other("rejected card write"));
            }
            let first = index.0 as usize;
            self.sectors.borrow_mut()[first..first + blocks.len()].clone_from_slice(blocks);
            Ok(())
        }

        fn num_blocks(&self) -> Result<BlockCount, Self::Error> {
            Ok(BlockCount(self.sectors.borrow().len() as u32))
        }
    }

    #[test]
    fn partition_writes_preserve_neighboring_bytes_and_flush_evicts_the_cache() {
        let card = Card::new();
        let mbr = partition_table(2, 4);
        let mut vbr = [0xaa; 512];
        vbr[11..13].copy_from_slice(&512_u16.to_le_bytes());
        vbr[19..21].copy_from_slice(&3_u16.to_le_bytes());
        {
            let mut sectors = card.sectors.borrow_mut();
            sectors[0].contents = mbr;
            sectors[2].contents = vbr;
            sectors[3].contents.fill(0x33);
            sectors[4].contents.fill(0x44);
            sectors[5].contents.fill(0x55);
        }
        let partition = probe(&card).unwrap().fat.unwrap();
        assert_eq!((partition.start, partition.blocks), (2, 3));
        let mut disk = Disk::new(&card, partition);
        disk.seek(SeekFrom::Start(510)).unwrap();
        disk.write_all(b"ABCD").unwrap();
        disk.flush().unwrap();
        {
            let mut sectors = card.sectors.borrow_mut();
            assert_eq!(sectors[0].contents, mbr);
            assert_eq!(&sectors[2].contents[..510], &vbr[..510]);
            assert_eq!(&sectors[2].contents[510..], b"AB");
            assert_eq!(&sectors[3].contents[..2], b"CD");
            assert!(sectors[3].contents[2..].iter().all(|&b| b == 0x33));
            // Simulate a media mismatch on the last flushed sector. Readback must see it.
            sectors[3].contents[1] = b'!';
        }
        disk.seek(SeekFrom::Start(512)).unwrap();
        let mut bytes = [0; 2];
        disk.read_exact(&mut bytes).unwrap();
        assert_eq!(&bytes, b"C!");
        assert_eq!(disk.seek(SeekFrom::End(0)).unwrap(), 1536);
        assert_eq!(disk.read(&mut bytes).unwrap(), 0);
        assert!(matches!(disk.write(b"X"), Err(DiskError::Bounds)));
        assert!(matches!(
            disk.seek(SeekFrom::End(1)),
            Err(DiskError::Bounds)
        ));
        assert!(matches!(
            disk.seek(SeekFrom::Start(u64::MAX)),
            Err(DiskError::Bounds)
        ));
        assert!(matches!(
            disk.seek(SeekFrom::Current(i64::MIN)),
            Err(DiskError::Bounds)
        ));
        assert_eq!(card.sectors.borrow()[4].contents, [0x44; 512]);
        assert_eq!(card.sectors.borrow()[5].contents, [0x55; 512]);
    }

    #[test]
    fn flush_reports_a_rejected_physical_write() {
        let card = Card::new();
        let mut disk = Disk::new(
            &card,
            Partition {
                slot: 0,
                start: 2,
                blocks: 1,
            },
        );
        disk.write_all(b"one frame").unwrap();
        card.reject_writes.set(true);
        assert!(matches!(disk.flush(), Err(DiskError::Media { .. })));
        assert_eq!(card.sectors.borrow()[2].contents, [0; 512]);
    }

    #[test]
    fn superfloppy_uses_physical_sector_zero_and_rejects_an_oversized_bpb() {
        let card = Card::new();
        {
            let mut sectors = card.sectors.borrow_mut();
            let vbr = &mut sectors[0].contents;
            vbr[11..13].copy_from_slice(&512_u16.to_le_bytes());
            vbr[32..36].copy_from_slice(&7_u32.to_le_bytes());
            vbr[82..90].copy_from_slice(b"FAT32   ");
            vbr[510..].copy_from_slice(&[0x55, 0xaa]);
        }
        let partition = probe(&card).unwrap().fat.unwrap();
        assert_eq!((partition.start, partition.blocks), (0, 7));
        card.sectors.borrow_mut()[0].contents[32] = 9;
        assert!(matches!(probe(&card), Err(ProbeError::InvalidPartition)));
    }

    #[test]
    fn format_eligibility_is_not_a_fallback_for_unreadable_fat_or_unknown_layouts() {
        let card = Card::new();
        assert!(probe(&card).unwrap().fat.is_none());
        card.sectors.borrow_mut()[0].contents = partition_table(2, 4);
        // A FAT partition with a blank VBR is damaged, not permission to format.
        assert!(matches!(probe(&card), Err(ProbeError::InvalidPartition)));
        card.sectors.borrow_mut()[0].contents[450] = 0xee;
        assert!(matches!(probe(&card), Err(ProbeError::Unsupported)));
        // Type 07 alone cannot distinguish NTFS from exFAT.
        card.sectors.borrow_mut()[0].contents[450] = 0x07;
        assert!(matches!(probe(&card), Err(ProbeError::Unsupported)));
        card.sectors.borrow_mut()[2].contents[3..11].copy_from_slice(b"EXFAT   ");
        let exfat = probe(&card).unwrap();
        assert!(exfat.fat.is_none());
        card.sectors.borrow_mut()[2].contents[96] = 1;
        assert_ne!(probe(&card).unwrap().format_token, exfat.format_token);
        // A second, overlapping partition rules out both mounting and formatting.
        let other = partition_table(3, 4);
        card.sectors.borrow_mut()[0].contents[462..478].copy_from_slice(&other[446..462]);
        assert!(matches!(probe(&card), Err(ProbeError::InvalidPartition)));
    }

    #[test]
    fn partition_table_stays_outside_the_format_permission_sector() {
        let total = 62_500_000;
        let start = 2048;
        let table = partition_table(start, total - start - 1);
        assert_eq!(le32(&table, 454), start);
        assert_eq!(le32(&table, 458) + start, total - 1);
        assert_eq!(table[450], 0x0c);
        assert_eq!(&table[510..], &[0x55, 0xaa]);
        assert!(!fat_boot(&table));
    }
}
