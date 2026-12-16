package dev.miao.locus

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class CoverageEncodingTest {
    @Test fun identicalZeroPatternsRoundTripWithNoDifferingBits() {
        val ids = longArrayOf(0L, 0L)
        assertArrayEquals(ids, unpackCells(packCells(ids)))
    }

    @Test fun sharedLowBitsCompressDeltasAcrossTheSignBit() {
        // These leaf IDs all end in 0000001. Gaps 128 and 384 reduce to 1 and 3.
        val ids = longArrayOf(Long.MAX_VALUE - 126, Long.MIN_VALUE + 1, Long.MIN_VALUE + 385)
        val singleton = packCells(ids, limit = 1)
        assertArrayEquals(longArrayOf(ids[0]), unpackCells(singleton))

        val packed = packCells(ids)
        assertEquals(singleton.size + 2, packed.size)
        assertArrayEquals(ids, unpackCells(packed))
    }
}
