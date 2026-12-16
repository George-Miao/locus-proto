package dev.miao.locus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrackFilterTest {
    private fun fix(tow: Long, lon: Int, speed: Int = 1000, utcMs: Long? = null) = CoverageFix(
        tow, utcMs, 0, lon, 3, true, false, hAccMm = 1000, groundSpeedMmS = speed, sAccMmS = 100,
    )

    private fun line(vararg longitudes: Int) = longitudes.map { TrackPoint(0.0, it / 1e7) }

    @Test fun rejectedEpochsAreHolesNotShortcuts() {
        val middle = fix(200, 18)
        val rejected = listOf(
            middle.copy(fixType = 1), middle.copy(gnssFixOK = false), middle.copy(invalidLlh = true),
            middle.copy(latE7 = 900_000_001), middle.copy(lonE7 = 1_800_000_001),
            middle.copy(hAccMm = 10_001), middle.copy(hAccMm = 0), middle.copy(sAccMmS = 4000),
            middle.copy(groundSpeedMmS = -1), middle.copy(groundSpeedMmS = 200_000),
        )
        for (bad in rejected) {
            assertEquals(bad.toString(), listOf(line(0), line(36)), acceptedPaths(listOf(fix(0, 0), bad, fix(400, 36))))
        }
    }

    @Test fun aFiveHertzWalkKeepsSubmeterSteps() {
        val frames = (0..4).map { fix(it * 200L, it * 18) }
        assertEquals(listOf(line(0, 18, 36, 54, 72)), acceptedPaths(frames))
    }

    @Test fun aParkedReceiverDoesNotPaintItsWanderOrDrawAFictitiousDeparture() {
        // Poorly resolved Doppler motion and gradual drift of 22 m, not just identical coordinates.
        val parked = (0..50).map { fix(it * 200L, it * 40, speed = 500).copy(sAccMmS = 300) }
        val filter = TrackFilter()
        assertEquals(listOf(line(0)), filter.accept(parked.take(10)))
        assertEquals(listOf(line(0)), TrackFilter(filter.state).accept(parked.drop(10)))

        val departure = listOf(fix(10_200, 2020), fix(10_400, 2040))
        assertEquals(listOf(line(0), line(2020, 2040)), acceptedPaths(parked + departure))
    }

    @Test fun parkedDriftSplitsDepartureOnlyBeyondTenMeters() {
        val start = fix(0, 0, speed = 0).copy(hAccMm = 5000)
        fun departAfter(drift: Int) = acceptedPaths(listOf(start, fix(200, drift, speed = 0), fix(400, 918)))

        // At the equator, 899 and 900 E7 units straddle 10 m.
        assertEquals(listOf(line(0, 918)), departAfter(899))
        assertEquals(listOf(line(0), line(918)), departAfter(900))
    }

    @Test fun stepsAcrossThePoleRespectTheTravelLimit() {
        val start = fix(0, 0).copy(latE7 = 900_000_000 - 198)
        val across = fix(200, 1_800_000_000).copy(latE7 = start.latE7)
        fun anchorAfter(next: CoverageFix): CoverageFix? {
            val filter = TrackFilter()
            filter.accept(listOf(start, next))
            return filter.state.anchor
        }

        // Opposite meridians: 395 and 396 E7 units via the pole straddle 4.4 m.
        val nearer = across.copy(latE7 = across.latE7 + 1)
        assertEquals(nearer, anchorAfter(nearer))
        assertNull(anchorAfter(across))
    }

    @Test fun isolatedTeleportsDoNotAddADiskOrAReturnLeg() {
        val track = listOf(fix(0, 0), fix(200, 18), fix(400, 1_000_000), fix(600, 54), fix(800, 72))
        assertEquals(listOf(line(0, 18), line(54, 72)), acceptedPaths(track))
    }

    @Test fun outagesAndReversedTimeSeparatePaths() {
        val track = listOf(fix(0, 0), fix(200, 18), fix(5000, 36), fix(4800, 54), fix(5000, 72))
        assertEquals(listOf(line(0, 18), line(36), line(54, 72)), acceptedPaths(track))
    }

    @Test fun shortDatelineStepMayCrossGpsWeekButNotAnUnobservedDatedWeek() {
        val utc = java.time.Instant.parse("2026-11-21T23:59:41.800Z").toEpochMilli()
        val west = fix(604_799_800, 1_799_999_995, utcMs = utc)
        val east = fix(0, -1_799_999_995, utcMs = utc + 200)
        val connected = listOf(line(west.lonE7, east.lonE7))
        assertEquals(connected, acceptedPaths(listOf(west, east)))
        assertEquals(connected, acceptedPaths(listOf(west.copy(utcMs = null), east.copy(utcMs = null))))
        assertEquals(listOf(line(west.lonE7), line(east.lonE7)),
            acceptedPaths(listOf(west, east.copy(utcMs = utc + 604_800_200))))
    }

    @Test fun utcMidnightAndItsLeapSecondFoldDoNotInterruptGpsTime() {
        val midnight = java.time.Instant.parse("2017-01-01T00:00:00Z").toEpochMilli()
        val normal = listOf(fix(16_800, 0, utcMs = midnight - 200), fix(17_000, 18, utcMs = midnight))
        val leap = listOf(fix(17_800, 0, utcMs = midnight + 800), fix(18_000, 18, utcMs = midnight))
        assertEquals(listOf(line(0, 18)), acceptedPaths(normal))
        assertEquals(listOf(line(0, 18)), acceptedPaths(leap))
    }

    @Test fun aUsableAbsoluteClockCanReplaceAnOutOfRangeTowButNoClockCannot() {
        val first = fix(0xffff_ffffL, 0, utcMs = 1_000)
        val next = fix(0xffff_ffffL, 18, utcMs = 1_200)
        assertEquals(listOf(line(0, 18)), acceptedPaths(listOf(first, next)))
        assertEquals(emptyList<List<TrackPoint>>(), acceptedPaths(listOf(first.copy(utcMs = null))))
    }

    @Test fun resumingAtAnyFramePreservesDisksAndEdgesIncludingAnUnconfirmedJump() {
        val frames = listOf(
            fix(0, 0), fix(200, 18), fix(400, 36, 0), fix(600, 40, 0), fix(800, 45, 0),
            fix(1000, 63), fix(1200, 72).copy(gnssFixOK = false), fix(1400, 80),
            fix(1600, 1_000_000), fix(1800, 1_000_018), fix(2000, 1_000_036),
        )
        val expected = listOf(line(0, 18, 36, 63), line(80), line(1_000_000, 1_000_018, 1_000_036))
        assertEquals(expected, acceptedPaths(frames))
        fun disksAndEdges(paths: List<List<TrackPoint>>) =
            paths.flatMap { path -> path.map { it to it } + path.zipWithNext() }.toSet()
        for (split in 0..frames.size) {
            val filter = TrackFilter()
            val prefix = filter.accept(frames.take(split))
            val suffix = TrackFilter(filter.state).accept(frames.drop(split))
            assertEquals("split at $split", disksAndEdges(expected), disksAndEdges(prefix + suffix))
        }
    }
}
