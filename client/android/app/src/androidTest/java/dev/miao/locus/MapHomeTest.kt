package dev.miao.locus

import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MapHomeTest {
    @Test fun floatingControlsLeaveTheMapInteractiveDuringSync() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val mapTaps = AtomicInteger()
        val mapTapped = CountDownLatch(1)
        val settingsOpened = CountDownLatch(1)
        val sync = LogScreenState(connection = Connection.LINKED, phase = Phase.SYNCING,
            transferProgress = TransferProgress(4_000, 1_000, 2_000))
        ActivityScenario.launch(MainActivity::class.java).use { scene ->
            lateinit var map: View
            scene.onActivity { activity ->
                map = View(activity).apply { setOnClickListener { mapTaps.incrementAndGet(); mapTapped.countDown() } }
                activity.setContentView(ComposeView(activity).apply {
                    setContent {
                        LocusTheme {
                            MapHome(sync, false, CoverageState.Updating, settingsOpened::countDown, {}, {},
                                meanCno = 38, locate = {}) {
                                AndroidView(factory = { map }, modifier = Modifier.fillMaxSize())
                            }
                        }
                    }
                })
            }
            var signal: Rect? = null
            fun findSync(node: AccessibilityNodeInfo): Rect? {
                if (!node.isClickable && node.contentDescription?.toString() == "GPS signal: 38 dB-Hz")
                    signal = Rect().also(node::getBoundsInScreen)
                if (node.isClickable && node.stateDescription?.toString() == "USB connected, Syncing, 25%")
                    return Rect().also(node::getBoundsInScreen)
                for (i in 0 until node.childCount) node.getChild(i)?.let { child -> findSync(child)?.let { return it } }
                return null
            }
            val end = SystemClock.uptimeMillis() + 5_000
            var status: Rect? = null
            while (status == null && SystemClock.uptimeMillis() < end) {
                status = inst.uiAutomation.rootInActiveWindow?.let(::findSync)
                if (status == null) SystemClock.sleep(50)
            }
            val button = checkNotNull(status) { "USB status button did not expose sync progress" }
            assertTrue("GPS signal must appear to the left of the connection button", checkNotNull(signal).right <= button.left)
            fun tap(x: Int, y: Int) {
                val start = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x.toFloat(), y.toFloat(), 0)
                    try {
                        event.source = InputDevice.SOURCE_TOUCHSCREEN
                        inst.sendPointerSync(event)
                    } finally { event.recycle() }
                }
            }
            val bounds = Rect()
            scene.onActivity { map.getGlobalVisibleRect(bounds) }
            tap(bounds.centerX(), bounds.centerY())
            assertTrue("Map tap intercepted by the overlay", mapTapped.await(2, TimeUnit.SECONDS))
            tap(button.centerX(), button.centerY())
            assertTrue("Sync ring intercepted the status tap", settingsOpened.await(2, TimeUnit.SECONDS))
            assertEquals(1, mapTaps.get())
        }
    }
}
