use core::cell::{Cell, RefCell};

use fatfs::{FormatVolumeOptions, FsOptions, IoBase, Read, Seek, SeekFrom};

use super::*;

// Format and remount actual FAT images. Start with dirty data sectors: seeking to the last
// byte or only updating the directory size is not sufficient to establish the zero tail.
struct Image {
    bytes: RefCell<Vec<u8>>,
    fault: Cell<MediaFault>,
    read_bytes: Cell<usize>,
}

#[derive(Clone, Copy, Eq, PartialEq)]
enum MediaFault {
    None,
    Short,
    ReadZero,
    WriteZero,
    Flush,
    SubstituteFrame,
    DirtyAllocation,
}

struct Disk<'a> {
    image: &'a Image,
    pos: usize,
}

impl Image {
    fn new() -> Self {
        Self::with_size(1024 * 1024)
    }

    fn with_size(size: usize) -> Self {
        let image = Self {
            bytes: RefCell::new(vec![0xa5; size]),
            fault: Cell::new(MediaFault::None),
            read_bytes: Cell::new(0),
        };
        fatfs::format_volume(&mut image.disk(), FormatVolumeOptions::new()).unwrap();
        image
    }

    fn disk(&self) -> Disk<'_> {
        Disk { image: self, pos: 0 }
    }

    fn mount(&self) -> FileSystem<Disk<'_>> {
        FileSystem::new(self.disk(), FsOptions::new()).unwrap()
    }
}

impl IoBase for Disk<'_> {
    type Error = ();
}

impl Read for Disk<'_> {
    fn read(&mut self, buf: &mut [u8]) -> Result<usize, ()> {
        let bytes = self.image.bytes.borrow();
        let limit = match self.image.fault.get() {
            MediaFault::ReadZero => 0,
            MediaFault::Short => 17,
            _ => usize::MAX,
        };
        let n = buf.len().min(limit).min(bytes.len() - self.pos);
        buf[..n].copy_from_slice(&bytes[self.pos..self.pos + n]);
        self.image.read_bytes.set(self.image.read_bytes.get() + n);
        self.pos += n;
        Ok(n)
    }
}

impl Write for Disk<'_> {
    fn write(&mut self, buf: &[u8]) -> Result<usize, ()> {
        let mut bytes = self.image.bytes.borrow_mut();
        let fault = self.image.fault.get();
        let limit = match fault {
            MediaFault::WriteZero => 0,
            MediaFault::Short => 23,
            _ => usize::MAX,
        };
        let n = buf.len().min(limit).min(bytes.len() - self.pos);
        bytes[self.pos..self.pos + n].copy_from_slice(&buf[..n]);
        if fault == MediaFault::DirtyAllocation && n == 512 && buf[..n].iter().all(|&b| b == 0) {
            bytes[self.pos + 256] = 0xa5;
            self.image.fault.set(MediaFault::None);
        }
        if fault == MediaFault::SubstituteFrame && n >= FRAME_LEN && buf.starts_with(&[0xb5, 0x62]) {
            // A valid but different fix must not pass verification just because its checksum works.
            bytes[self.pos..self.pos + FRAME_LEN].copy_from_slice(&frame(999));
            self.image.fault.set(MediaFault::None);
        }
        self.pos += n;
        Ok(n)
    }

    fn flush(&mut self) -> Result<(), ()> {
        if self.image.fault.get() == MediaFault::Flush {
            return Err(());
        }
        Ok(())
    }
}

impl Seek for Disk<'_> {
    fn seek(&mut self, pos: SeekFrom) -> Result<u64, ()> {
        let len = self.image.bytes.borrow().len() as i64;
        let next = match pos {
            SeekFrom::Start(n) => i64::try_from(n).ok(),
            SeekFrom::Current(n) => (self.pos as i64).checked_add(n),
            SeekFrom::End(n) => len.checked_add(n),
        }
        .filter(|n| (0..=len).contains(n))
        .ok_or(())?;
        self.pos = next as usize;
        Ok(next as u64)
    }
}

fn payload(index: u32) -> [u8; PAYLOAD_LEN] {
    let mut raw = [0; PAYLOAD_LEN];
    raw[..4].copy_from_slice(&(index * 200).to_le_bytes());
    raw[4..6].copy_from_slice(&2024u16.to_le_bytes());
    raw[6..12].copy_from_slice(&[2, 29, 0, (index / 300) as u8, (index / 5 % 60) as u8, 7]);
    raw[32..36].copy_from_slice(&(index * 31).to_le_bytes());
    raw
}

fn frame(index: u32) -> [u8; FRAME_LEN] {
    let mut bytes = [0; FRAME_LEN];
    encode_pvt(&payload(index), &mut bytes);
    bytes
}

fn name(text: &str) -> SegmentName {
    SegmentName::parse(text.as_bytes()).unwrap()
}

const FIRST: &str = "20240229T000000Z.UBX";
const SECOND: &str = "20240229T000324Z.UBX";
const THIRD: &str = "20240229T000649Z.UBX";

fn list(log: &mut Segments<'_, Disk<'_>, fatfs::DefaultTimeProvider>, after: Option<&str>) -> Reply {
    log.serve(Request::List { after: after.map(name) }).unwrap()
}

fn get(
    log: &mut Segments<'_, Disk<'_>, fatfs::DefaultTimeProvider>,
    file: &str,
    offset: u32,
    len: u16,
) -> Reply {
    log.serve(Request::Read { name: name(file), offset, len }).unwrap()
}

fn delete(
    log: &mut Segments<'_, Disk<'_>, fatfs::DefaultTimeProvider>,
    file: &str,
    committed: u32,
) -> Reply {
    log.serve(Request::Delete { name: name(file), committed }).unwrap()
}

fn revision(log: &mut Segments<'_, Disk<'_>, fatfs::DefaultTimeProvider>) -> u32 {
    let Reply::Catalog(revision) = log.serve(Request::Catalog).unwrap() else {
        panic!("expected CATALOG");
    };
    revision
}

fn data(reply: Reply, expected: &[u8]) {
    let Reply::Data { len, bytes } = reply else { panic!("expected DATA") };
    assert_eq!(&bytes[..usize::from(len)], expected);
}

fn segment(reply: Reply, file: &str, size: u32) {
    assert!(matches!(reply, Reply::Segment { name, committed } if name.as_str() == file && committed == size));
}

fn contents(fs: &FileSystem<Disk<'_>>, path: &str, size: usize) -> Vec<u8> {
    let mut file = fs.root_dir().open_file(path).unwrap();
    let mut bytes = vec![0; size];
    file.read_exact(&mut bytes).unwrap();
    assert_eq!(file.read(&mut [0]).unwrap(), 0);
    bytes
}

#[test]
fn first_valid_utc_preallocates_zeros_and_only_flush_publishes_bytes() {
    let image = Image::new();
    let fs = image.mount();
    let root = fs.root_dir();
    root.create_file("L0000001.UBX").unwrap().write_all(b"unchanged").unwrap();
    // Both case-folded LFN collisions and directories are looked up before fatfs create_file,
    // which by itself would reopen existing files, even empty ones.
    root.create_file("20240229t000001z.ubx").unwrap().write_all(b"untouched").unwrap();
    root.create_dir("20240229T000002Z.UBX").unwrap();
    let mut log = Segments::open(&fs).unwrap();
    for (byte, bad) in [(11, 3), (11, 5), (11, 6), (7, 30), (10, 60)] {
        let mut raw = payload(0);
        raw[byte] = bad;
        assert!(!log.append(&raw).unwrap());
    }
    assert!(!log.append(&payload(5)).unwrap());
    assert!(!log.append(&payload(10)).unwrap());
    assert!(matches!(list(&mut log, None), Reply::End));
    assert!(matches!(get(&mut log, "20240229T000001Z.UBX", 0, 0), Reply::Error(Fault::NotFound)));
    image.fault.set(MediaFault::Short);
    assert!(log.append(&payload(0)).unwrap());
    assert_eq!(log.pending(), 1);
    assert_eq!(log.verified(), 0);
    segment(list(&mut log, None), FIRST, 0);
    data(get(&mut log, FIRST, 0, 0), &[]);
    assert!(matches!(get(&mut log, FIRST, 0, 1), Reply::Error(Fault::Range)));
    let bytes = contents(&fs, FIRST, SEGMENT_BYTES as usize);
    assert!(bytes.iter().all(|b| *b == 0));
    assert_eq!(log.flush().unwrap(), 1);
    assert_eq!(log.flush().unwrap(), 0);
    assert_eq!(log.verified(), 1);
    segment(list(&mut log, None), FIRST, 100);
    data(get(&mut log, FIRST, 0, 100), &frame(0));
    let bytes = contents(&fs, FIRST, SEGMENT_BYTES as usize);
    assert_eq!(&bytes[..100], &frame(0));
    assert!(bytes[100..].iter().all(|b| *b == 0));
    assert_eq!(contents(&fs, "L0000001.UBX", 9).as_slice(), b"unchanged");
    assert_eq!(contents(&fs, "20240229t000001z.ubx", 9).as_slice(), b"untouched");
}

#[test]
fn reboot_resumes_partial_and_rotation_waits_for_a_later_resolved_utc() {
    let image = Image::new();
    {
        let fs = image.mount();
        let mut log = Segments::open(&fs).unwrap();
        for i in 0..1019 {
            assert!(log.append(&payload(i)).unwrap());
        }
        log.flush().unwrap();
        assert_eq!(log.active(), Some((name(FIRST), 101_900)));
        // The host has not been promised this RAM-only frame.
        assert!(log.append(&payload(1019)).unwrap());
    }
    {
        let fs = image.mount();
        let mut log = Segments::open(&fs).unwrap();
        assert_eq!(log.active(), Some((name(FIRST), 101_900)));
        assert_eq!(log.verified(), 0);
        data(get(&mut log, FIRST, 101_800, 100), &frame(1018));
        // A segment already has its name. Even a fix without UTC is still a record.
        let mut no_utc = payload(1019);
        no_utc[11] = 0;
        assert!(log.append(&no_utc).unwrap());
        for i in 1020..1024 {
            assert!(log.append(&payload(i)).unwrap());
        }
        assert!(!log.append(&no_utc).unwrap());
        assert_eq!(log.active(), Some((name(FIRST), SEGMENT_BYTES)));
        assert_eq!(log.verified(), 5); // Rotation flushed the batch even though UTC was missing.
        assert!(!log.append(&payload(0)).unwrap()); // Name collision with the full segment.
        let mut older = payload(0);
        older[7] = 28;
        assert!(!log.append(&older).unwrap());
        data(get(&mut log, FIRST, 102_300, 100), &frame(1023));
        assert!(matches!(list(&mut log, Some(FIRST)), Reply::End));
    }
    {
        let fs = image.mount();
        let mut log = Segments::open(&fs).unwrap();
        assert_eq!(log.active(), Some((name(FIRST), SEGMENT_BYTES)));
        // Cross two rotation boundaries, not just one transition out of a newly mounted file.
        for i in 1024..2050 {
            assert!(log.append(&payload(i)).unwrap());
        }
        assert_eq!(log.flush().unwrap(), 2);
        assert_eq!(log.verified(), 1026);
        segment(list(&mut log, None), FIRST, SEGMENT_BYTES);
        segment(list(&mut log, Some(FIRST)), SECOND, SEGMENT_BYTES);
        segment(list(&mut log, Some(SECOND)), THIRD, 200);
        assert!(matches!(list(&mut log, Some(THIRD)), Reply::End));
    }
    let fs = image.mount();
    let mut log = Segments::open(&fs).unwrap();
    assert_eq!(log.active(), Some((name(THIRD), 200)));
    data(get(&mut log, FIRST, 102_300, 100), &frame(1023));
    data(get(&mut log, SECOND, 0, 100), &frame(1024));
    data(get(&mut log, SECOND, 102_300, 100), &frame(2047));
    data(get(&mut log, THIRD, 0, 100), &frame(2048));
    data(get(&mut log, THIRD, 100, 100), &frame(2049));
}

fn file(fs: &FileSystem<Disk<'_>>, name: &str, bytes: &[u8]) {
    let mut file = fs.root_dir().create_file(name).unwrap();
    file.write_all(bytes).unwrap();
    file.flush().unwrap();
}

#[test]
fn rotated_catalog_walks_both_runs_in_time_order_and_survives_removing_the_pivot() {
    let image = Image::new();
    let fs = image.mount();
    let names: Vec<_> = (0..30).map(|s| name(&format!("20240229T0000{s:02}Z.UBX"))).collect();
    for i in (19..30).chain(0..19) {
        file(&fs, names[i].as_str(), &[0; 30][..i]);
    }
    let (mut catalog, newest) = Catalog::open(&fs).unwrap();
    assert_eq!(newest.unwrap().0, names[29]);
    image.read_bytes.set(0);
    let mut after = None;
    for (i, &expected) in names.iter().enumerate() {
        let (found, entry) = catalog.next(after).unwrap().unwrap();
        assert_eq!((found, entry.len()), (expected, i as u64));
        assert_eq!(catalog.find(expected).unwrap().unwrap().len(), i as u64);
        after = Some(found);
    }
    assert!(catalog.next(after).unwrap().is_none());
    // Two independent walks, each bounded by two passes over three FAT slots per name.
    assert!(image.read_bytes.get() <= 4 * (3 * names.len() + 1) * 32);

    fs.root_dir().remove(names[19].as_str()).unwrap();
    catalog.reset_cursors();
    assert_eq!(catalog.next(Some(names[18])).unwrap().unwrap().0, names[20]);
    assert!(catalog.find(names[19]).unwrap().is_none());
    assert_eq!(catalog.find(names[20]).unwrap().unwrap().len(), 20);
    assert_eq!(catalog.next(None).unwrap().unwrap().0, names[0]);
    assert_eq!(catalog.find(names[1]).unwrap().unwrap().len(), 1);
}

#[test]
fn multiple_descents_are_not_a_rotation_even_when_the_last_name_precedes_the_first() {
    let image = Image::new();
    let fs = image.mount();
    let fourth = "20240229T001014Z.UBX";
    for segment in [THIRD, SECOND, fourth, FIRST] {
        file(&fs, segment, &[]);
    }
    let (mut catalog, _) = Catalog::open(&fs).unwrap();
    let mut after = None;
    for segment in [FIRST, SECOND, THIRD, fourth] {
        let (found, _) = catalog.next(after).unwrap().unwrap();
        assert_eq!(found, name(segment));
        after = Some(found);
    }
}

#[test]
fn capacity_includes_old_files_and_the_whole_new_segment_before_its_first_commit() {
    let image = Image::with_size(8 * 1024 * 1024);
    {
        let fs = image.mount();
        file(&fs, "OTHER.BIN", &[0x5a; 513]);
    }
    let fs = image.mount();
    let initial = Capacity::from(fs.stats().unwrap()).packet();
    let used = |packet: &[u8; 9]| u32::from_le_bytes(packet[1..5].try_into().unwrap());
    let total = u32::from_le_bytes(initial[5..9].try_into().unwrap());
    assert_eq!(used(&initial), 2);
    // 16,384 sectors less the boot sector, two 32-sector FATs, the 32-sector
    // root directory and one sector too small for a complete 1 KiB cluster.
    assert_eq!(fs.fat_type(), fatfs::FatType::Fat16);
    assert_eq!(total, 16_286);

    let mut log = Segments::open(&fs).unwrap();
    assert!(log.append(&payload(0)).unwrap());
    assert_eq!(log.verified(), 0);
    image.read_bytes.set(0);
    let allocated = log.take_capacity().unwrap().packet();
    assert_eq!(used(&allocated), 202);
    assert_eq!(&allocated[5..], &initial[5..]);
    assert!(log.take_capacity().is_none());
    assert_eq!(image.read_bytes.get(), 0);

    assert_eq!(log.flush().unwrap(), 1);
    assert!(log.take_capacity().is_none()); // Writing inside the allocation used no new space.
}

#[test]
fn deleting_closed_segments_reclaims_their_allocation_and_evicts_download_cursors() {
    const FOURTH: &str = "20240229T001014Z.UBX";
    let image = Image::with_size(8 * 1024 * 1024);
    let free_after;
    {
        let fs = image.mount();
        let mut bytes = vec![0; SEGMENT_BYTES as usize];
        file(&fs, FIRST, &bytes);
        bytes[..FRAME_LEN].copy_from_slice(&frame(1024));
        file(&fs, SECOND, &bytes);
        for (slot, index) in bytes.chunks_exact_mut(FRAME_LEN).zip(2048..) {
            slot.copy_from_slice(&frame(index));
        }
        file(&fs, THIRD, &bytes);
        let stats = fs.stats().unwrap();
        let initial_free = stats.free_clusters();
        let clusters = SEGMENT_BYTES / stats.cluster_size();
        let mut log = Segments::open(&fs).unwrap();
        assert_eq!(revision(&mut log), 0);
        segment(list(&mut log, None), FIRST, 0);
        segment(list(&mut log, Some(FIRST)), SECOND, 100);
        data(get(&mut log, SECOND, 0, 100), &frame(1024));
        // The destructive precondition is the prefix on the card, not the cached READ size.
        {
            let mut changed = fs.root_dir().open_file(SECOND).unwrap();
            changed.seek(SeekFrom::Start(100)).unwrap();
            changed.write_all(&frame(1025)).unwrap();
            changed.flush().unwrap();
        }
        assert!(matches!(delete(&mut log, SECOND, 100), Reply::Error(Fault::Changed)));
        assert_eq!(revision(&mut log), 0);
        segment(list(&mut log, Some(FIRST)), SECOND, 200);
        data(get(&mut log, SECOND, 100, 100), &frame(1025));
        assert!(matches!(delete(&mut log, SECOND, 200), Reply::Deleted(n) if n == name(SECOND)));
        assert_eq!(revision(&mut log), 1);
        let stats = fs.stats().unwrap();
        assert_eq!(stats.free_clusters(), initial_free + clusters);
        assert_eq!(log.take_capacity().unwrap().packet(), Capacity::from(stats).packet());
        assert!(log.take_capacity().is_none());
        assert!(matches!(get(&mut log, SECOND, 0, 1), Reply::Error(Fault::NotFound)));
        assert!(matches!(delete(&mut log, SECOND, 200), Reply::Error(Fault::NotFound)));
        segment(list(&mut log, Some(FIRST)), THIRD, SEGMENT_BYTES);

        // Rotation can reuse SECOND's directory slots, before THIRD in physical order.
        assert!(log.append(&payload(3072)).unwrap());
        assert!(log.take_capacity().is_some());
        segment(list(&mut log, None), FIRST, 0);
        segment(list(&mut log, Some(FIRST)), THIRD, SEGMENT_BYTES);
        segment(list(&mut log, Some(THIRD)), FOURTH, 0);
        assert_eq!(revision(&mut log), 1);

        // A closed file with no committed frames still owns the full preallocation.
        assert!(matches!(delete(&mut log, FIRST, 0), Reply::Deleted(n) if n == name(FIRST)));
        assert_eq!(revision(&mut log), 2);
        segment(list(&mut log, None), THIRD, SEGMENT_BYTES);
        assert_eq!(log.flush().unwrap(), 1);
        let stats = fs.stats().unwrap();
        free_after = initial_free + clusters;
        assert_eq!(stats.free_clusters(), free_after);
        assert_eq!(log.take_capacity().unwrap().packet(), Capacity::from(stats).packet());
    }
    let fs = image.mount();
    assert_eq!(fs.stats().unwrap().free_clusters(), free_after);
    for removed in [FIRST, SECOND] {
        assert!(matches!(fs.root_dir().open_file(removed), Err(fatfs::Error::NotFound)));
    }
    let mut log = Segments::open(&fs).unwrap();
    segment(list(&mut log, None), THIRD, SEGMENT_BYTES);
    segment(list(&mut log, Some(THIRD)), FOURTH, 100);
    assert!(matches!(list(&mut log, Some(FOURTH)), Reply::End));
    data(get(&mut log, THIRD, 0, 100), &frame(2048));
    data(get(&mut log, FOURTH, 0, 100), &frame(3072));
}

#[test]
fn active_stale_foreign_and_missing_targets_do_not_interrupt_recording() {
    let image = Image::new();
    let fs = image.mount();
    let root = fs.root_dir();
    let foreign = "20240228t235958z.ubx";
    let directory = "20240228T235959Z.UBX";
    let malformed = "20240228T235957Z.UBX";
    file(&fs, foreign, b"keep");
    root.create_dir(directory).unwrap();
    let mut bytes: Vec<_> = (0..1023).flat_map(frame).collect();
    bytes.resize(SEGMENT_BYTES as usize, 0);
    file(&fs, FIRST, &bytes);
    bytes.fill(0);
    bytes[102_300..].copy_from_slice(&frame(1023));
    file(&fs, malformed, &bytes);
    let mut log = Segments::open(&fs).unwrap();
    // A valid final frame is enough for LIST's fast path, not for deletion.
    segment(list(&mut log, None), malformed, SEGMENT_BYTES);
    segment(list(&mut log, Some(malformed)), FIRST, 102_300);
    assert!(log.append(&payload(1023)).unwrap());
    assert_eq!(log.flush().unwrap(), 1);
    assert!(matches!(delete(&mut log, FIRST, SEGMENT_BYTES), Reply::Error(Fault::Active)));

    // The old selection no longer describes FIRST after its final frame and rotation.
    assert!(log.append(&payload(1024)).unwrap());
    assert!(log.take_capacity().is_some());
    for (file, size, expected) in [
        (FIRST, 102_300, Fault::Changed),
        (SECOND, 0, Fault::Active),
        (malformed, SEGMENT_BYTES, Fault::Invalid),
        ("20240228T235958Z.UBX", 0, Fault::NotFound),
        (directory, 0, Fault::NotFound),
        ("20240227T000000Z.UBX", 0, Fault::NotFound),
        (THIRD, 0, Fault::NotFound),
    ] {
        assert!(matches!(delete(&mut log, file, size), Reply::Error(fault) if fault == expected));
    }
    assert_eq!(revision(&mut log), 0);
    assert!(log.take_capacity().is_none());
    data(get(&mut log, FIRST, 102_300, 100), &frame(1023));
    assert_eq!(contents(&fs, foreign, 4).as_slice(), b"keep");
    assert_eq!(contents(&fs, malformed, SEGMENT_BYTES as usize), bytes);
    assert!(root.open_dir(directory).is_ok());
    assert_eq!(log.flush().unwrap(), 1);
    data(get(&mut log, SECOND, 0, 100), &frame(1024));
}

#[test]
fn wire_delete_accepts_only_the_canonical_name_not_the_cards_short_alias() {
    let image = Image::new();
    let fs = image.mount();
    let empty = vec![0; SEGMENT_BYTES as usize];
    file(&fs, FIRST, &empty);
    file(&fs, SECOND, &empty);
    let root = fs.root_dir();
    let first = root.iter().next().unwrap().unwrap();
    let alias = core::str::from_utf8(first.short_file_name_as_bytes()).unwrap();
    assert!(root.open_file(alias).is_ok());

    let mut log = Segments::open(&fs).unwrap();
    let mut decoder = crate::transfer::Decoder::default();
    let mut request = |line: &str| {
        let reply = match decoder.log_fragment(line.as_bytes()).unwrap() {
            Ok(request) => log.serve(request).unwrap(),
            Err(fault) => Reply::Error(fault),
        };
        let mut header = String::new();
        reply.write_header(&mut header).unwrap();
        assert!(reply.data().is_empty());
        header
    };
    assert_eq!(request("CATALOG\n"), "CATALOG 0\n");
    assert_eq!(request(&format!("DELETE {alias} 0\n")), "ERR INVALID\n");
    assert_eq!(request(&format!("DELETE {FIRST} 0\n")), format!("DELETED {FIRST}\n"));
    assert_eq!(request("CATALOG\n"), "CATALOG 1\n");
}

#[test]
fn a_failed_delete_flush_never_acknowledges_or_publishes_free_space() {
    let image = Image::new();
    let fs = image.mount();
    let bytes = vec![0; SEGMENT_BYTES as usize];
    file(&fs, FIRST, &bytes);
    file(&fs, SECOND, &bytes);
    let mut log = Segments::open(&fs).unwrap();
    data(get(&mut log, FIRST, 0, 0), &[]);
    image.fault.set(MediaFault::Flush);
    assert!(log.serve(Request::Delete { name: name(FIRST), committed: 0 }).is_err());
    image.fault.set(MediaFault::None);
    assert!(log.take_capacity().is_none());
    assert!(log.append(&payload(1024)).is_err());
}

#[test]
fn unaligned_closed_and_active_reads_remain_exact_during_appends() {
    let image = Image::new();
    let fs = image.mount();
    let first: Vec<_> = (0..1024).flat_map(frame).collect();
    // Insert in nonchronological FAT directory order. The older partial file is also valid
    // input after another host has copied a subset of its archive onto this card.
    let mut partial = vec![0; SEGMENT_BYTES as usize];
    partial[..FRAME_LEN].copy_from_slice(&frame(1024));
    file(&fs, SECOND, &partial);
    file(&fs, FIRST, &first);
    file(&fs, THIRD, &partial);
    let mut log = Segments::open(&fs).unwrap();
    image.read_bytes.set(0);
    segment(list(&mut log, None), FIRST, SEGMENT_BYTES);
    assert!(image.read_bytes.get() < SEGMENT_BYTES as usize);
    segment(list(&mut log, Some(FIRST)), SECOND, 100);
    segment(list(&mut log, Some("20240229T000325Z.UBX")), THIRD, 100);

    // Only the first READ of a historical file pays for validating its payload.
    data(get(&mut log, FIRST, 0, 1), &first[..1]);
    image.read_bytes.set(0);
    for offset in [0, 511, 1023, 2048, 1, 102_400 - 1024] {
        data(get(&mut log, FIRST, offset, 1024), &first[offset as usize..offset as usize + 1024]);
        assert!(log.append(&payload(100 + offset % 1000)).unwrap());
        data(get(&mut log, THIRD, 17, 62), &frame(1024)[17..79]);
        log.flush().unwrap();
    }
    assert!(image.read_bytes.get() < SEGMENT_BYTES as usize);
    data(get(&mut log, SECOND, 96, 4), &frame(1024)[96..]);
    data(get(&mut log, SECOND, 100, 0), &[]);
    data(get(&mut log, SECOND, 30, 0), &[]);
    for (offset, len) in [(98, 3), (100, 1), (101, 0), (u32::MAX, 100), (0, 1025)] {
        assert!(matches!(get(&mut log, SECOND, offset, len), Reply::Error(Fault::Range)));
    }
    assert!(matches!(get(&mut log, "20240229T000808Z.UBX", 0, 0), Reply::Error(Fault::NotFound)));
    data(get(&mut log, FIRST, 7, 24), &first[7..31]);
    assert_eq!(log.active(), Some((name(THIRD), 700)));
}

#[test]
fn torn_allocation_corrupt_frame_or_hole_is_never_reused_on_restart() {
    for defect in ["short", "checksum", "torn", "gap"] {
        let image = Image::new();
        let mut bytes = vec![0; SEGMENT_BYTES as usize];
        bytes[..100].copy_from_slice(&frame(0));
        match defect {
            "short" => bytes.truncate(512),
            "checksum" => bytes[98] ^= 1,
            "torn" => bytes[100..107].copy_from_slice(&frame(1)[..7]),
            "gap" => bytes[300..400].copy_from_slice(&frame(3)),
            _ => unreachable!(),
        }
        {
            let fs = image.mount();
            file(&fs, FIRST, &bytes);
        }
        let fs = image.mount();
        assert!(Segments::open(&fs).is_err(), "{defect}");
        assert_eq!(contents(&fs, FIRST, bytes.len()), bytes);
    }
}

#[test]
fn latest_is_recovered_at_mount_and_older_files_are_verified_before_read() {
    let image = Image::new();
    let fs = image.mount();
    let mut old: Vec<_> = (0..1024).flat_map(frame).collect();
    old[400..500].fill(0); // Valid final slot, but a corrupted interior.
    file(&fs, FIRST, &old);
    file(&fs, SECOND, &vec![0; SEGMENT_BYTES as usize]);
    let mut log = Segments::open(&fs).unwrap();
    segment(list(&mut log, None), FIRST, SEGMENT_BYTES);
    assert!(log.serve(Request::Read { name: name(FIRST), offset: 0, len: 100 }).is_err());
    assert!(log.append(&payload(0)).is_err());
}

#[test]
fn short_io_and_checksum_valid_wrong_readback_never_advance_the_commit() {
    for fault in [MediaFault::ReadZero, MediaFault::WriteZero, MediaFault::SubstituteFrame] {
        let image = Image::new();
        let fs = image.mount();
        let mut log = Segments::open(&fs).unwrap();
        assert!(log.append(&payload(0)).unwrap());
        assert_eq!(log.flush().unwrap(), 1);
        assert!(log.append(&payload(1)).unwrap());
        image.fault.set(fault);
        assert!(log.flush().is_err());
        assert_eq!(log.active(), Some((name(FIRST), 100)));
        assert_eq!(log.verified(), 1);
        image.fault.set(MediaFault::None);
        assert!(log.flush().is_err());
        assert!(log.append(&payload(2)).is_err());
        assert!(log.serve(Request::List { after: None }).is_err());
    }
}

#[test]
fn incomplete_zero_fill_is_never_opened_for_append() {
    let image = Image::new();
    {
        let fs = image.mount();
        let mut log = Segments::open(&fs).unwrap();
        image.fault.set(MediaFault::DirtyAllocation);
        assert!(log.append(&payload(0)).is_err());
        assert_eq!(log.active(), None);
        assert_eq!(log.pending(), 0);
    }
    let fs = image.mount();
    assert!(Segments::open(&fs).is_err());
    assert_eq!(contents(&fs, FIRST, SEGMENT_BYTES as usize)[256], 0xa5);
}
