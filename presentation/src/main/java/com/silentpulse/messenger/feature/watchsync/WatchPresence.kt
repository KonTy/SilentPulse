package com.silentpulse.messenger.feature.watchsync

import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.os.Build
import android.os.Parcelable
import android.os.ParcelUuid
import androidx.annotation.RequiresApi
import androidx.core.content.IntentCompat
import timber.log.Timber
import javax.inject.Inject

/** Finds the watch and notices when it is near, both done by Android, so the app needs no scan of its own. */
class WatchPresence @Inject constructor(private val context: Context) {

    private companion object {
        /** SilentPulse's and Microcore's services; an advertisement may have room for only one. */
        val SERVICES = listOf("0000b001", "0000a001")
            .map { ParcelUuid.fromString("$it-0000-0000-0000-00a57e401d05") }
    }

    /** Android's own dialog to pick a device. */
    val canChoose: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && hasCompanions()

    /** Since Android 12 it can also tell when the picked device is near. */
    private val canObserve: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hasCompanions()

    private fun hasCompanions() =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)

    @RequiresApi(Build.VERSION_CODES.O)
    private fun manager() = context.getSystemService(CompanionDeviceManager::class.java)

    @RequiresApi(Build.VERSION_CODES.O)
    fun choose(from: android.app.Activity, callback: CompanionDeviceManager.Callback) {
        val request = AssociationRequest.Builder()
        for (service in SERVICES) {
            request.addDeviceFilter(
                BluetoothLeDeviceFilter.Builder()
                    .setScanFilter(ScanFilter.Builder().setServiceUuid(service).build())
                    .build()
            )
        }
        from.getSystemService(CompanionDeviceManager::class.java).associate(request.build(), callback, null)
    }

    @Suppress("DEPRECATION") // Later versions still fill it in, next to their own extra.
    @RequiresApi(Build.VERSION_CODES.O)
    fun chosen(result: Intent): BluetoothDevice? =
        when (val picked = IntentCompat.getParcelableExtra(
            result, CompanionDeviceManager.EXTRA_DEVICE, Parcelable::class.java
        )) {
            is ScanResult -> picked.device
            is BluetoothDevice -> picked
            else -> null
        }

    /** True when Android wakes [WatchPresenceService] once the watch is near. */
    @Suppress("DEPRECATION") // The replacement needs Android 16.
    fun observe(address: String): Boolean {
        if (!canObserve) return false
        return try {
            val known = association(address) ?: return false
            manager().startObservingDevicePresence(known)
            true
        } catch (e: RuntimeException) {
            Timber.w("watch presence: ${e.javaClass.simpleName}")
            false
        }
    }

    @Suppress("DEPRECATION")
    fun stopObserving(address: String) {
        if (!canObserve) return
        try {
            association(address)?.let { manager().stopObservingDevicePresence(it) }
        } catch (e: RuntimeException) {
            Timber.w("watch presence: ${e.javaClass.simpleName}")
        }
    }

    @Suppress("DEPRECATION")
    fun forget(address: String) {
        if (!canChoose) return
        try {
            association(address)?.let { manager().disassociate(it) }
        } catch (e: RuntimeException) {
            Timber.w("watch presence: ${e.javaClass.simpleName}")
        }
    }

    /** The address as Android wrote it down, which may differ in case. */
    @Suppress("DEPRECATION")
    @RequiresApi(Build.VERSION_CODES.O)
    private fun association(address: String): String? =
        manager().associations.firstOrNull { it.equals(address, ignoreCase = true) }
}
