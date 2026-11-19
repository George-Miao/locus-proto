package dev.miao.locus

import android.graphics.Color
import android.graphics.Insets
import android.view.View
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.GoogleMapOptions
import com.google.android.gms.maps.MapView
import com.google.android.gms.maps.model.CameraPosition
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.MapColorScheme
import kotlinx.coroutines.delay

private const val FRAME_TIMEOUT_MS = 12_000L
private const val FRAME_MOVING = -1
private const val FRAME_READY = -2

@Composable
internal fun GoogleVisitMap(store: VisitStore, revision: Long, provider: MapProvider, camera: VisitCamera, latest: Visit?,
    padding: Insets) {
    val context = LocalContext.current
    val initialCamera = remember(context, store, provider) { camera.googlePosition() }
    val view = remember(context, store, provider) {
        try {
            if (GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) != ConnectionResult.SUCCESS) null
            else {
                val type = checkNotNull(provider.layer.googleType)
                val options = GoogleMapOptions().mapType(type).mapColorScheme(MapColorScheme.LIGHT)
                    .backgroundColor(Color.rgb(91, 111, 100))
                    .camera(initialCamera)
                    .rotateGesturesEnabled(false).tiltGesturesEnabled(false).mapToolbarEnabled(false).zoomControlsEnabled(false)
                MapView(context, options).apply { contentDescription = "Visited map"; onCreate(null) }
            }
        } catch (_: RuntimeException) {
            null
        }
    }
    if (view == null) {
        LaunchedEffect(provider) { provider.rendererFailed() }
        return
    }
    MapLifecycle(view, { provider.render { view.onStart() } }, { provider.render { view.onResume() } },
        { provider.render { view.onPause() } }, { provider.render { view.onStop() } },
        { provider.render { view.onDestroy() } }, { provider.render { view.onLowMemory() } })
    var map by remember(view) { mutableStateOf<GoogleMap?>(null) }
    var fog by remember(view) { mutableStateOf<GoogleFog?>(null) }
    var window by remember(view) { mutableStateOf<Set<FogCell>?>(null) }
    val visible = provider.atlasReason == null
    val ownsCamera by rememberUpdatedState(visible)
    // Start the deadline before getMapAsync: a broken renderer may never even return a map.
    val frames = remember(view) { GoogleFrames() }
    val request = frames.request
    if (request >= 0) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(view, request, lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                delay(FRAME_TIMEOUT_MS)
                if (frames.request == request) provider.rendererFailed()
            }
        }
    }
    AndroidView(factory = { view }, modifier = Modifier.fillMaxSize(), update = {
        it.importantForAccessibility = if (visible) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    })
    DisposableEffect(view) {
        var active = true
        provider.render {
            view.getMapAsync { ready ->
                if (active) provider.render {
                    view.hideCredit("GoogleWatermark")
                    view.hideCredit("GoogleCopyrights")
                    val mask = GoogleFogView.attach(view)
                    fog = GoogleFog(mask, store)
                    ready.setOnCameraMoveListener { if (active) provider.render { mask.move(ready) } }
                    fun captureWindow() {
                        if (view.width <= 0 || view.height <= 0) return
                        mask.move(ready)
                        val zoom = ready.cameraPosition.zoom
                        val worldWidth = 256.0 * view.resources.displayMetrics.density * Math.pow(2.0, zoom.toDouble())
                        window = fogWindow(ready.projection.visibleRegion.latLngBounds, zoom, view.width >= worldWidth)
                    }
                    ready.setOnCameraMoveStartedListener { reason ->
                        if (active) {
                            if (ownsCamera && reason == GoogleMap.OnCameraMoveStartedListener.REASON_GESTURE) camera.mayCenter = false
                            window = null
                            frames.moving()
                        }
                    }
                    ready.setOnCameraIdleListener {
                        if (active) provider.render {
                            if (ownsCamera) camera.capture(ready.cameraPosition)
                            captureWindow()
                            frames.await(ready)
                        }
                    }
                    map = ready
                    captureWindow()
                    frames.await(ready)
                }
            }
        }
        onDispose {
            active = false
            frames.moving()
            // The view owns its listeners and overlays. Save the camera even if a gesture is in flight.
            if (ownsCamera) map?.let { provider.render { camera.capture(it.cameraPosition) } }
        }
    }
    LaunchedEffect(map, padding) {
        map?.let { provider.render { it.setPadding(padding.left, padding.top, padding.right, padding.bottom) } }
    }
    var requestedCamera by remember(view) { mutableStateOf(initialCamera) }
    if (provider.probing && request == FRAME_READY && !camera.atlasMoving) {
        LaunchedEffect(map, requestedCamera) {
            val ready = map ?: return@LaunchedEffect
            provider.render {
                val target = camera.googlePosition()
                if (requestedCamera == target) provider.rendererLoaded()
                else {
                    // The atlas moved during the retry. Load the new viewport before revealing Google.
                    requestedCamera = target
                    ready.moveCamera(CameraUpdateFactory.newCameraPosition(target))
                    frames.await(ready)
                }
            }
        }
    }
    LaunchedEffect(map, latest, visible, camera.requestedCenter) {
        val ready = map ?: return@LaunchedEffect
        if (!visible) return@LaunchedEffect
        val requested = camera.requestedCenter
        if (requested == null && !camera.mayCenter) return@LaunchedEffect
        provider.render {
            val update = if (requested != null) {
                CameraUpdateFactory.newLatLngZoom(LatLng(requested.lat, requested.lon), maxOf(13f, ready.cameraPosition.zoom))
            } else {
                val fix = latest ?: return@render
                CameraUpdateFactory.newLatLngZoom(LatLng(fix.lat, fix.lon), 13f)
            }
            ready.moveCamera(update)
            camera.mayCenter = false
            if (requested != null) camera.centered()
            camera.capture(ready.cameraPosition)
        }
    }
    LaunchedEffect(fog, window, revision, latest == null) {
        val cover = fog ?: return@LaunchedEffect
        val cells = window ?: return@LaunchedEffect
        try {
            cover.update(if (latest == null) emptySet() else cells, revision)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            provider.rendererFailed()
        }
    }
    GooglePositionDot(map, latest, provider::rendererFailed)
}

private fun MapView.hideCredit(tag: String) {
    val credit = findViewWithTag<View>(tag) ?: return
    // The renderer changes visibility when the map area changes.
    credit.alpha = 0f
    credit.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

private class GoogleFrames {
    var request by mutableIntStateOf(0)
        private set
    private var generation = 0

    fun moving() { request = FRAME_MOVING }

    fun await(ready: GoogleMap) {
        val token = ++generation
        request = token
        ready.setOnMapLoadedCallback { if (request == token) request = FRAME_READY }
    }
}

private fun VisitCamera.googlePosition() = CameraPosition.fromLatLngZoom(LatLng(lat, lon), zoom.toFloat())

private fun VisitCamera.capture(position: CameraPosition) {
    lat = position.target.latitude
    lon = position.target.longitude
    zoom = position.zoom.toDouble()
}

// SDK lifecycle and binder calls can also fail synchronously, before a frame deadline.
private inline fun MapProvider.render(action: () -> Unit) {
    try {
        action()
    } catch (_: RuntimeException) {
        rendererFailed()
    }
}
