package dev.miao.locus

import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Locale

internal data class Segment(val name: String, val size: Long) {
    init {
        require(isValidName(name)) { "Invalid UTC segment name." }
        require(size in 0..CAPACITY && size % FRAME_BYTES == 0L) { "Invalid segment size." }
    }

    companion object {
        const val FRAME_BYTES = 100
        const val CAPACITY = 102_400L
        private val format = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z.UBX'", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT)

        fun isValidName(name: String): Boolean {
            if (name.length != 20) return false
            return try {
                LocalDateTime.parse(name, format).year in 1980..2099
            } catch (_: DateTimeParseException) {
                false
            }
        }
    }
}

internal class StorageUnavailableException : IOException("Device storage is not available.")
internal class DeleteRejectedException(message: String) : IOException(message)
private class CommandRefused(val code: String, override val message: String) : IOException(message)

// One caller owns this stream. The packet cursor survives header and payload reads.
internal class LogProtocol(
    private val packet: ByteArray,
    private val read: (ByteArray) -> Int,
    private val write: (ByteArray, Int) -> Unit,
) {
    private var pos = 0
    private var limit = 0
    var atReplyBoundary = true
        private set
    private val header = ByteArray(64)
    private val command = ByteArray(48)
    private val statusBytes = ByteArray(DeviceStatus.SIZE)
    private val positionBytes = ByteArray(BoardPosition.SIZE)
    private val errorBytes = ByteArray(BoardErrors.SIZE)
    private val capacityBytes = ByteArray(StorageCapacity.SIZE)
    private enum class StatusFormat(val command: ByteArray, val header: String) {
        BASIC("STATUS".toByteArray(Charsets.US_ASCII), "STATUS 20"),
        EXTENDED("STATUS2".toByteArray(Charsets.US_ASCII), "STATUS 48"),
        WITH_CAPACITY("STATUS3".toByteArray(Charsets.US_ASCII), "STATUS 57"),
    }
    private var statusFormat: StatusFormat? = StatusFormat.WITH_CAPACITY

    // Append-only boards need no further probes. On newer boards either port can delete a closed file.
    private var catalogRevision = UNKNOWN_CATALOG
    val supportsDelete get() = catalogRevision >= 0
    private var listed = emptyList<Segment>()

    fun status(): DeviceStatus? {
        while (true) {
            val format = statusFormat ?: return null
            request(format.command, null)
            val end = try { readHeader() } catch (e: CommandRefused) {
                if (e.code != "INVALID") throw e
                // Formats are ordered oldest first. Probe each only once per link.
                statusFormat = StatusFormat.entries.getOrNull(format.ordinal - 1)
                continue
            }
            if (end != format.header.length || !startsWith(format.header, end)) badReply()
            readBytes(statusBytes)
            if (format == StatusFormat.BASIC) {
                atReplyBoundary = true
                return DeviceStatus.decode(statusBytes)
            }
            readBytes(positionBytes)
            readBytes(errorBytes)
            if (format == StatusFormat.WITH_CAPACITY) readBytes(capacityBytes)
            atReplyBoundary = true
            return DeviceStatus.decode(statusBytes, BoardPosition.decode(positionBytes), BoardErrors.decode(errorBytes),
                if (format == StatusFormat.WITH_CAPACITY) StorageCapacity.decode(capacityBytes) else null)
        }
    }

    private fun readBytes(bytes: ByteArray) {
        var at = 0
        while (at < bytes.size) {
            fill()
            val n = minOf(bytes.size - at, limit - pos)
            packet.copyInto(bytes, at, pos, pos + n)
            pos += n
            at += n
        }
    }

    fun inventory(): List<Segment> {
        checkCatalog()
        val tail = listed.lastOrNull()?.takeIf { it.size < Segment.CAPACITY }
        var keep = if (tail == null) listed.size else listed.size - 1
        var segment = next(listed.getOrNull(keep - 1)?.name)
        if (tail != null) {
            if (segment?.name != tail.name) throw IOException("The segment list changed. Reconnect the board.")
            if (segment == tail) {
                // A new recording can follow a partial segment even if it never grew.
                keep++
                segment = next(tail.name)
            }
        }
        if (segment == null) return listed
        val current = buildList {
            addAll(listed.subList(0, keep))
            while (true) {
                val item = segment ?: break
                add(item)
                segment = next(item.name)
            }
        }
        listed = current
        return current
    }

    private fun checkCatalog() {
        if (catalogRevision == LEGACY_CATALOG) return
        request(CATALOG, null)
        val end = try { readHeader() } catch (e: CommandRefused) {
            if (e.code != "INVALID") throw e
            catalogRevision = LEGACY_CATALOG
            listed = emptyList()
            return
        }
        if (!startsWith("CATALOG ", end)) badReply()
        val revision = number(8, end, 0xffff_ffffL)
        if (revision != catalogRevision) listed = emptyList()
        catalogRevision = revision
        atReplyBoundary = true
    }

    private fun next(after: String?): Segment? {
        request(LIST, after)
        val end = readHeader()
        if (end == 3 && startsWith("END", end)) {
            atReplyBoundary = true
            return null
        }
        // The name has 20 ASCII bytes. Header bytes have already passed the ASCII check.
        if (!startsWith("SEGMENT ", end) || end <= 29 || header[28] != SPACE) badReply()
        val name = String(header, 8, 20, Charsets.US_ASCII)
        if (after != null && name <= after) badReply()
        val size = number(29, end, Segment.CAPACITY)
        return try {
            Segment(name, size).also { atReplyBoundary = true }
        } catch (_: IllegalArgumentException) {
            badReply()
        }
    }

    fun delete(segment: Segment) {
        if (!supportsDelete) throw DeleteRejectedException("Update the board firmware to delete segments.")
        listed = emptyList()
        request(DELETE, segment.name, segment.size)
        val end = try { readHeader() } catch (e: CommandRefused) {
            throw DeleteRejectedException(e.message)
        }
        if (end != 8 + segment.name.length || !startsWith("DELETED ", end) || !startsWith(segment.name, end, 8)) badReply()
        atReplyBoundary = true
    }

    fun copyRange(segment: Segment, offset: Long, length: Long, output: OutputStream, progress: (Long) -> Unit) {
        require(offset in 0..segment.size && length in 0..segment.size - offset) {
            "The byte range is outside the listed segment."
        }
        var cursor = offset
        val stop = offset + length
        while (cursor < stop) {
            val count = minOf(CHUNK, stop - cursor)
            request(READ, segment.name, cursor, count)
            val end = readHeader()
            if (!startsWith("DATA ", end)) badReply()
            if (number(5, end, count) != count) badReply()
            var left = count.toInt()
            while (left > 0) {
                fill()
                val n = minOf(left, limit - pos)
                output.write(packet, pos, n)
                pos += n
                left -= n
            }
            atReplyBoundary = true
            cursor += count
            progress(cursor)
        }
    }

    private fun fill() {
        if (pos < limit) return
        limit = read(packet)
        pos = 0
        if (limit <= 0) throw EOFException("The board response ended early.")
    }

    private fun readHeader(): Int {
        var end = 0
        while (true) {
            fill()
            val byte = packet[pos++]
            if (byte == LF) break
            if (end == header.size || byte.toInt() !in 32..126) badReply()
            header[end++] = byte
        }
        if (startsWith("ERR ", end)) {
            atReplyBoundary = true
            val code = String(header, 4, end - 4, Charsets.US_ASCII)
            if (code == "UNAVAILABLE") {
                listed = emptyList()
                throw StorageUnavailableException()
            }
            val reason = when (code) {
                "INVALID" -> "The device rejected the request."
                "NOT_FOUND" -> "The segment no longer exists."
                "RANGE" -> "The requested range is invalid."
                "ACTIVE" -> "The board is recording this segment."
                "CHANGED" -> "The segment size changed."
                "IO" -> throw IOException("SD card I/O error.")
                else -> throw IOException("The device reported an error: $code.")
            }
            throw CommandRefused(code, reason)
        }
        return end
    }

    private fun startsWith(prefix: String, end: Int, at: Int = 0): Boolean =
        end >= at + prefix.length && prefix.indices.all { header[at + it].toInt() == prefix[it].code }

    private fun number(start: Int, end: Int, max: Long): Long {
        if (start >= end) badReply()
        var value = 0L
        for (i in start until end) {
            val digit = header[i].toInt() - '0'.code
            if (digit !in 0..9) badReply()
            value = value * 10 + digit
            if (value > max) badReply()
        }
        return value
    }

    private fun badReply(): Nothing = throw IOException("Unexpected reply from the board.")

    private fun request(prefix: ByteArray, name: String?, value: Long = -1, length: Long = -1) {
        if (!atReplyBoundary) throw IOException("Incomplete reply. Reconnect the board.")
        prefix.copyInto(command)
        var end = prefix.size
        if (name != null) {
            command[end++] = SPACE
            for (char in name) command[end++] = char.code.toByte()
        }
        if (value >= 0) {
            command[end++] = SPACE
            end = putNumber(end, value)
        }
        if (length >= 0) {
            command[end++] = SPACE
            end = putNumber(end, length)
        }
        command[end++] = LF
        atReplyBoundary = false
        write(command, end)
    }

    // Encode directly in the reusable command buffer, including when value is zero.
    private fun putNumber(start: Int, value: Long): Int {
        var divisor = 1L
        while (value / divisor >= 10) divisor *= 10
        var at = start
        var rest = value
        do {
            command[at++] = ('0'.code + rest / divisor).toByte()
            rest %= divisor
            divisor /= 10
        } while (divisor != 0L)
        return at
    }

    private companion object {
        const val UNKNOWN_CATALOG = -1L
        const val LEGACY_CATALOG = -2L
        val CATALOG = "CATALOG".toByteArray(Charsets.US_ASCII)
        val DELETE = "DELETE".toByteArray(Charsets.US_ASCII)
        const val CHUNK = 1024L
        const val SPACE: Byte = 32
        const val LF: Byte = 10
        val LIST = "LIST".toByteArray(Charsets.US_ASCII)
        val READ = "READ".toByteArray(Charsets.US_ASCII)
    }
}
