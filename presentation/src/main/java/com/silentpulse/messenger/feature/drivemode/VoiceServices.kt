package com.silentpulse.messenger.feature.drivemode

import android.Manifest
import android.app.ActivityManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.silentpulse.messenger.R
import com.silentpulse.messenger.feature.drivemode.SpeechDiagnostics as Timber

/** Starts and stops the services that use the microphone, from the app, the widget and the Quick Settings tiles. */
object VoiceServices {

    fun hasMicrophone(context: Context): Boolean = ContextCompat.checkSelfPermission(
        context, Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

    /** Tells the user why nothing starts, where the permission can't be asked for. */
    fun explainMissingMicrophone(context: Context) {
        Toast.makeText(context, R.string.voice_microphone_missing, Toast.LENGTH_LONG).show()
    }

    /**
     * Returns false if the service can't start. Android refuses microphone services without the
     * permission, and most services that are started from the background.
     */
    fun start(context: Context, service: Class<out Service>): Boolean {
        if (!hasMicrophone(context)) return false
        return try {
            ContextCompat.startForegroundService(context, Intent(context, service))
            true
        } catch (e: IllegalStateException) {
            Timber.e("Voice service start not allowed")
            false
        } catch (e: SecurityException) {
            Timber.e("Voice service start not allowed")
            false
        }
    }

    fun stop(context: Context, service: Class<out Service>) {
        context.stopService(Intent(context, service))
    }

    /** Settings can be out of date after the process was killed, so the running services are checked instead. */
    @Suppress("DEPRECATION") // Still works for the app's own services
    fun isRunning(context: Context, service: Class<out Service>): Boolean {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return manager.getRunningServices(Int.MAX_VALUE).any { it.service.className == service.name }
    }
}
