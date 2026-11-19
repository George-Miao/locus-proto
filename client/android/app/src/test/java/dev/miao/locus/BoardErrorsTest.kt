package dev.miao.locus

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BoardErrorsTest {
    @Test fun decodesIndependentFaultsWarningsAndAnUnsignedBootCount() {
        val bytes = byteArrayOf(1, 4, 11, 16, 20, 0x11, 29, 0, 0x78, 0x56, 0x34, -2)
        assertEquals(BoardErrors(4, 11, 16, 20, 0x11, 29, 0xfe345678L), BoardErrors.decode(bytes))
    }

    @Test fun rejectsMalformedReportsInsteadOfReportingACleanBoard() {
        val clean = ByteArray(12).apply { this[0] = 1 }
        for (invalid in listOf(clean.copyOf(11), clean.copyOf(13), clean.copyOf().apply { this[0] = 2 },
                clean.copyOf().apply { this[5] = 32 }, clean.copyOf().apply { this[7] = 1 })) {
            assertThrows(IOException::class.java) { BoardErrors.decode(invalid) }
        }
    }
}
