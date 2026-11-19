package dev.miao.locus

import java.io.DataInputStream
import java.io.IOException
import java.time.DateTimeException
import java.time.LocalDate

// Raw receiver units. utcMs is Unix time, or null when the receiver cannot resolve UTC.
// iTOW still orders nearby epochs in the latter case; it is not a date.
internal data class CoverageFix(
    val tow: Long,
    val utcMs: Long?,
    val latE7: Int,
    val lonE7: Int,
    val fixType: Int,
    val gnssFixOK: Boolean,
    val invalidLlh: Boolean,
    val hAccMm: Long,
    val groundSpeedMmS: Int,
    val sAccMmS: Long,
) {
    val positionValid: Boolean get() = hasPosition(fixType, gnssFixOK, invalidLlh, latE7, lonE7)
}

private fun hasPosition(fixType: Int, gnssFixOK: Boolean, invalidLlh: Boolean, lat: Int, lon: Int) =
    fixType in 2..4 && gnssFixOK && !invalidLlh &&
        lat in -900_000_000..900_000_000 && lon in -1_800_000_000..1_800_000_000

// A firmware log contains only complete 92-byte NAV-PVT payloads with UBX framing.
// A bad frame is not a bad fix: reject the transfer instead of scanning for another sync byte.
internal class NavPvt {
    private val bytes = ByteArray(SIZE)
    val tow: Long get() = u32(6)
    val utcMs: Long? get() = utcMillis()
    val lat: Int get() = i32(34)
    val lon: Int get() = i32(30)

    private val fixType: Int get() = u8(26)
    private val gnssFixOK: Boolean get() = u8(27) and 1 != 0
    private val invalidLlh: Boolean get() = u8(84) and 1 != 0
    private var dateFields = 0
    private var utcDayStart: Long? = null

    fun read(input: DataInputStream, offset: Long): Boolean {
        input.readFully(bytes)
        if (u8(0) != 0xb5 || u8(1) != 0x62 || u8(2) != 1 || u8(3) != 7 || u8(4) != 92 || u8(5) != 0) {
            throw IOException("Invalid NAV-PVT header at byte $offset. No changes saved.")
        }
        var a = 0
        var b = 0
        for (i in 2 until SIZE - 2) {
            a += u8(i)
            b += a
        }
        if ((a and 0xff) != u8(98) || (b and 0xff) != u8(99)) {
            throw IOException("Invalid NAV-PVT checksum at byte $offset. No changes saved.")
        }
        // Dots use position validity only, never time, speed or the explored-area accuracy policy.
        return hasPosition(fixType, gnssFixOK, invalidLlh, lat, lon)
    }

    fun coverageFix() = CoverageFix(
        tow, utcMs, lat, lon, fixType, gnssFixOK, invalidLlh,
        hAccMm = u32(46), groundSpeedMmS = i32(66), sAccMmS = u32(74),
    )

    fun copyTo(destination: ByteArray, offset: Int) {
        bytes.copyInto(destination, destinationOffset = offset)
    }

    private fun utcMillis(): Long? {
        if (u8(17) and 7 != 7) return null // validDate, validTime and fullyResolved
        val hour = u8(14)
        val minute = u8(15)
        val second = u8(16)
        val nano = i32(22)
        if (hour > 23 || minute > 59 || second > 60 || nano !in -1_000_000_000..1_000_000_000) return null

        // A 5 Hz recording need only validate the calendar and convert it once per day.
        val fields = i32(10) // u16 year, u8 month, u8 day
        if (fields != dateFields) {
            dateFields = fields
            val year = fields and 0xffff
            utcDayStart = if (year !in 1980..9999) null else try {
                LocalDate.of(year, u8(12), u8(13)).toEpochDay() * 86_400_000L
            } catch (_: DateTimeException) {
                null
            }
        }
        val start = utcDayStart ?: return null
        // POSIX has no distinct leap second: :60 folds onto the following :00.
        return start + ((hour * 60 + minute) * 60 + second) * 1000L + Math.floorDiv(nano, 1_000_000)
    }

    private fun u8(i: Int) = bytes[i].toInt() and 0xff
    private fun i32(i: Int) = u8(i) or (u8(i + 1) shl 8) or (u8(i + 2) shl 16) or (u8(i + 3) shl 24)
    private fun u32(i: Int) = i32(i).toLong() and 0xffff_ffffL

    companion object {
        const val SIZE = 100
    }
}
