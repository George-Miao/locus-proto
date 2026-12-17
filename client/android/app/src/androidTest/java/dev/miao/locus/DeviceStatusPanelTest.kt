package dev.miao.locus

import android.os.SystemClock
import android.text.format.Formatter
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ScrollView
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceStatusPanelTest {
    @Test fun prefersFreshUsbThenShowsOnlyReadingsFromTheBluetoothBoard() {
        val usb = LogScreenState(phase = Phase.READY, connection = Connection.LINKED,
            usbStatus = DeviceStatus(GaugeStatus(73, 3910, -5), GnssStatus(3, true, 12, 1250),
                2, 38, RecorderState.RECORDING, 3_000_000_123L,
                BoardPosition(-338_688_200, -701_234_567, -12_345, 2), capacity = StorageCapacity(200_000_000, 800_000_000)),
            usbStatusAt = 10_000)
        val bluetooth = DeviceStatus(null, null, 42, 27, RecorderState.UNAVAILABLE, 0)
        var bluetoothAt by mutableLongStateOf(10_200L)
        var now by mutableStateOf<Long?>(10_200L)
        ActivityScenario.launch(MainActivity::class.java).use { scene ->
            scene.onActivity { activity ->
                activity.showPanel { DeviceStatusPanel(usb, true, bluetooth, bluetoothAt, 0, 0, 0, 91, now) }
            }
            assertPanel(shows = listOf("Source: USB", "Battery\n73%", "Voltage: 3910 mV", "Estimated change: -1.040 %/h",
                "GNSS\n3D fix", "Satellites used: 12", "Horizontal accuracy: 1.250 m", "Mean C/N0: 38 dB-Hz",
                "Position\n(-33.8688200, -70.1234567)", "Altitude (MSL): -12.345 m",
                "NAV-PVT age at report: 0.2 s", "SD recorder\nRecording", "Recorded this boot: 3000000123", quarterUsed()),
                hides = listOf("91%", "27 dB-Hz"))
            scene.onActivity { bluetoothAt = 17_000; now = 17_000 }
            assertPanel(shows = listOf("Source: Bluetooth", "Battery\nUnavailable", "GNSS\nStale NAV-PVT", "Position\nUnavailable",
                "NAV-PVT age at report: 4.2 s", "Mean C/N0: 27 dB-Hz", "SD recorder\nUnavailable", "Recorded this boot: 0"),
                hides = listOf("3910 mV", "91%", "Horizontal accuracy", "Satellites used", "Position\n(", "Altitude (MSL):", "Space used:"))
            scene.onActivity { now = 24_000 }
            assertPanel(shows = listOf("Readings expired", "Bluetooth battery: 91% (last reported)"),
                hides = listOf("Source: USB", "Source: Bluetooth", "GNSS\n", "SD recorder\n"))
            scene.onActivity { now = null }
            assertPanel(shows = listOf("Readings paused"), hides = listOf("91%", "GNSS\n", "SD recorder\n"))
        }
    }

    @Test fun distinguishesNoFixFromMissingPvtAndBatteryOnlyFromDisconnected() {
        val noFix = DeviceStatus(GaugeStatus(0, 3100, 0), GnssStatus(0, false, 0, 50_000),
            0, null, RecorderState.READY, 0)
        var usb by mutableStateOf(LogScreenState(phase = Phase.READY, connection = Connection.LINKED,
            usbStatus = noFix, usbStatusAt = 5_000))
        var bluetoothConnected by mutableStateOf(false)
        ActivityScenario.launch(MainActivity::class.java).use { scene ->
            scene.onActivity { activity ->
                activity.showPanel { DeviceStatusPanel(usb, bluetoothConnected, null, 0, 0, 0, 0, 23, 5_100) }
            }
            assertPanel(shows = listOf("Battery\n0%", "Voltage: 3100 mV", "GNSS\nNo fix", "Satellites used: 0",
                "Position\nUnavailable", "Mean C/N0: Unavailable", "SD recorder\nReady - waiting for records or UTC"),
                hides = listOf("Horizontal accuracy", "Position\n(", "Altitude (MSL):", "Space used:"))
            scene.onActivity { usb = usb.copy(usbStatus = noFix.copy(gnss = null, pvtAgeDs = null)) }
            assertPanel(shows = listOf("GNSS\nNo NAV-PVT received"), hides = listOf("Satellites used", "NAV-PVT age"))
            scene.onActivity { usb = usb.copy(usbStatus = noFix.copy(gnss = null, pvtAgeDs = 1)) }
            assertPanel(shows = listOf("GNSS\nFix type unavailable", "NAV-PVT age at report: 0.1 s"),
                hides = listOf("Satellites used", "Stale NAV-PVT"))
            scene.onActivity { usb = usb.copy(usbStatus = null, usbStatusUnsupported = true); bluetoothConnected = true }
            assertPanel(shows = listOf("USB status unavailable", "Bluetooth battery: 23% (last reported)"),
                hides = listOf("GNSS\n", "SD recorder\n"))
            scene.onActivity { usb = LogScreenState(); bluetoothConnected = false }
            assertPanel(shows = listOf("Not connected"),
                hides = listOf("23%", "Source:", "GNSS\n", "SD recorder\n"))
        }
    }

    @Test fun bluetoothPositionExpiresIndependentlyAndDoesNotSupplyMissingUsbFields() {
        val fix = DeviceStatus(null, GnssStatus(2, true, 6, 800), 10, null, RecorderState.READY, 0)
        val bluetooth = fix.copy(position = BoardPosition(0, 0, null, 10))
        var usb by mutableStateOf(LogScreenState(connection = Connection.LINKED, usbStatus = fix, usbStatusAt = 10_000))
        var bluetoothAt by mutableLongStateOf(10_000L)
        var now by mutableLongStateOf(10_000L)
        ActivityScenario.launch(MainActivity::class.java).use { scene ->
            scene.onActivity { activity ->
                activity.showPanel { DeviceStatusPanel(usb, true, bluetooth, bluetoothAt, 10_000, 0, 0, null, now) }
            }
            assertPanel(shows = listOf("Source: USB", "Position\nUnavailable"),
                hides = listOf("Position\n(", "Altitude (MSL):"))
            scene.onActivity { usb = LogScreenState(); now = 11_999 }
            assertPanel(shows = listOf("Source: Bluetooth", "Position\n(0.0000000, 0.0000000)",
                "Altitude (MSL): Unavailable"), hides = listOf("Position\nUnavailable", "Position\nExpired"))
            scene.onActivity { bluetoothAt = 12_000; now = 12_000 }
            assertPanel(shows = listOf("Source: Bluetooth", "Position\nExpired"),
                hides = listOf("Position\n(", "Altitude (MSL):"))
        }
    }

    @Test fun wideLayoutPutsActiveErrorsOrWarningsBeforeBatteryAndRemovesTheAlertAfterRecovery() {
        val faults = BoardErrors(4, 11, 16, 22, 0x11, 29, 42)
        val snapshot = DeviceStatus(null, null, null, null, RecorderState.ERROR, 0, errors = faults)
        var usb by mutableStateOf(LogScreenState(connection = Connection.LINKED, usbStatus = snapshot, usbStatusAt = 10_000))
        ActivityScenario.launch(MainActivity::class.java).use { scene ->
            scene.onActivity { activity ->
                activity.showPanel {
                    // Fit the two-column layout inside the test device's viewport.
                    BoxWithConstraints {
                        CompositionLocalProvider(LocalDensity provides Density(constraints.maxWidth / 800f)) {
                            DeviceStatusPanel(usb, false, null, 0, 0, 0, 0, null, 10_000)
                        }
                    }
                }
            }
            assertPanel(shows = listOf("Active errors", "GNSS serial data lost", "SD write or verification failed",
                "Battery gauge read failed", "Bluetooth advertising failed", "Recent warnings",
                "Invalid GNSS frame", "Bluetooth GATT error (last error)", "Error events this boot: 42"),
                hides = listOf("No current errors", "Last error:"), before = "Active errors" to "Battery\n")
            scene.onActivity {
                usb = usb.copy(usbStatus = snapshot.copy(storage = RecorderState.READY, errors = BoardErrors(0, 0, 0, 0, 1, 25, 42)))
            }
            assertPanel(shows = listOf("Recent warnings", "Invalid GNSS frame (last error)", "Error events this boot: 42"),
                hides = listOf("Active errors", "SD write or verification failed"), before = "Recent warnings" to "Battery\n")
            for (recovered in listOf(BoardErrors(0, 0, 0, 0, 0, 29, 42), BoardErrors(0, 0, 0, 0, 0, 0, 0))) {
                scene.onActivity { usb = usb.copy(usbStatus = snapshot.copy(storage = RecorderState.READY, errors = recovered)) }
                assertPanel(shows = listOf("Battery\nUnavailable", "Recorded this boot: 0"),
                    hides = listOf("Active errors", "Recent warnings", "No current errors", "Last error:", "Error events this boot:",
                        "Error report", "GNSS serial data lost", "Invalid GNSS frame"))
            }
        }
    }

    @Test fun bluetoothErrorsAndCapacityExpireIndependentlyAndNeverFillInForUsb() {
        val snapshot = DeviceStatus(null, null, null, null, RecorderState.READY, 0)
        val bluetooth = snapshot.copy(errors = BoardErrors(0, 8, 0, 0, 0, 8, 1),
            capacity = StorageCapacity(200_000_000, 800_000_000))
        var usb by mutableStateOf(LogScreenState(connection = Connection.LINKED, usbStatus = snapshot, usbStatusAt = 10_000))
        var bluetoothAt by mutableLongStateOf(10_000L)
        var errorsAt by mutableLongStateOf(10_000L)
        var capacityAt by mutableLongStateOf(9_999L)
        var now by mutableLongStateOf(10_000L)
        ActivityScenario.launch(MainActivity::class.java).use { scene ->
            scene.onActivity { activity ->
                activity.showPanel { DeviceStatusPanel(usb, true, bluetooth, bluetoothAt, 0, errorsAt, capacityAt, null, now) }
            }
            assertPanel(shows = listOf("Source: USB", "Recorded this boot: 0"),
                hides = listOf("Active errors", "No current errors", "Error report", "SD card unavailable", "Space used:"))
            scene.onActivity { usb = LogScreenState(); now = 14_998 }
            assertPanel(shows = listOf("Source: Bluetooth", "SD card unavailable", quarterUsed()), hides = listOf("Error report"))
            scene.onActivity { now = 14_999; bluetoothAt = 14_999 }
            assertPanel(shows = listOf("SD card unavailable", "Recorded this boot: 0"), hides = listOf("Space used:"))
            scene.onActivity { now = 15_000; capacityAt = 15_000 }
            assertPanel(shows = listOf("Source: Bluetooth", quarterUsed()),
                hides = listOf("Active errors", "Error report", "No current errors", "SD card unavailable"))
            scene.onActivity { now = 20_000; errorsAt = 20_000; capacityAt = 20_000 }
            assertPanel(shows = listOf("Readings expired"), hides = listOf("Source: Bluetooth", "GNSS\n", "Space used:"))
        }
    }

    @Test fun usbDistinguishesAlmostFullFromFullWithoutChangingRecorderState() {
        val total = 32L shl 30
        val free = 8L shl 20
        val recording = DeviceStatus(null, null, null, null, RecorderState.RECORDING, 851,
            capacity = StorageCapacity(total - free, total))
        var usb by mutableStateOf(LogScreenState(connection = Connection.LINKED, usbStatus = recording, usbStatusAt = 10_000))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch(MainActivity::class.java).use { scene ->
            scene.onActivity { activity ->
                activity.showPanel { DeviceStatusPanel(usb, false, null, 0, 0, 0, 0, null, 10_000) }
            }
            assertPanel(shows = listOf("Source: USB", "SD recorder\nRecording", ">99.9%",
                "Space free: ${Formatter.formatFileSize(context, free)}"),
                hides = listOf("100.0%", "100%", "Not enough space"))
            scene.onActivity { usb = usb.copy(usbStatus = recording.copy(capacity = StorageCapacity(total, total))) }
            assertPanel(shows = listOf("SD recorder\nRecording", "100%", "Space free: 0 bytes",
                "Not enough space for a new segment"), hides = listOf(">99.9%"))
            scene.onActivity { usb = usb.copy(usbStatus = recording.copy(storage = RecorderState.UNAVAILABLE, capacity = null)) }
            assertPanel(shows = listOf("SD recorder\nUnavailable"),
                hides = listOf("Space used:", "Space free:", "Not enough space"))
        }
    }

    @Test fun bluetoothWarnsOnlyBelowOneSegmentWhileCapacityIsFresh() {
        val total = 32L shl 30
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val usage = "Space used: >99.9% of ${Formatter.formatFileSize(context, total)}"
        val recording = DeviceStatus(null, null, null, null, RecorderState.RECORDING, 851)
        var bluetooth by mutableStateOf(recording.copy(capacity = StorageCapacity(total - 199 * 512, total)))
        var capacityAt by mutableLongStateOf(10_000)
        var now by mutableLongStateOf(14_999)
        ActivityScenario.launch(MainActivity::class.java).use { scene ->
            scene.onActivity { activity ->
                activity.showPanel { DeviceStatusPanel(LogScreenState(), true, bluetooth, 14_999, 0, 0, capacityAt, null, now) }
            }
            assertPanel(shows = listOf("Source: Bluetooth", "SD recorder\nRecording", usage, "Space free: 101888 bytes",
                "Not enough space for a new segment"), hides = listOf("100.0%", "100%"))
            scene.onActivity { now = 15_000 }
            assertPanel(shows = listOf("SD recorder\nRecording"),
                hides = listOf("Space used:", "Space free:", "Not enough space"))
            scene.onActivity {
                bluetooth = recording.copy(capacity = StorageCapacity(total - 200 * 512, total))
                capacityAt = now
            }
            assertPanel(shows = listOf(usage, "Space free: 102400 bytes"),
                hides = listOf("Not enough space", "100.0%", "100%"))
        }
    }

    private fun quarterUsed(): String {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val used = Formatter.formatFileSize(context, 200_000_000)
        val total = Formatter.formatFileSize(context, 800_000_000)
        return "Space used: $used / $total (25.0%)"
    }

    private lateinit var scroll: ScrollView

    private fun MainActivity.showPanel(content: @Composable () -> Unit) {
        scroll = ScrollView(this)
        scroll.addView(ComposeView(this).apply { setContent { MaterialTheme(content = content) } })
        setContentView(scroll)
    }

    // Read the same Compose text that Android exposes to a screen reader. No radio or USB fixture is needed.
    private fun assertPanel(shows: List<String>, hides: List<String>, before: Pair<String, String>? = null) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.uiAutomation
        val end = SystemClock.elapsedRealtime() + 5_000
        fun StringBuilder.collect(node: AccessibilityNodeInfo) {
            node.text?.let { appendLine(it) }
            for (i in 0 until node.childCount) node.getChild(i)?.let { collect(it) }
        }
        var text: String
        do {
            // Read every viewport, including fields that a narrow screen or large font puts below the fold.
            text = buildString {
                var offset = 0
                while (offset >= 0) {
                    var next = -1
                    instrumentation.runOnMainSync {
                        scroll.scrollTo(0, offset)
                        val bottom = scroll.getChildAt(0).height - scroll.height
                        if (offset < bottom && scroll.height > 0) {
                            next = (offset + (scroll.height / 2).coerceAtLeast(1)).coerceAtMost(bottom)
                        }
                    }
                    instrumentation.waitForIdleSync()
                    automation.rootInActiveWindow?.let { collect(it) }
                    offset = next
                }
            }
            if (shows.all { it in text } && hides.none { it in text } &&
                (before == null || text.indexOf(before.first) in 0 until text.indexOf(before.second))) return
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < end)
        val missing = shows.filterNot { it in text }.map { it.substringBefore('\n') }
        fail("Missing fields: $missing. Unexpected fields: ${hides.filter { it in text }}. Expected order: $before.")
    }
}
