package dev.miao.locus

import android.content.ComponentCallbacks
import android.content.res.Configuration
import android.graphics.Insets
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.MultiPoint
import org.maplibre.geojson.Point

private val controlsTop = 64.dp
private val controlsBottom = 76.dp

@Composable
internal fun VisitMap(
    store: VisitStore, revision: Long, provider: MapProvider, modifier: Modifier = Modifier,
    camera: VisitCamera = rememberVisitCamera(),
) {
    var latest by remember(store) { mutableStateOf<Visit?>(null) }
    var loaded by remember(store) { mutableStateOf(false) }
    LaunchedEffect(store, revision) {
        latest = withContext(Dispatchers.IO) { store.latest() }
        loaded = true
    }
    val safe = WindowInsets.safeDrawing
    val direction = LocalLayoutDirection.current
    val padding = with(LocalDensity.current) {
        Insets.of(safe.getLeft(this, direction), safe.getTop(this) + controlsTop.roundToPx(),
            safe.getRight(this, direction), safe.getBottom(this) + controlsBottom.roundToPx())
    }
    val offline = provider.atlasReason != null
    Box(modifier.background(Color(0xff303e34))) {
        if (provider.needsGoogle) key(provider) { GoogleVisitMap(store, revision, provider, camera, latest, padding) }
        if (offline) OfflineVisitMap(store, revision, camera, latest)
        if (loaded && latest == null) {
            Text("No saved positions", modifier = Modifier.align(Alignment.BottomStart).safeDrawingPadding()
                .padding(start = 14.dp, bottom = controlsBottom + 6.dp)
                .background(Color(0xe8212c25), MaterialTheme.shapes.extraSmall)
                .padding(horizontal = 8.dp, vertical = 3.dp),
                color = Color(0xffd4dfd7), style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
internal fun rememberVisitCamera() = rememberSaveable(saver = VisitCamera.saver) { VisitCamera() }

// Keep the same center and scale across both SDKs. Zoom here uses 256 dp world tiles.
internal class VisitCamera(var lat: Double = 25.0, var lon: Double = 12.0, var zoom: Double = 2.1,
    var mayCenter: Boolean = true) {
    var atlasMoving by mutableStateOf(false)
    var requestedCenter by mutableStateOf<Visit?>(null)
        private set

    fun centerOn(fix: Visit) {
        mayCenter = false
        requestedCenter = fix
    }

    fun centered() { requestedCenter = null }

    companion object {
        val saver = listSaver<VisitCamera, Any>(
            save = { listOf(it.lat, it.lon, it.zoom, it.mayCenter) },
            restore = { VisitCamera(it[0] as Double, it[1] as Double, it[2] as Double, it[3] as Boolean) },
        )
    }
}

@Composable
private fun OfflineVisitMap(store: VisitStore, revision: Long, camera: VisitCamera, latest: Visit?) {
    val context = LocalContext.current
    val view = remember(context) {
        OfflineAtlas.initialize(context)
        val options = MapLibreMapOptions.createFromAttributes(context)
            .camera(CameraPosition.Builder().target(LatLng(camera.lat, camera.lon)).zoom(camera.zoom - 1).build())
            .minZoomPreference(0.0).maxZoomPreference(19.0)
            .textureMode(true).rotateGesturesEnabled(false).tiltGesturesEnabled(false)
            .compassEnabled(false).attributionEnabled(false).logoEnabled(false)
            .setPrefetchZoomDelta(0)
            .foregroundLoadColor(android.graphics.Color.rgb(71, 101, 111))
        MapView(context, options).apply { contentDescription = "Visited map"; onCreate(null) }
    }
    var style by remember(view) { mutableStateOf<Style?>(null) }
    var viewport by remember(view) { mutableStateOf<MapViewport?>(null) }
    val currentRevision by rememberUpdatedState(revision)

    var map by remember(view) { mutableStateOf<MapLibreMap?>(null) }
    MapLifecycle(view, view::onStart, view::onResume, view::onPause, view::onStop, view::onDestroy, view::onLowMemory)
    DisposableEffect(view) {
        var active = true
        var layoutListener: View.OnLayoutChangeListener? = null
        view.getMapAsync { ready ->
            if (!active) return@getMapAsync
            map = ready
            val bounds = DoubleArray(4)
            fun capture() {
                if (style == null || view.width == 0 || view.height == 0) return
                val position = ready.cameraPosition
                position.target?.let { camera.lat = it.latitude; camera.lon = it.longitude }
                camera.zoom = position.zoom + 1
                ready.projection.getVisibleCoordinateBounds(bounds)
                viewport = MapViewport.fromUnwrapped(bounds[2], bounds[3], bounds[0], bounds[1])
            }
            ready.addOnCameraMoveStartedListener { cause ->
                if (active) {
                    camera.atlasMoving = true
                    if (cause == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) camera.mayCenter = false
                    viewport = null
                }
            }
            ready.addOnCameraIdleListener {
                if (active) {
                    capture()
                    camera.atlasMoving = false
                }
            }
            layoutListener = View.OnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
                if (r - l != oldR - oldL || b - t != oldB - oldT) capture()
            }.also(view::addOnLayoutChangeListener)
            ready.setStyle("asset://atlas/style.json") { loaded -> if (active) { style = loaded; capture() } }
        }
        onDispose {
            active = false
            camera.atlasMoving = false
            layoutListener?.let(view::removeOnLayoutChangeListener)
        }
    }
    LaunchedEffect(map, style, camera.requestedCenter) {
        val ready = map ?: return@LaunchedEffect
        val fix = camera.requestedCenter ?: return@LaunchedEffect
        if (style == null) return@LaunchedEffect
        ready.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(fix.lat, fix.lon), maxOf(12.0, ready.cameraPosition.zoom)))
        camera.centered()
    }
    LaunchedEffect(map, latest) {
        val ready = map ?: return@LaunchedEffect
        val fix = latest ?: return@LaunchedEffect
        if (camera.mayCenter) {
            camera.mayCenter = false
            ready.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(fix.lat, fix.lon), 12.0))
        }
    }
    LaunchedEffect(style, latest) {
        val source = style?.getSourceAs<GeoJsonSource>("latest-fix") ?: return@LaunchedEffect
        if (latest == null) source.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
        else source.setGeoJson(Point.fromLngLat(latest.lon, latest.lat))
    }
    LaunchedEffect(store, style) {
        val source = style?.getSourceAs<GeoJsonSource>("visits") ?: return@LaunchedEffect
        // collectLatest cancels before publishing and waits for the previous read. Panning or
        // a burst of sync completions cannot build an unbounded queue of SQLite reads.
        snapshotFlow { viewport to currentRevision }.collectLatest { (area, queriedRevision) ->
            if (area == null) return@collectLatest
            val dots = withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                MultiPoint.fromLngLats(buildList {
                    store.forEachFix(area) { lat, lon ->
                        job.ensureActive()
                        add(Point.fromLngLat(lon, lat))
                    }
                })
            }
            if (viewport == area && currentRevision == queriedRevision) source.setGeoJson(dots)
        }
    }

    key(view) { AndroidView(factory = { view }, modifier = Modifier.fillMaxSize().testTag("visit-map")) }
}


@Composable
internal fun MapLifecycle(view: View, start: () -> Unit, resume: () -> Unit, pause: () -> Unit, stop: () -> Unit,
    destroy: () -> Unit, lowMemory: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(view, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> start()
                Lifecycle.Event.ON_RESUME -> resume()
                Lifecycle.Event.ON_PAUSE -> pause()
                Lifecycle.Event.ON_STOP -> stop()
                else -> Unit
            }
        }
        val memory = object : ComponentCallbacks {
            override fun onConfigurationChanged(config: Configuration) = Unit
            override fun onLowMemory() = lowMemory()
        }
        val app = view.context.applicationContext
        app.registerComponentCallbacks(memory)
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            app.unregisterComponentCallbacks(memory)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) pause()
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) stop()
            destroy()
        }
    }
}
