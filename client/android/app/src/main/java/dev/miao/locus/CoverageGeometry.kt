package dev.miao.locus

import com.google.common.geometry.S2Cell
import com.google.common.geometry.S2CellId
import com.google.common.geometry.S2CellUnion
import com.google.common.geometry.S2LatLng
import com.google.common.geometry.S2Point
import com.google.common.geometry.S2Predicates
import com.google.common.geometry.S2Projections
import kotlin.math.sin
import kotlin.math.sqrt

internal data class TrackPoint(val lat: Double, val lon: Double)

/** Two normalized S2 cell unions, with inside contained in outside. Treat the arrays as read-only. */
internal data class CellBounds(val inside: LongArray, val outside: LongArray) {
    override fun equals(other: Any?): Boolean = other is CellBounds &&
        inside.contentEquals(other.inside) && outside.contentEquals(other.outside)

    override fun hashCode(): Int = 31 * inside.contentHashCode() + outside.contentHashCode()
}

private const val EARTH_RADIUS_M = 6_371_008.8
private const val BUFFER_M = 10.0
private const val MAX_LEVEL = 26
private const val MAX_LEAVES = 16_384
private const val TARGET_RELATIVE_GAP = 0.10
private val emptyIds = LongArray(0)

internal object CoverageGeometry {
    // Bump when the sphere, buffer, certification or refinement policy changes.
    const val VERSION: Int = 1
    const val TILE_LEVEL: Int = 10

    /** Each input path is continuous; there is no arc between paths. Single fixes contribute disks. */
    fun cover(paths: List<List<TrackPoint>>, checkActive: () -> Unit = {}): CellBounds {
        val region = BufferedPaths(paths)
        if (region.allEdges.isEmpty()) return CellBounds(emptyIds, emptyIds)
        val inside = ArrayList<S2CellId>()
        var boundary = ArrayList<Boundary>()
        for (face in 0 until 6) region.classify(S2CellId.fromFace(face), region.allEdges, inside, boundary)

        var measuredInside = 0
        var insideArea = 0.0
        while (boundary.isNotEmpty() && boundary[0].cell.level() < MAX_LEVEL) {
            if (inside.isNotEmpty()) {
                while (measuredInside < inside.size) insideArea += S2Cell(inside[measuredInside++]).exactArea()
                // Only unresolved leaves contribute to the gap. Sum them directly: subtracting two
                // areas accumulated from the original whole-earth faces would lose precision.
                val gap = boundary.sumOf { S2Cell(it.cell).exactArea() }
                if (gap <= TARGET_RELATIVE_GAP * insideArea) break
            }

            val next = ArrayList<Boundary>(minOf(2 * boundary.size, MAX_LEAVES - inside.size))
            var i = 0
            // Replacing a leaf by four children can add at most three retained cells.
            while (i < boundary.size && inside.size + next.size + (boundary.size - i) + 3 <= MAX_LEAVES) {
                if ((i and 255) == 0) checkActive()
                val parent = boundary[i++]
                for (k in 0..3) region.classify(parent.cell.child(k), parent.edges, inside, next)
            }
            if (i < boundary.size) {
                // Unrefined cells remain in the outer cover, never silently dropped at a limit.
                next.addAll(boundary.subList(i, boundary.size))
                boundary = next
                break
            }
            boundary = next
        }
        val outside = ArrayList<S2CellId>(inside.size + boundary.size)
        outside.addAll(inside)
        for (leaf in boundary) outside.add(leaf.cell)
        return CellBounds(normalizedIds(inside), normalizedIds(outside))
    }

    fun union(parts: List<CellBounds>): CellBounds {
        val inside = ArrayList<S2CellId>(parts.sumOf { it.inside.size })
        val outside = ArrayList<S2CellId>(parts.sumOf { it.outside.size })
        for (part in parts) {
            for (id in part.inside) inside.add(S2CellId(id))
            for (id in part.outside) outside.add(S2CellId(id))
        }
        return CellBounds(normalizedIds(inside), normalizedIds(outside))
    }

    /** Actual spherical cell areas, not ID counts times an average area. Units are square metres. */
    fun area(bounds: CellBounds): Pair<Double, Double> {
        fun squareMetres(ids: LongArray) = ids.sumOf { S2Cell(S2CellId(it)).exactArea() } *
            (EARTH_RADIUS_M * EARTH_RADIUS_M)
        return squareMetres(bounds.inside) to squareMetres(bounds.outside)
    }

    /** Partition without changing either union, including cells coarser than the storage tile. */
    fun byTile(bounds: CellBounds): Map<Long, CellBounds> {
        val tiles = LinkedHashMap<Long, CellBounds>()
        splitByTile(bounds.outside) { tile, ids -> tiles[tile] = CellBounds(emptyIds, ids) }
        splitByTile(bounds.inside) { tile, ids -> tiles[tile] = CellBounds(ids, tiles.getValue(tile).outside) }
        return tiles
    }

    private inline fun splitByTile(ids: LongArray, emit: (Long, LongArray) -> Unit) {
        var i = 0
        while (i < ids.size) {
            val cell = S2CellId(ids[i])
            if (cell.level() < TILE_LEVEL) {
                for (tile in cell.childrenAtLevel(TILE_LEVEL)) emit(tile.id(), longArrayOf(tile.id()))
                i++
            } else {
                val tile = cell.parent(TILE_LEVEL)
                val start = i++
                // Normalized S2 IDs are unsigned and sorted. If the last ID is in this tile,
                // the whole remaining range belongs to it. Otherwise it bounds the scan.
                val end = tile.rangeMax().id().toULong()
                if (ids.last().toULong() <= end) i = ids.size
                else while (ids[i].toULong() <= end) i++
                emit(tile.id(), if (start == 0 && i == ids.size) ids else ids.copyOfRange(start, i))
            }
        }
    }

    private fun normalizedIds(ids: ArrayList<S2CellId>): LongArray {
        S2CellUnion.normalize(ids)
        return LongArray(ids.size) { ids[it].id() }
    }
}

private class Boundary(val cell: S2CellId, val edges: IntArray)
private enum class Hit { INSIDE, OUTSIDE, POSSIBLE }

// The center of a cell is a vertex of each child. The maximum child diameter bounds the
// distance from that center to EVERY point of the cell, not just to its four vertices.
// Distance to a path is 1-Lipschitz: d(center, path) +/- this radius brackets the whole cell.
private class DistanceLimits(level: Int) {
    val inner: Double
    val outer: Double
    val inner2: Double
    val outer2: Double
    init {
        val radius = S2Projections.PROJ.maxDiag.getValue(level + 1) + ANGLE_PAD
        val buffer = BUFFER_M / EARTH_RADIUS_M
        inner = 2 * sin(0.5 * maxOf(0.0, buffer - radius))
        outer = 2 * sin(0.5 * (buffer + radius))
        inner2 = inner * inner
        outer2 = outer * outer
    }
}

// Widen the uncertain band for rounded lat/lng vectors, cell centers, and chord conversions.
// 1e-12 radians is about 6 micrometres on Earth; the actual edge comparison is an S2 predicate.
private const val ANGLE_PAD = 1e-12
private val limits = Array(MAX_LEVEL + 1) { DistanceLimits(it) }

private class Arc(private val start: S2Point, private val end: S2Point) {
    // The entire minor arc is within this Euclidean chord distance of its start.
    private val span = sqrt(start.getDistance2(end)) + ANGLE_PAD

    fun classify(center: S2Point, limit: DistanceLimits): Hit {
        val d2 = center.getDistance2(start)
        val outerReach = limit.outer + span
        if (d2 > outerReach * outerReach) return Hit.OUTSIDE
        if (limit.inner > 0) {
            if (d2 <= limit.inner2) return Hit.INSIDE
            val innerReach = limit.inner + span
            if (d2 <= innerReach * innerReach &&
                S2Predicates.compareEdgeDistance(center, start, end, limit.inner2) <= 0) return Hit.INSIDE
        }
        if (d2 <= limit.outer2 ||
            S2Predicates.compareEdgeDistance(center, start, end, limit.outer2) <= 0) return Hit.POSSIBLE
        return Hit.OUTSIDE
    }
}

private class BufferedPaths(paths: List<List<TrackPoint>>) {
    private val arcs = buildList {
        for (path in paths) {
            val firstEdge = size
            var previous: S2Point? = null
            for (fix in path) {
                val point = S2LatLng.fromDegrees(fix.lat, fix.lon).toPoint()
                if (previous != null && point != previous) add(Arc(previous, point))
                previous = point
            }
            if (size == firstEdge && previous != null) add(Arc(previous, previous))
        }
    }
    val allEdges = IntArray(arcs.size) { it }
    private val scratch = IntArray(arcs.size)

    // Traverse once for all fixes in the chunk. Children inherit only those edges their parent
    // could not exclude. No re-covering and unioning a disk or an entire corridor per 5 Hz fix.
    fun classify(cell: S2CellId, edges: IntArray, inside: ArrayList<S2CellId>, boundary: ArrayList<Boundary>) {
        val center = cell.toPoint()
        val limit = limits[cell.level()]
        var n = 0
        for (i in edges) {
            when (arcs[i].classify(center, limit)) {
                Hit.INSIDE -> {
                    inside.add(cell)
                    return
                }
                Hit.OUTSIDE -> Unit
                Hit.POSSIBLE -> scratch[n++] = i
            }
        }
        if (n > 0) boundary.add(Boundary(cell, if (n == edges.size) edges else scratch.copyOf(n)))
    }
}
