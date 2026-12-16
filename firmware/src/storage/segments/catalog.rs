use fatfs::{DirEntry, DirIter, FileSystem, LossyOemCpConverter, ReadWriteSeek, TimeProvider};

use crate::transfer::SegmentName;

type Entries<'a, I, T> = DirIter<'a, I, T, LossyOemCpConverter>;
pub(super) type Entry<'a, I, T> = DirEntry<'a, I, T, LossyOemCpConverter>;
type Found<'a, I, T> = Option<(SegmentName, Entry<'a, I, T>)>;

fn long_name<I: ReadWriteSeek, T>(entry: &Entry<'_, I, T>) -> Option<[u8; 20]> {
    let units: &[u16; 20] = entry.long_file_name_as_ucs2_units()?.try_into().ok()?;
    let mut bytes = [0; 20];
    for (byte, &unit) in bytes.iter_mut().zip(units) {
        *byte = u8::try_from(unit).ok()?;
    }
    Some(bytes)
}

fn name<I: ReadWriteSeek, T>(entry: &Entry<'_, I, T>) -> Option<SegmentName> {
    if !entry.is_file() {
        return None;
    }
    SegmentName::parse(&long_name(entry)?)
}

enum Search {
    After(Option<SegmentName>),
    Exact(SegmentName),
}

impl Search {
    fn below(&self, candidate: SegmentName) -> bool {
        match self {
            Self::After(after) => Some(candidate) <= *after,
            Self::Exact(name) => candidate < *name,
        }
    }
}

enum Order {
    Sorted,
    // Reusing deleted slots at the front puts the newest files before the oldest.
    // The first name separates two increasing runs even if that file is later removed.
    Rotated(SegmentName),
    Unsorted,
}

struct Cursor<'a, I: ReadWriteSeek, T> {
    entries: core::iter::Fuse<Entries<'a, I, T>>,
    previous: Option<SegmentName>,
    wrapped: bool,
}

impl<'a, I: ReadWriteSeek, T: TimeProvider> Cursor<'a, I, T> {
    fn new(fs: &'a FileSystem<I, T>) -> Self {
        Self { entries: fs.root_dir().iter().fuse(), previous: None, wrapped: false }
    }

    fn advance(
        &mut self,
        fs: &'a FileSystem<I, T>,
        order: &Order,
    ) -> Result<Found<'a, I, T>, fatfs::Error<I::Error>> {
        loop {
            let Some(entry) = self.entries.next() else {
                if self.wrapped || !matches!(order, Order::Rotated(_)) {
                    return Ok(None);
                }
                self.entries = fs.root_dir().iter().fuse();
                self.wrapped = true;
                continue;
            };
            let entry = entry?;
            let Some(name) = name(&entry) else { continue };
            if let Order::Rotated(first) = order {
                // Visit the older tail first, then only the newer prefix.
                if !self.wrapped && name >= *first {
                    continue;
                }
                if self.wrapped && name < *first {
                    return Ok(None);
                }
            }
            self.previous = Some(name);
            return Ok(Some((name, entry)));
        }
    }

    fn search(
        &mut self,
        fs: &'a FileSystem<I, T>,
        order: &Order,
        query: Search,
    ) -> Result<Found<'a, I, T>, fatfs::Error<I::Error>> {
        let sorted = !matches!(order, Order::Unsorted);
        if !sorted || self.previous.is_some_and(|last| !query.below(last)) {
            *self = Self::new(fs);
        }
        if self.previous.is_none() && matches!(order, Order::Rotated(first) if query.below(*first)) {
            self.wrapped = true;
        }
        let mut best = None;
        while let Some((name, entry)) = self.advance(fs, order)? {
            if query.below(name) {
                continue;
            }
            if let Search::Exact(wanted) = query {
                if name == wanted {
                    return Ok(Some((name, entry)));
                }
                if sorted {
                    break;
                }
            } else if sorted {
                return Ok(Some((name, entry)));
            } else if best.as_ref().is_none_or(|(old, _)| name < *old) {
                best = Some((name, entry));
            }
        }
        Ok(best)
    }
}

// Sequential listing and downloading each walk an append-only root once, or a rotated
// root at most twice. Arbitrary FAT slot order still requires a full search per request.
pub(super) struct Catalog<'a, I: ReadWriteSeek, T> {
    fs: &'a FileSystem<I, T>,
    order: Order,
    list: Cursor<'a, I, T>,
    read: Cursor<'a, I, T>,
}

impl<'a, I: ReadWriteSeek, T: TimeProvider> Catalog<'a, I, T> {
    // A newly created file can reuse a deleted FAT slot. Reestablish directory order on
    // creation as well as on mount.
    pub(super) fn open(fs: &'a FileSystem<I, T>) -> Result<(Self, Found<'a, I, T>), fatfs::Error<I::Error>> {
        let mut first = None;
        let mut last = None;
        let mut descents = 0u8;
        let mut latest = None;
        for entry in fs.root_dir().iter() {
            let entry = entry?;
            let Some(name) = name(&entry) else { continue };
            first.get_or_insert(name);
            if last >= Some(name) {
                descents = descents.saturating_add(1);
            }
            last = Some(name);
            if latest.as_ref().is_none_or(|(old, _)| name > *old) {
                latest = Some((name, entry));
            }
        }
        let order = match (descents, first, last) {
            (0, ..) => Order::Sorted,
            (1, Some(first), Some(last)) if last < first => Order::Rotated(first),
            _ => Order::Unsorted,
        };
        Ok((Self { fs, order, list: Cursor::new(fs), read: Cursor::new(fs) }, latest))
    }

    pub(super) fn next(&mut self, after: Option<SegmentName>) -> Result<Found<'a, I, T>, fatfs::Error<I::Error>> {
        self.list.search(self.fs, &self.order, Search::After(after))
    }

    pub(super) fn find(&mut self, name: SegmentName) -> Result<Option<Entry<'a, I, T>>, fatfs::Error<I::Error>> {
        Ok(self.read.search(self.fs, &self.order, Search::Exact(name))?.map(|(_, entry)| entry))
    }

    pub(super) fn deletion_target(
        &self,
        name: SegmentName,
    ) -> Result<Option<Entry<'a, I, T>>, fatfs::Error<I::Error>> {
        // fatfs removes the first case-insensitive path match, not an entry handle. Walk
        // from the root, refusing even a foreign name or directory shadowing a valid file.
        // A 20-byte UTC name cannot match an 8.3 alias.
        let wanted = name.as_str().as_bytes();
        for entry in self.fs.root_dir().iter() {
            let entry = entry?;
            let Some(lfn) = long_name(&entry) else { continue };
            if lfn.eq_ignore_ascii_case(wanted) {
                return Ok((lfn.as_slice() == wanted && entry.is_file()).then_some(entry));
            }
        }
        Ok(None)
    }

    pub(super) fn reset_cursors(&mut self) {
        // Removing an entry preserves any known ordering but invalidates both iterators.
        self.list = Cursor::new(self.fs);
        self.read = Cursor::new(self.fs);
    }
}
