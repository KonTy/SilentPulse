package com.silentpulse.messenger.feature.watchsync.source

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
    val silent: Boolean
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
    suspend fun calendar(fromMs: Long, toMs: Long): List<CalendarEvent>?

    /** Starred first, then by name. */
    suspend fun contacts(): List<PhoneContact>?
}

/** Leaves out what the user does not send. Empty rather than null, so the watch clears what it had. */
class SelectedPhoneData @Inject constructor(
    private val preferences: WatchSyncPreferences,
    private val notificationSource: NotificationSource,
    private val calendarSource: CalendarSource,
    private val contactSource: ContactSource
) : PhoneData {

    override suspend fun notifications() =
        if (!preferences.sends(DataKind.NOTIFICATIONS)) emptyList()
        else notificationSource.read(preferences.excludedApps, preferences.hideText)

    override suspend fun calendar(fromMs: Long, toMs: Long) =
        if (!preferences.sends(DataKind.CALENDAR)) emptyList() else calendarSource.read(fromMs, toMs)

    override suspend fun contacts() =
        if (!preferences.sends(DataKind.CONTACTS)) emptyList() else contactSource.read()
}
