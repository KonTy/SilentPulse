package com.silentpulse.messenger.feature.watchsync.source

import android.app.Notification
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.service.notification.StatusBarNotification
import com.silentpulse.messenger.feature.drivemode.SilentPulseNotificationListener
import com.silentpulse.messenger.feature.watchsync.WatchSyncPreferences
import com.silentpulse.messenger.feature.watchsync.releaseEach
import javax.inject.Inject

/** Tells when something changed that a connected watch may show. */
interface PhoneChanges {

    /** Called on any thread. */
    interface Listener {
        /** [urgent] when the user chose it, so it should not wait for more changes. */
        fun onChange(kind: DataKind, urgent: Boolean)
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
        private val filter = NotificationFilter()
        private var closed = false

        private val notifications: (StatusBarNotification?) -> Unit = { changed ->
            if (changed == null) filter.clear()
            val matters = changed == null || filter.matters(
                changed.key,
                isSendable = (changed.notification?.flags ?: 0) and NotificationSelection.NEVER == 0 &&
                    changed.packageName !in preferences.excludedApps
            )
            if (matters && preferences.sends(DataKind.NOTIFICATIONS)) listener.onChange(DataKind.NOTIFICATIONS, false)
        }

        private val system = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_DATE_CHANGED -> listener.onChange(DataKind.CALENDAR, false)
                    BluetoothAdapter.ACTION_STATE_CHANGED -> {
                        val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                        if (state != BluetoothAdapter.STATE_ON) listener.onReconnectNeeded()
                    }
                    else -> listener.onReconnectNeeded()
                }
            }
        }

        private val choices = preferences.observeChoices { kind ->
            follow(kind)
            listener.onChange(kind, true)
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
            override fun onChange(selfChange: Boolean, uri: Uri?) = listener.onChange(kind, false)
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

/**
 * Leaves out the many updates of notifications no watch shows, such as the progress of a download.
 * The first is let through, because the watch may still show what the notification was before.
 */
internal class NotificationFilter {
    private val quiet = HashSet<String>()

    @Synchronized
    fun matters(key: String, isSendable: Boolean): Boolean {
        if (!isSendable) return quiet.add(key)
        quiet -= key
        return true
    }

    /** Now and then, so that it does not remember notifications long gone. */
    @Synchronized
    fun clear() = quiet.clear()
}
