// LCB1 represents ONLY an authenticated, bonded LE Secure Connections key.
// Nothing here is a Rust memory image. A torn erase/write or a damaged bit is
// rejected: each body byte has a complement, and the last word commits it.
const BODY: usize = 44;
pub(super) const COMMIT: usize = BODY * 2;
pub(super) const SIZE: usize = COMMIT + 4;
const MAGIC: &[u8; 4] = b"LCB1";

#[derive(PartialEq, Eq)]
pub(super) struct Record {
    pub serial: u32,
    pub kind: u8,
    pub address: [u8; 6],
    pub ltk: [u8; 16],
    pub irk: [u8; 16],
}

impl Record {
    pub(super) fn encode(&self) -> [u8; SIZE] {
        let mut bytes = [0; SIZE];
        bytes[..4].copy_from_slice(&self.serial.to_le_bytes());
        bytes[4] = self.kind;
        bytes[5..11].copy_from_slice(&self.address);
        bytes[12..28].copy_from_slice(&self.ltk);
        bytes[28..44].copy_from_slice(&self.irk);
        for i in 0..BODY {
            bytes[BODY + i] = !bytes[i];
        }
        bytes[COMMIT..].copy_from_slice(MAGIC);
        bytes
    }

    fn decode(bytes: &[u8; SIZE]) -> Option<Self> {
        if bytes[COMMIT..] != *MAGIC
            || bytes[4] > 1
            || bytes[11] != 0
            || !(0..BODY).all(|i| bytes[i] == !bytes[BODY + i])
        {
            return None;
        }
        Some(Self {
            serial: u32::from_le_bytes(bytes[..4].try_into().ok()?),
            kind: bytes[4],
            address: bytes[5..11].try_into().ok()?,
            ltk: bytes[12..28].try_into().ok()?,
            irk: bytes[28..44].try_into().ok()?,
        })
    }
}

pub(super) fn latest(pages: &[[u8; SIZE]; 2]) -> Option<(usize, Record)> {
    pages
        .iter()
        .enumerate()
        .filter_map(|(page, bytes)| Record::decode(bytes).map(|record| (page, record)))
        .max_by_key(|(_, record)| record.serial)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_a_fully_committed_replacement_displaces_the_previous_bond() {
        let old = Record {
            serial: 4,
            kind: 0,
            address: [1; 6],
            ltk: [19; 16],
            irk: [0; 16],
        };
        let new = Record {
            serial: 5,
            kind: 1,
            address: [8; 6],
            ltk: [77; 16],
            irk: [64; 16],
        };
        let committed = new.encode();
        let mut pages = [old.encode(), [0xff; SIZE]];
        for cut in 0..SIZE {
            pages[1][..cut].copy_from_slice(&committed[..cut]);
            assert!(latest(&pages).is_some_and(|(page, record)| page == 0 && record == old));
        }
        pages[1] = committed;
        assert!(latest(&pages).is_some_and(|(page, record)| page == 1 && record == new));
        // Storage corruption must never change a valid key into a different accepted key.
        pages[1][14] ^= 0x80;
        pages[0].fill(0xff);
        assert!(latest(&pages).is_none());
    }
}
