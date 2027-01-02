package com.silentpulse.messenger.feature.watchsync.bolide

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.IntentCompat
import com.silentpulse.messenger.feature.watchsync.PrivacyGate
import com.silentpulse.messenger.feature.watchsync.SyncException
import com.silentpulse.messenger.feature.watchsync.SyncProblem
import com.silentpulse.messenger.feature.watchsync.releaseEach
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.UUID

/** One Bluetooth connection to the watch's link service. Android takes one operation at a time, so this does too. */
@SuppressLint("MissingPermission") // BolideSync checks it first.
internal class BolideGatt(
    private val context: Context, private val device: BluetoothDevice,
    private val mtuMs: Long = MTU_MS, private val busyMs: Long = BUSY_MS
) : BolideLink {

    private companion object {
        val SERVICE: UUID = UUID.fromString("0000b001-0000-0000-0000-00a57e401d05")
        val WRITE: UUID = UUID.fromString("0000b002-0000-0000-0000-00a57e401d05")
        val NOTIFY: UUID = UUID.fromString("0000b003-0000-0000-0000-00a57e401d05")
        val NOTIFY_SWITCH: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val WANTED_MTU = 517
        const val DEFAULT_MTU = 23
        const val WRITE_HEADER = 3
        /** Bluetooth's limit for one value, whatever the MTU. */
        const val MAX_VALUE = 512
        /** Shorter than Android's own 30 seconds, which end like a broken link. */
        const val CONNECT_MS = 20_000L
        const val STEP_MS = 10_000L
        const val MTU_MS = 3_000L
        /** For another app to finish writing. Android takes one write per device at a time, whoever it is from. */
        const val BUSY_MS = 5_000L
        /** Not always the same, so that two apps do not keep step. */
        val BUSY_PAUSE_MS = 20L..50L
        /** Time for the user to confirm on both sides. */
        const val BOND_MS = 60_000L
    }

    private enum class Step { CONNECT, MTU, DISCOVER, SUBSCRIBE, WRITE }
    private class Pending(val step: Step, val status: CompletableDeferred<Int> = CompletableDeferred())

    private val incoming = Channel<ByteArray>(Channel.UNLIMITED)
    private val joiner = LinkFrames.Joiner()
    private var gatt: BluetoothGatt? = null
    private var outlet: BluetoothGattCharacteristic? = null
    @Volatile private var pending: Pending? = null
    @Volatile private var lost = false
    @Volatile private var mtu = DEFAULT_MTU

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                finish(Step.CONNECT, status)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                lost = true
                pending?.status?.completeExceptionally(disconnected(status))
                incoming.close(disconnected(status))
            }
        }

        // Another app on the same link can change it at any time
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) this@BolideGatt.mtu = mtu
            finish(Step.MTU, BluetoothGatt.GATT_SUCCESS)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) = finish(Step.DISCOVER, status)

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) =
            finish(Step.SUBSCRIBE, status)

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int
        ) = finish(Step.WRITE, status)

        @Deprecated("Android 13 and later call the other one")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) =
            receive(characteristic.value)

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray
        ) = receive(value)
    }

    private fun finish(step: Step, status: Int) {
        pending?.takeIf { it.step == step }?.status?.complete(status)
    }

    private fun receive(frame: ByteArray) {
        joiner.add(frame)?.let { incoming.trySend(it) }
    }

    private fun disconnected(status: Int) = SyncException(SyncProblem.INTERRUPTED, "disconnected ($status)")

    /** The Bluetooth chip looks out for the watch, so waiting costs nothing. */
    override suspend fun connect(patiently: Boolean) = step(
        Step.CONNECT, if (patiently) Long.MAX_VALUE else CONNECT_MS, SyncProblem.NOT_FOUND
    ) {
        gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            device.connectGatt(context, patiently, callback, BluetoothDevice.TRANSPORT_LE)
        } else {
            device.connectGatt(context, patiently, callback)
        }
        gatt != null
    }

    /** While connected, so that Android pairs over Bluetooth LE. */
    override suspend fun bond() {
        if (device.bondState == BluetoothDevice.BOND_BONDED) return
        val bonded = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val changed = IntentCompat.getParcelableExtra(
                    intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java
                )
                if (changed != device) return
                when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)) {
                    BluetoothDevice.BOND_BONDED -> bonded.complete(true)
                    BluetoothDevice.BOND_NONE -> bonded.complete(false)
                }
            }
        }
        context.registerReceiver(receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
        try {
            val started = device.createBond() || device.bondState != BluetoothDevice.BOND_NONE
            if (!started || withTimeoutOrNull(BOND_MS) { bonded.await() } != true) {
                throw SyncException(SyncProblem.NOT_PAIRED, "pairing failed")
            }
        } finally {
            context.unregisterReceiver(receiver)
        }
    }

    @Suppress("DEPRECATION") // The replacements need Android 13.
    override suspend fun open() {
        val gatt = checkNotNull(gatt)
        gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        widen(gatt)
        step(Step.DISCOVER) { gatt.discoverServices() }
        val service = gatt.getService(SERVICE)
        val inlet = service?.getCharacteristic(NOTIFY)
        val switch = inlet?.getDescriptor(NOTIFY_SWITCH)
        outlet = service?.getCharacteristic(WRITE)
        if (outlet == null || switch == null) {
            throw SyncException(SyncProblem.NO_SYNC_SERVICE, "link service not found")
        }
        gatt.setCharacteristicNotification(inlet, true)
        step(Step.SUBSCRIBE, busyMs = busyMs) {
            switch.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            gatt.writeDescriptor(switch)
        }
    }

    /**
     * Asks for larger frames and goes on without them if need be. Not cancelled in between: on some phones a
     * connection closed before the answer leaves every later request of any app on that link unanswered.
     */
    private suspend fun widen(gatt: BluetoothGatt) {
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            try {
                step(Step.MTU, mtuMs) { gatt.requestMtu(WANTED_MTU) }
            } catch (e: SyncException) {
                if (lost) throw e
                Timber.w("watch sync: ${e.message}, small frames")
            }
        }
    }

    override fun rest() {
        gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER)
    }

    @Suppress("DEPRECATION") // The replacements need Android 13.
    override suspend fun send(message: ByteArray, permit: PrivacyGate.Permit) {
        val gatt = checkNotNull(gatt)
        val outlet = checkNotNull(outlet)
        for (frame in LinkFrames.split(message, minOf(mtu - WRITE_HEADER, MAX_VALUE))) {
            step(Step.WRITE, busyMs = busyMs) {
                permit.ifValid {
                    outlet.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    outlet.value = frame
                    gatt.writeCharacteristic(outlet)
                } ?: throw permit.ended()
            }
        }
    }

    override suspend fun receive(): ByteArray = incoming.receive()

    override fun close() {
        releaseEach({ gatt?.disconnect() }, { gatt?.close() })
        gatt = null
    }

    /** Calls [start] again for up to [busyMs] while Android does not accept it, and never once it has. */
    private suspend fun step(
        step: Step,
        limitMs: Long = STEP_MS,
        problem: SyncProblem = SyncProblem.INTERRUPTED,
        busyMs: Long = 0,
        start: () -> Boolean
    ) {
        currentCoroutineContext().ensureActive()
        val waiting = Pending(step)
        pending = waiting
        val since = System.nanoTime()
        while (true) {
            if (lost) throw SyncException(SyncProblem.INTERRUPTED, "already disconnected")
            if (start()) break
            if ((System.nanoTime() - since) / 1_000_000 >= busyMs) {
                throw SyncException(problem, "$step was not accepted")
            }
            delay(BUSY_PAUSE_MS.random())
        }
        val status = withTimeoutOrNull(limitMs) { waiting.status.await() }
            ?: throw SyncException(problem, "$step took too long")
        when (status) {
            BluetoothGatt.GATT_SUCCESS -> Unit
            BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION, BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION ->
                throw SyncException(SyncProblem.NOT_PAIRED, "$step needs pairing")
            else -> throw SyncException(problem, "$step failed ($status)")
        }
    }
}
