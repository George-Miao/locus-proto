package dev.miao.locus

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.MacAddress
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import no.nordicsemi.android.ble.BleManager
import no.nordicsemi.android.ble.data.Data
import no.nordicsemi.android.ble.observer.BondingObserver
import no.nordicsemi.android.ble.observer.ConnectionObserver
import java.io.IOException
import java.util.Locale
import java.util.UUID

private val batteryService = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
private val batteryLevel = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
private val statusService = UUID.fromString("38324ed0-7f13-4d2e-8f52-2d19ba00f001")
private val statusSnapshot = UUID.fromString("38324ed0-7f13-4d2e-8f52-2d19ba00f002")
private val positionSnapshot = UUID.fromString("38324ed0-7f13-4d2e-8f52-2d19ba00f003")
private val errorSnapshot = UUID.fromString("38324ed0-7f13-4d2e-8f52-2d19ba00f004")
private val logCommand = UUID.fromString("38324ed0-7f13-4d2e-8f52-2d19ba00f005")
private val logReply = UUID.fromString("38324ed0-7f13-4d2e-8f52-2d19ba00f006")
private val capacitySnapshot = UUID.fromString("38324ed0-7f13-4d2e-8f52-2d19ba00f007")
private val cccd = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

// Android stores the association in lowercase. GATT needs uppercase and the board's address type.
internal fun BluetoothAdapter.locusDevice(address: MacAddress): BluetoothDevice =
    getRemoteLeDevice(address.toString().uppercase(Locale.ROOT), BluetoothDevice.ADDRESS_TYPE_RANDOM)

// Samples belong to one GATT client. Late callbacks cannot update the next connection.
private class BatteryClient(
    context: Context,
    private val logsInvalidated: (BatteryClient) -> Unit,
) : BleManager(context) {
    private var battery: BluetoothGattCharacteristic? = null
    private var snapshot: BluetoothGattCharacteristic? = null
    private var position: BluetoothGattCharacteristic? = null
    private var diagnostics: BluetoothGattCharacteristic? = null
    private var capacity: BluetoothGattCharacteristic? = null
    private var endpoint: GattLogLink? = null
    val logs: BleLogLink? get() = endpoint
    var reconnectAfterAbort = false
        private set
    private var latestErrors: BoardErrors? = null
    private var latestCapacity: StorageCapacity? = null
    var servicesReady by mutableStateOf(false)
    var level by mutableStateOf<Int?>(null)
        private set
    var status by mutableStateOf<DeviceStatus?>(null)
        private set
    var statusAt by mutableLongStateOf(0L)
        private set
    var positionAt by mutableLongStateOf(0L)
        private set
    var errorsAt by mutableLongStateOf(0L)
        private set
    var capacityAt by mutableLongStateOf(0L)
        private set

    init {
        setBondingObserver(object : BondingObserver {
            override fun onBondingRequired(device: BluetoothDevice) = Unit // Leave Android's passkey dialog alone.
            override fun onBonded(device: BluetoothDevice) { endpoint?.bondResult(true) }
            override fun onBondingFailed(device: BluetoothDevice) { endpoint?.bondResult(false) }
        })
    }

    // Skip Nordic's INFO-level hex dumps of private application payloads.
    override fun getMinLogPriority() = Log.WARN

    override fun isRequiredServiceSupported(gatt: BluetoothGatt): Boolean {
        battery = gatt.getService(batteryService)?.getCharacteristic(batteryLevel)
        val service = gatt.getService(statusService)
        snapshot = service?.getCharacteristic(statusSnapshot)
        position = service?.getCharacteristic(positionSnapshot)
        diagnostics = service?.getCharacteristic(errorSnapshot)
        capacity = service?.getCharacteristic(capacitySnapshot)
        val command = service?.getCharacteristic(logCommand)
        val reply = service?.getCharacteristic(logReply)
        if (command != null && command.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0 &&
            reply != null && reply.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 &&
            reply.getDescriptor(cccd) != null) {
            val link = GattLogLink(gatt.device,
                subscribe = { enableNotifications(reply) },
                unsubscribe = { disableNotifications(reply).enqueue() },
                writeCommand = { bytes, size ->
                    // Explicitly use acknowledged ATT writes. Nordic splits at the current MTU - 3.
                    writeCharacteristic(command, bytes, 0, size, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT).split()
                },
                abandonConnection = ::abandonStream)
            endpoint = link
            setNotificationCallback(reply).setHandler(null).with { _, data -> link.notified(data.value) }
        }
        return battery != null || snapshot != null || endpoint != null
    }

    override fun initialize() {
        readAndSubscribe(snapshot) { data ->
            val report = data.decode { DeviceStatus.decode(it, errors = latestErrors, capacity = latestCapacity) }
            if (report != null && !report.storage.hasFilesystem) {
                // A later mount must not inherit the previous card's usage.
                latestCapacity = null
                capacityAt = 0L
            }
            status = report?.withPosition(status?.position)
            statusAt = if (report == null) 0L else SystemClock.elapsedRealtime()
        }
        readAndSubscribe(position) { data ->
            val sample = data.decode { BoardPosition.decode(it) }
            status = status?.withPosition(sample)
            positionAt = if (sample == null) 0L else SystemClock.elapsedRealtime()
        }
        readAndSubscribe(diagnostics) { data ->
            latestErrors = data.decode { BoardErrors.decode(it) }
            val current = status
            if (current != null && current.errors != latestErrors) status = current.copy(errors = latestErrors)
            errorsAt = if (latestErrors == null) 0L else SystemClock.elapsedRealtime()
        }
        readAndSubscribe(capacity) { data ->
            val current = status
            latestCapacity = if (current?.storage?.hasFilesystem == false) null else data.decode { StorageCapacity.decode(it) }
            if (current != null && current.capacity != latestCapacity) status = current.copy(capacity = latestCapacity)
            capacityAt = if (latestCapacity == null) 0L else SystemClock.elapsedRealtime()
        }
        readAndSubscribe(battery) { data ->
            level = data.getIntValue(Data.FORMAT_UINT8, 0)?.takeIf { it in 0..100 }
        }
    }

    // Either notification may arrive first. A worse fix discards values immediately;
    // a later status update cannot restore them or advance the position timestamp.
    private fun DeviceStatus.withPosition(sample: BoardPosition?): DeviceStatus {
        val usable = when {
            sample == null || gnss?.positionValid != true || pvtAgeDs == null || pvtAgeDs >= 30 -> null
            gnss.fixType !in 3..4 && sample.altitudeMslMm != null -> sample.copy(altitudeMslMm = null)
            else -> sample
        }
        return if (this.position == usable) this else copy(position = usable)
    }

    private inline fun <T> Data.decode(record: (ByteArray) -> T?): T? =
        try { value?.let(record) } catch (_: IOException) { null }

    private fun readAndSubscribe(source: BluetoothGattCharacteristic?, receive: (Data) -> Unit) {
        if (source == null) return
        val received: (BluetoothDevice, Data) -> Unit = { _, data ->
            if (source === battery || source === snapshot || source === position || source === diagnostics || source === capacity)
                receive(data)
        }
        if ((source.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
            setNotificationCallback(source).with(received)
            enableNotifications(source).enqueue()
        }
        readCharacteristic(source).with(received).enqueue()
    }

    override fun onDeviceReady() {
        // Optional MTU negotiation must not delay status readiness on an unauthenticated link.
        if (endpoint != null && mtu == 23) requestMtu(517).enqueue()
    }

    private fun abandonStream() {
        if (reconnectAfterAbort) return
        reconnectAfterAbort = true
        invalidateLogs()
        disconnect().timeout(5_000).enqueue()
    }

    fun invalidateLogs() {
        val old = endpoint ?: return
        endpoint = null
        old.invalidate()
        logsInvalidated(this)
    }

    override fun close() {
        invalidateLogs()
        super.close()
    }

    override fun onServicesInvalidated() {
        // A Service Changed indication can invalidate discovery without dropping the LE
        // connection. An active stream must not survive rediscovery on that same wire.
        if (isConnected && endpoint?.carriedCommands == true) abandonStream() else invalidateLogs()
        battery = null
        snapshot = null
        position = null
        diagnostics = null
        capacity = null
        latestErrors = null
        latestCapacity = null
        servicesReady = false
        level = null
        status = null
        statusAt = 0L
        positionAt = 0L
        errorsAt = 0L
        capacityAt = 0L
    }
}

// Association identifies the board. Only a live GATT link can set connected to true.
internal class BatteryLink(
    private val activity: ComponentActivity,
    private val logsChanged: (BleLogLink?) -> Unit,
) {
    private val manager = activity.getSystemService(CompanionDeviceManager::class.java)
    private val adapter = activity.getSystemService(BluetoothManager::class.java)?.adapter
    val available = manager != null && adapter != null &&
        activity.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)
    private var board by mutableStateOf<AssociationInfo?>(null)
    val associated get() = board != null
    private var client by mutableStateOf<BatteryClient?>(null)
    private val readyClient get() = client?.takeIf { it.servicesReady }
    val connected get() = readyClient != null
    var busy by mutableStateOf(false)
        private set
    val level get() = readyClient?.level
    val status get() = readyClient?.status
    val statusAt get() = readyClient?.statusAt ?: 0L
    val positionAt get() = readyClient?.positionAt ?: 0L
    val errorsAt get() = readyClient?.errorsAt ?: 0L
    val capacityAt get() = readyClient?.capacityAt ?: 0L
    var message by mutableStateOf("")
        private set
    private var foreground = false
    private var finding = false

    private val permission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) connect() else message = "Nearby devices permission denied"
    }
    private val chooser = activity.registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        finding = false
        refresh()
        if (associated && it.resultCode == android.app.Activity.RESULT_OK) connect()
        else message = "No board selected."
    }

    fun resume() {
        foreground = true
        refresh()
        if (associated && permitted()) open()
    }

    fun stop() {
        foreground = false
        val old = client
        client = null
        old?.close()
        logsChanged(null)
        busy = false
        if (old != null) message = ""
    }

    private fun refresh() {
        if (!available) return
        try {
            board = manager?.myAssociations?.firstOrNull()
        } catch (_: SecurityException) { message = "Cannot read the linked device." }
    }

    fun pair() {
        if (!available || finding || associated) return
        val filter = ScanFilter.Builder().setDeviceName("Locus").setServiceUuid(ParcelUuid(batteryService)).build()
        val request = AssociationRequest.Builder().addDeviceFilter(
            BluetoothLeDeviceFilter.Builder().setScanFilter(filter).build()
        ).build()
        finding = true
        message = "Searching for Locus"
        fun failed() { finding = false; message = "No board selected" }
        var chooserShown = false
        fun launch(sender: IntentSender) {
            if (activity.isDestroyed || activity.isFinishing) return
            chooserShown = true
            try { chooser.launch(IntentSenderRequest.Builder(sender).build()) }
            catch (_: RuntimeException) { failed() }
        }
        try {
            manager?.associate(request, activity.mainExecutor, object : CompanionDeviceManager.Callback() {
                override fun onAssociationPending(intentSender: IntentSender) = launch(intentSender)
                override fun onAssociationCreated(info: AssociationInfo) {
                    board = info
                    if (!chooserShown && !activity.isDestroyed) {
                        finding = false
                        connect()
                    }
                }
                override fun onFailure(error: CharSequence?) = failed()
            })
        } catch (_: RuntimeException) { failed() }
    }

    private fun permitted() =
        activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun connect() {
        if (!associated) return
        if (!permitted()) {
            permission.launch(Manifest.permission.BLUETOOTH_CONNECT)
            return
        }
        open()
    }

    @SuppressLint("MissingPermission")
    private fun open() {
        val mac = board?.deviceMacAddress ?: return
        if (!foreground || client != null || !permitted()) return
        val reader = BatteryClient(activity.applicationContext) { stale ->
            if (client === stale) logsChanged(null)
        }
        client = reader
        fun lost(detail: String) {
            if (client !== reader) return
            client = null
            reader.close()
            logsChanged(null)
            busy = false
            message = detail
        }
        reader.setConnectionObserver(object : ConnectionObserver {
            override fun onDeviceConnecting(device: BluetoothDevice) = Unit
            override fun onDeviceConnected(device: BluetoothDevice) = Unit
            override fun onDeviceReady(device: BluetoothDevice) {
                if (client === reader && reader.isReady && !reader.reconnectAfterAbort) {
                    reader.servicesReady = true
                    busy = false
                    message = ""
                    logsChanged(reader.logs)
                }
            }
            override fun onDeviceDisconnecting(device: BluetoothDevice) {
                if (client === reader) {
                    reader.servicesReady = false
                    reader.invalidateLogs()
                    busy = true
                    message = "Disconnecting Bluetooth."
                }
            }
            override fun onDeviceFailedToConnect(device: BluetoothDevice, reason: Int) = lost("Bluetooth connection failed (code $reason)")
            override fun onDeviceDisconnected(device: BluetoothDevice, reason: Int) {
                if (client !== reader) return
                lost("Bluetooth disconnected.")
                // The logical log session ended midway through a frame. Restore the live
                // status service on a fresh physical link, never reusing its old byte stream.
                if (reader.reconnectAfterAbort && foreground && permitted()) open()
            }
        })
        try {
            val device = adapter?.locusDevice(mac) ?: return lost("Bluetooth is unavailable.")
            if (!device.canStartLogConnection()) {
                return lost("The interrupted Bluetooth link is still open. Disconnect other clients from Locus, then reconnect.")
            }
            busy = true
            message = "Connecting to Locus."
            reader.connect(device).timeout(12000).enqueue()
        } catch (_: SecurityException) { lost("Nearby devices permission denied") }
        catch (_: IllegalArgumentException) { lost("The saved Bluetooth address is invalid.") }
    }

    fun forget() {
        val id = board?.id ?: return
        try {
            manager?.disassociate(id)
            val active = foreground
            stop()
            foreground = active
            refresh()
            message = ""
        } catch (_: RuntimeException) { message = "Android could not remove the link." }
    }
}
