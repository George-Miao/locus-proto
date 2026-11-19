package dev.miao.locus

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VisitStoreTest {
    private val first = "20251231T235959Z.UBX"
    private val second = "20260101T000324Z.UBX"
    private val third = "20260101T000649Z.UBX"
    private val fourth = "20260101T001014Z.UBX"
    private val fifth = "20260101T001338Z.UBX"
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val databaseName = "visit-test-${UUID.randomUUID()}.db"
    private lateinit var store: VisitStore

    @Before fun open() {
        store = VisitStore(context, databaseName)
    }

    @After fun close() {
        store.close()
        context.deleteDatabase(databaseName)
    }

    @Test fun emptyAndInvalidSegmentsAreSavedWithoutInventingAPosition() {
        save(first, byteArrayOf())
        save(second, navPvtFrame(200, type = 1) + navPvtFrame(400, flags = 0xfe) + navPvtFrame(600, flags3 = 0x6001) +
            navPvtFrame(800, lat = 900_000_001) + navPvtFrame(1000, lon = -1_800_000_001) + navPvtFrame(1200, type = 5))
        reopen()
        assertEquals(mapOf(first to 0L, second to 600L), store.savedSizes())
        assertNull(store.latest())
        assertEquals(emptyList<Visit>(), world())

        save(third, navPvtFrame(200, lat = -335_678_901, lon = -1_223_344_556, type = 4, flags3 = 0x6014))
        save(fourth, navPvtFrame(200, lat = 0, lon = 0, type = 2))
        save(fifth, navPvtFrame(200, type = 0))
        assertEquals(listOf(Visit(-33.5678901, -122.3344556), Visit(0.0, 0.0)), world())
        assertEquals(Visit(0.0, 0.0), store.latest())
    }

    @Test fun onlyCompleteCheckedAppendsAdvanceTheMarkerOrChangeSavedFixes() {
        val prefix = navPvtFrame(1000)
        val suffix = navPvtFrame(1200, lon = 50_000) + navPvtFrame(1400, lon = 100_000)
        save(first, prefix)
        val original = world()
        fun failedSuffix(bytes: ByteArray) {
            assertThrows(IOException::class.java) {
                runBlocking {
                    store.importSegment(Segment(first, 300)) { offset, sink ->
                        assertEquals(100L, offset)
                        sink.write(bytes)
                    }
                }
            }
            assertEquals(mapOf(first to 100L), store.savedSizes())
            assertEquals(original, world())
        }
        failedSuffix(suffix.copyOf(175))
        failedSuffix(suffix + 0.toByte())
        // Damage each header field or checksum in the second frame, after a good append frame.
        for (index in listOf(0, 1, 2, 3, 4, 5, 98, 99)) {
            failedSuffix(suffix.clone().apply {
                this[100 + index] = (this[100 + index].toInt() xor 1).toByte()
                if (index < 98) setChecksum(this, 100) // A different, correctly checksummed header is still wrong.
            })
        }
        assertThrows(IllegalArgumentException::class.java) { Segment(first, 250) }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                store.importSegment(Segment(first, 300)) { _, sink ->
                    sink.write(suffix)
                    throw CancellationException("USB detached")
                }
            }
        }
        reopen()
        assertEquals(mapOf(first to 100L), store.savedSizes())
        assertEquals(original, world())
        save(first, prefix + suffix, expectedOffset = 100)
        runBlocking { store.importSegment(Segment(first, 300)) { _, _ -> error("Already saved") } }
        assertEquals(mapOf(first to 300L), store.savedSizes())
        assertEquals(listOf(Visit(0.0, 0.0), Visit(0.0, 0.005), Visit(0.0, 0.01)), world())
        assertEquals(Visit(0.0, 0.01), store.latest())
    }

    @Test fun aFailedNextSegmentDoesNotUndoTheCompletedSegment() {
        val stationary = navPvtFrame(0)
        val prefix = ByteArray(102_300).also { bytes ->
            for (at in bytes.indices step stationary.size) stationary.copyInto(bytes, at)
        }
        save(first, prefix)
        save(first, prefix + navPvtFrame(200, lon = 1), expectedOffset = 102_300)
        assertThrows(IOException::class.java) {
            runBlocking {
                store.importSegment(Segment(second, 100)) { offset, sink ->
                    assertEquals(0L, offset)
                    sink.write(stationary, 0, 99)
                }
            }
        }
        reopen()
        assertEquals(mapOf(first to 102_400L), store.savedSizes())
        save(second, navPvtFrame(400, lon = 2), expectedOffset = 0)
        assertEquals(mapOf(first to 102_400L, second to 100L), store.savedSizes())
        assertEquals(1025, world().size)
        assertEquals(Visit(0.0, 2e-7), store.latest())
    }

    @Test fun observingAShorterFileBlocksLaterAppendsWithoutDeletingFixes() {
        save(first, navPvtFrame(200) + navPvtFrame(400, lon = 10_000))
        val before = world()
        assertEquals(setOf(first), store.conflictsIn(listOf(Segment(first, 100)), store.savedSizes()))
        reopen()
        val regrown = Segment(first, 300)
        assertEquals(setOf(first), store.conflictsIn(listOf(regrown), store.savedSizes()))
        assertThrows(IOException::class.java) {
            runBlocking { store.importSegment(regrown) { _, _ -> error("Must not append to a conflicting file") } }
        }
        assertEquals(mapOf(first to 200L), store.savedSizes())
        assertEquals(before, world())
    }

    @Test fun timeAndSegmentBoundariesDoNotAddOrRemoveValidFixes() {
        save(second, navPvtFrame(200, lon = 70_000_000))
        val older = navPvtFrame(604_799_800, lon = 10_000_000) + navPvtFrame(0, lon = 20_000_000) +
            navPvtFrame(200, flags3 = 1) + navPvtFrame(400, lon = 30_000_000) +
            navPvtFrame(800, lon = 40_000_000)
        save(first, older)
        save(first, older + navPvtFrame(1000, lon = 50_000_000), expectedOffset = 500)
        assertEquals(listOf(1.0, 2.0, 3.0, 4.0, 5.0, 7.0).map { Visit(0.0, it) }, world())
        assertEquals(Visit(0.0, 7.0), store.latest()) // Import order is not filename order.
    }

    @Test fun noDotsAreInventedBetweenFixesAcrossTheViewport() {
        save(first, navPvtFrame(0) + navPvtFrame(200, lat = 20_000_000) +
            navPvtFrame(400, lat = 20_000_000, lon = 10_000_000) + navPvtFrame(600, lon = 10_000_000))
        // Both endpoints of the second trip are outside the viewport.
        save(second, navPvtFrame(0, lon = -20_000_000) + navPvtFrame(200, lon = 20_000_000))
        assertEquals(listOf(Visit(0.0, 0.0), Visit(0.0, 1.0)), points(MapViewport(-0.5, -1.0, 0.5, 1.0)))
    }

    @Test fun wrappedViewportContainsOnlyRealPointsFromEachSideOfTheDateline() {
        save(first, navPvtFrame(0, lon = 1_790_000_000) + navPvtFrame(200, lon = -1_790_000_000) +
            navPvtFrame(400, lon = -1_780_000_000))
        val expected = listOf(Visit(0.0, -179.0), Visit(0.0, -178.0), Visit(0.0, 179.0))
        assertEquals(expected, points(MapViewport(-1.0, 178.0, 1.0, -178.0)))
        assertEquals(expected, world())
        assertEquals(emptyList<Visit>(), points(MapViewport(-1.0, -10.0, 1.0, 10.0)))
    }

    @Test fun stationaryAndCloselySpacedFixesRemainSeparateAcrossSyncs() {
        val prefix = navPvtFrame(0) + navPvtFrame(200)
        save(first, prefix)
        reopen()
        save(first, prefix + navPvtFrame(400, lon = 1), expectedOffset = 200)
        save(second, navPvtFrame(0))
        assertEquals(listOf(Visit(0.0, 0.0), Visit(0.0, 0.0), Visit(0.0, 0.0), Visit(0.0, 1e-7)), world())
    }

    @Test fun namedLegacyHistoryRequiresAnIdenticalDotPrefixBeforeItCanContributeArea() {
        store.close()
        context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("CREATE TABLE sources (id INTEGER PRIMARY KEY, bytes INTEGER NOT NULL, conflict INTEGER NOT NULL DEFAULT 0, name TEXT)")
            db.execSQL("CREATE UNIQUE INDEX source_names ON sources(name)")
            db.execSQL("""CREATE TABLE fixes (source INTEGER NOT NULL, pos INTEGER NOT NULL, tow INTEGER NOT NULL,
                lat INTEGER NOT NULL, lon INTEGER NOT NULL, PRIMARY KEY(source,pos)) WITHOUT ROWID""")
            db.execSQL("CREATE INDEX fixes_location ON fixes(lat,lon)")
            db.execSQL("INSERT INTO sources(id,bytes,name) VALUES (1,100,?),(2,200,?),(3,100,?),(4,200,?)",
                arrayOf(first, second, third, fourth))
            db.execSQL("INSERT INTO fixes VALUES (1,0,0,0,0),(2,100,200,0,2),(3,0,5000,0,3)")
            db.version = 3
        }
        store = VisitStore(context, databaseName)
        val original = world()
        assertEquals(0.0 to 0.0, runBlocking { store.coverageArea() })
        assertEquals(true, runBlocking { store.cachedCoverage()?.legacy })
        assertEquals(0L, store.savedSizes()[first])
        save(first, timedFrame(0))
        reopen()
        assertEquals(original, world())
        assertEquals(100L, store.savedSizes()[first])
        assertTrue(runBlocking { store.coverageArea().first } > 0)
        // The old prefix had no dot at byte zero. A structurally valid new fix there
        // is just as much a conflict as a different latitude at a saved offset.
        assertThrows(IOException::class.java) { save(second, timedFrame(0) + timedFrame(200, lon = 2)) }
        assertEquals(setOf(second), store.conflictsIn(listOf(Segment(second, 200)), store.savedSizes()))
        assertEquals(original, world())
        // Also compare shortened listings to the real watermark, not the reread offset.
        assertEquals(setOf(fourth), store.conflictsIn(listOf(Segment(fourth, 100)), store.savedSizes()))
        runBlocking { store.deleteCoverageInterval(TEST_EPOCH + 5000, TEST_EPOCH + 6000) }
        assertEquals(original, world()) // Unverified dots have no per-fix UTC yet.
        save(third, timedFrame(5000, lon = 3))
        assertEquals(original - Visit(0.0, 3e-7), world())
        assertEquals(100L, store.savedSizes()[third])
    }

    @Test fun revisitsAreNotAddedTwiceAndDeletingOnePreservesTheOther() {
        val morning = timedFrame(0, speed = 15_000) + timedFrame(1000, lon = 1200, speed = 15_000)
        val later = timedFrame(60_000, speed = 15_000) + timedFrame(61_000, lon = 1200, speed = 15_000)
        save(first, morning)
        val once = runBlocking { store.coverageArea() }
        assertTrue(once.first > 400.0)
        save(second, later)
        assertEquals(4, world().size)
        assertEquals(once, runBlocking { store.coverageArea() })

        runBlocking { store.deleteCoverageInterval(TEST_EPOCH, TEST_EPOCH + 1001) }
        reopen()
        assertEquals(2, world().size)
        assertEquals(once, runBlocking { store.coverageArea() })
        assertEquals(mapOf(first to 200L, second to 200L), store.savedSizes())
        runBlocking { store.importSegment(Segment(first, 200)) { _, _ -> error("Deleted checkpoint rewound") } }
        save(third, morning) // An overlapping file from the board cannot resurrect this interval.
        assertEquals(2, world().size)
        runBlocking { store.deleteCoverageInterval(TEST_EPOCH + 60_000, TEST_EPOCH + 61_000) }
        assertEquals(listOf(Visit(0.0, 0.00012)), world()) // End is exclusive.
        val disk = runBlocking { store.coverageArea() }
        assertTrue(disk.first in 200.0..315.0 && disk.second in 313.0..400.0)
        runBlocking { store.deleteCoverageInterval(TEST_EPOCH + 61_000, TEST_EPOCH + 61_001) }
        assertEquals(0.0 to 0.0, runBlocking { store.coverageArea() })
        assertNull(store.latest())
    }

    @Test fun suffixAcrossTimeBucketsIncludesItsIncomingEdgeButACutBetweenFixesRemovesIt() {
        val a = timedFrame(29_000, speed = 55_000)
        val b = timedFrame(30_000, lon = 4500, speed = 55_000)
        save(first, a)
        runBlocking { store.coverageArea() }
        reopen()
        save(first, a + b, expectedOffset = 100)
        val connected = runBlocking { store.coverageArea() }
        assertTrue("The plausible 50 m arc must contribute, not just its endpoints", connected.first > 1000)
        runBlocking { store.deleteCoverageInterval(TEST_EPOCH + 29_400, TEST_EPOCH + 29_600) }
        reopen()
        val split = runBlocking { store.coverageArea() }
        assertTrue(split.first > 500 && split.second < 800)
        assertEquals(2, world().size) // The cut contained no recorded fix.
        assertEquals(200L, store.savedSizes()[first])
    }

    @Test fun poorAccuracyIsStillADotButBreaksThePathThroughARawChunk() {
        val firstTwo = timedFrame(1000, speed = 55_000) +
            timedFrame(1500, lon = 2250, speed = 55_000, accuracy = 25_000)
        save(first, firstTwo)
        runBlocking { store.coverageArea() }
        save(first, firstTwo + timedFrame(2000, lon = 4500, speed = 55_000), expectedOffset = 200)
        val disks = runBlocking { store.coverageArea() }
        assertTrue(disks.first > 500 && disks.second < 800)
        assertEquals(3, world().size)
    }

    @Test fun outOfOrderFullSegmentRolloverRebuildsTheSuccessorAndRespectsADeletedTail() {
        val invalid = navPvtFrame(0, flags = 0)
        val older = ByteArray(Segment.CAPACITY.toInt())
        for (pos in 0 until older.size - NavPvt.SIZE step NavPvt.SIZE) invalid.copyInto(older, pos)
        timedFrame(1000, speed = 55_000).copyInto(older, older.size - NavPvt.SIZE)
        save(second, timedFrame(2000, lon = 4500, speed = 55_000))
        val alone = runBlocking { store.coverageArea() }
        save(first, older)
        assertTrue(runBlocking { store.coverageArea().first } > 1000)
        runBlocking { store.deleteCoverageInterval(TEST_EPOCH + 1000, TEST_EPOCH + 1001) }
        reopen()
        assertEquals(alone, runBlocking { store.coverageArea() })
        assertEquals(mapOf(first to Segment.CAPACITY, second to 100L), store.savedSizes())
    }

    @Test fun rolloverPropagatesANewStationaryAnchorThroughPreviouslyCleanChunks() {
        val origin = timedFrame(1000)
        val disk = VisitStore(context, null).use { reference ->
            runBlocking {
                reference.importFreshSegment(origin)
                reference.coverageArea(workers = 1)
            }
        }
        // The later file's parked fixes are 6.7 m from the original anchor. Until
        // the older full segment arrives, every chunk has its own cached contribution there.
        val parked = ByteArray(320 * NavPvt.SIZE)
        for (i in 0 until 320) timedFrame(1200 + 200 * i, lon = 600).copyInto(parked, i * NavPvt.SIZE)
        save(second, parked)
        runBlocking { store.coverageArea(workers = 1) }
        val invalid = navPvtFrame(0, flags = 0)
        val older = ByteArray(Segment.CAPACITY.toInt())
        for (pos in 0 until older.size - NavPvt.SIZE step NavPvt.SIZE) invalid.copyInto(older, pos)
        origin.copyInto(older, older.size - NavPvt.SIZE)
        save(first, older)
        save(third, invalid) // Another dirty job sorts after the previously clean successors.
        // Eight chunks in the older file: its tail and the next file's head share a batch.
        assertEquals(disk, runBlocking { store.coverageArea(workers = 3) })
    }

    @Test fun aPreparedCheckpointCannotCrossDeletedBytesEvenWhenTheNextFixHasNoUtc() {
        save(first, timedFrame(1000, speed = 55_000) + timedFrame(1500, lon = 2250, speed = 55_000) +
            navPvtFrame(2000, lon = 4500))
        val split = runBlocking {
            store.deleteCoverageInterval(TEST_EPOCH + 1500, TEST_EPOCH + 1501)
            store.coverageArea(workers = 4)
        }
        // Only the byte gap rules out an incoming 50 m edge: iTOW alone looks continuous.
        assertTrue(split.first > 500 && split.second < 800)
    }

    @Test fun consecutiveFixesInSeparateIncompleteFilesStillContributeOnlyTwoDisks() {
        save(first, timedFrame(1000, speed = 55_000))
        save(second, timedFrame(2000, lon = 4500, speed = 55_000))
        val split = runBlocking { store.coverageArea(workers = 4) }
        assertTrue(split.first > 500 && split.second < 800)
    }

    @Test fun suspendedDownloadDoesNotBlockCoverageOrExposeUncommittedFixes() = runBlocking {
        save(first, timedFrame(0))
        val staged = CompletableDeferred<Unit>()
        val finishTransfer = CompletableDeferred<Unit>()
        val next = timedFrame(60_000, lon = 300_000)
        val transfer = launch {
            store.importSegment(Segment(second, next.size.toLong())) { _, sink ->
                sink.write(next)
                staged.complete(Unit)
                finishTransfer.await()
            }
        }
        val committed = try {
            staged.await()
            withTimeout(15_000) { store.coverageArea() }
        } finally {
            finishTransfer.complete(Unit)
        }
        transfer.join()
        assertTrue(committed.first > 200 && committed.second < 400)
        assertTrue(store.coverageArea().first > 500)
    }

    @Test fun stalePolicyReplaysRawRecordsWithoutReimportingOrRestoringDeletedFixes() {
        val records = timedFrame(1000) + timedFrame(1200, lon = 1) + timedFrame(1400, lon = 2, accuracy = 25_000)
        save(first, records)
        runBlocking { store.deleteCoverageInterval(TEST_EPOCH + 1000, TEST_EPOCH + 1200) }
        val expected = runBlocking { store.coverageArea() }
        assertTrue(expected.first > 0)
        store.close()
        // Fixture for an installed app whose old policy published different bounds.
        context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("UPDATE coverage_policy SET filter=-1")
            db.execSQL("UPDATE coverage_tiles SET lower_m2=0,upper_m2=0")
        }
        store = VisitStore(context, databaseName)
        assertEquals(expected, runBlocking { store.coverageArea() })
        assertEquals(listOf(Visit(0.0, 1e-7), Visit(0.0, 2e-7)), world())
        assertEquals(mapOf(first to 300L), store.savedSizes())
    }

    @Test fun upgradeFromVersionOneKeepsDotsButDoesNotAdoptNumericCheckpoints() = upgradeFrom(1)

    @Test fun upgradeFromVersionTwoKeepsDotsButDoesNotAdoptNumericCheckpoints() = upgradeFrom(2)

    private fun upgradeFrom(version: Int) {
        store.close()
        context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("CREATE TABLE sessions (id INTEGER PRIMARY KEY, bytes INTEGER NOT NULL, conflict INTEGER NOT NULL DEFAULT 0)")
            db.execSQL("""CREATE TABLE fixes (session INTEGER NOT NULL, pos INTEGER NOT NULL, tow INTEGER NOT NULL,
                lat INTEGER NOT NULL, lon INTEGER NOT NULL, PRIMARY KEY(session,pos)) WITHOUT ROWID""")
            if (version == 1) {
                db.execSQL("""CREATE TABLE edges (session INTEGER NOT NULL, stop INTEGER NOT NULL, layer INTEGER NOT NULL,
                    start INTEGER NOT NULL, cy INTEGER NOT NULL, cx INTEGER NOT NULL, tail INTEGER NOT NULL,
                    PRIMARY KEY(session,stop,layer)) WITHOUT ROWID""")
                db.execSQL("CREATE INDEX edge_cells ON edges(layer,cy,cx)")
            } else {
                db.execSQL("CREATE INDEX fixes_location ON fixes(lat,lon)")
            }
            db.execSQL("INSERT INTO sessions(id,bytes,conflict) VALUES (3,200,1),(12,100,0)")
            db.execSQL("INSERT INTO fixes VALUES (3,0,0,0,0),(3,100,200,0,1),(12,0,0,0,2)")
            db.version = version
        }
        store = VisitStore(context, databaseName)
        val archived = listOf(Visit(0.0, 0.0), Visit(0.0, 1e-7), Visit(0.0, 2e-7))
        assertEquals(archived, world())
        assertEquals(archived.last(), store.latest())
        assertEquals(emptyMap<String, Long>(), store.savedSizes())
        assertEquals(emptySet<String>(), store.conflictsIn(listOf(Segment(first, 100)), store.savedSizes()))
        runBlocking { store.deleteCoverageInterval(TEST_EPOCH, TEST_EPOCH + 1000) }
        assertEquals(archived, world()) // An undated numeric checkpoint cannot be placed in that UTC interval.
        assertEquals(0.0 to 0.0, runBlocking { store.coverageArea() })
        assertEquals(true, runBlocking { store.cachedCoverage()?.legacy })

        val prefix = navPvtFrame(0, lon = 3)
        save(first, prefix, expectedOffset = 0)
        reopen()
        save(first, prefix + navPvtFrame(200, lon = 4), expectedOffset = 100)
        assertEquals(mapOf(first to 200L), store.savedSizes())
        assertEquals(archived + listOf(Visit(0.0, 3e-7), Visit(0.0, 4e-7)), world())
        assertEquals(Visit(0.0, 4e-7), store.latest())
    }

    private fun reopen() {
        store.close()
        store = VisitStore(context, databaseName)
    }

    private fun world() = points(MapViewport(-90.0, -180.0, 90.0, 180.0))

    private fun points(area: MapViewport): List<Visit> = buildList {
        store.forEachFix(area) { lat, lon -> add(Visit(lat, lon)) }
    }.sortedWith(compareBy(Visit::lat, Visit::lon))

    private fun save(name: String, bytes: ByteArray, expectedOffset: Int = 0) = runBlocking {
        store.importSegment(Segment(name, bytes.size.toLong())) { start, output ->
            assertEquals(expectedOffset.toLong(), start)
            // Packet boundaries are unrelated to the firmware's 100-byte records.
            var at = start.toInt()
            while (at < bytes.size) {
                val count = minOf(37, bytes.size - at)
                output.write(bytes, at, count)
                at += count
            }
        }
    }
}

internal suspend fun VisitStore.importFreshSegment(bytes: ByteArray) {
    importSegment(Segment("20260101T000000Z.UBX", bytes.size.toLong())) { offset, sink ->
        assertEquals(0L, offset)
        sink.write(bytes)
    }
}

private val TEST_EPOCH = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()

internal fun timedFrame(ms: Int, lon: Int = 0, speed: Int = 0, accuracy: Int = 2000): ByteArray =
    navPvtFrame(ms, lon = lon).also { bytes ->
        val utc = Instant.ofEpochMilli(TEST_EPOCH + ms).atOffset(ZoneOffset.UTC)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(10, utc.year.toShort())
            put(12, utc.monthValue.toByte())
            put(13, utc.dayOfMonth.toByte())
            put(14, utc.hour.toByte())
            put(15, utc.minute.toByte())
            put(16, utc.second.toByte())
            put(17, 7)
            putInt(22, utc.nano)
            putInt(46, accuracy)
            putInt(66, speed)
            putInt(74, 100)
        }
        setChecksum(bytes, 0)
    }

internal fun navPvtFrame(tow: Int, lat: Int = 0, lon: Int = 0, type: Int = 3, flags: Int = 1, flags3: Int = 0): ByteArray {
    val wire = ByteBuffer.allocate(100).order(ByteOrder.LITTLE_ENDIAN)
    wire.put(byteArrayOf(0xb5.toByte(), 0x62, 1, 7, 92, 0))
    wire.putInt(6, tow)
    wire.put(26, type.toByte())
    wire.put(27, flags.toByte())
    wire.putInt(30, lon)
    wire.putInt(34, lat)
    wire.putInt(46, 2000) // hAcc in millimeters
    wire.putShort(84, flags3.toShort())
    return wire.array().also { setChecksum(it, 0) }
}

private fun setChecksum(bytes: ByteArray, start: Int) {
    var a = 0
    var b = 0
    for (i in start + 2 until start + 98) {
        a = (a + bytes[i]) and 255
        b = (b + a) and 255
    }
    bytes[start + 98] = a.toByte()
    bytes[start + 99] = b.toByte()
}
