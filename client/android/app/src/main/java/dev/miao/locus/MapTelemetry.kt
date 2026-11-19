package dev.miao.locus

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private const val STATUS_POLL_MS = 2_000L
internal const val STATUS_FRESH_MS = 5_000L

internal data class MapTelemetry(val meanCno: Int?, val position: Visit?)

private fun BoardPosition.expiresAt(receivedAt: Long) = receivedAt + (BoardPosition.STALE_DS - ageDs) * 100L

internal class FreshStatus(val status: DeviceStatus, val fromUsb: Boolean, val position: BoardPosition?)

internal fun LogScreenState.freshStatus(bluetoothConnected: Boolean, bluetooth: DeviceStatus?, bluetoothAt: Long,
    bluetoothPositionAt: Long, now: Long?): FreshStatus? {
    if (now == null) return null
    val fromUsb = connection == Connection.LINKED && usbStatus != null && now - usbStatusAt < STATUS_FRESH_MS
    val status = when {
        fromUsb -> usbStatus
        bluetoothConnected && now - bluetoothAt < STATUS_FRESH_MS -> bluetooth
        else -> null
    } ?: return null
    val positionAt = if (fromUsb) usbStatusAt else bluetoothPositionAt
    val position = status.position?.takeIf { status.gnss?.positionValid == true && now < it.expiresAt(positionAt) }
    return FreshStatus(status, fromUsb, position)
}

// Wake at expiry even if notifications stop. Reading a new status must not extend an old position's life.
@Composable
internal fun rememberTelemetryTime(state: LogScreenState, battery: BatteryLink, includeDiagnostics: Boolean = false): Long? {
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    if (!lifecycleState.isAtLeast(Lifecycle.State.RESUMED)) return null
    var lastExpiry by remember { mutableLongStateOf(0L) }
    val now = maxOf(SystemClock.elapsedRealtime(), lastExpiry)
    var next = Long.MAX_VALUE
    fun consider(deadline: Long) {
        if (deadline > now && deadline < next) next = deadline
    }
    if (state.connection == Connection.LINKED) state.usbStatus?.let {
        consider(state.usbStatusAt + STATUS_FRESH_MS)
        it.position?.let { position -> consider(position.expiresAt(state.usbStatusAt)) }
    }
    battery.status?.let {
        consider(battery.statusAt + STATUS_FRESH_MS)
        it.position?.let { position -> consider(position.expiresAt(battery.positionAt)) }
        if (includeDiagnostics && it.errors != null) consider(battery.errorsAt + STATUS_FRESH_MS)
        if (includeDiagnostics && it.capacity != null) consider(battery.capacityAt + STATUS_FRESH_MS)
    }
    if (next != Long.MAX_VALUE) LaunchedEffect(next) {
        delay(next - SystemClock.elapsedRealtime())
        lastExpiry = next
    }
    return now
}

@Composable
internal fun rememberMapTelemetry(state: LogScreenState, model: LogViewModel, battery: BatteryLink): MapTelemetry {
    if (state.connection == Connection.LINKED && !state.usbStatusUnsupported) {
        val owner = LocalLifecycleOwner.current
        LaunchedEffect(owner, model) {
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (isActive) {
                    model.pollStatus()
                    delay(STATUS_POLL_MS)
                }
            }
        }
    }
    val now = rememberTelemetryTime(state, battery)
    val live = state.freshStatus(battery.connected, battery.status, battery.statusAt, battery.positionAt, now)
    return MapTelemetry(live?.status?.meanCno, live?.position?.let { Visit(it.latitudeE7 / 1e7, it.longitudeE7 / 1e7) })
}
