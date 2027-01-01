package com.silentpulse.messenger.feature.watchsync.garmin

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.ParcelUuid
import com.silentpulse.messenger.feature.watchsync.BluetoothAccess
import com.silentpulse.messenger.feature.watchsync.SyncWakeLock
import com.silentpulse.messenger.feature.watchsync.WatchSyncPreferences
import com.silentpulse.messenger.feature.watchsync.source.SelectedPhoneData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.TimeZone
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lets the Garmin app find the phone and fetch its data. The watch starts every
 * connection, so while it waits this costs one Bluetooth advertisement four
 * times a second; less often is easily missed by the watch's short scan.
 */
@Singleton
@SuppressLint("MissingPermission") // open() checks it first.
class GarminServer @Inject constructor(
    private val context: Context,
    private val preferences: WatchSyncPreferences,
    private val bluetooth: BluetoothAccess,
    private val data: SelectedPhoneData
) {
    enum class State { OFF, WAITING, UNAVAILABLE }

    private companion object {
        val SERVICE: UUID = UUID.fromString("53500001-7761-7463-682d-73696c656e74")
        val DATA: UUID = UUID.fromString("53500002-7761-7463-682d-73696c656e74")
        val REPLY: UUID = UUID.fromString("53500003-7761-7463-682d-73696c656e74")
        val ITEMS: UUID = UUID.fromString("53500004-7761-7463-682d-73696c656e74")
        val NOTIFY_SWITCH: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        /** Reading the phone's data, the longest step between two Bluetooth events. */
        const val READ_MS = 15_000L
    }

    private val _state = MutableStateFlow(State.OFF)
    val state: StateFlow<State> = _state

    private var running: Running? = null

    /** Starts over when it is already open, so that a changed key takes effect. */
    @Synchronized
    fun open() {
        close()
        val key = preferences.garminKey ?: return
        if (!bluetooth.canAdvertise || !bluetooth.isOn) return
        running = Running(key).also { it.start() }
    }

    @Synchronized
    fun close() {
        running?.stop()
        running = null
        _state.value = State.OFF
    }

    /** One opened server. Events are handled one after another, because reading the phone's data takes a moment. */
    private inner class Running(key: ByteArray) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val events = Channel<suspend () -> Unit>(Channel.UNLIMITED)
        private val wakeLock = SyncWakeLock(context, "garmin-sync")
        private val session = GarminSession(key, preferences) {
            wakeLock.hold(READ_MS)
            try {
                GarminItems.read(data, System.currentTimeMillis(), TimeZone.getDefault())
            } finally {
                wakeLock.release()
            }
        }
        private var server: BluetoothGattServer? = null
        private var advertiser: BluetoothLeAdvertiser? = null
        /** The device a notification is on its way to. */
        private var receiver: BluetoothDevice? = null

        fun start() {
            scope.launch { for (event in events) event() }
            advertiser = bluetooth.adapter?.bluetoothLeAdvertiser
            server = if (advertiser == null) null else bluetooth.manager?.openGattServer(context, callback)
            if (server?.addService(service()) != true) _state.value = State.UNAVAILABLE
        }

        fun stop() {
            scope.cancel()
            try {
                advertiser?.stopAdvertising(advertising)
                server?.close()
            } catch (e: RuntimeException) { // Bluetooth or the permission is already gone.
                Timber.w("garmin server: ${e.javaClass.simpleName}")
            }
        }

        private fun service() = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
            addCharacteristic(BluetoothGattCharacteristic(
                DATA,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            ))
            addCharacteristic(BluetoothGattCharacteristic(
                REPLY, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ
            ))
            addCharacteristic(BluetoothGattCharacteristic(
                ITEMS, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0
            ).apply {
                addDescriptor(BluetoothGattDescriptor(
                    NOTIFY_SWITCH,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
                ))
            })
        }

        private val advertising = object : AdvertiseCallback() {
            override fun onStartSuccess(settings: AdvertiseSettings) {
                _state.value = State.WAITING
            }

            override fun onStartFailure(error: Int) {
                Timber.w("garmin server: advertising error $error")
                _state.value = State.UNAVAILABLE
            }
        }

        private val callback = object : BluetoothGattServerCallback() {
            override fun onServiceAdded(status: Int, service: BluetoothGattService) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    _state.value = State.UNAVAILABLE
                    return
                }
                advertiser?.startAdvertising(
                    AdvertiseSettings.Builder()
                        .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                        .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                        .setConnectable(true)
                        .build(),
                    AdvertiseData.Builder().addServiceUuid(ParcelUuid(SERVICE)).build(),
                    advertising
                )
            }

            // Other devices come and go on the same server; the one being sent to may leave without a last word
            override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) = handle {
                if (device == receiver) receiver = null
            }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
                preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray
            ) = handle {
                val accepted = !preparedWrite && offset == 0 && characteristic.uuid == DATA && receive(value)
                if (responseNeeded) respond(device, requestId, accepted)
                if (accepted && receiver != device) sendPart(device)
            }

            override fun onCharacteristicReadRequest(
                device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic
            ) = handle {
                val reply = session.reply
                val known = characteristic.uuid == REPLY && offset <= reply.size
                respond(device, requestId, known, offset, if (known) reply.copyOfRange(offset, reply.size) else null)
            }

            override fun onDescriptorWriteRequest(
                device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
                preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray
            ) = handle {
                if (responseNeeded) respond(device, requestId, descriptor.uuid == NOTIFY_SWITCH && !preparedWrite)
            }

            override fun onNotificationSent(device: BluetoothDevice, status: Int) = handle {
                receiver = null
                if (status == BluetoothGatt.GATT_SUCCESS) sendPart(device)
            }
        }

        private fun handle(event: suspend () -> Unit) {
            events.trySend(event)
        }

        private suspend fun receive(frame: ByteArray): Boolean = try {
            session.write(frame)
            if (session.isComplete) preferences.garminLastSync = System.currentTimeMillis()
            true
        } catch (e: GarminProtocolException) {
            Timber.w("garmin server: refused, ${e.message}")
            false
        }

        /** One notification at a time; the next follows once this one is sent. */
        @Suppress("DEPRECATION") // The replacement needs Android 13.
        private fun sendPart(device: BluetoothDevice) {
            val server = server ?: return
            val items = server.getService(SERVICE)?.getCharacteristic(ITEMS) ?: return
            items.value = session.nextPart() ?: return
            receiver = device.takeIf { server.notifyCharacteristicChanged(it, items, false) }
        }

        private fun respond(
            device: BluetoothDevice, requestId: Int, ok: Boolean, offset: Int = 0, value: ByteArray? = null
        ) {
            val status = if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE
            server?.sendResponse(device, requestId, status, offset, value)
        }
    }
}
