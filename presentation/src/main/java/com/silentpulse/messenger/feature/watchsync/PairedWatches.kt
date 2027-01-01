package com.silentpulse.messenger.feature.watchsync

import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice

/**
 * The devices paired with this phone that may be the watch. One that is connected, perhaps to another app,
 * cannot be found by a search. Android does not always remember what a device offers, so without a
 * sure one all that are possible are in [devices]; whether it is the watch shows once it is connected.
 */
internal class PairedWatches<T>(val devices: List<T>, val isSure: Boolean) {

    class Traits(val services: Set<String>, val isLowEnergy: Boolean, val isAudio: Boolean)

    companion object {
        /** SilentPulse's and Microcore's services. */
        val SERVICES = listOf("0000b001", "0000a001").map { "$it-0000-0000-0000-00a57e401d05" }

        fun <T> among(paired: List<T>, traits: (T) -> Traits): PairedWatches<T> {
            val sure = paired.filter { device -> traits(device).services.any { it in SERVICES } }
            if (sure.isNotEmpty()) return PairedWatches(sure, isSure = true)
            return PairedWatches(
                paired.filter { device -> traits(device).let { it.isLowEnergy && !it.isAudio } }, isSure = false
            )
        }

        @SuppressLint("MissingPermission") // Without it there are no devices to ask about.
        fun traits(device: BluetoothDevice) = Traits(
            services = device.uuids.orEmpty().mapTo(HashSet()) { it.toString().lowercase() },
            isLowEnergy = device.type != BluetoothDevice.DEVICE_TYPE_CLASSIC,
            isAudio = device.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO
        )
    }
}
