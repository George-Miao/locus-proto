package dev.miao.locus

import android.content.Context
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlin.math.roundToLong

internal fun Connection.label() = when (this) {
    Connection.NONE -> "No log connection"
    Connection.ATTACHED -> "USB access required"
    Connection.AUTHORIZED -> "USB board available"
    Connection.LINKED -> "USB connected"
    Connection.BLUETOOTH_PAIRING_REQUIRED -> "Pair with the code from the USB debug port"
    Connection.BLUETOOTH -> "Bluetooth available"
    Connection.BLUETOOTH_LINKED -> "Bluetooth connected"
}

private const val SEGMENTS_NEWEST_FIRST = "segments_newest_first"

internal fun segments(n: Int) = if (n == 1) "1 segment" else "$n segments"
internal fun syncSummary(context: Context, state: LogScreenState) =
    "${segments(state.pending.size)}, ${Formatter.formatFileSize(context, state.pendingBytes)}"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DeviceScreen(state: LogScreenState, model: LogViewModel, battery: BatteryLink,
    back: () -> Unit, export: (Segment) -> Unit) {
    val bluetooth = battery.status
    val bluetoothAt = battery.statusAt
    val positionAt = battery.positionAt
    val errorsAt = battery.errorsAt
    val capacityAt = battery.capacityAt
    val now = rememberTelemetryTime(state, battery, includeDiagnostics = true)
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("usb_sync", Context.MODE_PRIVATE) }
    var newestFirst by remember(prefs) { mutableStateOf(prefs.getBoolean(SEGMENTS_NEWEST_FIRST, false)) }
    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { Text("Locus device") },
                navigationIcon = {
                    IconButton(onClick = back) { LocusIcon(LocusSymbol.Back, "Back to map") }
                },
                windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
            )
        },
    ) { insets ->
        Box(Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets), contentAlignment = Alignment.TopCenter) {
            SegmentList(state, newestFirst, modifier = Modifier.widthIn(max = 840.dp).fillMaxSize(),
                onSync = model::syncSegments, onDelete = model::deleteSegments, onExport = export, reverseOrder = {
                    newestFirst = !newestFirst
                    prefs.edit().putBoolean(SEGMENTS_NEWEST_FIRST, newestFirst).apply()
                }, beforeSegments = {
                item(key = "connections") {
                    DashboardPair(
                        first = { LogControls(state, model) },
                        second = { BluetoothControls(battery, primary = state.connection == Connection.NONE) },
                    )
                }
                item(key = "autoSync") {
                    SettingSwitch("Auto sync", state.autoSync, model::setAutoSync)
                }
                item(key = "autoCheck") {
                    SettingSwitch("Check for new segments", state.checksWhileConnected, model::setAutoCheck, enabled = !state.autoSync)
                }
                item(key = "telemetry") {
                    DeviceStatusPanel(state, battery.connected, bluetooth, bluetoothAt, positionAt, errorsAt, capacityAt,
                        battery.level, now)
                }
            }, afterSegments = {
                item(key = "acknowledgements") { MapAcknowledgements() }
            })
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LogControls(state: LogScreenState, model: LogViewModel) {
    val context = LocalContext.current
    val ready = state.phase == Phase.READY
    val transferring = state.phase == Phase.SYNCING || state.phase == Phase.COPYING
    DashboardCard {
        DashboardHeader(LocusSymbol.Sync, "Log sync", state.connection.label())
        if (state.message.isNotBlank()) SupportingText(state.message)
        if (transferring) {
            val progress = state.transferProgress
            val fraction = progress?.fraction
            if (fraction != null) LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            state.copying?.let { Text(it.name, style = MaterialTheme.typography.titleSmall) }
            if (progress != null) {
                SupportingText("${Formatter.formatFileSize(context, progress.transferredBytes)} of ${Formatter.formatFileSize(context, progress.totalBytes)}")
                val speed = progress.bytesPerSecond
                val remaining = progress.remainingSeconds
                if (speed != null && remaining != null) {
                    val rate = if (speed < 1) "<1 B/s" else "${Formatter.formatFileSize(context, speed.roundToLong())}/s"
                    SupportingText("$rate - ${DateUtils.formatElapsedTime(remaining)} remaining")
                } else if (progress.totalBytes > 0) SupportingText("Estimating speed and time remaining.")
            }
            OutlinedButton(onClick = model::disconnect) { Text("Cancel transfer") }
        } else if (state.phase == Phase.DELETING) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        } else if (state.connection.linked) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.pending.isNotEmpty()) {
                    Button(onClick = model::requestSync, enabled = ready) { Text("Sync ${segments(state.pending.size)}") }
                    OutlinedButton(onClick = model::refresh, enabled = ready) { Text("Check now") }
                } else Button(onClick = model::refresh, enabled = ready) { Text("Check now") }
                if (state.usbNeedsPermission && state.connection == Connection.BLUETOOTH_LINKED) {
                    OutlinedButton(onClick = model::useUsb, enabled = ready) { Text("Use USB") }
                }
                TextButton(onClick = model::disconnect, enabled = ready) { Text("Disconnect") }
            }
        } else if (state.connection != Connection.NONE) {
            Button(onClick = model::connect, enabled = state.phase == Phase.OFF) {
                Text(when (state.connection) {
                    Connection.BLUETOOTH_PAIRING_REQUIRED -> "Pair for sync"
                    Connection.BLUETOOTH -> "Connect Bluetooth"
                    else -> "Connect USB"
                })
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BluetoothControls(battery: BatteryLink, primary: Boolean) {
    DashboardCard {
        DashboardHeader(LocusSymbol.Bluetooth, "Bluetooth", when {
            battery.connected -> "Connected"
            battery.associated -> "Paired"
            !battery.available -> "Unavailable"
            else -> "No paired board"
        })
        if (battery.message.isNotBlank()) SupportingText(battery.message)
        if (battery.available) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!battery.associated) {
                    if (primary) Button(onClick = battery::pair) { Text("Pair Locus") }
                    else OutlinedButton(onClick = battery::pair) { Text("Pair Locus") }
                } else {
                    if (!battery.connected) OutlinedButton(onClick = battery::connect, enabled = !battery.busy) {
                        Text("Connect Bluetooth")
                    }
                    TextButton(onClick = battery::forget) { Text("Forget") }
                }
            }
        }
    }
}

@Composable
internal fun DashboardPair(first: @Composable () -> Unit, second: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= 560.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.weight(1f)) { first() }
                Box(Modifier.weight(1f)) { second() }
            }
        } else Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            first()
            second()
        }
    }
}

@Composable
internal fun DashboardCard(
    color: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = color) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
internal fun DashboardHeading(text: String) {
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
}

@Composable
internal fun DashboardHeader(symbol: LocusSymbol, label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.background(MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.shapes.medium)
            .padding(8.dp), contentAlignment = Alignment.Center) {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSecondaryContainer) {
                LocusIcon(symbol)
            }
        }
        val labelStyle = MaterialTheme.typography.labelLarge.toSpanStyle()
            .copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(buildAnnotatedString {
            withStyle(labelStyle) { append(label) }
            append('\n')
            append(value)
        }, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
internal fun SupportingText(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
