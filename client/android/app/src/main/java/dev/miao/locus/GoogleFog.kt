package dev.miao.locus

import android.graphics.Bitmap
import com.google.android.gms.maps.model.LatLngBounds
import kotlin.math.PI
import kotlin.math.asinh
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.tan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val ROOT_ZOOM = 2

internal data class FogCell(val x: Int, val y: Int, val z: Int) {
    fun parent() = FogCell(x / 2, y / 2, z - 1)
    fun child(i: Int) = FogCell(2 * x + i % 2, 2 * y + i / 2, z + 1)
}

private val roots = (0 until 16).map { FogCell(it % 4, it / 4, ROOT_ZOOM) }

internal fun fogCover(visited: Sequence<FogCell>): Set<FogCell> {
    val leaves = roots.toMutableSet()
    val split = mutableSetOf<FogCell>()
    for (cell in visited) {
        var node = cell
        while (node.z > ROOT_ZOOM) {
            node = node.parent()
            if (!split.add(node)) break
            for (i in 0..3) leaves.add(node.child(i))
        }
    }
    leaves.removeAll(split)
    return leaves
}

// Include the neighboring row and column so small pans keep their recorded fixes.
internal fun fogWindow(bounds: LatLngBounds, zoom: Float, worldVisible: Boolean): Set<FogCell> {
    val z = zoom.roundToInt().coerceIn(ROOT_ZOOM, 21)
    val n = 1 shl z
    fun row(lat: Double) = floor((1 - asinh(tan(Math.toRadians(lat.coerceIn(-85.051129, 85.051129)))) / PI) * n / 2).toInt().coerceIn(0, n - 1)
    fun col(lon: Double) = floor((lon + 180) / 360 * n).toInt().coerceIn(0, n - 1)
    val first = col(bounds.southwest.longitude) - 1
    val last = col(bounds.northeast.longitude) + 1 + if (bounds.northeast.longitude < bounds.southwest.longitude) n else 0
    val cols = if (worldVisible || last - first + 1 >= n) 0 until n else first..last
    return buildSet {
        for (y in (row(bounds.northeast.latitude) - 1).coerceAtLeast(0)..(row(bounds.southwest.latitude) + 1).coerceAtMost(n - 1)) {
            for (x in cols) add(FogCell(x and (n - 1), y, z))
        }
    }
}

// Keep the previous cover in place until all visible fix textures are ready.
internal class GoogleFog(private val view: GoogleFogView, store: VisitStore) {
    private val tiles = GoogleFixTiles(store)
    private var images: Map<FogCell, Bitmap?> = emptyMap()
    private var lastRevision: Long? = null

    suspend fun update(window: Set<FogCell>, revision: Long) {
        if (revision == lastRevision && window == images.keys) return
        val previous = if (revision == lastRevision) images else emptyMap()
        val missing = window - previous.keys
        val fresh = withContext(Dispatchers.IO) {
            missing.associateWith { cell ->
                ensureActive()
                tiles.bitmap(cell.x, cell.y, cell.z) { ensureActive() }
            }
        }
        val next = window.associateWith { cell -> fresh[cell] ?: previous[cell] }
        val visited = next.asSequence().filter { it.value != null }.map { it.key }
        view.display(if (next.values.any { it != null }) fogCover(visited) else emptySet(), next)
        images = next
        lastRevision = revision
    }
}
