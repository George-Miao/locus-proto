package dev.miao.locus

import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SegmentListTest {
    private val saved = Segment("20260131T235959Z.UBX", 100)
    private val partial = Segment("20260201T000000Z.UBX", 200)
    private val conflict = Segment("20260201T010000Z.UBX", 300)
    private val newest = Segment("20260202T000000Z.UBX", 400)
    private var state by mutableStateOf(LogScreenState(connection = Connection.LINKED, phase = Phase.READY,
        linkId = 7, canDelete = true, segments = listOf(saved, partial, conflict, newest),
        pending = listOf(partial, newest), conflicts = setOf(conflict.name)))
    private val synced = AtomicReference<Pair<Long, List<Segment>>?>()
    private val deleted = AtomicReference<Pair<Long, List<Segment>>?>()
    private val exported = AtomicReference<Segment?>()
    private val inst = InstrumentationRegistry.getInstrumentation()

    // This debug host has no LogViewModel, transport, map or visit store.
    private fun withList(test: (ActivityScenario<ComponentActivity>) -> Unit) {
        ActivityScenario.launch(ComponentActivity::class.java).use { scene ->
            scene.onActivity { activity ->
                activity.setContent {
                    var newestFirst by remember { mutableStateOf(false) }
                    MaterialTheme {
                        SegmentList(state, newestFirst, { newestFirst = !newestFirst },
                            onSync = { link, segments -> synced.set(link to segments) },
                            onDelete = { link, segments -> deleted.set(link to segments) }, onExport = exported::set)
                    }
                }
            }
            test(scene)
        }
    }

    @Test fun longPressAndOverflowShareRowActionsAndSortingKeepsSelection() {
        state = state.copy(segments = listOf(saved, newest), pending = listOf(newest), conflicts = emptySet())
        withList {
            assertTrue(bounds(saved.name).top < bounds(newest.name).top)
            touch(saved.name, longPress = true)
            shown("Export raw")
            click("Select")
            shown("1 selected")
            click("UTC: oldest first")
            shown("UTC: newest first")
            await("descending row order") { true.takeIf { bounds(newest.name).top < bounds(saved.name).top } }
            click("Actions for ${saved.name}")
            shown("Deselect")
            click("Export raw")
            assertEquals(saved, await("export") { exported.get() })
            click("UTC: newest first")
            shown("UTC: oldest first")
            touch(saved.name)
            shown("0 selected")
            click("Actions for ${newest.name}")
            assertFalse(button("Delete from board").isEnabled)
            click("Sync")
            assertEquals(7L to listOf(newest), await("row sync") { synced.get() })
            assertNull(deleted.get())
        }
    }

    @Test fun bulkSelectionFiltersSyncAndSelectAllSyncedExcludesConflicts() = withList {
        click("UTC: oldest first")
        choose("Select all")
        shown("4 selected")
        click("Sync selected")
        assertEquals(7L to listOf(partial, newest), await("sync") { synced.get() })
        choose("Select all synced")
        shown("1 selected")
        assertFalse(button("Sync selected").isEnabled)
        click("Delete selected")
        shown("Delete 1 segment?")
        shown(saved.name)
        click("Cancel")
        choose("Clear selection")
        shown("0 selected")
        assertNull(deleted.get())
    }

    @Test fun deletingWarnsAboutUnsyncedDataAndConfirmsOnlyClosedSegments() = withList {
        choose("Select all")
        click("Delete selected")
        shown("Delete 3 segments?")
        shown("2 segments are not fully synced. Unsaved data will be lost.")
        shown("The newest segment is protected and will stay on the board.")
        shown("Deletion is permanent on the board's SD card. Data saved on this phone stays.")
        click("Cancel")
        shown("4 selected")
        assertNull(deleted.get())
        click("Delete selected")
        click("Delete from board")
        assertEquals(7L to listOf(saved, partial, conflict), await("deletion") { deleted.get() })
    }

    @Test fun busyOrChangedInventoryCancelsConfirmationAndANewLinkClearsSelection() = withList { scene ->
        // A row action targets only that row, even while other rows are selected.
        choose("Select all")
        click("Actions for ${saved.name}")
        click("Delete from board")
        shown("Delete 1 segment?")
        scene.onActivity { state = state.copy(phase = Phase.LISTING) }
        await("busy list") { true.takeIf { find("Cancel") == null && !button("Selection options").isEnabled } }
        scene.onActivity { state = state.copy(phase = Phase.READY) }
        click("Delete selected")
        shown("Delete 3 segments?")
        val changed = partial.copy(size = 500)
        scene.onActivity { state = state.copy(segments = listOf(saved, changed, conflict, newest), pending = listOf(changed, newest)) }
        shown("3 selected")
        assertNull(find("Cancel"))
        click("Delete selected")
        shown("Delete 2 segments?")
        scene.onActivity { state = state.copy(linkId = 8) }
        shown("0 selected")
        assertNull(find("Cancel"))
        assertNull(deleted.get())
        scene.onActivity { state = state.copy(canDelete = false) }
        choose("Select all")
        assertFalse(button("Delete selected").isEnabled)
    }

    private fun choose(label: String) {
        click("Selection options")
        click(label)
    }

    private fun find(label: String): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.text?.toString() == label || node.contentDescription?.toString() == label) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let { visit(it)?.let { match -> return match } }
            return null
        }
        return inst.uiAutomation.rootInActiveWindow?.let(::visit)
    }

    private fun <T : Any> await(description: String, read: () -> T?): T {
        val end = SystemClock.uptimeMillis() + 5_000
        do {
            inst.waitForIdleSync()
            read()?.let { return it }
            SystemClock.sleep(40)
        } while (SystemClock.uptimeMillis() < end)
        throw AssertionError("Did not find $description")
    }

    private fun shown(label: String) = await(label) { find(label) }
    private fun bounds(label: String) = Rect().also(shown(label)::getBoundsInScreen)
    private fun findButton(label: String) = generateSequence(find(label)) { it.parent }.firstOrNull { it.isClickable }
    private fun button(label: String) = await("$label button") { findButton(label) }

    private fun click(label: String) {
        val node = await("enabled $label") { findButton(label)?.takeIf { it.isEnabled } }
        assertTrue("Could not click $label", node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun touch(label: String, longPress: Boolean = false) {
        val bounds = bounds(label)
        val down = SystemClock.uptimeMillis()
        fun send(action: Int) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                inst.sendPointerSync(event)
            } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN)
        if (longPress) SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + 100L)
        send(MotionEvent.ACTION_UP)
    }
}
