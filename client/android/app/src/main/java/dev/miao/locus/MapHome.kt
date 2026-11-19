package dev.miao.locus

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em

private enum class MapLink(val icon: LocusSymbol, val label: String) {
    USB(LocusSymbol.Usb, "USB connected"),
    USB_AVAILABLE(LocusSymbol.Usb, "USB available"),
    BLUETOOTH(LocusSymbol.Bluetooth, "Bluetooth connected"),
    DISCONNECTED(LocusSymbol.Disconnected, "Disconnected"),
}

@Composable
internal fun MapHome(state: LogScreenState, bluetooth: Boolean, area: CoverageState,
    device: () -> Unit, layers: () -> Unit, coverage: () -> Unit,
    meanCno: Int?, locate: () -> Unit, map: @Composable BoxScope.() -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        map()
        Box(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp)) {
            Row(Modifier.fillMaxWidth().align(Alignment.TopCenter), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BoxWithConstraints(Modifier.weight(1f)) {
                    if (maxWidth < 96.dp) {
                        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                            Icon(painterResource(R.drawable.locus_mark), "Locus", Modifier.padding(4.dp).size(32.dp))
                        }
                    } else Wordmark()
                }
                if (bluetooth || state.connection.linked) GpsSignal(meanCno)
                StatusButton(state, bluetooth, device)
            }
            Row(Modifier.fillMaxWidth().align(Alignment.BottomCenter), verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.SpaceBetween) {
                AreaButton(area, coverage, Modifier.weight(1f, fill = false))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalIconButton(onClick = locate, modifier = Modifier.size(48.dp)) {
                        LocusIcon(LocusSymbol.CurrentLocation, "Current location")
                    }
                    FilledTonalIconButton(onClick = layers, modifier = Modifier.size(48.dp)) {
                        LocusIcon(LocusSymbol.Layers, "Map layers")
                    }
                }
            }
        }
    }
}

@Composable
private fun GpsSignal(meanCno: Int?) {
    val bars = when {
        meanCno == null || meanCno <= 0 -> 0
        meanCno < 25 -> 1
        meanCno < 35 -> 2
        meanCno < 45 -> 3
        else -> 4
    }
    val ink = MaterialTheme.colorScheme.secondaryContainer
    val edge = MaterialTheme.colorScheme.onSecondaryContainer
    Canvas(Modifier.size(28.dp, 24.dp).semantics {
        role = Role.Image
        contentDescription = if (meanCno == null) "GPS signal unavailable" else "GPS signal: $meanCno dB-Hz"
    }) {
        val stroke = 1.dp.toPx()
        val slot = size.width / 4
        for (i in 0 until 4) {
            val height = size.height * (i + 1) / 4 - stroke
            val origin = Offset(i * slot + stroke, size.height - height - stroke / 2)
            val bar = Size(slot - 2 * stroke, height)
            val radius = CornerRadius(stroke)
            if (i < bars) drawRoundRect(ink, origin, bar, radius)
            drawRoundRect(edge, origin, bar, radius, style = Stroke(stroke))
        }
        if (meanCno == null) drawLine(edge, Offset(stroke, stroke), Offset(size.width - stroke, size.height - stroke), 2 * stroke)
    }
}

@Composable
private fun Wordmark() {
    val title = remember { buildAnnotatedString { append("L"); appendInlineContent("pin", "O"); append("CUS") } }
    val glyph = remember {
        mapOf("pin" to InlineTextContent(Placeholder(0.62.em, 0.78.em, PlaceholderVerticalAlign.TextCenter)) {
            Icon(painterResource(R.drawable.locus_mark), null, Modifier.fillMaxSize())
        })
    }
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Text(title, Modifier.clearAndSetSemantics { contentDescription = "Locus" }.padding(horizontal = 10.dp, vertical = 5.dp),
            inlineContent = glyph, style = MaterialTheme.typography.titleLarge,
            fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun StatusButton(state: LogScreenState, bluetooth: Boolean, open: () -> Unit) {
    val link = when {
        state.connection == Connection.LINKED -> MapLink.USB
        state.connection == Connection.BLUETOOTH_LINKED || bluetooth -> MapLink.BLUETOOTH
        state.connection == Connection.ATTACHED || state.connection == Connection.AUTHORIZED -> MapLink.USB_AVAILABLE
        else -> MapLink.DISCONNECTED
    }
    val fraction = state.syncProgress?.fraction
    val activity = when (state.phase) {
        Phase.SYNCING -> if (fraction == null) "Syncing" else "Syncing, ${(100 * fraction).toInt()}%"
        Phase.COPYING -> "Exporting"
        Phase.DELETING -> "Deleting segments"
        Phase.OPENING -> "Connecting"
        Phase.PAIRING -> "Pairing"
        else -> null
    }
    FilledTonalIconButton(onClick = open, shape = CircleShape, modifier = Modifier.size(48.dp).semantics {
        contentDescription = "Connection status"
        stateDescription = if (activity == null) link.label else "${link.label}, $activity"
    }) {
        Box(contentAlignment = Alignment.Center) {
            LocusIcon(link.icon)
            if (state.phase == Phase.SYNCING) {
                val ring = Modifier.size(42.dp).clearAndSetSemantics {}
                val ink = LocalContentColor.current
                if (fraction == null) CircularProgressIndicator(modifier = ring, color = ink, strokeWidth = 3.dp)
                else CircularProgressIndicator(progress = { fraction }, modifier = ring, color = ink,
                    trackColor = ink.copy(alpha = 0.18f), strokeWidth = 3.dp)
            }
        }
    }
}

@Composable
private fun AreaButton(area: CoverageState, open: () -> Unit, modifier: Modifier) {
    val value = when (area) {
        CoverageState.Updating -> "Updating"
        is CoverageState.Failed -> "Unavailable"
        is CoverageState.Ready -> remember(area.bounds) { areaText(area.bounds) }
    }
    Surface(onClick = open, modifier = modifier, shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 5.dp)) {
            Text("Explored area", style = MaterialTheme.typography.labelMedium)
            Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        }
    }
}
