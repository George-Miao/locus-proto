package dev.miao.locus

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.findViewTreeViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import java.time.DateTimeException
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private fun utcMillis(text: String): Long? = try {
    Instant.parse(text.trim()).takeIf { it.nano % 1_000_000 == 0 }?.toEpochMilli()
} catch (_: DateTimeException) { null } catch (_: ArithmeticException) { null }

internal sealed interface RemovalState {
    data object Idle : RemovalState
    data object Deleting : RemovalState
    data object Done : RemovalState
    data class Failed(val message: String) : RemovalState
}

// Retain the confirmed operation across rotation. Restoring form fields must never replay it.
internal class IntervalRemoval : ViewModel() {
    var state by mutableStateOf<RemovalState>(RemovalState.Idle)
        private set

    fun clear() { if (state != RemovalState.Deleting) state = RemovalState.Idle }

    fun submit(from: Long, until: Long, delete: suspend (Long, Long) -> Unit) {
        if (state == RemovalState.Deleting || state == RemovalState.Done) return
        state = RemovalState.Deleting
        viewModelScope.launch {
            state = try {
                delete(from, until)
                RemovalState.Done
            } catch (e: CancellationException) {
                state = RemovalState.Idle
                throw e
            } catch (e: Exception) {
                RemovalState.Failed(e.localizedMessage?.takeIf { it.isNotBlank() } ?: "Could not delete this interval.")
            }
        }
    }
}

@Composable
internal fun CoverageIntervalDialog(delete: suspend (Long, Long) -> Unit, back: () -> Unit) {
    val view = LocalView.current
    val removal = remember(view) { ViewModelProvider(checkNotNull(view.findViewTreeViewModelStoreOwner()))[IntervalRemoval::class.java] }
    var from by rememberSaveable { mutableStateOf("") }
    var until by rememberSaveable { mutableStateOf("") }
    var review by rememberSaveable { mutableStateOf(false) }
    val startMs = remember(from) { utcMillis(from) }
    val endMs = remember(until) { utcMillis(until) }
    val valid = startMs != null && endMs != null && startMs < endMs
    val state = removal.state
    val blocked = state == RemovalState.Deleting || state == RemovalState.Done
    LaunchedEffect(state) {
        if (state == RemovalState.Done) {
            back()
            removal.clear()
        }
    }
    val goBack: () -> Unit = {
        if (removal.state != RemovalState.Deleting && removal.state != RemovalState.Done) {
            removal.clear()
            if (review) review = false else back()
        }
    }
    Dialog(onDismissRequest = goBack, properties = DialogProperties(dismissOnBackPress = !blocked,
        dismissOnClickOutside = !blocked, usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxWidth().wrapContentWidth().windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(16.dp).widthIn(max = 480.dp).fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            key(review) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(if (review) "Delete local travel?" else "Select a time interval", Modifier.semantics { heading() },
                        style = MaterialTheme.typography.headlineSmall)
                    if (review) {
                        if (startMs != null && endMs != null) {
                            ReviewTime("Start (included)", startMs)
                            ReviewTime("End (excluded)", endMs)
                        }
                        Text("Permanently removes travel from this phone. The SD card is unchanged.", style = MaterialTheme.typography.bodyMedium)
                        if (state is RemovalState.Failed) Text(state.message, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                        if (state == RemovalState.Deleting) LinearProgressIndicator(Modifier.fillMaxWidth())
                        Button(onClick = { if (startMs != null && endMs != null && startMs < endMs) removal.submit(startMs, endMs, delete) },
                            enabled = valid && !blocked, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError)) {
                            Text(if (state == RemovalState.Deleting) "Deleting" else "Delete from phone")
                        }
                    } else {
                        Text("Use UTC. The start is included; the end is not.", style = MaterialTheme.typography.bodyMedium)
                        OutlinedTextField(from, { from = it }, Modifier.fillMaxWidth(), enabled = !blocked, label = { Text("Start (UTC)") },
                            placeholder = { Text("2026-01-15T12:30:00Z") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next))
                        OutlinedTextField(until, { until = it }, Modifier.fillMaxWidth(), enabled = !blocked, label = { Text("End (UTC, exclusive)") },
                            placeholder = { Text("2026-01-15T13:30:00Z") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done))
                        if (from.isNotBlank() && until.isNotBlank() && !valid) {
                            Text(if (startMs != null && endMs != null) "End must be after start." else "Use a UTC time like 2026-01-15T12:30:00Z.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                        Button(onClick = { review = true }, enabled = valid && !blocked, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Review") }
                    }
                    TextButton(onClick = goBack, enabled = !blocked, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Back") }
                }
            }
        }
    }
}

@Composable
private fun ReviewTime(label: String, millis: Long) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(Instant.ofEpochMilli(millis).toString(), style = MaterialTheme.typography.titleMedium)
    }
}
