package com.silentpulse.messenger.feature.watchsync.source

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.os.SystemClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import com.silentpulse.messenger.feature.drivemode.SilentPulseNotificationListener
import com.silentpulse.messenger.feature.watchsync.WatchSyncPreferences
import com.silentpulse.messenger.feature.watchsync.releaseEach
import javax.inject.Inject

/** Tells when something changed that a connected watch may show. */
interface PhoneChanges {

    enum class Pace {
        /** The user chose it. */
        AT_ONCE,
        /** Someone may be waiting for it. */
        SOON,
        /** No reason to wake the phone. */
        LATER
    }

    /** Called on any thread. */
    interface Listener {
        fun onChange(kind: DataKind, pace: Pace)
        /** Only a new connection tells the watch the time, or works after Bluetooth was off. */
        fun onReconnectNeeded()
    }

    /** Nothing is registered before this or after closing what it returns. */
    fun observe(listener: Listener): AutoCloseable
}

class AndroidPhoneChanges @Inject constructor(
    private val context: Context,
    private val preferences: WatchSyncPreferences,
    private val calendarSource: CalendarSource,
    private val contactSource: ContactSource
) : PhoneChanges {

    override fun observe(listener: PhoneChanges.Listener): AutoCloseable = Observation(listener)

    private inner class Observation(private val listener: PhoneChanges.Listener) : AutoCloseable {
        private val providers = HashMap<DataKind, ContentObserver>()
        private val filter = NotificationFilter(SystemClock::elapsedRealtime)
        private var closed = false

        private val notifications: (NotificationEvent) -> Unit = { event ->
            val pace = filter.pace(event) { it.isSendable && it.packageName !in preferences.excludedApps }
            if (pace != null && preferences.sends(DataKind.NOTIFICATIONS)) {
                listener.onChange(DataKind.NOTIFICATIONS, pace)
            }
        }

        private val system = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_DATE_CHANGED -> listener.onChange(DataKind.CALENDAR, PhoneChanges.Pace.LATER)
                    BluetoothAdapter.ACTION_STATE_CHANGED -> {
                        val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                        if (state != BluetoothAdapter.STATE_ON) listener.onReconnectNeeded()
                    }
                    else -> listener.onReconnectNeeded()
                }
            }
        }

        private val choices = preferences.observeChoices { kind, _ ->
            follow(kind)
            listener.onChange(kind, PhoneChanges.Pace.AT_ONCE)
        }

        init {
            SilentPulseNotificationListener.observers += notifications
            context.registerReceiver(system, IntentFilter().apply {
                addAction(Intent.ACTION_DATE_CHANGED)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            })
            DataKind.values().forEach(::follow)
        }

        /** Watches the provider of [kind] only while the user sends it. */
        @Synchronized
        private fun follow(kind: DataKind) {
            val (uri, allowed) = when (kind) {
                DataKind.NOTIFICATIONS -> return
                DataKind.CALENDAR -> CalendarContract.CONTENT_URI to calendarSource.allowed
                DataKind.CONTACTS -> ContactsContract.AUTHORITY_URI to contactSource.allowed
            }
            val wanted = !closed && allowed && preferences.sends(kind)
            if (wanted && kind !in providers) {
                val observer = observer(kind)
                releaseEach({
                    context.contentResolver.registerContentObserver(uri, true, observer)
                    providers[kind] = observer
                })
            } else if (!wanted) {
                providers.remove(kind)?.let(context.contentResolver::unregisterContentObserver)
            }
        }

        private fun observer(kind: DataKind) = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean, uri: Uri?) = listener.onChange(kind, PhoneChanges.Pace.LATER)
        }

        @Synchronized
        override fun close() {
            closed = true
            SilentPulseNotificationListener.observers -= notifications
            releaseEach(
                { choices.close() },
                { context.unregisterReceiver(system) },
                { DataKind.values().forEach(::follow) }
            )
        }
    }
}
