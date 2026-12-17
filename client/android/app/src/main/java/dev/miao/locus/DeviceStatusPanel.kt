package dev.miao.locus

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import java.util.Locale

@Composable
internal fun DeviceStatusPanel(state: LogScreenState, bluetoothConnected: Boolean, bluetooth: DeviceStatus?,
    bluetoothAt: Long, bluetoothPositionAt: Long, bluetoothErrorsAt: Long, bluetoothCapacityAt: Long,
    bluetoothLevel: Int?, now: Long?) {
    val linked = state.connection == Connection.LINKED
    val live = state.freshStatus(bluetoothConnected, bluetooth, bluetoothAt, bluetoothPositionAt, now)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        DashboardHeading("Live status")
        if (now == null || live == null) {
            val stale = now != null && ((linked && state.usbStatus != null) || (bluetoothConnected && bluetooth != null))
            DashboardCard(color = if (stale) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.surfaceContainerLow) {
                val message = when {
                    now == null -> "Readings paused"
                    stale -> "Readings expired"
                    linked && state.usbStatusUnsupported -> "USB status unavailable"
                    linked || state.connection == Connection.AUTHORIZED -> "Waiting for USB status"
                    bluetoothConnected -> "Waiting for Bluetooth status"
                    else -> "Not connected"
                }
                StatusLine(if (stale) LocusSymbol.Warning else LocusSymbol.Board, message)
                if (now != null && bluetoothConnected && bluetoothLevel != null) {
                    Text("Bluetooth battery: $bluetoothLevel% (last reported)", style = MaterialTheme.typography.bodyMedium)
                }
            }
        } else {
            val status = live.status
            val fromUsb = live.fromUsb
            StatusLine(if (fromUsb) LocusSymbol.Usb else LocusSymbol.Bluetooth,
                if (fromUsb) "Source: USB" else "Source: Bluetooth", MaterialTheme.colorScheme.secondary)
            if (fromUsb || now - bluetoothErrorsAt < STATUS_FRESH_MS) status.errors?.let { Diagnostics(it) }
            val capacity = status.capacity.takeIf { fromUsb || now - bluetoothCapacityAt < STATUS_FRESH_MS }
            DashboardPair(first = { BatteryStatus(status.battery) }, second = { GnssReadings(status) })
            DashboardPair(first = { PositionReadings(live.position, status.position != null && live.position == null) },
                second = { StorageReadings(status.storage, status.committedRecords, capacity) })
        }
    }
}

@Composable
private fun StatusLine(symbol: LocusSymbol, text: String, color: Color = LocalContentColor.current) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CompositionLocalProvider(LocalContentColor provides color) {
            LocusIcon(symbol)
            Text(text, style = MaterialTheme.typography.titleSmall)
        }
    }
}

@Composable
private fun Metric(label: String, value: String) {
    val labelStyle = MaterialTheme.typography.bodyMedium.toSpanStyle().copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(buildAnnotatedString {
        withStyle(labelStyle) { append(label); append(": ") }
        append(value)
    }, style = MaterialTheme.typography.titleSmall)
}

@Composable
private fun BatteryStatus(battery: GaugeStatus?) {
    DashboardCard {
        DashboardHeader(LocusSymbol.Battery, "Battery", battery?.let { "${it.percent}%" } ?: "Unavailable")
        if (battery != null) {
            Metric("Voltage", "${battery.millivolts} mV")
            Metric("Estimated change", String.format(Locale.ROOT, "%+.3f %%/h", battery.rateRaw * 0.208))
        }
    }
}

@Composable
private fun GnssReadings(status: DeviceStatus) {
    val gnss = status.gnss
    val age = status.pvtAgeDs
    val positionFix = gnss != null && gnss.fixType in 1..4
    val fix = if (gnss == null) when {
        age == null -> "No NAV-PVT received"
        age < BoardPosition.STALE_DS -> "Fix type unavailable"
        else -> "Stale NAV-PVT"
    } else when (gnss.fixType) {
        0 -> "No fix"
        1 -> "Dead reckoning only"
        2 -> "2D fix"
        3 -> "3D fix"
        4 -> "GNSS and dead reckoning"
        5 -> "Time only"
        else -> "Unknown fix type ${gnss.fixType}"
    }
    DashboardCard {
        DashboardHeader(LocusSymbol.Satellite, "GNSS", fix)
        if (gnss != null) {
            if (positionFix && !gnss.positionValid) Text("Position not valid", color = MaterialTheme.colorScheme.tertiary)
            Metric("Satellites used", gnss.satellites.toString())
            if (positionFix && gnss.positionValid) Metric("Horizontal accuracy", metres(gnss.horizontalAccuracyMm))
        }
        Metric("Mean C/N0", status.meanCno?.let { "$it dB-Hz" } ?: "Unavailable")
        if (age != null) {
            val prefix = if (age == 65_534) "at least " else ""
            Metric("NAV-PVT age at report", "$prefix${age / 10}.${age % 10} s")
        }
    }
}

private fun metres(millimetres: Long) = String.format(Locale.ROOT, "%.3f m", millimetres / 1000.0)
private fun degrees(valueE7: Int) = String.format(Locale.ROOT, "%.7f", valueE7 / 10_000_000.0)

@Composable
private fun PositionReadings(position: BoardPosition?, expired: Boolean) {
    DashboardCard {
        DashboardHeader(LocusSymbol.Map, "Position", when {
            position != null -> "(${degrees(position.latitudeE7)}, ${degrees(position.longitudeE7)})"
            expired -> "Expired"
            else -> "Unavailable"
        })
        if (position != null) {
            Metric("Altitude (MSL)", position.altitudeMslMm?.let { metres(it.toLong()) } ?: "Unavailable")
        }
    }
}

@Composable
private fun StorageReadings(storage: RecorderState, committedRecords: Long, capacity: StorageCapacity?) {
    DashboardCard {
        DashboardHeader(LocusSymbol.Storage, "SD recorder", when (storage) {
            RecorderState.STARTING -> "Starting"
            RecorderState.UNAVAILABLE -> "Unavailable"
            RecorderState.READY -> "Ready - waiting for records or UTC"
            RecorderState.RECORDING -> "Recording"
            RecorderState.ERROR -> "Error"
        })
        Metric("Recorded this boot", committedRecords.toString())
        if (capacity != null) {
            val context = LocalContext.current
            val used = Formatter.formatFileSize(context, capacity.usedBytes)
            val total = Formatter.formatFileSize(context, capacity.totalBytes)
            val free = capacity.totalBytes - capacity.usedBytes
            val share = 100.0 * capacity.usedBytes / capacity.totalBytes
            val percent = when {
                free == 0L -> "100%"
                share > 99.9 -> ">99.9%"
                share == 0.0 -> "0%"
                share < 0.01 -> "<0.01%"
                share < 1 -> String.format(Locale.ROOT, "%.2f%%", share)
                else -> String.format(Locale.ROOT, "%.1f%%", share)
            }
            Metric("Space used", if (used == total) "$percent of $total" else "$used / $total ($percent)")
            // Rounded sizes can look identical one sector below and exactly at the allocation size.
            Metric("Space free", if (free <= Segment.CAPACITY) "$free bytes" else Formatter.formatFileSize(context, free))
            // The current segment is already allocated. FAT may need extra space for a new directory entry.
            if (free < Segment.CAPACITY) {
                StatusLine(LocusSymbol.Warning, "Not enough space for a new segment", MaterialTheme.colorScheme.tertiary)
            }
        }
    }
}

private fun errorName(code: Int) = when (code) {
    1 -> "GNSS configuration timed out"
    2 -> "GNSS command rejected"
    3 -> "GNSS configuration or readback invalid"
    4 -> "GNSS serial data lost"
    5 -> "GNSS serial transmit failed"
    8 -> "SD card unavailable"
    9 -> "SD startup or communication failed"
    10 -> "SD layout or mount failed"
    11 -> "SD write or verification failed"
    12 -> "Waiting for valid UTC to start an SD segment"
    13 -> "SD download failed"
    14 -> "SD format refused or failed"
    16 -> "Battery gauge read failed"
    20 -> "Bluetooth controller error"
    21 -> "Bluetooth host error"
    22 -> "Bluetooth advertising failed"
    23 -> "Bluetooth stopped"
    25 -> "Invalid GNSS frame"
    26 -> "Storage dropped a GNSS record"
    27 -> "GNSS record interval was not 200 ms"
    28 -> "Bluetooth notification failed"
    29 -> "Bluetooth GATT error"
    else -> "Unknown board error (code $code)"
}

private fun BoardErrors.hasWarning(code: Int) = code in 25..29 && recentWarnings and (1 shl (code - 25)) != 0

@Composable
private fun ErrorLine(code: Int, last: Int) {
    if (code != 0) Text(if (code == last) "${errorName(code)} (last error)" else errorName(code),
        style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun Diagnostics(report: BoardErrors) {
    val hasFault = report.gnss != 0 || report.sd != 0 || report.battery != 0 || report.ble != 0
    val hasWarnings = report.recentWarnings != 0
    if (!hasFault && !hasWarnings) return
    val last = report.lastError
    val orange = Color(0x66FF8000).compositeOver(MaterialTheme.colorScheme.surface)
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
        DashboardCard(color = orange) {
            StatusLine(LocusSymbol.Warning, if (hasFault) "Active errors" else "Recent warnings")
            if (hasFault) {
                ErrorLine(report.gnss, last)
                ErrorLine(report.sd, last)
                ErrorLine(report.battery, last)
                ErrorLine(report.ble, last)
            }
            if (hasWarnings) {
                if (hasFault) Text("Recent warnings", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                for (code in 25..29) if (report.hasWarning(code)) ErrorLine(code, last)
            }
            if (last != 0 && last != report.gnss && last != report.sd && last != report.battery &&
                last != report.ble && !report.hasWarning(last)) Text("Last error: ${errorName(last)}", style = MaterialTheme.typography.bodyMedium)
            if (report.eventCount != 0L) Text("Error events this boot: ${report.eventCount}", style = MaterialTheme.typography.bodyMedium)
        }
    }
}
