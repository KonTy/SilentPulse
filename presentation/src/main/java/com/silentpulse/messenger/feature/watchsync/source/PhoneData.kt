package com.silentpulse.messenger.feature.watchsync.source

import android.content.Context
import android.os.SystemClock
import com.silentpulse.messenger.feature.watchsync.SyncWakeLock
import com.silentpulse.messenger.feature.watchsync.WatchSyncPreferences
import javax.inject.Inject

enum class DataKind(val wireName: String) {
    NOTIFICATIONS("notifications"),
    CALENDAR("calendar"),
    CONTACTS("contacts")
}

data class PhoneNotification(
    val id: String,
    val app: String,
    val title: String,
    val text: String,
    val timeMs: Long,
    val silent: Boolean,
    /** Differs when what it says does, also where the user hides that. Stays on the phone. */
    val content: Int = 0
)

/** All-day events start and end at midnight UTC. */
data class CalendarEvent(
    val id: String,
    val title: String,
    val startMs: Long,
    val endMs: Long,
    val allDay: Boolean,
    val location: String,
    val description: String
)

data class PhoneContact(val name: String, val numbers: List<String>)

/** What the phone holds right now. Null means it cannot be read, so the watch should keep what it has. */
interface PhoneData {
    /** Newest first. */
    suspend fun notifications(): List<PhoneNotification>?

    /** By start time. */
    suspend fun calendar(window: CalendarWindow): List<CalendarEvent>?

    /** Starred first, then by name. Stops once [more] returns false for a name and number. */
    suspend fun contacts(more: (String, String) -> Boolean = { _, _ -> true }): List<PhoneContact>?
}

/**
 * Leaves out what the user does not send. Empty rather than null, whatever the permissions, so the
 * watch clears what it had. A source that takes too long counts as unreadable.
 */
class SelectedPhoneData internal constructor(
    private val preferences: WatchSyncPreferences,
    private val notificationSource: NotificationSource,
    private val calendarSource: CalendarSource,
    private val contactSource: ContactSource,
    limits: Limits,
    keepAwake: () -> AutoCloseable,
    elapsed: () -> Long
) : PhoneData {

    /** How long a sync waits for one source, and how long it may use a read that an earlier one did not wait for. */
    enum class Limits(val readMs: Long, val keepMs: Long) {
        /** Two slow sources stay below the 2 silent minutes after which the watch switches its Bluetooth off. */
        BOLIDE(45_000, 0),
        /** The watch has about 20 seconds for everything, and often comes only once an hour. */
        GARMIN(5_000, 65 * 60_000)
    }

    class Factory @Inject constructor(
        private val context: Context,
        private val preferences: WatchSyncPreferences,
        private val notificationSource: NotificationSource,
        private val calendarSource: CalendarSource,
        private val contactSource: ContactSource
    ) {
        fun create(limits: Limits): PhoneData = SelectedPhoneData(
            preferences, notificationSource, calendarSource, contactSource, limits,
            keepAwake = { SyncWakeLock(context, "watch-read").also { it.hold(AWAKE_MS) } },
            elapsed = SystemClock::elapsedRealtime
        )
    }

    private companion object {
        const val AWAKE_MS = 60_000L
    }

    // What is shown changes by the minute, so an old answer is of no use
    private val notificationRead = TimedRead<List<PhoneNotification>>(limits.readMs, 0, keepAwake, elapsed)
    private val calendarRead = TimedRead<List<CalendarEvent>>(limits.readMs, limits.keepMs, keepAwake, elapsed)
    private val contactRead = TimedRead<List<PhoneContact>>(limits.readMs, limits.keepMs, keepAwake, elapsed)

    override suspend fun notifications(): List<PhoneNotification>? {
        if (!preferences.sends(DataKind.NOTIFICATIONS)) return emptyList()
        val excluded = preferences.excludedApps
        val hideText = preferences.hideText
        return notificationRead.read(excluded to hideText) { notificationSource.read(excluded, hideText) }
    }

    override suspend fun calendar(window: CalendarWindow) =
        if (!preferences.sends(DataKind.CALENDAR)) emptyList()
        else calendarRead.read(window.fromMs to window.toMs) { calendarSource.read(window) }

    override suspend fun contacts(more: (String, String) -> Boolean) =
        if (!preferences.sends(DataKind.CONTACTS)) emptyList()
        else contactRead.read(Unit) { contactSource.read(more) }
}
