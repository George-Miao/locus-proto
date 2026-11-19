package dev.miao.locus

import org.junit.Assert.assertEquals
import org.junit.Test

class MapViewportTest {
    @Test fun eitherWorldCopyRequestsBothSidesOfTheDateLine() {
        val expected = MapViewport(-8.0, 170.0, 14.0, -160.0)
        assertEquals(expected, MapViewport.fromUnwrapped(-8.0, 170.0, 14.0, 200.0))
        assertEquals(expected, MapViewport.fromUnwrapped(-8.0, -190.0, 14.0, -160.0))
    }

    @Test fun wholeWorldNeverCollapsesToOneMeridian() {
        val expected = MapViewport(-80.0, -180.0, 80.0, 180.0)
        assertEquals(expected, MapViewport.fromUnwrapped(-80.0, 180.0, 80.0, 540.0))
        assertEquals(expected, MapViewport.fromUnwrapped(-80.0, -205.0, 80.0, 200.0))
    }
}
