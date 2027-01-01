package com.silentpulse.messenger.feature.watchsync

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.silentpulse.messenger.R
import com.silentpulse.messenger.feature.watchsync.bolide.BolideSync
import com.silentpulse.messenger.feature.watchsync.garmin.GarminServer
import com.silentpulse.messenger.injection.appComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/**
 * Runs only when a watch cannot be served without it: for Garmin, whose app connects to the phone,
 * and for BolideOS on phones that cannot tell when the watch is near.
 */
class WatchSyncService : Service() {

    private companion object {
        const val CHANNEL = "watch_sync"
        const val NOTIFICATION = 4302
        const val ACTION_WAIT_AGAIN = "com.silentpulse.messenger.WATCH_SYNC_WAIT_AGAIN"
        /** Longer than the watch keeps its Bluetooth on after a sync, or it would connect again at once. */
        const val PAUSE_MS = 3 * 60_000L
        const val PAUSE_AFTER_PROBLEM_MS = 15 * 60_000L
    }

    @Inject lateinit var manager: WatchSyncManager
    @Inject lateinit var bluetooth: BluetoothAccess
    @Inject lateinit var bolideSync: BolideSync
    @Inject lateinit var garminServer: GarminServer

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val waitAgain by lazy {
        PendingIntent.getService(
            this, 0, Intent(this, WatchSyncService::class.java).setAction(ACTION_WAIT_AGAIN),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
    private val alarms by lazy { getSystemService(Context.ALARM_SERVICE) as AlarmManager }

    private val bluetoothState = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_ON -> open()
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> close()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        appComponent.inject(this)
        registerReceiver(bluetoothState, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        scope.launch { bolideSync.finished.collect(::pause) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else 0
            ServiceCompat.startForeground(this, NOTIFICATION, notification(), type)
        } catch (e: RuntimeException) { // The Bluetooth permission was taken away.
            Timber.w("watch sync service: ${e.javaClass.simpleName}")
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_WAIT_AGAIN) waitForWatch() else open()
        return START_STICKY
    }

    private fun open() {
        if (manager.servesGarmin()) garminServer.open() else garminServer.close()
        waitForWatch()
    }

    private fun waitForWatch() {
        if (bluetooth.isOn && manager.waitsForWatch() && bolideSync.isPaired) {
            alarms.cancel(waitAgain)
            bolideSync.start(BolideSync.Trigger.WAIT)
        }
    }

    private fun close() {
        alarms.cancel(waitAgain)
        garminServer.close()
        if (manager.waitsForWatch()) bolideSync.stop()
    }

    private fun pause(problem: SyncProblem?) {
        if (!manager.waitsForWatch()) return
        val at = SystemClock.elapsedRealtime() + if (problem == null) PAUSE_MS else PAUSE_AFTER_PROBLEM_MS
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, waitAgain)
        } else {
            alarms.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, waitAgain)
        }
    }

    private fun notification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.watch_sync_title), NotificationManager.IMPORTANCE_MIN)
            )
        }
        val settings = PendingIntent.getActivity(
            this, 0, Intent(this, WatchSyncActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_watch_black_24dp)
            .setContentTitle(getString(R.string.watch_sync_running))
            .setContentIntent(settings)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        unregisterReceiver(bluetoothState)
        alarms.cancel(waitAgain)
        garminServer.close()
        if (bolideSync.state.value == BolideSync.State.WAITING) bolideSync.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
