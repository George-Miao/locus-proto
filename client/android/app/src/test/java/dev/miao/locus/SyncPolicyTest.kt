package dev.miao.locus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncPolicyTest {
    private val first = "20251231T235959Z.UBX"
    private val second = "20260101T000000Z.UBX"
    private val third = "20260101T000324Z.UBX"
    private val fourth = "20260101T000649Z.UBX"
    private val fifth = "20260101T001014Z.UBX"

    @Test fun progressCountsOnlyMissingPayloadAcrossRangesAtOneOverallRate() {
        val meter = TransferMeter(totalBytes = 2_000, startedAtMs = 10_000)
        meter.beginRange(offset = 100_000)
        val first = meter.progressAt(cursor = 100_800, nowMs = 11_000)
        assertEquals(800L, first.transferredBytes)
        assertEquals(800.0, first.bytesPerSecond!!, 0.001)
        assertEquals(2L, first.remainingSeconds)

        meter.beginRange(offset = 100)
        val middle = meter.progressAt(cursor = 500, nowMs = 13_000)
        assertEquals(1_200L, middle.transferredBytes)
        assertEquals(0.6f, middle.fraction!!, 0.0001f)
        assertEquals(400.0, middle.bytesPerSecond!!, 0.001)
        assertEquals(2L, middle.remainingSeconds)
        val done = meter.progressAt(cursor = 1_300, nowMs = 14_000)
        assertEquals(2_000L, done.transferredBytes)
        assertEquals(1f, done.fraction!!, 0f)
        assertEquals(0L, done.remainingSeconds)
    }

    @Test fun retryUsesRemainingSegmentsAndStartsANewClock() {
        val files = listOf(Segment(first, 1_000), Segment(second, 1_000))
        val retry = planSync(files, mapOf(first to 1_000L, second to 200L), emptySet(), files)
        val meter = TransferMeter(retry.bytes, startedAtMs = 80_000)
        meter.beginRange(offset = 200)
        val immediate = meter.progressAt(cursor = 400, nowMs = 80_000)
        assertEquals(null, immediate.bytesPerSecond)
        assertEquals(null, immediate.remainingSeconds)
        val resumed = meter.progressAt(cursor = 600, nowMs = 80_500)
        assertEquals(400L, resumed.transferredBytes)
        assertEquals(0.5f, resumed.fraction!!, 0f)
        assertEquals(800.0, resumed.bytesPerSecond!!, 0.001)
        assertEquals(1L, resumed.remainingSeconds)
    }

    @Test fun progressHasNoEstimateBeforeTheFirstBytesOrForAnEmptySegment() {
        val empty = TransferProgress(totalBytes = 0)
        assertEquals(null, empty.fraction)
        assertEquals(null, empty.remainingSeconds)
        val start = TransferProgress(totalBytes = 100)
        assertEquals(0f, start.fraction!!, 0f)
        assertEquals(null, start.bytesPerSecond)
        assertEquals(null, start.remainingSeconds)
    }

    @Test fun firstInventoryOffersOnlyMissingSegmentsAndChangedPrefixes() {
        val files = listOf(Segment(first, 102_400), Segment(second, 300), Segment(third, 100),
            Segment(fourth, 0), Segment(fifth, 0))
        val saved = mapOf(second to 100L, third to 100L, fifth to 0L, "20251201T010000Z.UBX" to 1000L)
        val plan = planSync(files, saved, emptySet(), previous = emptyList())

        assertEquals(listOf(first, second, fourth), plan.pending.map { it.name })
        assertEquals(102_600L, plan.bytes)
        assertTrue(plan.prompt)
    }

    @Test fun aKnownFileCanGrowWithoutReopeningThePrompt() {
        val previous = listOf(Segment(first, 100), Segment(second, 100))
        val next = listOf(Segment(first, 100), Segment(second, 200))
        val ignored = planSync(next, emptyMap(), emptySet(), previous)
        assertFalse(ignored.prompt)
        assertEquals(next, ignored.pending)
        val syncedEarlier = planSync(next, mapOf(first to 100L, second to 100L), emptySet(), previous)
        assertFalse(syncedEarlier.prompt)
        assertEquals(listOf(Segment(second, 200)), syncedEarlier.pending)
        assertEquals(100L, syncedEarlier.bytes)
    }

    @Test fun newSegmentOffersTheLatestPendingSnapshotIncludingAnEmptySegment() {
        val previous = listOf(Segment(first, 100), Segment(third, 200))
        val next = listOf(Segment(first, 100), Segment(second, 0), Segment(third, 300))
        val plan = planSync(next, mapOf(first to 100L, third to 200L), emptySet(), previous)
        assertTrue(plan.prompt)
        assertEquals(listOf(Segment(second, 0), Segment(third, 300)), plan.pending)
        assertEquals(100L, plan.bytes)
    }

    @Test fun aShortenedOrRegrownQuarantinedSegmentIsNeverAppended() {
        val saved = mapOf(first to 200L, second to 0L)
        for (size in listOf(100L, 200L, 300L)) {
            val plan = planSync(listOf(Segment(first, size), Segment(second, 0)), saved, setOf(first), emptyList())
            assertFalse(plan.prompt)
            assertTrue(plan.pending.isEmpty())
            assertEquals(0L, plan.bytes)
        }
    }

    @Test fun selectedSyncUsesCurrentMissingSuffixesAndLeavesOtherWorkPending() {
        val board = listOf(Segment(first, 300), Segment(second, 200), Segment(third, 400),
            Segment(fourth, 0), Segment(fifth, 100))
        val conflicts = setOf(third)
        val plan = planSync(board, mapOf(first to 100L, second to 100L, third to 500L, fifth to 100L),
            conflicts, previous = board)
        val ready = LogScreenState(linkId = 7, connection = Connection.BLUETOOTH_LINKED, phase = Phase.READY,
            segments = board, pending = plan.pending, pendingBytes = plan.bytes, conflicts = conflicts, autoSync = true)
        // The selected first file grew after the tap. Read its current suffix, not its old prefix.
        val picked = listOf(board[3], board[4], board[2], Segment(first, 100), board[3])
        val batch = checkNotNull(ready.selectedSync(7, picked, plan.prefixes))
        assertEquals(listOf(board[0], board[3]), batch.segments)
        assertEquals(200L, batch.bytes)
        val done = batch.finished(ready.copy(phase = Phase.SYNCING, transferProgress = TransferProgress(200)))
        assertEquals(Phase.READY, done.phase)
        assertEquals(listOf(board[1]), done.pending)
        assertEquals(100L, done.pendingBytes)
        assertEquals(conflicts, done.conflicts)
        assertEquals(board, done.segments)
        assertTrue(done.autoSync)
        assertFalse(done.prompt)
        assertEquals(null, done.transferProgress)

        assertEquals(null, ready.selectedSync(6, picked, plan.prefixes))
        assertEquals(null, ready.copy(phase = Phase.LISTING).selectedSync(7, picked, plan.prefixes))
        assertEquals(null, ready.copy(prompt = true).selectedSync(7, picked, plan.prefixes))
        assertEquals(null, ready.selectedSync(7, listOf(board[2], board[4]), plan.prefixes))
    }

    @Test fun deletingRequiresTheSameLiveLinkAndExactClosedRecords() {
        val board = listOf(Segment(first, 100), Segment(second, 200), Segment(third, 300))
        val ready = LogScreenState(phase = Phase.READY, connection = Connection.LINKED,
            linkId = 8, canDelete = true, segments = board)
        val confirmed = mutableListOf(board.last(), Segment(second, 100), board.first(), board.first())
        val batch = checkNotNull(ready.selectedDelete(8, confirmed))
        confirmed.clear()
        assertEquals(listOf(board.first()), batch.targets)
        assertEquals(2, batch.skipped)
        assertEquals(null, ready.selectedDelete(7, board))
        assertEquals(null, ready.copy(canDelete = false).selectedDelete(8, board))
        assertEquals(null, ready.copy(phase = Phase.DELETING).selectedDelete(8, board))
        assertEquals(null, ready.copy(connection = Connection.AUTHORIZED).selectedDelete(8, board))
    }
}
