package dev.miao.locus

import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavPvtTest {
    private fun firmwareFrame(): ByteArray {
        // firmware/src/ubx.rs nav_payload(), including embedded sync bytes and the wire checksum.
        val hex = "b56201075c00d0a39a14ea070b110c223c0f40e2010080217f" +
            "fd03a3e012543e15b74bf2fdeb1fefffff6cd9ffff41010000" +
            "8e020000c9fdffff7a03000085ffffff1f0400007929edff2d" +
            "000000b45b01007b001460b56224ff3235dcff2efb2e1610f9"
        return hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    @Test fun readsTheF10FrameUsedInTheFirmwareDecoderTests() {
        val bytes = firmwareFrame()
        val frame = NavPvt()
        assertTrue(frame.read(DataInputStream(bytes.inputStream()), 0))
        assertEquals(345_678_800L, frame.tow)
        assertEquals(-335_678_901, frame.lat)
        assertEquals(-1_223_344_556, frame.lon)
        assertEquals(
            CoverageFix(345_678_800L, Instant.parse("2026-11-17T12:34:59.958Z").toEpochMilli(),
                -335_678_901, -1_223_344_556, 3, true, false, 321L, 1055, 45L),
            frame.coverageFix(),
        )
        val chunk = ByteArray(2 * NavPvt.SIZE)
        frame.copyTo(chunk, NavPvt.SIZE)
        assertArrayEquals(bytes, chunk.copyOfRange(NavPvt.SIZE, chunk.size))
    }

    @Test fun signedSubmillisecondTimeRoundsDownAcrossMidnight() {
        val fix = modifiedFix {
            put(14, 0) // hour
            put(15, 0)
            put(16, 0)
            putInt(22, -1) // 1 ns before the encoded second
        }
        assertEquals(Instant.parse("2026-11-16T23:59:59.999Z").toEpochMilli(), fix.utcMs)
    }

    @Test fun unresolvedOrImpossibleUtcDoesNotInvalidateThePosition() {
        for (valid in listOf(3, 5, 6)) assertNull(modifiedFix { put(17, valid.toByte()) }.utcMs)
        assertNull(modifiedFix { put(12, 2); put(13, 30) }.utcMs)
        assertNull(modifiedFix { put(16, 61) }.utcMs)
        assertNull(modifiedFix { putInt(22, 1_000_000_001) }.utcMs)
    }

    @Test fun accuracyIsUnsignedButGroundSpeedIsSigned() {
        val fix = modifiedFix { putInt(46, -2); putInt(66, -10); putInt(74, -1) }
        assertEquals(4_294_967_294L, fix.hAccMm)
        assertEquals(-10, fix.groundSpeedMmS)
        assertEquals(4_294_967_295L, fix.sAccMmS)
    }

    @Test fun aRejectedPositionStillExposesItsTimeAndQualityForReplay() {
        val fix = modifiedFix(positionValid = false) { put(26, 1); put(27, 0); putShort(84, 0x6015) }
        assertEquals(1, fix.fixType)
        assertFalse(fix.gnssFixOK)
        assertTrue(fix.invalidLlh)
        assertFalse(fix.positionValid)
        assertEquals(Instant.parse("2026-11-17T12:34:59.958Z").toEpochMilli(), fix.utcMs)
    }

    private fun modifiedFix(positionValid: Boolean = true, change: ByteBuffer.() -> Unit): CoverageFix {
        val bytes = firmwareFrame()
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).change()
        var a = 0
        var b = 0
        for (i in 2 until 98) {
            a += bytes[i].toInt() and 255
            b += a
        }
        bytes[98] = a.toByte()
        bytes[99] = b.toByte()
        val frame = NavPvt()
        assertEquals(positionValid, frame.read(DataInputStream(bytes.inputStream()), 0))
        return frame.coverageFix()
    }
}
