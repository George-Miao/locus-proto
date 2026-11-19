package dev.miao.locus

import java.io.IOException

private fun ByteArray.u8(at: Int) = this[at].toInt() and 0xff
private fun ByteArray.u16(at: Int) = u8(at) or (u8(at + 1) shl 8)
private fun ByteArray.i32(at: Int) = u16(at) or (u16(at + 2) shl 16)
private fun ByteArray.u32(at: Int) = i32(at).toLong() and 0xffff_ffffL

internal data class GaugeStatus(val percent: Int, val millivolts: Int, val rateRaw: Int)
internal data class GnssStatus(
    val fixType: Int, val positionValid: Boolean, val satellites: Int, val horizontalAccuracyMm: Long,
)

internal data class BoardPosition(val latitudeE7: Int, val longitudeE7: Int, val altitudeMslMm: Int?, val ageDs: Int) {
    companion object {
        const val SIZE = 16
        const val STALE_DS = 30

        fun decode(bytes: ByteArray, offset: Int = 0): BoardPosition? {
            if (offset < 0 || bytes.size - offset != SIZE) throw IOException("Invalid position record size.")
            if (bytes.u8(offset) != 1) throw IOException("Unsupported position record version.")
            val flags = bytes.u8(offset + 1)
            if (flags == 0) return null
            if (flags != 1 && flags != 3) throw IOException("Invalid position flags.")
            val age = bytes.u16(offset + 2)
            if (age >= STALE_DS) return null
            val lat = bytes.i32(offset + 4)
            val lon = bytes.i32(offset + 8)
            if (lat !in -900_000_000..900_000_000 || lon !in -1_800_000_000..1_800_000_000)
                throw IOException("Coordinates are outside the valid range.")
            return BoardPosition(lat, lon, if (flags == 3) bytes.i32(offset + 12) else null, age)
        }
    }
}

internal data class BoardErrors(
    val gnss: Int, val sd: Int, val battery: Int, val ble: Int,
    val recentWarnings: Int, val lastError: Int, val eventCount: Long,
) {
    companion object {
        const val SIZE = 12

        fun decode(bytes: ByteArray): BoardErrors {
            if (bytes.size != SIZE) throw IOException("Invalid error report size.")
            if (bytes.u8(0) != 1) throw IOException("Unsupported error report version.")
            if (bytes.u8(5) > 0x1f || bytes.u8(7) != 0) throw IOException("Invalid error report flags.")
            return BoardErrors(bytes.u8(1), bytes.u8(2), bytes.u8(3), bytes.u8(4), bytes.u8(5), bytes.u8(6), bytes.u32(8))
        }
    }
}

internal data class StorageCapacity(val usedBytes: Long, val totalBytes: Long) {
    companion object {
        const val SIZE = 9
        private const val SECTOR_BYTES = 512L

        fun decode(bytes: ByteArray): StorageCapacity? {
            if (bytes.size != SIZE) throw IOException("Invalid SD capacity record size.")
            if (bytes.u8(0) != 1) throw IOException("Unsupported SD capacity record version.")
            val used = bytes.u32(1)
            val total = bytes.u32(5)
            if (used > total) throw IOException("Used SD space exceeds the reported capacity.")
            return if (total == 0L) null else StorageCapacity(used * SECTOR_BYTES, total * SECTOR_BYTES)
        }
    }
}

// The ordinal is byte 13 in status v1.
internal enum class RecorderState {
    STARTING, UNAVAILABLE, READY, RECORDING, ERROR;

    val hasFilesystem get() = this == READY || this == RECORDING
}

internal data class DeviceStatus(
    val battery: GaugeStatus?, val gnss: GnssStatus?, val pvtAgeDs: Int?, val meanCno: Int?,
    val storage: RecorderState, val committedRecords: Long,
    val position: BoardPosition? = null,
    val errors: BoardErrors? = null,
    val capacity: StorageCapacity? = null,
) {
    companion object {
        const val SIZE = 20

        fun decode(bytes: ByteArray, position: BoardPosition? = null, errors: BoardErrors? = null,
            capacity: StorageCapacity? = null): DeviceStatus {
            if (bytes.size != SIZE) throw IOException("Invalid device status size.")
            if (bytes.u8(0) != 1) throw IOException("Unsupported device status version.")

            val battery = when (val percent = bytes.u8(1)) {
                255 -> null
                in 0..100 -> GaugeStatus(percent, bytes.u16(2), bytes.u16(4).toShort().toInt())
                else -> throw IOException("Invalid battery level.")
            }
            val fix = bytes.u8(6)
            val type = fix and 0x7f
            val valid = fix and 0x80 != 0
            val gnss = when {
                fix == 255 -> null
                type !in 0..5 || (valid && type !in 1..4) -> throw IOException("Invalid GNSS fix type.")
                else -> GnssStatus(type, valid, bytes.u8(7), bytes.u32(8))
            }
            val storage = RecorderState.entries.getOrNull(bytes.u8(13)) ?: throw IOException("Invalid recorder state.")
            val age = bytes.u16(18).takeUnless { it == 65535 }
            if (position != null && (gnss?.positionValid != true || age != position.ageDs ||
                    (position.altitudeMslMm != null && gnss.fixType !in 3..4)))
                throw IOException("The position does not match the reported fix.")
            return DeviceStatus(battery, gnss, age, bytes.u8(12).takeUnless { it == 255 }, storage, bytes.u32(14),
                position, errors, if (storage.hasFilesystem) capacity else null)
        }
    }
}
