package dev.miao.locus

import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView

@RunWith(AndroidJUnit4::class)
class VisitMapTest {
    @Test fun syncDrawsOnlyDotsAtValidFixesWithoutConnectingConsecutiveFixes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "map-test-${java.util.UUID.randomUUID()}.db"
        val store = VisitStore(context, name)
        val revision = mutableLongStateOf(0)
        val lat = 420800000
        val west = -994350000
        fun sample(tow: Int, offset: Int, valid: Boolean = true) =
            navPvtFrame(tow, lat, west + offset, flags = if (valid) 1 else 0)
        val start = sample(1000, 0) + sample(1200, 4000)
        val end = sample(1400, 8000, false) + sample(1600, 24000) + sample(1800, 28000)
        fun import(total: ByteArray) = runBlocking {
            store.importSegment(Segment("20250616T120000Z.UBX", total.size.toLong())) { offset, sink ->
                sink.write(total, offset.toInt(), total.size - offset.toInt())
            }
        }
        try {
            import(start)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                var map: MapLibreMap? = null
                lateinit var root: ComposeView
                scenario.onActivity { activity ->
                    root = ComposeView(activity)
                    activity.setContentView(root)
                    val offline = MapProvider(MapLayer.TERRAIN, AtlasReason.NO_NETWORK)
                    root.setContent { VisitMap(store, revision.longValue, offline, Modifier.fillMaxSize()) }
                }
                scenario.await("Offline map style did not load") {
                    if (map == null) root.findMap()?.getMapAsync { map = it }
                    map?.style?.getLayer("fix-dots") != null
                }
                fun position(offset: Int) = LatLng(lat / 1e7, (west + offset) / 1e7)
                fun visible(layer: String, offset: Int): Boolean {
                    val atlas = checkNotNull(map)
                    val p = atlas.projection.toScreenLocation(position(offset))
                    return atlas.queryRenderedFeatures(RectF(p.x-2, p.y-2, p.x+2, p.y+2), layer).isNotEmpty()
                }
                scenario.onActivity { map!!.moveCamera(CameraUpdateFactory.newLatLngZoom(position(14000), 16.0)) }
                scenario.await("No dots at saved fixes") { visible("fix-dots", 0) && visible("fix-dots", 4000) && visible("land", 2000) }
                scenario.onActivity {
                    assertFalse("Consecutive fixes must not be connected", visible("fix-dots", 2000))
                    assertFalse(visible("fix-dots", 24000))
                }
                import(start + end)
                scenario.onActivity { revision.longValue++ }
                scenario.await("New fixes did not appear after sync") { visible("fix-dots", 24000) && visible("fix-dots", 28000) }
                scenario.onActivity {
                    assertTrue(visible("fix-dots", 0))
                    assertFalse("Invalid fix was drawn", visible("fix-dots", 8000))
                    assertFalse("New consecutive fixes must not be connected", visible("fix-dots", 26000))
                }
            }
        } finally {
            store.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun offlineMapShowsCityNamesAndStreetDetailAtTheRequestedLocation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "map-test-${java.util.UUID.randomUUID()}.db"
        val store = VisitStore(context, name)
        val boston = Visit(42.360614, -71.057402)
        val camera = VisitCamera(lat = 40.75, lon = -73.98, zoom = 7.0)
        val automation = instrumentation.uiAutomation
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var root: ComposeView
                var map: MapLibreMap? = null
                scenario.onActivity { activity ->
                    root = ComposeView(activity)
                    activity.setContentView(root)
                    val offline = MapProvider(MapLayer.TERRAIN, AtlasReason.NO_NETWORK)
                    root.setContent {
                        MapHome(LogScreenState(), false, CoverageState.Updating, device = {}, layers = {}, coverage = {},
                            meanCno = null, locate = { camera.centerOn(boston) }) {
                            VisitMap(store, 0, offline, Modifier.fillMaxSize(), camera = camera)
                        }
                    }
                }
                scenario.await("City names must appear without any saved travel") {
                    val view = root.findMap() ?: return@await false
                    if (map == null) view.getMapAsync { map = it }
                    val atlas = map ?: return@await false
                    if (atlas.style == null) return@await false
                    val screen = RectF(0f, 0f, view.width.toFloat(), view.height.toFloat())
                    atlas.queryRenderedFeatures(screen, "city-label").any { !it.getStringProperty("name").isNullOrBlank() }
                }
                fun locationButton(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
                    if (node.contentDescription?.toString() == "Current location")
                        return generateSequence(node) { it.parent }.firstOrNull { it.isClickable }
                    for (i in 0 until node.childCount) node.getChild(i)?.let { child ->
                        locationButton(child)?.let { return it }
                    }
                    return null
                }
                val button = checkNotNull(automation.rootInActiveWindow?.let(::locationButton)) { "Missing Current location button" }
                assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                val target = LatLng(boston.lat, boston.lon)
                scenario.await("Current location must center the map on the requested fix") {
                    val pos = map!!.cameraPosition
                    pos.target?.distanceTo(target)?.let { it < 5 } == true && pos.zoom >= 12
                }
                scenario.onActivity { map!!.moveCamera(CameraUpdateFactory.zoomTo(15.0)) }
                scenario.await("Expected local street names in downtown Boston") {
                    val atlas = checkNotNull(map)
                    val p = atlas.projection.toScreenLocation(target)
                    val nearby = RectF(p.x - 160f, p.y - 160f, p.x + 160f, p.y + 160f)
                    atlas.queryRenderedFeatures(nearby, "corridor-road-label").any { !it.getStringProperty("name").isNullOrBlank() }
                }
            }
        } finally {
            store.close()
            context.deleteDatabase(name)
        }
    }


    private fun ActivityScenario<MainActivity>.await(message: String, check: (MainActivity) -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 45000
        do {
            var passed = false
            onActivity { passed = check(it) }
            if (passed) return
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < end)
        throw AssertionError(message)
    }

    private fun View.findMap(): MapView? {
        if (this is MapView) return this
        if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).findMap()?.let { return it }
        return null
    }
}
