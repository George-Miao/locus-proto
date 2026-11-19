package dev.miao.locus

import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.ComposeView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CoverageDialogTest {
    @Test fun oneAcceptedPositionShowsAnEstimateForATenMeterDisk() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        VisitStore(context, null).use { store ->
            val coverage = runBlocking {
                store.importFreshSegment(timedFrame(0))
                assertNull(store.cachedCoverage())
                store.coverageArea()
                checkNotNull(store.cachedCoverage())
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContentView(ComposeView(activity).apply {
                        setContent { MaterialTheme { CoverageDialog(coverage, store::deleteCoverageInterval) {} } }
                    })
                }
                val pattern = Regex("(\\d+) m²")
                fun estimate(node: AccessibilityNodeInfo): MatchResult? {
                    pattern.matchEntire(node.text?.toString().orEmpty())?.let { return it }
                    for (i in 0 until node.childCount) node.getChild(i)?.let { child -> estimate(child)?.let { return it } }
                    return null
                }
                val deadline = SystemClock.elapsedRealtime() + 15_000
                while (SystemClock.elapsedRealtime() < deadline) {
                    val match = inst.uiAutomation.rootInActiveWindow?.let(::estimate)
                    if (match != null) {
                        val disk = Math.PI * 100
                        val measured = match.groupValues[1].toDouble()
                        assertTrue("Expected the area of a 10 m disk, got $measured m²",
                            kotlin.math.abs(measured - disk) <= disk * 0.05 + 1)
                        return
                    }
                    SystemClock.sleep(50)
                }
                throw AssertionError("The explored area dialog did not show an area estimate.")
            }
        }
    }
}
