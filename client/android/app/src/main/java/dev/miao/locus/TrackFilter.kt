package dev.miao.locus

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

internal fun acceptedPaths(frames: List<CoverageFix>): List<List<TrackPoint>> = TrackFilter().accept(frames)

// previous is the last quality fix, anchor the last emitted point. A lone previous
// with no anchor is an unconfirmed jump: it must not contribute even a disk yet.
internal data class TrackFilterState(val previous: CoverageFix? = null, val anchor: CoverageFix? = null)

// Feed source/byte order, not UTC-sorted points. Start fresh at a deletion, missing
// bytes or an unproven source boundary. Save state even when a chunk emits nothing.
internal class TrackFilter(initial: TrackFilterState = TrackFilterState()) {
    private var previous = initial.previous
    private var anchor = initial.anchor
    val state: TrackFilterState get() = TrackFilterState(previous, anchor)

    // Each chunk owns its incoming edge (both endpoints) or its stationary disk.
    // Thus unioning chunk covers gives the same footprint as one uninterrupted pass.
    fun accept(frames: List<CoverageFix>): List<List<TrackPoint>> {
        val paths = mutableListOf<List<TrackPoint>>()
        var path: MutableList<TrackPoint>? = null
        for (fix in frames) {
            if (!fix.usable()) {
                previous = null
                anchor = null
                path = null
                continue
            }
            val last = previous
            val origin = anchor
            if (fix == last) {
                if (path == null && origin != null) path = paths.startAt(origin)
                continue
            }
            previous = fix
            val dt = if (last == null) 0L else elapsedMs(last, fix)
            if (last == null || dt == 0L) {
                anchor = fix
                path = paths.startAt(fix)
                continue
            }
            if (!plausibleStep(last, fix, dt)) {
                // Do not count an isolated teleport, nor draw the return leg. Allow a
                // new path there only after a second, consistent receiver epoch.
                anchor = null
                path = null
                continue
            }
            val start = origin ?: last
            val wasMoving = last.moving()
            val moving = fix.moving()
            if (!wasMoving && moving && start !== last && !withinMeters(start, last, RADIUS_MM / 1000.0)) {
                // Slow position drift while parked is not a route to the next departure.
                anchor = fix
                path = paths.startAt(fix)
                continue
            }
            if (path == null) path = paths.startAt(start)
            if (wasMoving || moving) {
                if (start.latE7 != fix.latE7 || start.lonE7 != fix.lonE7) path.add(fix.point())
                anchor = fix
            } else {
                // Keep the original anchor, not a rolling average or the last jittery fix.
                anchor = start
            }
        }
        return paths
    }

    companion object {
        // Bump on any acceptance, continuity, checkpoint or timestamp policy change.
        const val VERSION = 1
    }
}

private const val RADIUS_MM = 10_000L
private const val MAX_SPEED_MM_S = 120_000 // Ground travel, including high-speed rail (432 km/h).
private const val MAX_GAP_MS = 2_000L // Ten normal 5 Hz periods; do not bridge longer outages.
private const val WEEK_MS = 604_800_000L

private fun CoverageFix.usable() = positionValid && hAccMm in 1L..RADIUS_MM &&
    groundSpeedMmS in 0..MAX_SPEED_MM_S && sAccMmS in 0L..3000L && (utcMs != null || tow in 0 until WEEK_MS)

// Require both detectable motion (twice the receiver's Doppler speed uncertainty)
// and at least 0.3 m/s. This uses speed, not per-sample distance: 5 Hz walks survive.
private fun CoverageFix.moving() = groundSpeedMmS > maxOf(300L, 2 * sAccMmS)

private fun CoverageFix.point() = TrackPoint(latE7 / 1e7, lonE7 / 1e7)

private fun MutableList<List<TrackPoint>>.startAt(fix: CoverageFix): MutableList<TrackPoint> =
    mutableListOf(fix.point()).also { add(it) }

// Prefer GPS elapsed time across UTC midnight and GPS week rollover. Resolved UTC
// also vetoes a whole-week outage masquerading as a 200 ms step. When UTC is absent,
// a small forward iTOW delta is relative timing only, never an absolute date.
private fun elapsedMs(from: CoverageFix, to: CoverageFix): Long {
    val validTow = from.tow in 0 until WEEK_MS && to.tow in 0 until WEEK_MS
    val diff = to.tow - from.tow
    val gps = if (diff < 0) diff + WEEK_MS else diff
    val a = from.utcMs
    val b = to.utcMs
    if (a != null && b != null) {
        val utc = b - a
        if (!validTow) return if (utc in 1..MAX_GAP_MS) utc else 0L
        if (utc !in 1..MAX_GAP_MS || abs(gps - utc) > 100L) {
            // POSIX folds 23:59:60 onto 00:00:00. Across that fold only, GPS can
            // advance one second more than the UTC stamps (allow ms rounding).
            if (gps - utc !in 998L..1002L || Math.floorMod(b, 86_400_000L) > MAX_GAP_MS) return 0L
        }
    }
    return if (validTow && gps in 1..MAX_GAP_MS) gps else 0L
}

private fun plausibleStep(from: CoverageFix, to: CoverageFix, dtMs: Long): Boolean {
    val seconds = dtMs / 1000.0
    val speed = maxOf(from.groundSpeedMmS + 2 * from.sAccMmS, to.groundSpeedMmS + 2 * to.sAccMmS) / 1000.0
    // Even a stopped receiver scatters. Allow twice both endpoint hAcc estimates,
    // and up to 8 m/s^2 acceleration during the interval, subject to the ground cap.
    val uncertainty = 2.0 * (from.hAccMm + to.hAccMm) / 1000.0
    val travel = minOf(MAX_SPEED_MM_S / 1000.0 * seconds, speed * seconds + 4 * seconds * seconds)
    return withinMeters(from, to, uncertainty + travel)
}

private const val RAD_PER_E7 = Math.PI / 1_800_000_000.0
private const val EARTH_RADIUS_M = 6_371_008.8

private fun withinMeters(a: CoverageFix, b: CoverageFix, maxMeters: Double): Boolean {
    if (a.latE7 == b.latE7 && a.lonE7 == b.lonE7) return true
    // Cast before subtracting: dateline neighbors can be > Int.MAX_VALUE E7 units apart.
    val dy = sin((b.latE7.toDouble() - a.latE7) * RAD_PER_E7 * 0.5)
    val dx = sin((b.lonE7.toDouble() - a.lonE7) * RAD_PER_E7 * 0.5)
    val h = dy * dy + cos(a.latE7 * RAD_PER_E7) * cos(b.latE7 * RAD_PER_E7) * dx * dx
    // Haversine increases up to half a circumference, well beyond either limit.
    val limit = sin(maxMeters / (2 * EARTH_RADIUS_M))
    return h <= limit * limit
}
