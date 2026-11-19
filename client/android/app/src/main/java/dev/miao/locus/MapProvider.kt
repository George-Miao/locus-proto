package dev.miao.locus

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.gms.maps.GoogleMap
import kotlinx.coroutines.delay

internal enum class MapLayer(val googleType: Int?) {
    TERRAIN(GoogleMap.MAP_TYPE_TERRAIN), ROAD(GoogleMap.MAP_TYPE_NORMAL), OFFLINE(null);

    fun save(settings: SharedPreferences) = settings.edit().putString(PREFERENCE, name).apply()

    companion object {
        private const val PREFERENCE = "googleLayer"

        fun preferred(settings: SharedPreferences): MapLayer {
            val saved = settings.getString(PREFERENCE, null)
            return entries.firstOrNull { it.name == saved } ?: TERRAIN
        }
    }
}

internal enum class AtlasReason(val explanation: String) {
    SELECTED(""),
    NO_KEY("This build has no Google Maps key."),
    NO_NETWORK("There is no verified internet connection."),
    RENDERER("Google Maps did not load."),
}

private const val FIRST_RETRY_MS = 15_000L
private const val MAX_RETRY_MS = 5 * 60_000L

// Do not persist availability. A new validated network must get a fresh Google attempt.
internal class MapProvider(val layer: MapLayer, initialReason: AtlasReason?) {
    var atlasReason by mutableStateOf(if (layer == MapLayer.OFFLINE) AtlasReason.SELECTED else initialReason)
        private set
    var probing by mutableStateOf(false)
        private set
    var retryDelayMs = FIRST_RETRY_MS
        private set

    val shouldRetry get() = atlasReason == AtlasReason.RENDERER && !probing
    val needsGoogle get() = atlasReason == null || probing

    fun rendererFailed() {
        if (!needsGoogle) return
        if (probing) retryDelayMs = (retryDelayMs * 2).coerceAtMost(MAX_RETRY_MS)
        probing = false
        atlasReason = AtlasReason.RENDERER
    }

    fun retryRenderer() {
        if (shouldRetry) probing = true
    }

    fun rendererLoaded() {
        if (!probing) return
        retryDelayMs = FIRST_RETRY_MS
        probing = false
        atlasReason = null
    }
}

@Composable
internal fun rememberMapProvider(layer: MapLayer): MapProvider {
    if (layer == MapLayer.OFFLINE) return remember { MapProvider(layer, null) }
    val provider = if (BuildConfig.GOOGLE_MAPS_CONFIGURED) networkMapProvider(layer)
        else remember(layer) { MapProvider(layer, AtlasReason.NO_KEY) }
    if (provider.shouldRetry) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(provider, lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                delay(provider.retryDelayMs)
                provider.retryRenderer()
            }
        }
    }
    return provider
}

@Composable
private fun networkMapProvider(layer: MapLayer): MapProvider {
    val context = LocalContext.current.applicationContext
    val manager = remember(context) { context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager }
    val initial = remember(manager, layer) { manager.validatedDefault() }
    var provider by remember(manager, layer) {
        mutableStateOf(MapProvider(layer, if (initial == null) AtlasReason.NO_NETWORK else null))
    }
    DisposableEffect(manager, layer) {
        var active = true
        var network = initial
        fun changed(net: Network?) {
            if (!active || network == net) return
            network = net
            provider = when {
                net == null -> MapProvider(layer, AtlasReason.NO_NETWORK)
                // Keep the current atlas interactive until this network delivers a Google frame.
                provider.atlasReason != null -> MapProvider(layer, AtlasReason.RENDERER).also { it.retryRenderer() }
                else -> MapProvider(layer, null)
            }
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(net: Network, capabilities: NetworkCapabilities) {
                changed(net.takeIf { capabilities.isValidated() })
            }

            override fun onLost(net: Network) {
                if (network == net) changed(null)
            }
        }
        manager.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))
        // The system need not call onLost if it lost the network before the registration.
        changed(manager.validatedDefault())
        onDispose {
            active = false
            manager.unregisterNetworkCallback(callback)
        }
    }
    return provider
}

private fun ConnectivityManager.validatedDefault() = activeNetwork?.takeIf { getNetworkCapabilities(it)?.isValidated() == true }

private fun NetworkCapabilities.isValidated() = hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
    hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
