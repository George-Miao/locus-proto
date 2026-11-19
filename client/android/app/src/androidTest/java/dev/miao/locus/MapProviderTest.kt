package dev.miao.locus

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MapProviderTest {
    @Test fun defaultsToTerrainAndRestoresTheSelectedLayer() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "map-choice-${UUID.randomUUID()}"
        val settings = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        try {
            assertEquals(MapLayer.TERRAIN, MapLayer.preferred(settings))
            for (old in listOf("OFFLINE", "ROAD")) {
                settings.edit().putString("mapBase", old).apply()
                assertEquals(MapLayer.TERRAIN, MapLayer.preferred(settings))
            }
            for (layer in listOf(MapLayer.ROAD, MapLayer.OFFLINE, MapLayer.TERRAIN)) {
                layer.save(settings)
                assertEquals(layer, MapLayer.preferred(settings))
            }
        } finally {
            context.deleteSharedPreferences(name)
        }
    }

    @Test fun atlasStaysVisibleUntilGoogleRendersEvenAfterAProlongedOutage() {
        val map = MapProvider(MapLayer.ROAD, null)
        map.rendererFailed()
        for (seconds in listOf(15, 30, 60, 120, 240, 300, 300)) {
            assertTrue(map.shouldRetry)
            assertEquals(seconds * 1000L, map.retryDelayMs)
            assertFalse(map.needsGoogle)
            map.retryRenderer()
            assertTrue(map.needsGoogle)
            assertEquals(AtlasReason.RENDERER, map.atlasReason)
            map.rendererFailed()
        }
        map.retryRenderer()
        map.rendererLoaded()
        assertNull(map.atlasReason)
        assertEquals(MapLayer.ROAD, map.layer)
        map.rendererFailed()
        assertEquals(15_000L, map.retryDelayMs)
    }

    @Test fun retryDoesNotStartGoogleWithoutAKeyOrValidatedNetwork() {
        for (reason in listOf(AtlasReason.NO_KEY, AtlasReason.NO_NETWORK)) {
            val map = MapProvider(MapLayer.TERRAIN, reason)
            map.retryRenderer()
            assertFalse(map.needsGoogle)
            assertFalse(map.shouldRetry)
            assertEquals(reason, map.atlasReason)
        }
    }

    @Test fun manualAtlasNeverStartsOrRetriesGoogle() {
        val map = MapProvider(MapLayer.OFFLINE, null)
        map.rendererFailed()
        map.retryRenderer()
        map.rendererLoaded()
        assertEquals(AtlasReason.SELECTED, map.atlasReason)
        assertFalse(map.shouldRetry)
        assertFalse(map.needsGoogle)
    }
}
