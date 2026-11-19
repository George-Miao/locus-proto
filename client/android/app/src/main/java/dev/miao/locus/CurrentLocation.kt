package dev.miao.locus

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

private const val MAX_FIX_AGE_MS = 10_000L
private const val FIX_TIMEOUT_MS = 45_000L
private const val PERMISSION_NEEDED = "Allow location to use your phone’s position."

@Composable
internal fun rememberPhoneLocation(onFix: (Visit) -> Unit, onUnavailable: (String) -> Unit): () -> Unit {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val fix by rememberUpdatedState(onFix)
    val unavailable by rememberUpdatedState(onUnavailable)
    val request = remember(context, lifecycle) { PhoneFix(context, { fix(it) }, { unavailable(it) }) }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        // Ignore results from a screen that was stopped or recreated while permission was pending.
        if (request.awaitingPermission) {
            request.awaitingPermission = false
            if (request.hasPermission()) request.start() else unavailable(PERMISSION_NEEDED)
        }
    }
    DisposableEffect(lifecycle, request) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) request.cancel() }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            request.cancel()
        }
    }
    return {
        if (request.hasPermission()) request.start()
        else if (!request.awaitingPermission) {
            request.cancel()
            request.awaitingPermission = true
            permissions.launch(arrayOf(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION))
        }
    }
}

// All starts, callbacks and cancellations run on the main thread. Only one tap owns a listener.
private class PhoneFix(val context: Context, val onFix: (Visit) -> Unit, val onUnavailable: (String) -> Unit) {
    private val manager = context.getSystemService(LocationManager::class.java)
    private val handler = Handler(context.mainLooper)
    private var active: LocationListener? = null
    private val timeout = Runnable { unavailable() }
    var awaitingPermission = false

    fun hasPermission() = context.checkSelfPermission(ACCESS_COARSE_LOCATION) == PERMISSION_GRANTED ||
        context.checkSelfPermission(ACCESS_FINE_LOCATION) == PERMISSION_GRANTED

    fun cancel() {
        awaitingPermission = false
        handler.removeCallbacks(timeout)
        active?.let { manager?.removeUpdates(it) }
        active = null
    }

    private fun unavailable() {
        cancel()
        onUnavailable(when {
            !hasPermission() -> PERMISSION_NEEDED
            manager?.isLocationEnabled == false -> "Phone location is off."
            else -> "No current phone location."
        })
    }

    fun start() {
        cancel()
        if (manager == null || !manager.isLocationEnabled) {
            unavailable()
            return
        }
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (active !== this || location.elapsedRealtimeAgeMillis !in 0..MAX_FIX_AGE_MS) return
                if (location.latitude !in -90.0..90.0 || location.longitude !in -180.0..180.0) return
                cancel()
                onFix(Visit(location.latitude, location.longitude))
            }

            override fun onProviderDisabled(provider: String) {
                if (active === this && !manager.isLocationEnabled) unavailable()
            }
        }
        active = listener
        var registered = false
        for (provider in manager.getProviders(true)) {
            if (provider != LocationManager.FUSED_PROVIDER && provider != LocationManager.NETWORK_PROVIDER &&
                provider != LocationManager.GPS_PROVIDER) continue
            try {
                manager.requestLocationUpdates(provider, 1_000L, 0f, context.mainExecutor, listener)
                registered = true
            } catch (_: SecurityException) {
                // An approximate grant may permit only a subset of the enabled providers.
            } catch (_: IllegalArgumentException) {
                // The provider disappeared after the enabled-provider snapshot.
            }
        }
        if (registered) handler.postDelayed(timeout, FIX_TIMEOUT_MS) else unavailable()
    }
}
