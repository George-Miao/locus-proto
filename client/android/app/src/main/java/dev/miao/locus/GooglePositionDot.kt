package dev.miao.locus

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.Marker
import com.google.android.gms.maps.model.MarkerOptions
import kotlin.math.roundToInt

@Composable
internal fun GooglePositionDot(map: GoogleMap?, latest: Visit?, onRendererFailure: () -> Unit) {
    if (map == null || latest == null) return
    val density = LocalDensity.current.density
    val reportFailure by rememberUpdatedState(onRendererFailure)
    var marker by remember(map, density) { mutableStateOf<Marker?>(null) }

    DisposableEffect(map, density) {
        // The position dot is the only marker. Suppress the SDK's default tap-to-center action.
        renderDot(reportFailure) { map.setOnMarkerClickListener { true } }
        onDispose {
            renderDot(reportFailure) { marker?.remove() }
            renderDot(reportFailure) { map.setOnMarkerClickListener(null) }
        }
    }
    LaunchedEffect(map, density, latest) {
        renderDot(reportFailure) {
            val position = LatLng(latest.lat, latest.lon)
            val existing = marker
            if (existing != null) {
                existing.position = position
            } else {
                marker = checkNotNull(map.addMarker(MarkerOptions().position(position).anchor(0.5f, 0.5f)
                    .icon(BitmapDescriptorFactory.fromBitmap(positionIcon(density))).zIndex(2f)))
            }
        }
    }
}

private fun positionIcon(density: Float): Bitmap {
    val size = (18f * density).roundToInt().coerceAtLeast(1)
    val radius = size / 2f
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(radius, radius, radius,
            intArrayOf(Color.argb(190, 156, 206, 255), Color.argb(0, 156, 206, 255)),
            floatArrayOf(2f / 3f, 1f), Shader.TileMode.CLAMP)
    }
    canvas.drawCircle(radius, radius, radius, paint)
    paint.shader = null
    paint.color = Color.rgb(66, 145, 255)
    canvas.drawCircle(radius, radius, radius * 2f / 3f, paint)
    return bitmap
}

private inline fun renderDot(onFailure: () -> Unit, action: () -> Unit) {
    try {
        action()
    } catch (_: RuntimeException) {
        onFailure()
    }
}
