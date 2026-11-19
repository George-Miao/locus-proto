package dev.miao.locus

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.net.MacAddress
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BoardAddressTest {
    @Test fun savedAssociationOpensTheStaticRandomPeerWithoutAnotherScan() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val adapter = requireNotNull(context.getSystemService(BluetoothManager::class.java).adapter)
        val saved = MacAddress.fromString("e2:ac:9b:43:12:0f")
        val peer = adapter.locusDevice(saved)
        assertEquals("E2:AC:9B:43:12:0F", peer.address)
        assertEquals(BluetoothDevice.ADDRESS_TYPE_RANDOM, peer.addressType)
    }
}
