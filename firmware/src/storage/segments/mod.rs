mod catalog;
mod file;

use core::fmt;

use fatfs::{FileSystem, ReadWriteSeek, TimeProvider, Write};
use snafu::Snafu;

use self::{catalog::{Catalog, Entry}, file::{Active, Stored}};
use super::{FRAME_LEN, PAYLOAD_LEN};
use crate::{
    status::Capacity,
    transfer::{Fault, Reply, Request, SEGMENT_BYTES, SegmentName},
    ubx::encode_pvt,
};

#[cfg(test)]
mod tests;

pub(super) const BATCH_RECORDS: u32 = 5;

#[derive(Debug, Snafu)]
#[snafu(module)]
pub(super) enum Error<E: fmt::Debug> {
    // fatfs::Error has no core::error::Error implementation with its std feature off.
    #[snafu(display("FAT: {detail:?}"))]
    Fat { detail: fatfs::Error<E> },

    #[snafu(display("{name}: expected {SEGMENT_BYTES} bytes, found {actual}"))]
    Capacity { name: SegmentName, actual: u64 },

    #[snafu(display("FAT seek stopped at byte {actual}, expected {offset}"))]
    Seek { offset: u32, actual: u64 },

    #[snafu(display("{name}: invalid NAV-PVT frame at byte {offset}"))]
    Frame { name: SegmentName, offset: u32 },

    #[snafu(display("{name}: nonzero data after a gap at byte {offset}"))]
    Tail { name: SegmentName, offset: u32 },

    #[snafu(display("{name}: readback differs at byte {offset}"))]
    Readback { name: SegmentName, offset: u32 },

    #[snafu(display("{name}: preallocated file missing or not empty"))]
    Allocation { name: SegmentName },

    #[snafu(display("segment storage stopped after an error"))]
    Stopped,
}

impl<E: fmt::Debug> From<fatfs::Error<E>> for Error<E> {
    fn from(detail: fatfs::Error<E>) -> Self {
        Self::Fat { detail }
    }
}

pub(super) struct Segments<'a, I: ReadWriteSeek, T> {
    fs: &'a FileSystem<I, T>,
    catalog: Catalog<'a, I, T>,
    revision: u32,
    active: Option<Active<'a, I, T>>,
    closed: Option<Stored<'a, I, T>>,
    batch: [[u8; FRAME_LEN]; BATCH_RECORDS as usize],
    pending: u32,
    verified: u32,
    new_capacity: Option<Capacity>,
    stopped: bool,
}

impl<'a, I: ReadWriteSeek, T: TimeProvider> Segments<'a, I, T> {
    pub(super) fn open(fs: &'a FileSystem<I, T>) -> Result<Self, Error<I::Error>> {
        let (catalog, latest) = Catalog::open(fs)?;
        let active = match latest {
            Some((name, entry)) => Some(Active::resume(Stored::recover(name, entry)?)?),
            None => None,
        };
        Ok(Self {
            fs,
            catalog,
            revision: 0,
            active,
            closed: None,
            batch: [[0; FRAME_LEN]; BATCH_RECORDS as usize],
            pending: 0,
            verified: 0,
            new_capacity: None,
            stopped: false,
        })
    }

    pub(super) fn active(&self) -> Option<(SegmentName, u32)> {
        self.active.as_ref().map(|a| (a.stored.name, a.stored.committed))
    }

    pub(super) fn pending(&self) -> u32 {
        self.pending
    }

    // This mount counts new, verified records, never the recovered on-card prefix.
    pub(super) fn verified(&self) -> u32 {
        self.verified
    }

    pub(super) fn take_capacity(&mut self) -> Option<Capacity> {
        self.new_capacity.take()
    }

    // A failed write, flush, seek, or read can leave a handle at an indeterminate offset. Do
    // not retry on this mount or publish a gap. Recovery starts with a fresh physical scan.
    fn live<R>(&mut self, op: impl FnOnce(&mut Self) -> Result<R, Error<I::Error>>) -> Result<R, Error<I::Error>> {
        if self.stopped {
            return Err(Error::Stopped);
        }
        let result = op(self);
        self.stopped = result.is_err();
        result
    }

    pub(super) fn append(&mut self, payload: &[u8; PAYLOAD_LEN]) -> Result<bool, Error<I::Error>> {
        self.live(|s| {
            let at_end = s.active.as_ref().is_none_or(|a| {
                a.stored.committed + s.pending * FRAME_LEN as u32 == SEGMENT_BYTES
            });
            if s.pending != 0 && (at_end || s.pending == BATCH_RECORDS) {
                s.commit()?;
            }
            if at_end {
                let Some(name) = SegmentName::from_pvt(payload) else {
                    return Ok(false);
                };
                if s.active.as_ref().is_some_and(|a| name <= a.stored.name) || !s.create(name)? {
                    return Ok(false);
                }
            }
            encode_pvt(payload, &mut s.batch[s.pending as usize]);
            s.pending += 1;
            Ok(true)
        })
    }

    fn create(&mut self, name: SegmentName) -> Result<bool, Error<I::Error>> {
        let root = self.fs.root_dir();
        // fatfs create_file is open-or-create. The SD owner is exclusive; a case-insensitive
        // file or directory lookup must prove absence before any zero is written.
        match root.open_file(name.as_str()) {
            Ok(_) | Err(fatfs::Error::InvalidInput) => return Ok(false),
            Err(fatfs::Error::NotFound) => {}
            Err(error) => return Err(error.into()),
        }
        {
            let mut file = root.create_file(name.as_str())?;
            const ZERO: [u8; 512] = [0; 512];
            const { assert!(SEGMENT_BYTES.is_multiple_of(ZERO.len() as u32)) };
            for _ in 0..SEGMENT_BYTES / ZERO.len() as u32 {
                file.write_all(&ZERO)?;
            }
            file.flush()?;
            self.fs.flush()?;
        }
        // Reopen from the flushed directory. A torn allocation (even with a plausible prefix)
        // is never repaired by extending or truncating a possibly acknowledged segment.
        let (catalog, latest) = Catalog::open(self.fs)?;
        let (_, entry) = latest.filter(|(n, _)| *n == name).ok_or(Error::Allocation { name })?;
        let stored = Stored::recover(name, entry)?;
        if stored.committed != 0 {
            return Err(Error::Allocation { name });
        }
        let active = Active::resume(stored)?;
        if let Some(old) = self.active.replace(active) {
            self.closed = Some(old.stored);
        }
        self.catalog = catalog;
        // Only creation allocates data or directory clusters. Later appends overwrite
        // this allocation. The mount already initialized fatfs's free-cluster count.
        self.new_capacity = Some(self.fs.stats()?.into());
        Ok(true)
    }

    pub(super) fn flush(&mut self) -> Result<u32, Error<I::Error>> {
        self.live(Self::commit)
    }

    fn commit(&mut self) -> Result<u32, Error<I::Error>> {
        if self.pending != 0 {
            let active = self.active.as_mut().expect("only a preallocated segment accepts frames");
            active.commit(&self.batch[..self.pending as usize])?;
            self.verified = self.verified.saturating_add(self.pending);
        }
        Ok(core::mem::take(&mut self.pending))
    }

    pub(super) fn serve(&mut self, request: Request) -> Result<Reply, Error<I::Error>> {
        self.live(|s| match request {
            Request::Catalog => Ok(Reply::Catalog(s.revision)),
            Request::List { after } => s.list(after),
            Request::Read { name, offset, len } => s.read(name, offset, len),
            Request::Delete { name, committed } => s.delete(name, committed),
        })
    }

    fn list(&mut self, after: Option<SegmentName>) -> Result<Reply, Error<I::Error>> {
        if self.active().is_none_or(|(latest, _)| Some(latest) <= after) {
            return Ok(Reply::End);
        }
        let Some((name, entry)) = self.catalog.next(after)? else { return Ok(Reply::End) };
        let committed = if let Some((_, committed)) = self.active().filter(|(n, _)| *n == name) {
            committed
        } else if let Some(stored) = self.closed.as_ref().filter(|s| s.name == name) {
            stored.committed
        } else {
            Stored::listed(name, entry)?
        };
        Ok(Reply::Segment { name, committed })
    }

    fn read(&mut self, name: SegmentName, offset: u32, len: u16) -> Result<Reply, Error<I::Error>> {
        let Some(active) = self.active.as_mut() else {
            return Ok(Reply::Error(Fault::NotFound));
        };
        match name.cmp(&active.stored.name) {
            core::cmp::Ordering::Equal => return active.stored.read(offset, len),
            core::cmp::Ordering::Greater => return Ok(Reply::Error(Fault::NotFound)),
            core::cmp::Ordering::Less => {}
        }
        if self.closed.as_ref().is_none_or(|s| s.name != name) {
            let Some(entry) = self.catalog.find(name)? else { return Ok(Reply::Error(Fault::NotFound)) };
            self.closed = Some(Stored::recover(name, entry)?);
        }
        self.closed.as_mut().expect("the verified historical reader is installed").read(offset, len)
    }

    fn delete(&mut self, name: SegmentName, committed: u32) -> Result<Reply, Error<I::Error>> {
        let Some(active) = &self.active else {
            return Ok(Reply::Error(Fault::NotFound));
        };
        match name.cmp(&active.stored.name) {
            core::cmp::Ordering::Equal => return Ok(Reply::Error(Fault::Active)),
            core::cmp::Ordering::Greater => return Ok(Reply::Error(Fault::NotFound)),
            core::cmp::Ordering::Less => {}
        }
        let Some(entry) = self.catalog.deletion_target(name)? else {
            return Ok(Reply::Error(Fault::NotFound));
        };
        // Drop the cached handle before checking the entry that fatfs will unlink. LIST's
        // last-frame shortcut and a previous READ's cached length are not delete authority.
        self.closed = None;
        let actual = match Stored::recover(name, entry) {
            Ok(stored) => stored.committed,
            Err(Error::Capacity { .. } | Error::Frame { .. } | Error::Tail { .. }) => {
                return Ok(Reply::Error(Fault::Invalid));
            }
            Err(error) => return Err(error),
        };
        if actual != committed {
            return Ok(Reply::Error(Fault::Changed));
        }

        self.fs.root_dir().remove(name.as_str())?;
        self.catalog.reset_cursors();
        self.fs.flush()?;
        self.new_capacity = Some(self.fs.stats()?.into());
        self.revision = self.revision.wrapping_add(1);
        Ok(Reply::Deleted(name))
    }
}
