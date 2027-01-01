package com.silentpulse.messenger.feature.watchsync.garmin

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.ParcelUuid
import com.silentpulse.messenger.feature.watchsync.BluetoothAccess
import com.silentpulse.messenger.feature.watchsync.releaseEach
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Lets the Garmin app find the phone and connect to it. The watch starts every
 * connection, so while it waits this costs one Bluetooth advertisement four
 * times a second; less often is easily missed by the watch's short scan.
 */
@SuppressLint("MissingPermission") // GarminServer checks it first.
internal class AndroidGarminRadio(
    private val context: Context, private val bluetooth: BluetoothAccess
) : GarminRadio {

    private companion object {
        val SERVICE: UUID = UUID.fromString("53500001-7761-7463-682d-73696c656e74")
        val DATA: UUID = UUID.fromString("53500002-7761-7463-682d-73696c656e74")
        val REPLY: UUID = UUID.fromString("53500003-7761-7463-682d-73696c656e74")
        val ITEMS: UUID = UUID.fromString("53500004-7761-7463-682d-73696c656e74")
        val NOTIFY_SWITCH: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    /** Kept as Android gave them: an address alone does not say which type it is. */
    private val devices = ConcurrentHashMap<String, BluetoothDevice>()
    private var server: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertising: AdvertiseCallback? = null
    private lateinit var listener: GarminRadio.Listener

    override fun open(listener: GarminRadio.Listener): Boolean {
        this.listener = listener
        advertiser = bluetooth.adapter?.bluetoothLeAdvertiser ?: return false
        server = bluetooth.manager?.openGattServer(context, callback)
        return server?.addService(service()) == true
    }

    override fun advertise() {
        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settings: AdvertiseSettings) = listener.onAdvertising(true)
            override fun onStartFailure(error: Int) = listener.onAdvertising(false)
        }
        advertising = callback
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()
        val data = AdvertiseData.Builder().addServiceUuid(ParcelUuid(SERVICE)).build()
        try {
            advertiser?.startAdvertising(settings, data, callback)
        } catch (_: IllegalStateException) { // Bluetooth was just switched off.
            listener.onAdvertising(false)
        }
    }

    override fun respond(peer: String, requestId: Int, value: ByteArray?, offset: Int) {
        val status = if (value != null) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE
        devices[peer]?.let { server?.sendResponse(it, requestId, status, offset, value) }
    }

    @Suppress("DEPRECATION") // The replacement needs Android 13.
    override fun notify(peer: String, part: ByteArray): Boolean {
        val server = server ?: return false
        val device = devices[peer] ?: return false
        val items = server.getService(SERVICE)?.getCharacteristic(ITEMS) ?: return false
        items.value = part
        return server.notifyCharacteristicChanged(device, items, false)
    }

    override fun disconnect(peer: String) {
        devices[peer]?.let { server?.cancelConnection(it) }
    }

    override fun close() = releaseEach(
        { advertising?.let { advertiser?.stopAdvertising(it) } },
        { server?.close() }
    )

    private fun service() = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
        addCharacteristic(BluetoothGattCharacteristic(
            DATA,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        ))
        addCharacteristic(BluetoothGattCharacteristic(
            REPLY, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ
        ))
        addCharacteristic(BluetoothGattCharacteristic(ITEMS, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0).apply {
            addDescriptor(BluetoothGattDescriptor(
                NOTIFY_SWITCH, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
            ))
        })
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) =
            listener.onServiceAdded(status == BluetoothGatt.GATT_SUCCESS)

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            listener.onConnectionChanged(peer(device))
            if (newState == BluetoothProfile.STATE_DISCONNECTED) devices.remove(device.address)
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray
        ) {
            val supported = !preparedWrite && offset == 0 && characteristic.uuid == DATA
            listener.onWrite(peer(device), requestId.takeIf { responseNeeded }, value.takeIf { supported })
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic
        ) {
            if (characteristic.uuid == REPLY) listener.onRead(peer(device), requestId, offset)
            else respond(peer(device), requestId, null)
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray
        ) {
            if (descriptor.uuid == NOTIFY_SWITCH && !preparedWrite) {
                val on = value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                listener.onSubscribe(peer(device), requestId.takeIf { responseNeeded }, on)
            } else if (responseNeeded) {
                respond(peer(device), requestId, null)
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) =
            listener.onSent(peer(device), status == BluetoothGatt.GATT_SUCCESS)
    }

    private fun peer(device: BluetoothDevice): String = device.address.also { devices[it] = device }
}
