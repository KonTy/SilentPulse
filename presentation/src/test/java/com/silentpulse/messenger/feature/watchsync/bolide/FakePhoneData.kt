package com.silentpulse.messenger.feature.watchsync.bolide

import com.silentpulse.messenger.feature.watchsync.source.CalendarEvent
import com.silentpulse.messenger.feature.watchsync.source.CalendarWindow
import com.silentpulse.messenger.feature.watchsync.source.PhoneContact
import com.silentpulse.messenger.feature.watchsync.source.PhoneData
import com.silentpulse.messenger.feature.watchsync.source.PhoneNotification

internal class FakePhoneData(
    var notifications: List<PhoneNotification>? = emptyList(),
    var events: List<CalendarEvent>? = emptyList(),
    var contacts: List<PhoneContact>? = emptyList()
) : PhoneData {
    override suspend fun notifications() = notifications
    override suspend fun calendar(window: CalendarWindow) = events?.filter(window::holds)
    override suspend fun contacts(more: (String, String) -> Boolean) = contacts
}
