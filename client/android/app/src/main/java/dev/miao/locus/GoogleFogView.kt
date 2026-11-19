package dev.miao.locus

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Rect
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.MapView
import kotlin.math.PI
import kotlin.math.asinh
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.tan

// The SDK draws its road shields above ground overlays. Draw above its map surface,
// but below its attribution and controls. This view has no touch or accessibility actions.
internal class GoogleFogView private constructor(context: Context) : View(context) {
    private var cover: Set<FogCell> = emptySet()
    private var tiles: Map<FogCell, Bitmap?> = emptyMap()
    private var world = 0.0
    private var west = 0.0
    private var north = 0.0
    private val center = Point()
    private val dest = Rect()
    private val fog = Paint().apply { color = fogColor }
    private val texture = Paint(Paint.FILTER_BITMAP_FLAG)

    fun display(cover: Set<FogCell>, tiles: Map<FogCell, Bitmap?>) {
        this.cover = cover
        this.tiles = tiles
        invalidate()
    }

    fun move(map: GoogleMap) {
        if (width == 0 || height == 0) return
        center.set(width / 2, height / 2)
        val at = map.projection.fromScreenLocation(center)
        world = 256.0 * resources.displayMetrics.density * Math.pow(2.0, map.cameraPosition.zoom.toDouble())
        val lat = Math.toRadians(at.latitude.coerceIn(-85.05112878, 85.05112878))
        west = center.x - (at.longitude + 180) / 360 * world
        north = center.y - (1 - asinh(tan(lat)) / PI) * 0.5 * world
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (world <= 0 || cover.isEmpty()) {
            canvas.drawColor(fogColor)
            return
        }
        val bottom = (north + world).roundToInt()
        if (north > 0) canvas.drawRect(0f, 0f, width.toFloat(), north.roundToInt().toFloat(), fog)
        if (bottom < height) canvas.drawRect(0f, bottom.toFloat(), width.toFloat(), height.toFloat(), fog)
        for (cell in cover) {
            val span = world / (1 shl cell.z)
            val top = (north + cell.y * span).roundToInt()
            val end = (north + (cell.y + 1) * span).roundToInt()
            if (end <= 0 || top >= height) continue
            var left = west + cell.x * span
            left += ceil((-left - span) / world) * world
            val image = tiles[cell]
            while (left < width) {
                dest.set(left.roundToInt(), top, (left + span).roundToInt(), end)
                if (dest.right > 0) {
                    if (image == null) canvas.drawRect(dest, fog) else canvas.drawBitmap(image, null, dest, texture)
                }
                left += world
            }
        }
    }

    companion object {
        fun attach(map: MapView): GoogleFogView {
            val surface = checkNotNull(map.renderSurface()) { "Google map surface unavailable" }
            val host = surface.parent as ViewGroup
            return GoogleFogView(map.context).also { fog ->
                fog.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                host.addView(fog, host.indexOfChild(surface) + 1, ViewGroup.LayoutParams(-1, -1))
            }
        }

        private fun View.renderSurface(): View? {
            if (this is TextureView || this is SurfaceView) return this
            if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).renderSurface()?.let { return it }
            return null
        }
    }
}
