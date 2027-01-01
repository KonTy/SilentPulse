package com.silentpulse.messenger.feature.watchsync

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import javax.inject.Inject

/** The phone's Bluetooth and the permissions to use it, which exist since Android 12. */
class BluetoothAccess @Inject constructor(private val context: Context) {

    val manager: BluetoothManager? get() = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    /** Null on a phone without Bluetooth. */
    val adapter: BluetoothAdapter? get() = manager?.adapter

    val isOn: Boolean get() = adapter?.isEnabled == true

    val supported: Boolean
        get() = adapter != null && context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)

    val canConnect: Boolean
        get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || granted(Manifest.permission.BLUETOOTH_CONNECT)

    val canAdvertise: Boolean
        get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            canConnect && granted(Manifest.permission.BLUETOOTH_ADVERTISE)

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
