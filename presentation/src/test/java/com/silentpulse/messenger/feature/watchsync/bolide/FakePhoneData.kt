package com.silentpulse.messenger.feature.watchsync.bolide

import com.silentpulse.messenger.feature.watchsync.source.CalendarEvent
import com.silentpulse.messenger.feature.watchsync.source.CalendarWindow
import com.silentpulse.messenger.feature.watchsync.source.PhoneContact
import com.silentpulse.messenger.feature.watchsync.source.PhoneData
import com.silentpulse.messenger.feature.watchsync.source.PhoneNotification
import com.silentpulse.messenger.feature.watchsync.source.PostTimes

internal class FakePhoneData(
    var notifications: List<PhoneNotification>? = emptyList(),
    var events: List<CalendarEvent>? = emptyList(),
    var contacts: List<PhoneContact>? = emptyList()
) : PhoneData {
    val usedTimes = HashSet<PostTimes>()

    override suspend fun notifications(times: PostTimes) = notifications.also { usedTimes += times }
    override suspend fun calendar(window: CalendarWindow) = events?.filter(window::holds)
    override suspend fun contacts(more: (String, String) -> Boolean) = contacts
}
