package com.silentpulse.messenger.feature.watchsync

import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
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
        for (service in PairedWatches.SERVICES) { // An advertisement may have room for only one.
            request.addDeviceFilter(
                BluetoothLeDeviceFilter.Builder()
                    .setScanFilter(ScanFilter.Builder().setServiceUuid(ParcelUuid.fromString(service)).build())
                    .build()
            )
        }
        from.getSystemService(CompanionDeviceManager::class.java).associate(request.build(), callback, null)
    }

    /** Whether [link] would let Android tell when this watch is near. */
    fun canLink(address: String) = canObserve && association(address) == null

    /**
     * Asks the user to link a watch that is paired already. For a single device with a known address Android
     * 8 to 16 looks among the paired ones first, so it need not be found by a search.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    fun link(from: android.app.Activity, address: String, callback: CompanionDeviceManager.Callback) {
        val request = AssociationRequest.Builder()
            .addDeviceFilter(BluetoothDeviceFilter.Builder().setAddress(address.uppercase()).build())
            .setSingleDevice(true)
            .build()
        try {
            from.getSystemService(CompanionDeviceManager::class.java).associate(request, callback, null)
        } catch (e: RuntimeException) {
            Timber.w("watch presence: ${e.javaClass.simpleName}")
            callback.onFailure(e.javaClass.simpleName)
        }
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
