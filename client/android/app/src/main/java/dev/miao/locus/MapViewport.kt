package dev.miao.locus

internal data class MapViewport(val south: Double, val west: Double, val north: Double, val east: Double) {
    companion object {
        // Native returns an *unwrapped* longitude interval, even across the date line.
        fun fromUnwrapped(south: Double, west: Double, north: Double, east: Double): MapViewport {
            if (east - west >= 360.0) return MapViewport(south, -180.0, north, 180.0)
            return MapViewport(south, wrap(west), north, wrap(east))
        }

        private fun wrap(lon: Double): Double =
            if (lon in -180.0..180.0) lon else ((lon + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
    }
}
