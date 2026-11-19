package dev.miao.locus

import java.io.ByteArrayInputStream
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DeleteBatchTest {
    private val a = Segment("20260101T000100Z.UBX", 100)
    private val b = Segment("20260101T000200Z.UBX", 200)
    private val c = Segment("20260101T000300Z.UBX", 0)
    private val d = Segment("20260101T000400Z.UBX", 100)

    private class Link(replies: String) {
        private val input = ByteArrayInputStream("CATALOG 7\nEND\n$replies".toByteArray())
        val commands = mutableListOf<String>()
        val protocol = LogProtocol(ByteArray(7), input::read) { data, size ->
            commands.add(String(data, 0, size, Charsets.US_ASCII).trimEnd('\n'))
        }
        init { protocol.inventory(); commands.clear() }
    }

    @Test fun refusalsAreReportedWithoutCancelingOtherConfirmedDeletes() {
        val link = Link("DELETED ${a.name}\nERR CHANGED\nERR ACTIVE\nDELETED ${d.name}\n")
        val batch = DeleteBatch(listOf(a, b, c, d), skipped = 0)
        runBlocking { batch.execute(link.protocol) }
        assertEquals(listOf("DELETE ${a.name} 100", "DELETE ${b.name} 200", "DELETE ${c.name} 0", "DELETE ${d.name} 100"),
            link.commands)
        assertTrue(batch.summary().contains("2 of 4"))
        assertTrue(batch.summary().contains(b.name))
        assertTrue(batch.summary().contains(c.name))
        assertTrue(batch.summary().contains("changed", ignoreCase = true))
        assertFalse(batch.summary().contains("unknown", ignoreCase = true))
    }

    @Test fun lostAcknowledgementStopsAtTheUncertainFileAndCannotBeReplayed() {
        val link = Link("DELETED ${a.name}\nDELET")
        val batch = DeleteBatch(listOf(a, b, c), skipped = 0)
        assertThrows(IOException::class.java) { runBlocking { batch.execute(link.protocol) } }
        assertTrue(batch.summary().contains("1 of 3"))
        assertTrue(batch.summary().contains("Outcome unknown for ${b.name}"))
        val reconnected = Link("")
        assertThrows(IllegalStateException::class.java) { runBlocking { batch.execute(reconnected.protocol) } }
        assertEquals(listOf("DELETE ${a.name} 100", "DELETE ${b.name} 200"), link.commands)
        assertTrue(reconnected.commands.isEmpty())
    }

    @Test fun unavailableCardAndDiskFailureBothStopTheBatchButOnlyDiskFailureIsUncertain() {
        for (reason in listOf("UNAVAILABLE", "IO")) {
            val link = Link("ERR $reason\nCATALOG 7\nEND\n")
            val batch = DeleteBatch(listOf(a, b), skipped = 0)
            runBlocking { batch.execute(link.protocol) }
            assertEquals(listOf("DELETE ${a.name} 100"), link.commands)
            assertTrue(batch.summary().contains("0 of 2"))
            assertEquals(reason == "IO", batch.summary().contains("Outcome unknown for ${a.name}"))
            assertTrue(link.protocol.inventory().isEmpty()) // Both errors left a complete reply boundary for a refresh.
        }
    }
}
