package dev.miao.locus

import java.nio.ByteBuffer

// Near each other on the Hilbert curve, normalized S2 IDs have small deltas.
// All arithmetic on IDs is modulo 2^64, including across the sign bit.
internal fun packCells(ids: LongArray, offset: Int = 0, limit: Int = ids.size): ByteArray {
    val count = minOf(ids.size - offset, limit)
    if (count <= 0) return byteArrayOf()
    val end = offset + count
    // The first ID is stored whole, so any common low bits cancel in every delta,
    // even if they are nonzero. A singleton has no differing bits (64 trailing zeros).
    val first = ids[offset]
    var differing = 0L
    for (i in offset + 1 until end) differing = differing or (first xor ids[i])
    val shift = java.lang.Long.numberOfTrailingZeros(differing).coerceAtMost(63)
    var bytes = 13 // count, shift, first full ID
    for (i in offset + 1 until end) {
        val delta = (ids[i] - ids[i - 1]) ushr shift
        bytes += maxOf(1, (70 - java.lang.Long.numberOfLeadingZeros(delta)) / 7)
    }
    val out = ByteBuffer.allocate(bytes).putInt(count).put(shift.toByte()).putLong(first)
    for (i in offset + 1 until end) {
        var delta = (ids[i] - ids[i - 1]) ushr shift
        while ((delta and -128L) != 0L) {
            out.put((delta.toInt() or 0x80).toByte())
            delta = delta ushr 7
        }
        out.put(delta.toByte())
    }
    return out.array()
}

internal fun unpackCells(bytes: ByteArray): LongArray {
    if (bytes.isEmpty()) return longArrayOf()
    val input = ByteBuffer.wrap(bytes)
    val count = input.int
    val shift = input.get().toInt()
    check(count in 1..bytes.size && shift in 0..63) { "Invalid cached S2 cells" }
    val ids = LongArray(count)
    ids[0] = input.long
    for (i in 1 until count) {
        var delta = 0L
        var bits = 0
        do {
            val digit = input.get().toInt() and 255
            delta = delta or ((digit and 127).toLong() shl bits)
            bits += 7
        } while (digit >= 128)
        ids[i] = ids[i - 1] + (delta shl shift)
    }
    return ids
}

// Short filter checkpoints let a suffix append resume the true stationary anchor,
// even if that anchor originated in a much older chunk. Not an alternative raw log:
// changing either policy version discards these along with the cell caches.
private const val FIX_BYTES = 49

internal fun encodeState(state: TrackFilterState): ByteArray {
    val previous = state.previous
    val anchor = state.anchor
    val mask = (if (previous != null) 1 else 0) or when {
        anchor == null -> 0
        anchor == previous -> 4
        else -> 2
    }
    val out = ByteBuffer.allocate(1 + FIX_BYTES * Integer.bitCount(mask and 3)).put(mask.toByte())
    fun write(f: CoverageFix) {
        val flags = (if (f.gnssFixOK) 1 else 0) or (if (f.invalidLlh) 2 else 0)
        out.putLong(f.tow).putLong(f.utcMs ?: Long.MIN_VALUE).putInt(f.latE7).putInt(f.lonE7)
            .putInt(f.fixType).put(flags.toByte()).putLong(f.hAccMm).putInt(f.groundSpeedMmS).putLong(f.sAccMmS)
    }
    if (previous != null) write(previous)
    if ((mask and 2) != 0) write(checkNotNull(anchor))
    return out.array()
}

internal fun decodeState(bytes: ByteArray): TrackFilterState {
    val input = ByteBuffer.wrap(bytes)
    val mask = input.get().toInt()
    fun read(): CoverageFix {
        val tow = input.long
        val utc = input.long.takeUnless { it == Long.MIN_VALUE }
        val lat = input.int
        val lon = input.int
        val type = input.int
        val flags = input.get().toInt()
        return CoverageFix(tow, utc, lat, lon, type, (flags and 1) != 0, (flags and 2) != 0,
            input.long, input.int, input.long)
    }
    val previous = if ((mask and 1) != 0) read() else null
    return TrackFilterState(previous, when {
        (mask and 2) != 0 -> read()
        (mask and 4) != 0 -> previous
        else -> null
    })
}
