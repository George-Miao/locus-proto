package dev.miao.locus

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {
    private val model: LogViewModel by viewModels()
    private lateinit var battery: BatteryLink
    private val document = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        model.destination(it)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        battery = BatteryLink(this, model::bluetoothChanged)
        enableEdgeToEdge()
        val settings = getSharedPreferences("map", MODE_PRIVATE)
        val initialLayer = MapLayer.preferred(settings)
        setContent {
            LocusTheme {
                val state by model.screen.collectAsStateWithLifecycle()
                val revision by model.revision.collectAsStateWithLifecycle()
                val telemetry = rememberMapTelemetry(state, model, battery)
                var showDevice by rememberSaveable { mutableStateOf(false) }
                var tool by rememberSaveable { mutableStateOf<MapTool?>(null) }
                var layer by remember { mutableStateOf(initialLayer) }
                val darkIcons = showDevice && !isSystemInDarkTheme()
                LaunchedEffect(darkIcons) {
                    val bars = WindowCompat.getInsetsController(window, window.decorView)
                    bars.isAppearanceLightStatusBars = darkIcons
                    bars.isAppearanceLightNavigationBars = darkIcons
                }
                val keepAwake = state.phase == Phase.SYNCING || state.phase == Phase.COPYING || state.phase == Phase.DELETING
                DisposableEffect(keepAwake) {
                    if (keepAwake) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                }
                BackHandler(enabled = showDevice) { showDevice = false }
                Box(Modifier.fillMaxSize()) {
                    val provider = rememberMapProvider(layer)
                    val area by model.coverage.collectAsStateWithLifecycle()
                    val camera = rememberVisitCamera()
                    val phoneLocation = if (showDevice) null else rememberPhoneLocation(
                        onFix = { camera.centerOn(telemetry.position ?: it) },
                        onUnavailable = { Toast.makeText(this@MainActivity, it, Toast.LENGTH_SHORT).show() },
                    )
                    MapHome(state, battery.connected, area,
                        device = { showDevice = true }, layers = { tool = MapTool.LAYERS }, coverage = { tool = MapTool.AREA },
                        meanCno = telemetry.meanCno, locate = {
                            val fix = telemetry.position
                            if (fix != null) camera.centerOn(fix) else phoneLocation?.invoke()
                        }) {
                        VisitMap(model.visits, revision, provider, Modifier.fillMaxSize(), camera = camera)
                    }
                    if (tool == MapTool.AREA) CoverageDialog(area, model::deleteLocalInterval) { tool = null }
                    if (tool == MapTool.LAYERS) MapLayers(provider, select = {
                        layer = it
                        it.save(settings)
                    }, close = { tool = null })
                    if (showDevice) Surface(Modifier.fillMaxSize()) {
                        DeviceScreen(state, model, battery, { showDevice = false }, ::chooseDocument)
                    }
                }
                if (state.prompt) AlertDialog(onDismissRequest = model::dismissSync,
                    icon = { LocusIcon(LocusSymbol.Sync) },
                    title = { Text("Sync new travel?") },
                    text = { Text(syncSummary(this@MainActivity, state)) },
                    confirmButton = { TextButton(onClick = model::confirmSync) { Text("Sync") } },
                    dismissButton = { TextButton(onClick = model::dismissSync) { Text("Not now") } })
            }
        }
    }

    private fun chooseDocument(segment: Segment) {
        val name = model.choose(segment) ?: return
        try { document.launch(name) }
        catch (_: android.content.ActivityNotFoundException) { model.destination(null, pickerFailed = true) }
    }

    override fun onResume() {
        super.onResume()
        model.visible()
        battery.resume()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) model.visible()
    }

    override fun onStop() {
        if (!isChangingConfigurations) model.hidden()
        val phase = model.screen.value.phase
        if (isChangingConfigurations || phase != Phase.PICKING && phase != Phase.PAIRING) battery.stop()
        super.onStop()
    }

    override fun onDestroy() {
        battery.stop()
        super.onDestroy()
    }
}

private enum class MapTool { LAYERS, AREA }
