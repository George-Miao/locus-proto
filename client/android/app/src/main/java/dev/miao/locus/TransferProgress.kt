package dev.miao.locus

import kotlin.math.ceil

internal data class TransferProgress(val totalBytes: Long, val transferredBytes: Long = 0, val elapsedMs: Long = 0) {
    val fraction: Float? get() = if (totalBytes == 0L) null else transferredBytes.toFloat() / totalBytes
    val bytesPerSecond: Double? get() = if (elapsedMs > 0 && transferredBytes > 0)
        transferredBytes * 1000.0 / elapsedMs else null
    val remainingSeconds: Long? get() = bytesPerSecond?.let { ceil((totalBytes - transferredBytes) / it).toLong() }
}

// One port worker owns one meter per transfer. Protocol cursors are absolute within each segment.
internal class TransferMeter(private val totalBytes: Long, private val startedAtMs: Long) {
    var transferredBytes = 0L
        private set
    private var lastCursor = 0L

    fun beginRange(offset: Long) { lastCursor = offset }

    fun progressAt(cursor: Long, nowMs: Long): TransferProgress {
        transferredBytes += cursor - lastCursor
        lastCursor = cursor
        return TransferProgress(totalBytes, transferredBytes, nowMs - startedAtMs)
    }
}
