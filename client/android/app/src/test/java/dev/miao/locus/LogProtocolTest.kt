package dev.miao.locus

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LogProtocolTest {
    // A stream may split a header or return the LF and binary data in one read.
    private class Link(responses: ByteArray, packetSize: Int = 7) {
        val commands = mutableListOf<String>()
        val protocol = LogProtocol(ByteArray(packetSize), ByteArrayInputStream(responses)::read) { data, size ->
            commands.add(String(data, 0, size, Charsets.US_ASCII))
        }
    }

    private val leap = "20240229T235959Z.UBX"
    private val next = "20240301T000321Z.UBX"

    // Status v1 from a discharging board with a valid 3D fix.
    private val snapshot = byteArrayOf(
        1, 73, 0x32, 0x0f, -5, -1, -125, 9, -30, 4, 0, 0, 38, 3, -121, -42, 0x12, 0, 2, 0,
    )
    private val fix = byteArrayOf(1, 3, 2, 0, 0, 8, -48, -21, 120, -72, -32, -43, -57, -49, -1, -1)
    private val warnings = byteArrayOf(1, 0, 0, 16, 0, 1, 25, 0, 7, 0, 0, 0)
    private val capacity = byteArrayOf(1, 0, 0, 0, 64, 0, 0, 0, -128)

    @Test fun statusAndInventoryUseTheSamePortEvenWhenTheCardIsUnavailable() {
        for (packetSize in listOf(1, 7, 64)) {
            val link = Link("ERR UNAVAILABLE\nSTATUS 57\n".toByteArray() + snapshot + fix + warnings + capacity +
                "CATALOG 0\nEND\n".toByteArray(), packetSize)
            assertThrows(StorageUnavailableException::class.java) { link.protocol.inventory() }
            assertEquals(DeviceStatus(GaugeStatus(73, 3890, -5), GnssStatus(3, true, 9, 1250),
                2, 38, RecorderState.RECORDING, 1234567, BoardPosition(-338688000, -706693000, -12345, 2),
                BoardErrors.decode(warnings), StorageCapacity(549_755_813_888L, 1_099_511_627_776L)),
                link.protocol.status())
            assertEquals(emptyList<Segment>(), link.protocol.inventory())
            assertEquals(listOf("CATALOG\n", "STATUS3\n", "CATALOG\n", "LIST\n"), link.commands)
        }
    }

    @Test fun aCardFailureDiscardsTheSegmentCursorButKeepsTheStatusLink() {
        val link = Link(("ERR INVALID\nSEGMENT $leap 102400\nEND\nERR UNAVAILABLE\nERR INVALID\nERR INVALID\nSTATUS 20\n").toByteArray() +
            snapshot + "SEGMENT $next 0\nEND\n".toByteArray())
        link.protocol.inventory()
        assertThrows(StorageUnavailableException::class.java) { link.protocol.inventory() }
        assertEquals(RecorderState.RECORDING, link.protocol.status()?.storage)
        assertEquals(listOf(Segment(next, 0)), link.protocol.inventory())
        assertEquals(listOf("CATALOG\n", "LIST\n", "LIST $leap\n", "LIST $leap\n", "STATUS3\n", "STATUS2\n", "STATUS\n", "LIST\n", "LIST $next\n"), link.commands)
    }

    @Test fun missingStatusSupportDoesNotStopDownloads() {
        val link = Link("ERR INVALID\nERR INVALID\nERR INVALID\nERR INVALID\nSEGMENT $leap 100\nEND\nDATA 4\nabcd".toByteArray())
        assertEquals(null, link.protocol.status())
        assertEquals(null, link.protocol.status())
        val output = ByteArrayOutputStream()
        val file = link.protocol.inventory().single()
        assertEquals(false, link.protocol.supportsDelete)
        assertThrows(DeleteRejectedException::class.java) { link.protocol.delete(file) }
        link.protocol.copyRange(file, 1, 4, output) {}
        assertArrayEquals("abcd".toByteArray(), output.toByteArray())
        assertEquals(listOf("STATUS3\n", "STATUS2\n", "STATUS\n", "CATALOG\n", "LIST\n", "LIST $leap\n", "READ $leap 1 4\n"), link.commands)
    }

    @Test fun statusDistinguishesMissingSamplesFromZeroAndPreservesUnsignedCounters() {
        val empty = ByteArray(DeviceStatus.SIZE) { -1 }.apply { this[0] = 1; this[13] = 1 }
        assertEquals(DeviceStatus(null, null, null, null, RecorderState.UNAVAILABLE, 0xffff_ffffL),
            DeviceStatus.decode(empty))
        val zero = ByteArray(DeviceStatus.SIZE).apply { this[0] = 1 }
        assertEquals(DeviceStatus(GaugeStatus(0, 0, 0), GnssStatus(0, false, 0, 0), 0, 0,
            RecorderState.STARTING, 0), DeviceStatus.decode(zero))
    }

    @Test fun capacityDistinguishesAnEmptyFilesystemFromMissingCounters() {
        val unavailable = byteArrayOf(1, 0, 0, 0, 0, 0, 0, 0, 0)
        assertEquals(null, StorageCapacity.decode(unavailable))
        val empty = unavailable.copyOf().apply { this[5] = 2 }
        assertEquals(StorageCapacity(0, 1024), StorageCapacity.decode(empty))
        for (invalid in listOf(empty.copyOf(8), empty.copyOf(10), empty.copyOf().apply { this[0] = 2 },
                empty.copyOf().apply { this[1] = 3 }, unavailable.copyOf().apply { this[1] = 1 })) {
            assertThrows(IOException::class.java) { StorageCapacity.decode(invalid) }
        }
    }

    @Test fun anUnavailableFilesystemDropsThePreviousCapacityButKeepsOtherReadings() {
        val previous = checkNotNull(StorageCapacity.decode(capacity))
        for (state in listOf(RecorderState.STARTING, RecorderState.UNAVAILABLE, RecorderState.ERROR)) {
            val report = DeviceStatus.decode(snapshot.copyOf().apply { this[13] = state.ordinal.toByte() }, capacity = previous)
            assertEquals(state, report.storage)
            assertEquals(73, report.battery?.percent)
            assertEquals(null, report.capacity)
        }
    }

    @Test fun partialInvalidAndUnsupportedStatusFramesDoNotBecomeReadings() {
        for (header in listOf("STATUS 19\n", "STATUS 200\n", "DATA 20\n", "ERR IO\n")) {
            assertThrows(IOException::class.java) { Link(header.toByteArray() + snapshot).protocol.status() }
        }
        assertThrows(EOFException::class.java) {
            Link("STATUS 57\n".toByteArray() + snapshot + fix + warnings + capacity.copyOf(8)).protocol.status()
        }
        assertThrows(EOFException::class.java) {
            Link("ERR INVALID\nSTATUS 48\n".toByteArray() + snapshot + fix + warnings.copyOf(11)).protocol.status()
        }
        for ((at, value) in listOf(0 to 2, 1 to 101, 6 to 128, 13 to 5)) {
            val invalid = snapshot.copyOf().apply { this[at] = value.toByte() }
            assertThrows(IOException::class.java) { DeviceStatus.decode(invalid) }
        }
    }

    @Test fun coordinatesAtZeroAndBelowSeaLevelAreNotMissingValues() {
        val seaLevel = ByteArray(16).apply { this[0] = 1; this[1] = 3 }
        assertEquals(BoardPosition(0, 0, 0, 0), BoardPosition.decode(seaLevel))
        seaLevel[1] = 1
        assertEquals(BoardPosition(0, 0, null, 0), BoardPosition.decode(seaLevel))
        seaLevel[1] = 0
        assertEquals(null, BoardPosition.decode(seaLevel))
        assertEquals(null, BoardPosition.decode(fix.copyOf().apply { this[2] = 30 }))
        for (invalid in listOf(fix.copyOf(15), fix.copyOf().apply { this[1] = 2 },
                fix.copyOf().apply { this[7] = 127 }, fix.copyOf().apply { this[11] = 127 })) {
            assertThrows(IOException::class.java) { BoardPosition.decode(invalid) }
        }
    }

    @Test fun rejectingCapacityOnceKeepsPositionAndErrorsOnOlderBoards() {
        val extended = "STATUS 48\n".toByteArray() + snapshot + fix + warnings
        val link = Link("ERR INVALID\n".toByteArray() + extended + extended)
        repeat(2) {
            val status = checkNotNull(link.protocol.status())
            assertEquals(BoardPosition.decode(fix), status.position)
            assertEquals(BoardErrors.decode(warnings), status.errors)
            assertEquals(null, status.capacity)
        }
        assertEquals(listOf("STATUS3\n", "STATUS2\n", "STATUS2\n"), link.commands)
    }

    @Test fun rejectingExtendedStatusOnceStillAllowsRepeatedBasicStatus() {
        val basic = "STATUS 20\n".toByteArray() + snapshot
        val link = Link("ERR INVALID\nERR INVALID\n".toByteArray() + basic + basic)
        repeat(2) {
            val status = checkNotNull(link.protocol.status())
            assertEquals(9, status.gnss?.satellites)
            assertEquals(null, status.position)
            assertEquals(null, status.capacity)
        }
        assertEquals(listOf("STATUS3\n", "STATUS2\n", "STATUS\n", "STATUS\n"), link.commands)
    }

    @Test fun copiesOnlyTheRequestedRangeAcrossPacketAndChunkBoundaries() {
        val first = ByteArray(1024) { it.toByte() } // Includes NUL, CR, LF and high bytes.
        val last = byteArrayOf(0xb5.toByte())
        val link = Link("CATALOG 0\nSEGMENT $leap 1200\nSEGMENT $next 0\nEND\nDATA 1024\n".toByteArray() + first + "DATA 1\n".toByteArray() + last)
        val segments = link.protocol.inventory()
        assertEquals(listOf(Segment(leap, 1200), Segment(next, 0)), segments)
        val output = ByteArrayOutputStream()

        val progress = mutableListOf<Long>()
        link.protocol.copyRange(segments.first(), 123, 1025, output) { progress.add(it) }

        assertEquals(listOf("CATALOG\n", "LIST\n", "LIST $leap\n", "LIST $next\n", "READ $leap 123 1024\n", "READ $leap 1147 1\n"), link.commands)
        assertEquals(listOf(1147L, 1148L), progress)
        assertArrayEquals(first + last, output.toByteArray())
        assertEquals(true, link.protocol.atReplyBoundary)
    }

    @Test fun refusesUnsafeNamesInvalidDatesAndImpossibleSizes() {
        for (header in listOf("FILE 1 100", "SEGMENT ../20240229T235959Z.UBX 100",
            "SEGMENT 20230229T235959Z.UBX 100", "SEGMENT 20240101T240000Z.UBX 100",
            "SEGMENT $leap 100001", "SEGMENT $leap 102500", "SEGMENT $leap -1")) {
            val link = Link("CATALOG 0\n$header\nEND\n".toByteArray())
            assertThrows(header, IOException::class.java) { link.protocol.inventory() }
        }
    }

    @Test fun noReadAtTheListedEndAndNoRequestForAnInvalidOffset() {
        val link = Link(byteArrayOf())
        val file = Segment(leap, 100)
        val output = ByteArrayOutputStream()
        link.protocol.copyRange(file, 100, 0, output) {}
        for ((offset, len) in listOf(-1L to 0L, 101L to 0L, 100L to 1L, 1L to Long.MAX_VALUE, 0L to -1L)) {
            assertThrows(IllegalArgumentException::class.java) { link.protocol.copyRange(file, offset, len, output) {} }
        }
        assertEquals(emptyList<String>(), link.commands)
    }

    @Test fun listsPastTheFormerPageLimitWithoutReadingAnyPayload() {
        val names = (10..44).map { "20240301T0000${it}Z.UBX" }
        val replies = names.joinToString("") { "SEGMENT $it 100\n" } + "END\n"
        val link = Link(("CATALOG 0\n" + replies).toByteArray())
        assertEquals(names.map { Segment(it, 100) }, link.protocol.inventory())
        assertEquals(listOf("CATALOG\n", "LIST\n") + names.map { "LIST $it\n" }, link.commands)
    }

    @Test fun refreshChecksTheGrowingSegmentWithoutRelistingClosedSegments() {
        val start = "SEGMENT $leap 102400\nSEGMENT $next 100\nEND\n"
        val link = Link(("CATALOG 17\n" + start + "CATALOG 17\nSEGMENT $next 200\nEND\n").toByteArray())
        link.protocol.inventory()
        assertEquals(listOf(Segment(leap, 102400), Segment(next, 200)), link.protocol.inventory())
        assertEquals(listOf("CATALOG\n", "LIST\n", "LIST $leap\n", "LIST $next\n", "CATALOG\n", "LIST $leap\n", "LIST $next\n"), link.commands)
    }

    @Test fun refreshFindsANewRecordingAfterAnUnchangedPartialSegment() {
        val tail = "CATALOG 17\nSEGMENT $leap 100\n"
        val link = Link(("${tail}END\n${tail}END\n${tail}SEGMENT $next 0\nEND\n").toByteArray(), 1)
        val first = link.protocol.inventory()
        assertEquals(first, link.protocol.inventory())
        assertEquals(listOf(Segment(leap, 100), Segment(next, 0)), link.protocol.inventory())
        assertEquals(listOf(Segment(leap, 100)), first)
    }

    @Test fun aDeleteOnTheOtherPortInvalidatesTheClosedPrefix() {
        val link = Link(("CATALOG 4294967295\nSEGMENT $leap 102400\nSEGMENT $next 100\nEND\n" +
            "CATALOG 0\nSEGMENT $next 200\nEND\n").toByteArray())
        link.protocol.inventory()
        assertEquals(listOf(Segment(next, 200)), link.protocol.inventory())
        assertEquals(listOf("CATALOG\n", "LIST\n", "LIST $leap\n", "LIST $next\n", "CATALOG\n", "LIST\n", "LIST $next\n"), link.commands)
    }

    @Test fun invalidCatalogDoesNotEnableDeleteOrSendAListRequest() {
        for (reply in listOf("CATALOG 4294967296", "CATALOG -1", "CATALOG 0 extra", "ERR IO")) {
            val link = Link("$reply\n".toByteArray())
            assertThrows(IOException::class.java) { link.protocol.inventory() }
            assertThrows(DeleteRejectedException::class.java) { link.protocol.delete(Segment(leap, 100)) }
            assertEquals(listOf("CATALOG\n"), link.commands)
        }
    }

    @Test fun deleteChecksTheListedSizeAndRequiresTheNamedReceipt() {
        val inventory = "CATALOG 0\nSEGMENT $leap 100\nSEGMENT $next 0\nEND\n"
        val link = Link((inventory + "DELETED $leap\nCATALOG 1\nSEGMENT $next 0\nEND\n").toByteArray(), 1)
        link.protocol.delete(link.protocol.inventory().first())
        assertEquals(listOf(Segment(next, 0)), link.protocol.inventory())
        assertEquals(listOf("CATALOG\n", "LIST\n", "LIST $leap\n", "LIST $next\n", "DELETE $leap 100\n",
            "CATALOG\n", "LIST\n", "LIST $next\n"), link.commands)

        for (reply in listOf("DELETED $next\n", "DELETED $leap", "DELETED $leap extra\n")) {
            val bad = Link((inventory + reply).toByteArray())
            val file = bad.protocol.inventory().first()
            val failure = assertThrows(IOException::class.java) { bad.protocol.delete(file) }
            assertEquals(false, failure is DeleteRejectedException)
            assertEquals(false, bad.protocol.atReplyBoundary)
        }
    }

    @Test fun refusedDeletesLeaveTheConnectionAvailableForAFreshList() {
        for (reason in listOf("ACTIVE", "CHANGED", "NOT_FOUND", "INVALID")) {
            val link = Link(("CATALOG 8\nSEGMENT $leap 100\nEND\nERR $reason\n" +
                "CATALOG 9\nSEGMENT $next 0\nEND\n").toByteArray())
            val file = link.protocol.inventory().single()
            assertThrows(DeleteRejectedException::class.java) { link.protocol.delete(file) }
            assertEquals(listOf(Segment(next, 0)), link.protocol.inventory())
        }
    }

    @Test fun refusesListRepliesThatDoNotAdvanceTheCursor() {
        val link = Link("CATALOG 0\nSEGMENT $leap 100\nSEGMENT $leap 200\n".toByteArray())
        assertThrows(IOException::class.java) { link.protocol.inventory() }
    }

    @Test fun shortReplyIsRejectedBeforeWritingPayload() {
        val link = Link("DATA 2\nab".toByteArray(), 1)
        val output = ByteArrayOutputStream()
        assertThrows(IOException::class.java) { link.protocol.copyRange(Segment(leap, 100), 1, 3, output) {} }
        assertEquals(listOf("READ $leap 1 3\n"), link.commands)
        assertEquals(0, output.size())
    }

    @Test fun missingPayloadBytesAreNotSuccess() {
        val link = Link("DATA 4\nab".toByteArray())
        assertThrows(EOFException::class.java) { link.protocol.copyRange(Segment(leap, 100), 0, 4, ByteArrayOutputStream()) {} }
        assertEquals(false, link.protocol.atReplyBoundary)
        assertThrows(IOException::class.java) { link.protocol.inventory() }
        assertEquals(listOf("READ $leap 0 4\n"), link.commands)
    }

    @Test fun oversizedReplyIsRejectedBeforeWritingPayload() {
        val link = Link("DATA 2\nab".toByteArray())
        val output = ByteArrayOutputStream()
        assertThrows(IOException::class.java) { link.protocol.copyRange(Segment(leap, 100), 0, 1, output) {} }
        assertEquals(0, output.size())
    }
}
