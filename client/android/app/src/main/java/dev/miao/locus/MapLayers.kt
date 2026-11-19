package dev.miao.locus

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

@Composable
internal fun MapLayers(provider: MapProvider, select: (MapLayer) -> Unit, close: () -> Unit) {
    MapToolSheet("Map layers", close) {
        val reason = provider.atlasReason
        if (reason != null && reason != AtlasReason.SELECTED) Text(
            if (provider.probing) "Checking Google Maps." else "Using offline atlas. ${reason.explanation}",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (provider.shouldRetry) TextButton(onClick = provider::retryRenderer) { Text("Retry Google Maps") }
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(Modifier.selectableGroup()) {
                BaseRow("Google Maps - Terrain", provider.layer == MapLayer.TERRAIN && BuildConfig.GOOGLE_MAPS_CONFIGURED, BuildConfig.GOOGLE_MAPS_CONFIGURED) {
                    select(MapLayer.TERRAIN)
                }
                HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                BaseRow("Google Maps - Road", provider.layer == MapLayer.ROAD && BuildConfig.GOOGLE_MAPS_CONFIGURED, BuildConfig.GOOGLE_MAPS_CONFIGURED) {
                    select(MapLayer.ROAD)
                }
                HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                BaseRow("Offline atlas", provider.layer == MapLayer.OFFLINE || !BuildConfig.GOOGLE_MAPS_CONFIGURED, true) {
                    select(MapLayer.OFFLINE)
                }
            }
        }
        if (BuildConfig.GOOGLE_MAPS_CONFIGURED) Text(
            "Google Maps receives your IP address and map area.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun BaseRow(title: String, selected: Boolean, enabled: Boolean, select: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = select)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Text(title, style = MaterialTheme.typography.bodyLarge,
            color = if (enabled) LocalContentColor.current else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f))
    }
}

@Composable
internal fun SettingSwitch(title: String, checked: Boolean, change: (Boolean) -> Unit, enabled: Boolean = true) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = change)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge,
            color = if (enabled) LocalContentColor.current else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}
