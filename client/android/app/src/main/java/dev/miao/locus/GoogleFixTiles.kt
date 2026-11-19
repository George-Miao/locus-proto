package dev.miao.locus

import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.atanh
import kotlin.math.sin
import kotlin.math.sinh

// Google displays a tile at 256 dp; a 2x raster keeps small dots sharp on dense screens.
private const val TILE_PX = 512
private const val MERCATOR_LIMIT = 85.0511287798066

internal val fogColor = Color.argb(156, 34, 30, 33)

internal class GoogleFixTiles(private val store: VisitStore) {
    // Null means solid fog. All empty cells share one texture in the renderer.
    fun bitmap(x: Int, y: Int, zoom: Int, checkActive: () -> Unit = {}): Bitmap? {
        // Radius in 2x tile pixels. Keep regional paths fine without losing a single fix at street scale.
        val radius = 1.5f + (zoom - 9).coerceIn(0, 8) * 0.3f
        val world = Math.scalb(TILE_PX.toDouble(), zoom)
        val left = x.toDouble() * TILE_PX
        val top = y.toDouble() * TILE_PX
        fun longitude(px: Double) = px / world * 360.0 - 180.0
        fun latitude(py: Double) = Math.toDegrees(atan(sinh(PI * (1.0 - 2.0 * py / world))))

        // Include every dot whose rim can land on the tile, not just centers inside it.
        // Polar fixes are clamped to the Mercator edge, so include them in the polar rows.
        val bottom = top + TILE_PX
        val extent = MapViewport.fromUnwrapped(
            if (bottom == world) -90.0 else latitude(bottom + radius), longitude(left - radius),
            if (top == 0.0) 90.0 else latitude(top - radius), longitude(left + TILE_PX + radius),
        )

        var image: FogTile? = null
        store.forEachFix(extent) { lat, lon ->
            checkActive()
            val tile = image ?: FogTile(radius).also { image = it }
            val clamped = Math.toRadians(lat.coerceIn(-MERCATOR_LIMIT, MERCATOR_LIMIT))
            val py = ((0.5 - atanh(sin(clamped)) / (2.0 * PI)) * world - top).toFloat()
            var px = (lon + 180.0) / 360.0 * world - left
            if (px < -radius) px += world else if (px > TILE_PX + radius) px -= world
            tile.dot(px.toFloat(), py)
            // At zoom zero one tile contains BOTH sides of the dateline.
            if (zoom == 0) {
                if (px < radius) tile.dot((px + world).toFloat(), py)
                else if (px > TILE_PX - radius) tile.dot((px - world).toFloat(), py)
            }
        }
        return image?.bitmap
    }
}

private class FogTile(private val radius: Float) {
    val bitmap = Bitmap.createBitmap(TILE_PX, TILE_PX, Bitmap.Config.ARGB_8888).apply { eraseColor(fogColor) }
    private val canvas = Canvas(bitmap)
    // Keep some map detail inside each fix, even over a black road sign.
    private val trail = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(204, 211, 249, 226)
        blendMode = BlendMode.SRC
    }

    fun dot(x: Float, y: Float) {
        canvas.drawCircle(x, y, radius, trail)
    }
}
