use fatfs::{File, LossyOemCpConverter, Read, ReadWriteSeek, Seek, SeekFrom, TimeProvider, Write};

use super::{Entry, Error, FRAME_LEN};
use crate::{
    transfer::{CHUNK, Fault, Reply, SEGMENT_BYTES, SegmentName},
    ubx::pvt_frame_tow,
};

type Handle<'a, I, T> = File<'a, I, T, LossyOemCpConverter>;
const STRIDE: u32 = FRAME_LEN as u32;

fn checked_file<'a, I: ReadWriteSeek, T>(
    name: SegmentName,
    entry: Entry<'a, I, T>,
) -> Result<Handle<'a, I, T>, Error<I::Error>> {
    if entry.len() != u64::from(SEGMENT_BYTES) {
        return Err(Error::Capacity { name, actual: entry.len() });
    }
    Ok(entry.to_file())
}

fn seek<I: ReadWriteSeek, T>(
    file: &mut Handle<'_, I, T>,
    offset: u32,
) -> Result<(), Error<I::Error>> {
    // fatfs can return success with a smaller offset on a short cluster chain.
    let actual = file.seek(SeekFrom::Start(u64::from(offset)))?;
    if actual != u64::from(offset) {
        return Err(Error::Seek { offset, actual });
    }
    Ok(())
}

pub(super) struct Stored<'a, I: ReadWriteSeek, T> {
    pub(super) name: SegmentName,
    pub(super) committed: u32,
    reader: Handle<'a, I, T>,
}

impl<'a, I: ReadWriteSeek, T: TimeProvider> Stored<'a, I, T> {
    pub(super) fn recover(name: SegmentName, entry: Entry<'a, I, T>) -> Result<Self, Error<I::Error>> {
        Self::scan(name, checked_file(name, entry)?)
    }

    fn scan(name: SegmentName, mut reader: Handle<'a, I, T>) -> Result<Self, Error<I::Error>> {
        let mut committed = 0;
        let mut offset = 0;
        let mut frames = [[0; FRAME_LEN]; 8];
        const { assert!(SEGMENT_BYTES.is_multiple_of(8 * STRIDE)) };
        while offset < SEGMENT_BYTES {
            reader.read_exact(frames.as_flattened_mut())?;
            for frame in &frames {
                if frame.iter().any(|&byte| byte != 0) {
                    if offset != committed {
                        return Err(Error::Tail { name, offset });
                    }
                    if pvt_frame_tow(frame).is_none() {
                        return Err(Error::Frame { name, offset });
                    }
                    committed += STRIDE;
                }
                offset += STRIDE;
            }
        }
        // A zero slot alone does not prove EOF. Only a completely clean tail can be reused.
        seek(&mut reader, 0)?;
        Ok(Self { name, committed, reader })
    }

    // A newer segment can only be created after its predecessor was verified full. Inventory
    // need not reread all recorded payloads: check its physical allocation and final frame. A
    // partial file copied in by another host requires the full scan. READ always does that scan
    // on its first use of a historical file, even if LIST took the fast path.
    pub(super) fn listed(name: SegmentName, entry: Entry<'a, I, T>) -> Result<u32, Error<I::Error>> {
        let mut reader = checked_file(name, entry)?;
        let offset = SEGMENT_BYTES - STRIDE;
        seek(&mut reader, offset)?;
        let mut last = [0; FRAME_LEN];
        reader.read_exact(&mut last)?;
        if pvt_frame_tow(&last).is_some() {
            return Ok(SEGMENT_BYTES);
        }
        if last.iter().any(|&byte| byte != 0) {
            return Err(Error::Frame { name, offset });
        }
        seek(&mut reader, 0)?;
        Ok(Self::scan(name, reader)?.committed)
    }

    pub(super) fn read(&mut self, offset: u32, len: u16) -> Result<Reply, Error<I::Error>> {
        if usize::from(len) > CHUNK || offset.checked_add(u32::from(len)).is_none_or(|end| end > self.committed) {
            return Ok(Reply::Error(Fault::Range));
        }
        let mut bytes = [0; CHUNK];
        if len != 0 {
            seek(&mut self.reader, offset)?;
            self.reader.read_exact(&mut bytes[..usize::from(len)])?;
        }
        Ok(Reply::Data { len, bytes })
    }
}

// Independent read cursors never disturb the write position. All three handles start with the
// final on-disk file size. Readers do not update metadata (mount with update_accessed_date off).
pub(super) struct Active<'a, I: ReadWriteSeek, T> {
    pub(super) stored: Stored<'a, I, T>,
    writer: Handle<'a, I, T>,
    verifier: Handle<'a, I, T>,
}

impl<'a, I: ReadWriteSeek, T: TimeProvider> Active<'a, I, T> {
    pub(super) fn resume(stored: Stored<'a, I, T>) -> Result<Self, Error<I::Error>> {
        let mut writer = stored.reader.clone();
        seek(&mut writer, stored.committed)?;
        let verifier = writer.clone();
        Ok(Self { stored, writer, verifier })
    }

    pub(super) fn commit(&mut self, frames: &[[u8; FRAME_LEN]]) -> Result<(), Error<I::Error>> {
        self.writer.write_all(frames.as_flattened())?;
        // The disk flush must commit and invalidate its sector cache before these reads.
        self.writer.flush()?;
        let name = self.stored.name;
        let mut offset = self.stored.committed;
        let mut actual = [0; FRAME_LEN];
        for expected in frames {
            self.verifier.read_exact(&mut actual)?;
            if pvt_frame_tow(&actual).is_none() {
                return Err(Error::Frame { name, offset });
            }
            if actual != *expected {
                return Err(Error::Readback { name, offset });
            }
            offset += STRIDE;
        }
        self.stored.committed = offset;
        Ok(())
    }
}
