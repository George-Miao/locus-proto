package dev.miao.locus

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GoogleFixTilesTest {
    @Test fun worldTileShowsNewFixesButNoConnectingLineOrInvalidPosition() = runBlocking {
        VisitStore(InstrumentationRegistry.getInstrumentation().targetContext, dbName = null).use { store ->
            val tiles = GoogleFixTiles(store)
            val fog = Color.alpha(fogColor)
            assertTrue("The base map must remain visible through the fog", fog in 1..254)
            val frames = navPvtFrame(0, lon = -900_000_000) +
                navPvtFrame(200, lat = 665_132_604, flags = 0) + navPvtFrame(400, lon = 900_000_000)
            store.importFreshSegment(frames)
            val image = checkNotNull(tiles.bitmap(0, 0, 0))
            assertTrue("A fix must stay bright over a dark sign", image.intensityOnBlack(image.width / 4, image.height / 2) > 160)
            assertTrue(image.intensityOnBlack(image.width * 3 / 4, image.height / 2) > 160)
            assertEquals("No line between valid fixes", fog, image.alphaAt(image.width / 2, image.height / 2))
            assertEquals("Invalid fixes must not clear fog", fog, image.alphaAt(image.width / 2, image.height / 4))
        }
    }

    @Test fun validFixesCrossNeighboringTileCornersAndBothWorldEdges() = runBlocking {
        VisitStore(InstrumentationRegistry.getInstrumentation().targetContext, dbName = null).use { store ->
            // Both centers are in the NE tile at z1; only their radii enter the SW tile.
            val frames = navPvtFrame(0, lat = 200_000, lon = 200_000) +
                navPvtFrame(200, lat = 200_000, lon = 1_799_800_000)
            store.importFreshSegment(frames)
            val tiles = GoogleFixTiles(store)
            val sw = checkNotNull(tiles.bitmap(0, 1, 1))
            val fog = sw.intensityOnBlack(sw.width / 2, 0)
            assertTrue(fog < 40)
            assertTrue(sw.intensityOnBlack(sw.width - 1, 0) > fog)
            assertTrue(sw.intensityOnBlack(0, 0) > fog)
            val world = checkNotNull(tiles.bitmap(0, 0, 0))
            assertTrue(world.intensityOnBlack(0, world.height / 2) > fog)
            assertTrue(world.intensityOnBlack(world.width - 1, world.height / 2) > fog)
        }
    }

    @Test fun fogCoversEachLocationOnceWhenZoomChangesAcrossTheDateLine() {
        for (z in 2..6) {
            val n = 1 shl z
            val visited = listOf(FogCell(0, n / 2, z), FogCell(n - 1, n / 2, z))
            val cover = fogCover(visited.asSequence())
            assertTrue("Both saved locations must retain detailed fog", cover.containsAll(visited))
            val coverage = IntArray(n * n)
            for (tile in cover) {
                val size = 1 shl (z - tile.z)
                for (y in tile.y * size until (tile.y + 1) * size)
                    for (x in tile.x * size until (tile.x + 1) * size) coverage[y * n + x]++
            }
            assertTrue("A gap exposes the base map; overlap doubles the fog", coverage.all { it == 1 })
        }
    }

    private fun Bitmap.alphaAt(x: Int, y: Int) = Color.alpha(getPixel(x, y))

    private fun Bitmap.intensityOnBlack(x: Int, y: Int): Int {
        val pixel = getPixel(x, y)
        return Color.alpha(pixel) * Color.green(pixel) / 255
    }
}
