/* Stock SparkFun S140 v6 layout. Keep the SoftDevice and bootloader. */
MEMORY
{
  FLASH : ORIGIN = 0x00026000, LENGTH = 0x000EB000 - 0x00026000
  BONDS : ORIGIN = 0x000EB000, LENGTH = 0x2000
  RAM : ORIGIN = 0x20006000, LENGTH = 0x20040000 - 0x20006000
}

/* Two nRF52840 erase pages within application flash, never part of the UF2. */
__locus_bonds = ORIGIN(BONDS);
ASSERT(ORIGIN(BONDS) == ORIGIN(FLASH) + LENGTH(FLASH), "overlapping bond storage");
ASSERT(LENGTH(BONDS) == 8192 && ORIGIN(BONDS) + LENGTH(BONDS) == 0xED000,
       "bond pages must end before the stock bootloader reservation");
