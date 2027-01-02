package com.silentpulse.messenger.feature.watchsync.bolide

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.content.Context
import com.silentpulse.messenger.feature.watchsync.PrivacyGate
import com.silentpulse.messenger.feature.watchsync.SyncException
import com.silentpulse.messenger.feature.watchsync.SyncProblem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

@Suppress("DEPRECATION")
class BolideGattTest {
    private val log = CopyOnWriteArrayList<String>()
    private val frames = CopyOnWriteArrayList<Int>()
    private lateinit var callback: BluetoothGattCallback
    private val gatt = mock(BluetoothGatt::class.java)
    private val outlet = mock(BluetoothGattCharacteristic::class.java)
    @Volatile private var onMtu: () -> Boolean = { true }

    private fun gatt(mtuMs: Long): BolideGatt {
        val device = mock(BluetoothDevice::class.java)
        `when`(device.connectGatt(any(), anyBoolean(), any())).thenAnswer {
            callback = it.getArgument(2)
            callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
            gatt
        }
        `when`(gatt.requestMtu(anyInt())).thenAnswer { log += "mtu"; onMtu() }
        `when`(gatt.discoverServices()).thenAnswer {
            log += "discover"
            callback.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
            true
        }
        `when`(gatt.writeDescriptor(any())).thenAnswer {
            callback.onDescriptorWrite(gatt, it.getArgument(0), BluetoothGatt.GATT_SUCCESS)
            true
        }
        `when`(gatt.writeCharacteristic(any())).thenAnswer {
            callback.onCharacteristicWrite(gatt, outlet, BluetoothGatt.GATT_SUCCESS)
            true
        }
        `when`(outlet.setValue(any(ByteArray::class.java))).thenAnswer {
            frames += it.getArgument<ByteArray>(0).size
            true
        }
        `when`(gatt.close()).thenAnswer { log += "close"; null }
        val inlet = mock(BluetoothGattCharacteristic::class.java)
        `when`(inlet.getDescriptor(any())).thenReturn(mock(BluetoothGattDescriptor::class.java))
        val service = mock(BluetoothGattService::class.java)
        `when`(service.getCharacteristic(any())).thenAnswer {
            if (it.getArgument<UUID>(0).toString().startsWith("0000b002")) outlet else inlet
        }
        `when`(gatt.getService(any())).thenReturn(service)
        return BolideGatt(mock(Context::class.java), device, mtuMs)
    }

    private fun largestFrame(link: BolideGatt): Int = runBlocking {
        frames.clear()
        link.send(ByteArray(600), PrivacyGate().Access { true }.permit())
        frames.maxOrNull()!!
    }

    private fun answerMtu() = callback.onMtuChanged(gatt, 517, BluetoothGatt.GATT_SUCCESS)

    private fun goesOnWithSmallFrames() = runBlocking {
        val link = gatt(mtuMs = 50)
        link.connect(patiently = false)
        link.open()
        assertEquals(20, largestFrame(link))
        answerMtu()
        assertEquals("a late answer still counts", 512, largestFrame(link))
    }

    @Test
    fun `without an answer about the frame size it goes on with small frames`() = goesOnWithSmallFrames()

    @Test
    fun `when Android refuses the question it goes on with small frames`() {
        onMtu = { false }
        goesOnWithSmallFrames()
    }

    @Test
    fun `cancelling waits for the answer about the frame size before it closes`() = runBlocking {
        val link = gatt(mtuMs = 5_000)
        val job = launch(Dispatchers.Default) {
            try {
                link.connect(patiently = false)
                link.open()
            } finally {
                link.close()
            }
        }
        while ("mtu" !in log) delay(2)
        job.cancel()
        delay(100)
        assertEquals(listOf("mtu"), log.toList())
        answerMtu()
        job.join()
        assertEquals(listOf("mtu", "close"), log.toList())
    }

    @Test
    fun `cancelling waits only briefly`() = runBlocking {
        val link = gatt(mtuMs = 200)
        link.connect(patiently = false)
        val job = launch(Dispatchers.Default) { link.open() }
        while ("mtu" !in log) delay(2)
        val start = System.nanoTime()
        job.cancelAndJoin()
        assertTrue((System.nanoTime() - start) / 1_000_000 < 2_000)
        assertFalse("discover" in log)
    }

    @Test
    fun `a link lost during the question ends at once`() = runBlocking {
        onMtu = {
            callback.onConnectionStateChange(gatt, 8, BluetoothProfile.STATE_DISCONNECTED)
            true
        }
        val link = gatt(mtuMs = 60_000)
        link.connect(patiently = false)
        try {
            link.open()
            fail()
        } catch (e: SyncException) {
            assertEquals(SyncProblem.INTERRUPTED, e.problem)
        }
        assertFalse("discover" in log)
    }
}
