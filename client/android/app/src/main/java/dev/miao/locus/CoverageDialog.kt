package dev.miao.locus

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.roundToLong

// The midpoint minimizes the largest possible error within the S2 bounds.
internal fun areaText(bounds: Pair<Double, Double>): String {
    val (lo, hi) = bounds
    val estimate = lo + (hi - lo) / 2
    if (estimate < 100_000) return "${estimate.roundToLong()} m²"
    return String.format(Locale.ROOT, "%.2f km²", estimate / 1_000_000)
}

@Composable
internal fun CoverageDialog(coverage: CoverageState, delete: suspend (Long, Long) -> Unit, close: () -> Unit) {
    var editingInterval by rememberSaveable { mutableStateOf(false) }
    if (editingInterval) {
        CoverageIntervalDialog(delete, back = { editingInterval = false })
        return
    }
    MapToolSheet("Explored area", close) {
        Surface(
            modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.primaryContainer,
        ) {
            Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LocusIcon(LocusSymbol.Area)
                    Text("Your travel", style = MaterialTheme.typography.titleSmall)
                }
                when (coverage) {
                    CoverageState.Updating -> {
                        Text("Measuring area", style = MaterialTheme.typography.titleLarge)
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    is CoverageState.Failed -> {
                        Text("Area unavailable", style = MaterialTheme.typography.titleLarge)
                        if (coverage.message.isNotBlank()) Text(coverage.message, style = MaterialTheme.typography.bodyMedium)
                    }
                    is CoverageState.Ready -> {
                        Text(areaText(coverage.bounds), style = MaterialTheme.typography.headlineMedium)
                        Text(if (coverage.bounds.second == 0.0) "No measured travel" else "Estimated area",
                            style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
        if (coverage is CoverageState.Ready && coverage.legacy) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LocusIcon(LocusSymbol.Warning)
                Text("Older fixes excluded", style = MaterialTheme.typography.bodyMedium)
            }
        }
        HorizontalDivider()
        TextButton(onClick = { editingInterval = true }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Delete a time interval", color = MaterialTheme.colorScheme.error)
        }
    }
}
