package dev.miao.locus

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.SystemClock
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun UsbDevice.isLocus() = vendorId == 0x1b4f && productId == 0x0030

// Run on IO. The connection never leaves this scope, even if open races cancellation.
internal suspend fun withUsbLogs(manager: UsbManager, device: UsbDevice, use: suspend (LogProtocol) -> Unit) {
    val owner = currentCoroutineContext()
    owner.ensureActive()
    val port = CdcAcmSerialDriver(device).ports.getOrNull(1)
        ?: throw IOException("No download port. The device needs firmware with two USB serial ports.")
    val connection = manager.openDevice(device) ?: throw IOException("Could not open the USB device.")
    // UsbSerialPort.open takes ownership of connection, including on failure.
    port.open(connection)
    port.use {
        try {
            port.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            port.setDTR(false)
            // One endpoint packet per read: never truncate a packet or wait for a later one.
            val packet = ByteArray(port.readEndpoint.maxPacketSize)
            // Give the firmware time to observe DTR low and abandon any old request.
            drainOldReplies(port, packet, owner)
            port.setDTR(true)
            drainOldReplies(port, packet, owner)
            var replyDeadline = 0L
            use(LogProtocol(packet, { input -> readPacket(port, input, owner, replyDeadline) }) { bytes, size ->
                owner.ensureActive()
                port.write(bytes, size, 3000)
                replyDeadline = SystemClock.elapsedRealtime() + 10_000
            })
        } finally {
            // A detached device can reject DTR. The enclosing use still closes the port.
            try { port.setDTR(false) } catch (_: IOException) { }
        }
    }
}

private fun drainOldReplies(port: UsbSerialPort, packet: ByteArray, owner: CoroutineContext) {
    val start = SystemClock.elapsedRealtime()
    var lastData = start
    while (true) {
        owner.ensureActive()
        val n = port.read(packet, 250)
        val now = SystemClock.elapsedRealtime()
        if (n > 0) lastData = now
        if (now - lastData >= 250) return
        if (now - start >= 3000) throw IOException("The USB download port did not go idle.")
    }
}

private fun readPacket(port: UsbSerialPort, packet: ByteArray, owner: CoroutineContext, deadline: Long): Int {
    while (true) {
        owner.ensureActive()
        val remaining = deadline - SystemClock.elapsedRealtime()
        if (remaining <= 0) throw SocketTimeoutException("The device did not send its reply in time.")
        val n = port.read(packet, minOf(500L, remaining).toInt())
        if (n > 0) return n
        // A zero-length USB packet or poll timeout is not file EOF.
    }
}
