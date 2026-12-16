package dev.miao.locus

import com.google.common.geometry.S2CellId
import com.google.common.geometry.S2LatLng
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverageGeometryTest {
    @Test fun singletonIsATenMetreDiskEvenNearThePole() {
        val bounds = CoverageGeometry.cover(listOf(listOf(TrackPoint(89.99, -60.0))))
        val (lower, upper) = CoverageGeometry.area(bounds)
        // Spherical cap, 4 pi R^2 sin^2(10 / 2R), in square metres.
        assertTrue("$lower .. $upper", 314.1592653589 in lower..upper)
        assertTrue("$lower .. $upper", upper - lower <= 0.10001 * lower)
    }

    @Test fun emptyPathsHaveNoFootprint() {
        assertEquals(0.0 to 0.0, CoverageGeometry.area(CoverageGeometry.cover(listOf(emptyList()))))
    }

    @Test fun kilometreCrossingDateLineIsOneContinuousCapsuleWithRoundEnds() {
        val half = Math.toDegrees(500.0 / 6_371_008.8)
        val path = listOf(TrackPoint(0.0, 180 - half), TrackPoint(0.0, -180 + half))
        val bounds = CoverageGeometry.cover(listOf(path))
        val (lower, upper) = CoverageGeometry.area(bounds)
        // 1 km times the 20 m corridor width, plus two half-disks. Curvature changes < 1e-7 m2.
        assertTrue("$lower .. $upper", 20_314.159265 in lower..upper)
        assertTrue(contains(bounds.inside, 0.0, 180.0))
        assertFalse(contains(bounds.outside, 0.0, 0.0))
    }

    @Test fun polarArcBowsTowardsThePoleRatherThanFollowingAParallel() {
        val bounds = CoverageGeometry.cover(listOf(listOf(TrackPoint(89.999, -45.0), TrackPoint(89.999, 45.0))))
        // Midpoint of the shorter great-circle arc; the midpoint on the parallel is ~33 m south.
        assertTrue(contains(bounds.inside, 89.999292893, 0.0))
        assertFalse(contains(bounds.outside, 89.999, 0.0))
    }

    @Test fun brokenPathsLeaveAGapAndRepeatedVisitsDoNotAddArea() {
        val p = TrackPoint(10.0, 20.0)
        val q = TrackPoint(10.003, 20.0)
        val bounds = CoverageGeometry.cover(listOf(listOf(p, p), listOf(q)))
        val (lower, upper) = CoverageGeometry.area(bounds)
        assertTrue("$lower .. $upper", 628.318530718 in lower..upper)
        assertFalse(contains(bounds.outside, 10.0015, 20.0))
        assertEquals(bounds, CoverageGeometry.union(listOf(bounds, bounds)))
    }

    @Test fun unionMergesSiblingsAndNestedCellsUsingUnsignedS2Order() {
        val parent = leaf(-89.0, 10.0).parent(17)
        assertTrue(parent.id() < 0)
        val visits = parent.children().map { CellBounds(longArrayOf(it.id()), longArrayOf(it.id())) }
        val positive = leaf(1.0, 1.0).parent(17).id()
        val result = CoverageGeometry.union(visits.reversed() + visits.first() +
            CellBounds(longArrayOf(positive), longArrayOf(positive, parent.id())))
        assertArrayEquals(longArrayOf(positive, parent.id()), result.inside)
        assertArrayEquals(longArrayOf(positive, parent.id()), result.outside)
    }

    @Test fun tilingSplitsCoarseCellsWithoutChangingEitherUnion() {
        val coarse = leaf(-89.0, 10.0).parent(CoverageGeometry.TILE_LEVEL - 1)
        val fine = coarse.child(2).child(0)
        val bounds = CellBounds(longArrayOf(fine.id()), longArrayOf(coarse.id()))
        val tiles = CoverageGeometry.byTile(bounds)
        assertEquals(coarse.children().map { it.id() }.toSet(), tiles.keys)
        for ((tile, part) in tiles) {
            assertArrayEquals(longArrayOf(tile), part.outside)
            assertArrayEquals(if (tile == coarse.child(2).id()) bounds.inside else longArrayOf(), part.inside)
        }
        assertEquals(bounds, CoverageGeometry.union(tiles.values.toList()))
    }

    @Test fun tilingIncludesBothRangeEndpointsAcrossTheSignBit() {
        val negative = S2CellId.fromFace(4).childBegin(CoverageGeometry.TILE_LEVEL)
        val positive = negative.prev()
        val first = longArrayOf(positive.rangeMin().id(), positive.rangeMax().id())
        val second = longArrayOf(negative.rangeMin().id(), negative.rangeMax().id())
        val bounds = CellBounds(second, first + second)

        val tiles = CoverageGeometry.byTile(bounds)
        assertEquals(listOf(positive.id(), negative.id()), tiles.keys.toList())
        assertEquals(CellBounds(longArrayOf(), first), tiles.getValue(positive.id()))
        assertEquals(CellBounds(second, second), tiles.getValue(negative.id()))
    }

    @Test fun cappedRefinementKeepsTheUnresolvedPartOfALongArc() {
        val end = Math.toDegrees(100_000.0 / 6_371_008.8)
        val bounds = CoverageGeometry.cover(listOf(listOf(TrackPoint(0.0, 0.0), TrackPoint(0.0, end))))
        val (lower, upper) = CoverageGeometry.area(bounds)
        assertTrue("$lower .. $upper", 2_000_314.159265 in lower..upper)
        for (i in 0..16) assertTrue("Missing sixteenth $i", contains(bounds.outside, 0.0, end * i / 16))
        assertTrue(bounds.outside.size <= 16_384)
    }

    @Test fun denseCornerCreditsBothLegsWithoutFillingTheDiagonal() {
        val path = buildList {
            for (i in 0..75) add(TrackPoint(0.0, i * 0.001 / 75))
            for (i in 1..75) add(TrackPoint(i * 0.001 / 75, 0.001))
        }
        val bounds = CoverageGeometry.cover(listOf(path))
        assertTrue(contains(bounds.inside, 0.0, 0.0004))
        assertTrue(contains(bounds.inside, 0.0008, 0.001))
        assertFalse(contains(bounds.outside, 0.0005, 0.0005))
    }

    @Test fun areaUsesTheIndividualCellNotItsLevelAverage() {
        val id = leaf(1.0, 1.0).parent(2).id()
        // This face-0 cell projects the rectangle [0, 5/12]^2 at x=1 onto the unit sphere.
        val u = 5.0 / 12
        val steradians = Math.atan2(u * u, Math.sqrt(1 + 2 * u * u))
        val expected = steradians * 6_371_008.8 * 6_371_008.8
        val (lower, upper) = CoverageGeometry.area(CellBounds(longArrayOf(id), longArrayOf(id)))
        assertEquals(expected, lower, expected * 1e-12)
        assertEquals(lower, upper, 0.0)
    }

    private fun leaf(lat: Double, lon: Double): S2CellId = S2CellId.fromLatLng(S2LatLng.fromDegrees(lat, lon))

    private fun contains(ids: LongArray, lat: Double, lon: Double): Boolean {
        val target = leaf(lat, lon)
        return ids.any { S2CellId(it).contains(target) }
    }
}
