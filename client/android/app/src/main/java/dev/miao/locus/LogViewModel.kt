package dev.miao.locus

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

internal enum class Connection {
    NONE, ATTACHED, AUTHORIZED, LINKED, BLUETOOTH_PAIRING_REQUIRED, BLUETOOTH, BLUETOOTH_LINKED;

    val linked get() = this == LINKED || this == BLUETOOTH_LINKED
}
internal enum class Phase { OFF, PERMISSION, PAIRING, OPENING, LISTING, READY, PICKING, COPYING, SYNCING, DELETING, CLOSING }

internal data class LogScreenState(
    val phase: Phase = Phase.OFF,
    val connection: Connection = Connection.NONE,
    val linkId: Long = 0,
    val canDelete: Boolean = false,
    val message: String = "",
    val segments: List<Segment> = emptyList(),
    val pending: List<Segment> = emptyList(),
    val pendingBytes: Long = 0,
    val conflicts: Set<String> = emptySet(),
    val prompt: Boolean = false,
    val autoCheck: Boolean = true,
    val autoSync: Boolean = false,
    val copying: Segment? = null,
    val transferProgress: TransferProgress? = null,
    val usbStatus: DeviceStatus? = null,
    val usbStatusAt: Long = 0,
    val usbStatusUnsupported: Boolean = false,
    val usbNeedsPermission: Boolean = false,
) {
    val checksWhileConnected get() = autoCheck || autoSync
    val syncProgress get() = if (phase == Phase.SYNCING) transferProgress else null
}

internal data class SyncPlan(
    val pending: List<Segment>, val bytes: Long, val prompt: Boolean, val prefixes: Map<String, Long>,
)

// Inventories are in filename order. Only a newly listed name needs a manual prompt.
internal fun planSync(
    segments: List<Segment>, saved: Map<String, Long>, conflicts: Set<String>, previous: List<Segment>,
): SyncPlan {
    val pending = ArrayList<Segment>()
    var prefixes: MutableMap<String, Long>? = null
    var bytes = 0L
    var prompt = false
    var cursor = 0
    for (segment in segments) {
        val local = saved[segment.name]
        if (local == segment.size || segment.name in conflicts) continue
        check(local == null || local < segment.size) { "A shortened segment was not marked as a conflict." }
        pending.add(segment)
        bytes += segment.size - (local ?: 0L)
        if (local != null && local > 0) {
            if (prefixes == null) prefixes = HashMap()
            prefixes[segment.name] = local
        }
        if (!prompt) {
            while (cursor < previous.size && previous[cursor].name < segment.name) cursor++
            prompt = previous.getOrNull(cursor)?.name != segment.name
        }
    }
    return SyncPlan(pending, bytes, prompt, prefixes.orEmpty())
}

internal sealed interface LogWork

internal data class SyncBatch(val segments: List<Segment>, val bytes: Long, val remaining: List<Segment>) : LogWork {
    fun finished(state: LogScreenState): LogScreenState {
        val unit = if (segments.size == 1) "segment" else "segments"
        return state.copy(phase = Phase.READY, pending = remaining, pendingBytes = state.pendingBytes - bytes,
            copying = null, transferProgress = null, message = "Saved ${segments.size} $unit on this phone.")
    }
}

private fun LogScreenState.acceptsSelection(id: Long) =
    id != 0L && id == linkId && connection.linked && phase == Phase.READY && !prompt

internal fun LogScreenState.selectedSync(id: Long, selected: List<Segment>, prefixes: Map<String, Long>): SyncBatch? {
    if (!acceptsSelection(id) || selected.isEmpty() || pending.isEmpty()) return null
    val names = selected.mapTo(HashSet()) { it.name }
    val (targets, remaining) = pending.partition { it.name in names }
    if (targets.isEmpty()) return null
    val bytes = if (remaining.isEmpty()) pendingBytes else targets.sumOf { it.size - (prefixes[it.name] ?: 0L) }
    return SyncBatch(targets, bytes, remaining)
}

internal fun LogScreenState.selectedDelete(id: Long, selected: List<Segment>): DeleteBatch? {
    if (!acceptsSelection(id) || !canDelete || selected.isEmpty()) return null
    val exact = selected.toHashSet()
    // Sorting for display never changes the inventory order or which file may still be recording.
    val targets = if (segments.size < 2) emptyList() else segments.subList(0, segments.lastIndex).filter { it in exact }
    return DeleteBatch(targets, skipped = exact.size - targets.size)
}

// Owned by one port worker. A lost acknowledgement is not permission to resend DELETE.
internal class DeleteBatch(val targets: List<Segment>, val skipped: Int) : LogWork {
    private var started = false
    private var deleted = 0
    private class Refusal(val firstName: String, var count: Int = 0)
    private var refusals: MutableMap<String, Refusal>? = null
    private var outstanding: Segment? = null
    private var storageError: String? = null

    suspend fun execute(protocol: LogProtocol) {
        check(!started) { "A delete batch cannot be replayed." }
        started = true
        val owner = currentCoroutineContext()
        for (target in targets) {
            owner.ensureActive()
            outstanding = target
            try {
                protocol.delete(target)
                deleted++
            } catch (e: DeleteRejectedException) {
                rejected(target, e)
            } catch (e: StorageUnavailableException) {
                rejected(target, e)
                outstanding = null
                break // There is no card for the remaining commands.
            } catch (e: IOException) {
                if (!protocol.atReplyBoundary) throw e // The next byte is not safe to interpret as a header.
                storageError = e.message
                break // A framed SD I/O error still leaves this file's outcome uncertain. Relist, don't retry.
            }
            outstanding = null
        }
    }

    private fun rejected(target: Segment, error: IOException) {
        val reasons = refusals ?: LinkedHashMap<String, Refusal>().also { refusals = it }
        reasons.getOrPut(error.message ?: "Request refused.") { Refusal(target.name) }.count++
    }

    fun summary() = buildString {
        append("Deleted $deleted of ${targets.size + skipped} from the board.")
        if (skipped > 0) append(" Skipped $skipped (changed, missing or active).")
        for ((reason, refusal) in refusals.orEmpty()) {
            if (refusal.count == 1) append(" ${refusal.firstName}: ") else append(" ${refusal.count} refused: ")
            append(reason)
        }
        storageError?.let { append(" $it") }
        outstanding?.let { append(" Outcome unknown for ${it.name}.") }
    }
}

internal class LogViewModel(private val app: Application, private val saved: SavedStateHandle) : AndroidViewModel(app) {
    private val synced = SyncedVisits.get(app)
    val visits = synced.store
    val coverage = synced.coverage
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()

    suspend fun deleteLocalInterval(startMs: Long, endMs: Long) = synced.changing {
        visits.deleteCoverageInterval(startMs, endMs)
        changes.update { it + 1 }
    }

    private val prefs = app.getSharedPreferences("usb_sync", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(LogScreenState(
        autoCheck = prefs.getBoolean(AUTO_CHECK, true), autoSync = prefs.getBoolean(AUTO_SYNC, false),
        message = withExportWarning(""),
    ))
    val screen = mutable.asStateFlow()

    private data object Status : LogWork
    private data class Check(val previous: List<Segment>) : LogWork
    private data class Save(val segment: Segment, val uri: Uri) : LogWork

    private sealed interface Port {
        val linked: Connection
        suspend fun useLogs(use: suspend (LogProtocol) -> Unit)

        data class Usb(val manager: UsbManager, val device: UsbDevice) : Port {
            override val linked get() = Connection.LINKED
            override suspend fun useLogs(use: suspend (LogProtocol) -> Unit) = withUsbLogs(manager, device, use)
        }

        data class Bluetooth(val link: BleLogLink) : Port {
            override val linked get() = Connection.BLUETOOTH_LINKED
            override suspend fun useLogs(use: suspend (LogProtocol) -> Unit) = link.useLogs(use)
        }
    }

    private data class Cable(val device: UsbDevice?, val state: Connection, val note: String)
    private data class Pick(val owner: Channel<LogWork>, val segment: Segment)

    // Main owns connection identity and all transitions. Only the IO worker talks to the port.
    private val usb = app.getSystemService(UsbManager::class.java)
    private val permissionAction = "${app.packageName}.USB_PERMISSION.${UUID.randomUUID()}"
    private var ticket = 0
    private var grant: PendingIntent? = null
    private var cable = Cable(null, Connection.NONE, "")
    private var requestedUsb: String? = null
    private var grantName: String? = null
    private var port: Port? = null
    private var bluetooth: BleLogLink? = null
    private var holdName: String? = null
    private var holdBluetooth = false // A new GATT client does not clear a failed or canceled transfer.
    private val visible = MutableStateFlow(false)
    private val foreground get() = visible.value
    private var clock: Job? = null
    private var link: Job? = null
    private var inbox: Channel<LogWork>? = null
    // A poll can reach only an idle port worker. It never occupies the queue for log work.
    private val statusPolls = Channel<Unit>(Channel.RENDEZVOUS)
    private var pick: Pick? = null // Keep the original port identity until the picker returns.
    private var stopReason: String? = null
    private var cleared = false
    private var lastInventory: List<Segment> = emptyList()
    private var savedPrefixes = emptyMap<String, Long>() // Positive pending prefixes at the last inventory.
    private var nextCheckAt = 0L

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                permissionAction -> if (grant != null && intent.getIntExtra(TICKET, -1) == ticket) {
                    val name = grantName
                    cancelGrant()
                    // An immutable PendingIntent need not contain fill-in extras. Read the live grant.
                    checkCable(permissionFor = name)
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> if (foreground) checkCable()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val gone = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    checkCable(detached = gone?.deviceName)
                }
            }
        }
    }

    init {
        val filter = IntentFilter(permissionAction).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        synced.recover()
    }

    fun visible() {
        visible.value = true
        checkCable()
        if (clock != null) return
        clock = viewModelScope.launch {
            while (isActive) {
                delay(CABLE_CHECK_MS)
                checkCable() // Some hosts deliver attach only as an activity intent.
                val state = mutable.value
                if (state.checksWhileConnected && state.phase == Phase.READY && !state.prompt &&
                    SystemClock.elapsedRealtime() >= nextCheckAt) refresh()
            }
        }
    }

    fun bluetoothChanged(link: BleLogLink?) {
        if (bluetooth === link) return
        bluetooth = link
        checkCable()
    }

    fun hidden() {
        visible.value = false
        clock?.cancel()
        clock = null
        // System permission, pairing and export dialogs can cover this activity.
        when (mutable.value.phase) {
            Phase.PERMISSION, Phase.PAIRING, Phase.PICKING, Phase.OFF, Phase.CLOSING -> Unit
            else -> stop("Disconnected")
        }
    }

    // Only a user action can open the USB permission dialog.
    fun connect() {
        if (foreground && mutable.value.phase == Phase.OFF) checkCable(explicit = true)
    }

    fun useUsb() {
        if (!foreground || mutable.value.phase != Phase.READY || mutable.value.prompt || port !is Port.Bluetooth) return
        requestedUsb = cable.device?.deviceName ?: return
        stop("Switching to USB.")
    }

    private fun probe(detached: String?): Cable {
        val manager = usb ?: return Cable(null, Connection.NONE, "USB host unavailable")
        return try {
            val devices = manager.deviceList
            holdName = holdName?.takeIf { it != detached && it in devices }
            var found: UsbDevice? = null
            for (device in devices.values) {
                if (device.deviceName == detached || !device.isLocus()) continue
                if (found != null) return Cable(null, Connection.NONE, "Multiple boards connected")
                found = device
            }
            val one = found ?: return Cable(null, Connection.NONE, "")
            Cable(one, if (manager.hasPermission(one)) Connection.AUTHORIZED else Connection.ATTACHED, "")
        } catch (e: Exception) {
            Cable(null, Connection.NONE, e.message ?: "Could not inspect USB devices.")
        }
    }

    private fun checkCable(
        explicit: Boolean = false, detached: String? = null, permissionFor: String? = null, note: String? = null,
    ) {
        val old = cable
        cable = probe(detached)
        val found = cable.device
        val name = found?.deviceName
        val askUsb = requestedUsb != null && requestedUsb == name
        if (!askUsb) requestedUsb = null
        val attached = cable.state == Connection.ATTACHED
        if (mutable.value.usbNeedsPermission != attached) mutable.update { it.copy(usbNeedsPermission = attached) }
        if (old.device?.deviceName != name && port !is Port.Bluetooth) lastInventory = emptyList()
        if (inbox != null) {
            when (val active = port) {
                is Port.Usb -> if (active.device.deviceName != name || cable.state != Connection.AUTHORIZED)
                    stop("USB disconnected.")
                is Port.Bluetooth -> when {
                    active.link !== bluetooth -> {
                        if (foreground && mutable.value.phase in interruptedRadioPhases) holdBluetooth = true
                        stop("Bluetooth disconnected.")
                    }
                    cable.state == Connection.AUTHORIZED && name != holdName &&
                        mutable.value.phase == Phase.READY && !mutable.value.prompt -> stop("Switching to USB.")
                }
                null -> Unit
            }
            return
        }
        if (grant != null) {
            if (grantName == name && cable.state == Connection.ATTACHED) return
            cancelGrant() // Unplugged or already granted before the callback.
        }
        if (explicit) {
            holdName = null
            holdBluetooth = false
        }
        if (old != cable || available() != mutable.value.connection || explicit || note != null || mutable.value.phase != Phase.OFF) {
            val message = note ?: when {
                permissionFor != null && name == permissionFor && cable.state == Connection.ATTACHED ->
                    "USB permission denied"
                pick != null -> "Export window open"
                else -> cable.note
            }
            offline(message)
        }
        if (!foreground || pick != null) return
        requestedUsb = null
        val radio = bluetooth
        when {
            found != null && usb != null && cable.state == Connection.AUTHORIZED && holdName != name ->
                open(Port.Usb(usb, found))
            (askUsb || explicit) && found != null && usb != null && cable.state == Connection.ATTACHED -> authorize(usb, found)
            radio != null && !holdBluetooth && (explicit || !radio.needsPairing) -> open(Port.Bluetooth(radio))
        }
    }

    private fun authorize(manager: UsbManager, found: UsbDevice) {
        grantName = found.deviceName
        try {
            val intent = Intent(permissionAction).setPackage(app.packageName).putExtra(TICKET, ++ticket)
            val pending = PendingIntent.getBroadcast(app, ticket, intent,
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE)
            grant = pending
            mutable.value = mutable.value.copy(phase = Phase.PERMISSION, message = "Waiting for USB permission.")
            manager.requestPermission(found, pending)
        } catch (e: Exception) {
            cancelGrant()
            checkCable(note = e.message ?: "Could not request USB permission.")
        }
    }

    private fun cancelGrant() {
        grant?.cancel()
        grant = null
        grantName = null
    }

    private fun open(source: Port) {
        if (source is Port.Bluetooth) lastInventory = emptyList()
        val queue = Channel<LogWork>(1)
        val previous = lastInventory
        inbox = queue
        port = source
        val pairing = source is Port.Bluetooth && source.link.needsPairing
        mutable.value = mutable.value.copy(phase = if (pairing) Phase.PAIRING else Phase.OPENING,
            connection = if (source is Port.Bluetooth) Connection.BLUETOOTH else Connection.AUTHORIZED,
            linkId = ++lastLinkId, canDelete = false, message = "")
        link = viewModelScope.launch {
            var error: String? = null
            var unfinishedDelete: DeleteBatch? = null
            try {
                withContext(Dispatchers.IO) {
                    source.useLogs { protocol ->
                        withContext(Dispatchers.Main) {
                            if (pairing) visible.first { it }
                            listing()
                        }
                        checkInventory(protocol, previous)
                        while (isActive) {
                            val work = select<LogWork> {
                                queue.onReceive { it }
                                statusPolls.onReceive { Status }
                            }
                            when (work) {
                                is Check -> checkInventory(protocol, work.previous)
                                is SyncBatch -> importSegments(protocol, work)
                                is DeleteBatch -> {
                                    unfinishedDelete = work
                                    work.execute(protocol)
                                    checkInventory(protocol, emptyList(), afterDelete = work.summary())
                                    unfinishedDelete = null
                                }
                                is Save -> save(protocol, work)
                                Status -> {
                                    val status = protocol.status()
                                    val at = SystemClock.elapsedRealtime()
                                    withContext(Dispatchers.Main) {
                                        mutable.update { it.copy(usbStatus = status, usbStatusAt = at,
                                            usbStatusUnsupported = status == null) }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "Could not read the board."
            } finally {
                queue.close()
                inbox = null
                link = null
                port = null
                if (source is Port.Bluetooth) lastInventory = emptyList()
                if (unfinishedDelete != null) {
                    // Keep the result visible instead of immediately opening a fallback link.
                    holdName = cable.device?.deviceName
                    holdBluetooth = true
                } else if (error != null && stopReason == null) when (source) {
                    is Port.Usb -> holdName = source.device.deviceName
                    is Port.Bluetooth -> holdBluetooth = true
                }
                val reason = stopReason ?: interrupted(error ?: "Disconnected.")
                stopReason = null
                if (!cleared) checkCable(note = unfinishedDelete?.let { "${it.summary()} $reason" } ?: reason)
            }
        }
    }

    private fun listing() {
        mutable.value = mutable.value.copy(phase = Phase.LISTING, message = "Checking the device for segments.")
    }

    private suspend fun checkInventory(protocol: LogProtocol, previous: List<Segment>, afterDelete: String? = null) {
        val listed = try { protocol.inventory() } catch (_: StorageUnavailableException) { null }
        val segments = listed.orEmpty()
        val savedSizes = if (segments.isEmpty()) emptyMap() else visits.savedSizes()
        val conflicts = if (segments.isEmpty()) emptySet() else visits.conflictsIn(segments, savedSizes)
        val plan = planSync(segments, savedSizes, conflicts, previous)
        val canDelete = protocol.supportsDelete
        withContext(Dispatchers.Main) {
            lastInventory = segments
            savedPrefixes = plan.prefixes
            nextCheckAt = SystemClock.elapsedRealtime() + INVENTORY_CHECK_MS
            val message = when {
                afterDelete != null -> if (listed == null) "$afterDelete Inventory unavailable." else afterDelete
                listed == null -> "Storage unavailable"
                segments.isEmpty() -> "No segments"
                conflicts.isNotEmpty() -> "Segment conflict"
                plan.pending.isNotEmpty() -> ""
                else -> "Up to date"
            }
            val state = mutable.value
            val ready = state.copy(phase = Phase.READY, connection = requireNotNull(port).linked, canDelete = canDelete,
                message = withExportWarning(message), segments = segments, pending = plan.pending, pendingBytes = plan.bytes,
                conflicts = conflicts, prompt = afterDelete == null && plan.prompt && !state.autoSync)
            if (afterDelete == null) offerSync(ready) else mutable.value = ready
        }
    }

    fun pollStatus() {
        val state = mutable.value
        if (foreground && state.connection == Connection.LINKED && state.phase == Phase.READY && !state.prompt && !state.usbStatusUnsupported)
            statusPolls.trySend(Unit)
    }

    fun refresh() {
        val state = mutable.value
        if (!foreground || state.phase != Phase.READY || state.prompt) return
        listing()
        submit(Check(lastInventory))
    }

    fun setAutoCheck(enabled: Boolean) {
        prefs.edit().putBoolean(AUTO_CHECK, enabled).apply()
        mutable.update { it.copy(autoCheck = enabled) }
    }

    fun setAutoSync(enabled: Boolean) {
        prefs.edit().putBoolean(AUTO_SYNC, enabled).apply()
        mutable.update { it.copy(autoSync = enabled) }
        val state = mutable.value
        if (!enabled || state.phase != Phase.READY) return
        if (state.pending.isEmpty()) refresh() else offerSync(state)
    }

    fun requestSync() {
        val state = mutable.value
        if (foreground && state.phase == Phase.READY && state.pending.isNotEmpty()) {
            mutable.value = state.copy(prompt = true)
        }
    }

    fun dismissSync() {
        mutable.update { it.copy(prompt = false) }
    }

    fun confirmSync() {
        val state = mutable.value
        if (state.prompt) offerSync(state, confirmed = true)
    }

    fun syncSegments(linkId: Long, segments: List<Segment>) {
        if (!foreground) return
        val state = mutable.value
        val batch = state.selectedSync(linkId, segments, savedPrefixes) ?: return
        startSync(state, batch)
    }

    fun deleteSegments(linkId: Long, segments: List<Segment>) {
        if (!foreground) return
        val state = mutable.value
        val batch = state.selectedDelete(linkId, segments) ?: return
        if (batch.targets.isEmpty()) {
            mutable.value = state.copy(message = batch.summary())
            return
        }
        mutable.value = state.copy(phase = Phase.DELETING, message = "Deleting from the board.")
        submit(batch)
    }

    private fun offerSync(state: LogScreenState, confirmed: Boolean = false) {
        if (!foreground || state.phase != Phase.READY || state.pending.isEmpty() || (!state.autoSync && !confirmed)) {
            mutable.value = state
            return
        }
        startSync(state, SyncBatch(state.pending, state.pendingBytes, emptyList()))
    }

    private fun startSync(state: LogScreenState, batch: SyncBatch) {
        mutable.value = state.copy(phase = Phase.SYNCING, prompt = false, message = "Syncing to this phone.",
            transferProgress = TransferProgress(batch.bytes))
        submit(batch)
    }

    private suspend fun importSegments(protocol: LogProtocol, batch: SyncBatch) {
        synced.changing {
            val meter = TransferMeter(batch.bytes, SystemClock.elapsedRealtime())
            for (segment in batch.segments) {
                currentCoroutineContext().ensureActive()
                visits.importSegment(segment) { offset, sink ->
                    transfer(protocol, segment, offset, sink, Phase.SYNCING, meter)
                }
                // Publish a committed segment even if the next one fails or the user unplugs now.
                changes.update { it + 1 }
            }
        }
        withContext(Dispatchers.Main) {
            // Publish the remaining inventory once, not a copy of a long list after every imported file.
            nextCheckAt = SystemClock.elapsedRealtime() + INVENTORY_CHECK_MS
            mutable.value = batch.finished(mutable.value)
        }
    }

    fun choose(segment: Segment): String? {
        val state = mutable.value
        val owner = inbox ?: return null
        if (!foreground || state.phase != Phase.READY || state.prompt || pick != null || segment !in state.segments) return null
        pick = Pick(owner, segment)
        saved[UNCONFIRMED] = segment.name
        mutable.value = state.copy(phase = Phase.PICKING, message = "Choose where to export ${segment.name}.")
        return segment.name
    }

    fun destination(uri: Uri?, pickerFailed: Boolean = false) {
        val selection = pick
        pick = null
        val state = mutable.value
        if (selection == null || state.phase != Phase.PICKING || selection.owner !== inbox) {
            // The original connection is gone or the process was restarted. Never replay this URI.
            if (uri == null && selection == null) return
            val note = if (uri == null) {
                saved.remove<String>(UNCONFIRMED)
                "Export canceled"
            } else "Export interrupted"
            if (state.phase == Phase.CLOSING) stopReason = note
            mutable.value = state.copy(message = note)
            return
        }
        if (uri == null || uri.scheme != ContentResolver.SCHEME_CONTENT) {
            saved.remove<String>(UNCONFIRMED)
            val note = when {
                pickerFailed -> "Could not open the system file picker."
                uri != null -> "Cannot write to document"
                else -> "Export canceled"
            }
            offerSync(state.copy(phase = Phase.READY, message = note))
            return
        }
        mutable.value = state.copy(phase = Phase.COPYING, copying = selection.segment, transferProgress = TransferProgress(selection.segment.size),
            message = "Exporting ${selection.segment.name}.")
        submit(Save(selection.segment, uri))
    }

    private fun submit(work: LogWork) {
        if (inbox?.trySend(work)?.isSuccess != true) stop("The board is no longer connected.")
    }

    private fun transfer(protocol: LogProtocol, segment: Segment, offset: Long, sink: OutputStream, phase: Phase,
        meter: TransferMeter) {
        meter.beginRange(offset)
        mutable.update { if (it.phase == phase) it.copy(copying = segment) else it }
        var lastUpdate = SystemClock.elapsedRealtime()
        protocol.copyRange(segment, offset, segment.size - offset, sink) { written ->
            val now = SystemClock.elapsedRealtime()
            if (now - lastUpdate >= 150 || written == segment.size) {
                lastUpdate = now
                val progress = meter.progressAt(written, now)
                mutable.update { if (it.phase == phase) it.copy(transferProgress = progress) else it }
            }
        }
    }

    private suspend fun save(protocol: LogProtocol, work: Save) {
        currentCoroutineContext().ensureActive()
        val sink = app.contentResolver.openOutputStream(work.uri, "wt")
            ?: throw IOException("Could not open the chosen document for writing.")
        val meter = TransferMeter(work.segment.size, SystemClock.elapsedRealtime())
        sink.buffered().use { transfer(protocol, work.segment, 0, it, Phase.COPYING, meter) }
        withContext(Dispatchers.Main) {
            saved.remove<String>(UNCONFIRMED)
            offerSync(mutable.value.copy(phase = Phase.READY, copying = null, transferProgress = null,
                message = "Exported all ${work.segment.size} bytes of ${work.segment.name}."))
        }
    }

    fun disconnect() {
        holdName = cable.device?.deviceName
        holdBluetooth = true
        stop("Disconnected.")
    }

    private fun interrupted(reason: String): String = if (mutable.value.phase == Phase.SYNCING)
        "$reason Sync incomplete." else reason

    private fun stop(reason: String) {
        val state = mutable.value
        if (state.phase == Phase.OFF) return
        if (state.phase == Phase.CLOSING) {
            mutable.update { it.copy(connection = available()) }
            return
        }
        val message = interrupted(reason)
        val worker = link
        if (worker == null) {
            cancelGrant()
            offline(message)
            return
        }
        stopReason = message
        mutable.value = state.copy(phase = Phase.CLOSING, connection = available(), linkId = 0, canDelete = false, prompt = false,
            copying = null, transferProgress = null,
            usbStatus = null, usbStatusAt = 0, usbStatusUnsupported = false, message = "Disconnecting.")
        worker.cancel()
    }

    private fun withExportWarning(note: String) = saved.get<String>(UNCONFIRMED)?.let {
        "$note Export may be incomplete: $it".trimStart()
    } ?: note

    private fun available(): Connection {
        val radio = bluetooth ?: return cable.state
        if (cable.state != Connection.NONE) return cable.state
        return if (radio.needsPairing) Connection.BLUETOOTH_PAIRING_REQUIRED else Connection.BLUETOOTH
    }

    private fun offline(note: String) {
        savedPrefixes = emptyMap()
        val state = mutable.value
        mutable.value = LogScreenState(connection = available(), autoCheck = state.autoCheck, autoSync = state.autoSync,
            message = withExportWarning(note), usbNeedsPermission = cable.state == Connection.ATTACHED)
    }

    override fun onCleared() {
        cleared = true
        cancelGrant()
        app.unregisterReceiver(receiver)
        link?.cancel()
        super.onCleared()
    }

    private companion object {
        var lastLinkId = 0L // Main thread; never reuse a live port's ID across ViewModels.
        val interruptedRadioPhases = setOf(Phase.OPENING, Phase.LISTING, Phase.SYNCING, Phase.COPYING, Phase.DELETING)
        const val CABLE_CHECK_MS = 5_000L
        const val INVENTORY_CHECK_MS = 30_000L
        const val AUTO_CHECK = "check_while_connected"
        const val AUTO_SYNC = "sync_while_connected"
        const val TICKET = "request_number"
        const val UNCONFIRMED = "unconfirmed_save"
    }
}
