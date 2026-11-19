mod record;

use core::{fmt, ptr};

use embassy_nrf::nvmc::PAGE_SIZE;
use nrf_mpsl::{Flash, FlashError};
use trouble_host::prelude::*;

use record::{COMMIT, Record, SIZE, latest};

unsafe extern "C" {
    // Absolute symbol for the two erase pages reserved by memory.x, not a byte to load.
    static __locus_bonds: u8;
}

#[derive(Clone, Copy)]
enum Page {
    First,
    Second,
}

impl Page {
    fn other(self) -> Self {
        match self {
            Self::First => Self::Second,
            Self::Second => Self::First,
        }
    }

    fn address(self) -> u32 {
        const { assert!(PAGE_SIZE == 4096 && SIZE <= PAGE_SIZE) };
        ptr::addr_of!(__locus_bonds) as u32 + self as u32 * PAGE_SIZE as u32
    }
}

struct Saved {
    page: Page,
    serial: u32,
    bond: BondInformation,
}

pub(super) struct Bonds {
    flash: Flash<'static>,
    saved: Option<Saved>,
}

pub(super) enum SaveError {
    Flash(FlashError),
    Readback,
    Invalid,
}

impl From<FlashError> for SaveError {
    fn from(error: FlashError) -> Self {
        Self::Flash(error)
    }
}

impl fmt::Display for SaveError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Flash(error) => write!(f, "flash: {error:?}"),
            Self::Readback => f.write_str("readback mismatch"),
            Self::Invalid => f.write_str("invalid bond record"),
        }
    }
}

impl Bonds {
    pub(super) fn open(mut flash: Flash<'static>) -> Self {
        let pages = [Page::First, Page::Second];
        let mut bytes = [[0; SIZE]; 2];
        for (page, out) in pages.into_iter().zip(&mut bytes) {
            // MPSL reads memory-mapped flash and fails only for an out-of-bounds address.
            flash
                .read(page.address(), out)
                .expect("linker reserves both bond pages");
        }
        let saved = latest(&bytes).map(|(index, record)| Saved {
            page: pages[index],
            serial: record.serial,
            bond: BondInformation::new(
                Identity {
                    addr: Address::new(
                        if record.kind == 0 {
                            AddrKind::PUBLIC
                        } else {
                            AddrKind::RANDOM
                        },
                        BdAddr::new(record.address),
                    ),
                    irk: IdentityResolvingKey::from_le_bytes(record.irk),
                },
                LongTermKey::from_le_bytes(record.ltk),
                SecurityLevel::EncryptedAuthenticated,
                true,
            ),
        });
        Self { flash, saved }
    }

    // Restore before advertising, at boot and after disconnect. In particular,
    // a Just Works bond, an interrupted pairing, or a replaced phone must not
    // remain in the host's RAM table or take up the next enrollment slot.
    pub(super) fn restore<C: Controller>(
        &self,
        stack: &Stack<'_, C, DefaultPacketPool>,
    ) -> Result<(), Error> {
        let owner = self.saved.as_ref().map(|saved| &saved.bond);
        while let Some(stale) = stack.with_bond_information(|keys| {
            keys.iter()
                .find(|&key| Some(key) != owner)
                .map(|key| key.identity)
        }) {
            stack.remove_bond_information(stale)?;
        }
        if let Some(owner) = owner
            && !stack.with_bond_information(|keys| keys.contains(owner))
        {
            stack.add_bond_information(owner.clone())?;
        }
        Ok(())
    }

    pub(super) async fn save(&mut self, bond: BondInformation) -> Result<(), SaveError> {
        if !bond.is_bonded || bond.security_level != SecurityLevel::EncryptedAuthenticated {
            return Err(SaveError::Invalid);
        }
        let (page, serial) = match &self.saved {
            Some(saved) if saved.bond == bond => return Ok(()),
            Some(saved) => (
                saved.page.other(),
                saved.serial.checked_add(1).ok_or(SaveError::Invalid)?,
            ),
            None => (Page::First, 1),
        };
        let bytes = Record {
            serial,
            kind: bond.identity.addr.kind.into_inner() & 1,
            address: bond.identity.addr.addr.into_inner(),
            ltk: bond.ltk.to_le_bytes(),
            irk: bond.identity.irk.map_or([0; 16], |irk| irk.to_le_bytes()),
        }
        .encode();
        let address = page.address();
        let mut check = [0; SIZE];
        self.flash.read(address, &mut check)?;
        if check.iter().any(|&byte| byte != 0xff) {
            self.flash
                .erase(address, address + PAGE_SIZE as u32)
                .await?;
        }
        self.flash.write(address, &bytes[..COMMIT]).await?;
        self.flash
            .write(address + COMMIT as u32, &bytes[COMMIT..])
            .await?;
        self.flash.read(address, &mut check)?;
        if check != bytes {
            return Err(SaveError::Readback);
        }
        if let Some(old) = self.saved.replace(Saved { page, serial, bond }) {
            let old = old.page.address();
            self.flash.erase(old, old + PAGE_SIZE as u32).await?;
        }
        Ok(())
    }
}
