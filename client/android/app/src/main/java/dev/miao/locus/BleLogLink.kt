package dev.miao.locus

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import no.nordicsemi.android.ble.WriteRequest
import no.nordicsemi.android.ble.callback.FailCallback

internal interface BleLogLink {
    val needsPairing: Boolean

    // One IO worker owns the protocol until use returns. No command runs during discovery or pairing.
    suspend fun useLogs(use: suspend (LogProtocol) -> Unit)
}

private const val MAX_ATT_PAYLOAD = 517 - 3
private const val GATT_TIMEOUT_MS = 8_000L
private const val REPLY_TIMEOUT_MS = 15_000L
private const val BOND_TIMEOUT_MS = 60_000L
// BondStatus exposes the variant, but the public SDK does not name PAIRING_VARIANT_PASSKEY.
private const val PASSKEY_ENTRY_VARIANT = 1
private const val REPAIR_BOND = "If the board's bond changed, forget Locus in Android Bluetooth settings and pair again with USB debug open."

// Android can keep a physical LE link up for a second GATT client, even across activity
// recreation. After an abort do not mistake a new BluetoothGatt object for a new wire.
// Accessed only on main; no Activity, packet contents or bond keys are retained.
private val interruptedPeers = mutableSetOf<BluetoothDevice>()

@SuppressLint("MissingPermission")
internal fun BluetoothDevice.canStartLogConnection(): Boolean {
    if (this !in interruptedPeers) return true
    if (isConnected(BluetoothDevice.TRANSPORT_LE)) return false
    interruptedPeers.remove(this)
    return true
}

// A handle is bound to the actual characteristics from *one* service discovery. Main owns
// its lifetime, bonding observer and notification routing; only the protocol worker blocks.
@SuppressLint("MissingPermission")
internal class GattLogLink(
    private val device: BluetoothDevice,
    private val subscribe: () -> WriteRequest,
    private val unsubscribe: () -> Unit,
    private val writeCommand: (ByteArray, Int) -> WriteRequest,
    private val abandonConnection: () -> Unit,
) : BleLogLink {
    private val main = Handler(Looper.getMainLooper())
    private var live = true
    private var active: ReplyInbox? = null
    private var bonding: CompletableDeferred<Boolean>? = null
    val carriedCommands get() = active?.sentCommand == true

    override val needsPairing: Boolean
        get() = try { device.bondState != BluetoothDevice.BOND_BONDED } catch (_: SecurityException) { true }

    fun bondResult(success: Boolean) { bonding?.complete(success) }
    fun notified(value: ByteArray?) { active?.offer(value) }

    fun invalidate() {
        live = false
        val inbox = active
        if (inbox?.sentCommand == true) interruptedPeers += device
        active = null
        inbox?.cancel()
    }

    // Called on main. A companion-device association alone is not a Bluetooth bond. Android
    // owns the passkey dialog; never intercept it, supply a PIN, or remove an old system bond.
    private suspend fun pairIfNeeded() {
        if (device.bondState == BluetoothDevice.BOND_BONDED) return
        val result = CompletableDeferred<Boolean>()
        bonding = result
        try {
            if (device.bondState == BluetoothDevice.BOND_NONE && !device.createBond(BluetoothDevice.TRANSPORT_LE)) {
                throw IOException("Android could not start Bluetooth pairing. $REPAIR_BOND")
            }
            if (device.bondState != BluetoothDevice.BOND_BONDED &&
                withTimeoutOrNull(BOND_TIMEOUT_MS) { result.await() } != true) {
                throw IOException("Bluetooth pairing did not finish. Retry with the code from the board's USB debug port.")
            }
        } finally {
            bonding = null
        }
    }

    private fun requirePrivateLink() {
        val bond = device.getBondStatus(BluetoothDevice.TRANSPORT_LE)
        val encryption = device.getEncryptionStatus(BluetoothDevice.TRANSPORT_LE)
        if (bond == null || bond.pairingAlgorithm != BluetoothDevice.PAIRING_ALGORITHM_SC ||
            (bond.pairingVariant != PASSKEY_ENTRY_VARIANT && bond.pairingVariant != BluetoothDevice.PAIRING_VARIANT_PIN &&
                bond.pairingVariant != BluetoothDevice.PAIRING_VARIANT_PASSKEY_CONFIRMATION) ||
            encryption == null || encryption.algorithm != BluetoothDevice.ENCRYPTION_ALGORITHM_AES || encryption.keySize != 16) {
            throw IOException("Bluetooth sync requires an encrypted passkey-authenticated connection. $REPAIR_BOND")
        }
    }

    override suspend fun useLogs(use: suspend (LogProtocol) -> Unit) = withContext(Dispatchers.IO) {
        val inbox = ReplyInbox(currentCoroutineContext())
        var subscribed = false
        var commandSubmitted = false
        var protocol: LogProtocol? = null
        try {
            withContext(Dispatchers.Main.immediate) {
                if (!live) throw IOException("The Bluetooth log connection is no longer available.")
                if (active != null) throw IOException("The Bluetooth log connection is already in use.")
                active = inbox
                pairIfNeeded()
            }
            // The board protects the reply CCCD as well as command writes. No command can
            // race this acknowledgement, even if the board notifies before the write callback.
            inbox.await(subscribe(), main, "subscribe to Bluetooth log replies")
            subscribed = true
            // Authenticate this physical LE connection. The board also enforces security on
            // every command write and reply; no Binder queries are needed per data chunk.
            requirePrivateLink()
            val stream = LogProtocol(ByteArray(MAX_ATT_PAYLOAD), inbox::read) { bytes, size ->
                commandSubmitted = false
                inbox.beforeCommand()
                val request = writeCommand(bytes, size)
                commandSubmitted = true
                inbox.await(request, main, "write the Bluetooth log command", command = true)
                inbox.expectReply()
            }
            protocol = stream
            use(stream)
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                if (active === inbox) {
                    active = null
                    if (live) {
                        // Flushing a local queue or toggling the CCCD cannot retract a partial
                        // command or a notification still in flight at the board. Only a new
                        // GATT connection may issue another command after abandoning a frame.
                        if (inbox.corrupt || (commandSubmitted && protocol?.atReplyBoundary == false)) {
                            interruptedPeers += device
                            abandonConnection()
                        } else if (subscribed) unsubscribe()
                    }
                }
            }
        }
    }
}

private class ReplyInbox(private val owner: CoroutineContext) {
    // One READ returns at most 1024 bytes + a header. Even a whole reply fragmented into
    // single bytes can arrive before Android delivers the command-write completion.
    private val packets = ArrayBlockingQueue<ByteArray>(1024 + 64)
    @Volatile private var failure: IOException? = null
    val corrupt get() = failure != null
    private var deadline = 0L
    var sentCommand = false // Main only, including the instant before enqueue.
        private set

    fun offer(value: ByteArray?) {
        if (failure != null) return
        if (value == null || value.isEmpty() || value.size > MAX_ATT_PAYLOAD || !packets.offer(value)) {
            failure = IOException("Invalid or overflowing Bluetooth log reply.")
        }
    }

    fun cancel() { owner.cancel(CancellationException("Bluetooth log connection closed.")) }

    private fun checkOpen() {
        owner.ensureActive()
        failure?.let { throw it }
    }

    fun beforeCommand() {
        checkOpen()
        if (packets.isNotEmpty()) {
            val error = IOException("Unexpected bytes between Bluetooth log replies.")
            failure = error
            throw error
        }
    }

    fun expectReply() { deadline = SystemClock.elapsedRealtime() + REPLY_TIMEOUT_MS }

    // LogProtocol is synchronous on IO. Bound the time in the Nordic queue as well as on
    // the air; check cancellation during either wait, never block the GATT/main callbacks.
    fun await(request: WriteRequest, main: Handler, operation: String, command: Boolean = false) {
        checkOpen()
        val ack = CountDownLatch(1)
        var status = BluetoothGatt.GATT_SUCCESS
        var queueError: RuntimeException? = null
        request.setHandler(main).timeout(GATT_TIMEOUT_MS)
            .done { ack.countDown() }
            .fail { _, reason -> status = reason; ack.countDown() }
            .invalid { status = FailCallback.REASON_NULL_ATTRIBUTE; ack.countDown() }
        // A stop/service invalidation on main cancels owner. Order submission on that same
        // looper so a delayed worker cannot enqueue a stale request after invalidation.
        main.post {
            if (!owner.isActive) {
                status = FailCallback.REASON_CANCELLED
                ack.countDown()
            } else try {
                if (command) sentCommand = true
                request.enqueue()
            } catch (e: RuntimeException) {
                queueError = e
                ack.countDown()
            }
        }
        val end = SystemClock.elapsedRealtime() + GATT_TIMEOUT_MS
        while (true) {
            checkOpen()
            val left = end - SystemClock.elapsedRealtime()
            if (left <= 0) throw SocketTimeoutException("Timed out trying to $operation.")
            if (ack.await(minOf(200L, left), TimeUnit.MILLISECONDS)) break
        }
        checkOpen()
        queueError?.let { throw IOException("Could not $operation.", it) }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            val help = if (status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION ||
                status == BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION) " $REPAIR_BOND" else ""
            throw IOException("Could not $operation (code $status).$help")
        }
    }

    fun read(destination: ByteArray): Int {
        while (true) {
            checkOpen()
            val left = deadline - SystemClock.elapsedRealtime()
            if (left <= 0) throw SocketTimeoutException("The board did not finish its Bluetooth reply in time.")
            val packet = packets.poll(minOf(200L, left), TimeUnit.MILLISECONDS) ?: continue
            checkOpen()
            packet.copyInto(destination)
            return packet.size
        }
    }
}
