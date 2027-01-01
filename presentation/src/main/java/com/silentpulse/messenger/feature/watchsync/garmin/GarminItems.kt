package com.silentpulse.messenger.feature.watchsync.garmin

import com.silentpulse.messenger.feature.watchsync.source.CalendarEvent
import com.silentpulse.messenger.feature.watchsync.source.CalendarWindow
import com.silentpulse.messenger.feature.watchsync.source.DataKind
import com.silentpulse.messenger.feature.watchsync.source.PhoneContact
import com.silentpulse.messenger.feature.watchsync.source.PhoneData
import com.silentpulse.messenger.feature.watchsync.source.PhoneNotification
import com.silentpulse.messenger.feature.watchsync.source.limitUtf8
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.TimeZone

/**
 * Something the watch should hold. Changed content makes another [hash] and so another [name].
 * The watch looks an item up by its hash alone, so the kind and id are part of it: an empty
 * calendar must not pass for the empty notifications it already holds.
 */
internal class GarminItem(val kind: Int, val content: ByteArray) {
    val hash: ByteArray = MessageDigest.getInstance("SHA-256")
        .digest(byteArrayOf(kind.toByte()) + littleEndian(GARMIN_ITEM_ID, 2) + content).copyOf(4)
    val name = "$kind-" + hash.joinToString("") { "%02x".format(it) }
}

/** The phone's data in the watch app's compact form. */
internal object GarminItems {
    const val NOTIFICATIONS = 16
    const val CALENDAR = 17
    const val CONTACTS = 18

    const val MAX_NOTIFICATIONS = 15
    const val MAX_EVENTS = 40
    const val MAX_SEALED = 6_000
    private const val CALENDAR_DAYS = 14
    private const val ALL_DAY = 1

    /** [notSent] could not be read, so the watch keeps what it has. */
    class Snapshot(val items: List<GarminItem>, val notSent: Set<DataKind>)

    /** What can be read now, in the order the watch fetches it. */
    suspend fun read(data: PhoneData, nowMs: Long, zone: TimeZone): Snapshot = coroutineScope {
        val window = CalendarWindow(nowMs, 0, CALENDAR_DAYS, zone)
        val items = mapOf(
            DataKind.NOTIFICATIONS to async { data.notifications()?.let(::notifications) },
            DataKind.CALENDAR to async { data.calendar(window)?.let { calendar(it, nowMs) } },
            DataKind.CONTACTS to async { data.contacts(ContactEntries()::add)?.let(::contacts) }
        ).mapValues { it.value.await() }
        Snapshot(items.values.filterNotNull(), items.filterValues { it == null }.keys)
    }

    fun notifications(notifications: List<PhoneNotification>): GarminItem {
        val shown = notifications.take(MAX_NOTIFICATIONS)
        return item(NOTIFICATIONS) {
            write(shown.size)
            shown.forEach {
                time(it.timeMs)
                text(it.app, 24)
                text(it.title, 60)
                text(it.text, 160)
            }
        }
    }

    /** All-day events last the whole day, whatever the time in UTC. */
    fun calendar(events: List<CalendarEvent>, nowMs: Long): GarminItem {
        val shown = events.filter { it.allDay || it.endMs > nowMs }.take(MAX_EVENTS)
        return item(CALENDAR) {
            write(shown.size)
            shown.forEach {
                time(it.startMs)
                time(it.endMs)
                write(if (it.allDay) ALL_DAY else 0)
                text(it.title, 60)
                text(it.location, 40)
            }
        }
    }

    /** One entry per number, as many as fit. */
    fun contacts(contacts: List<PhoneContact>): GarminItem {
        val entries = ContactEntries()
        contacts.all { contact -> contact.numbers.all { entries.add(contact.name, it) } }
        return item(CONTACTS) {
            write(littleEndian(entries.count.toLong(), 2))
            entries.bytes.writeTo(this)
        }
    }

    private class ContactEntries {
        val bytes = ByteArrayOutputStream()
        var count = 0
            private set

        /** False when there is no room for it. */
        fun add(name: String, number: String): Boolean {
            val entry = ByteArrayOutputStream().apply {
                text(name, 40)
                text(number, 24)
            }
            if (GarminProtocol.sealedSize(2 + bytes.size() + entry.size()) > MAX_SEALED) return false
            entry.writeTo(bytes)
            count++
            return true
        }
    }

    private inline fun item(kind: Int, content: ByteArrayOutputStream.() -> Unit) =
        GarminItem(kind, ByteArrayOutputStream().apply(content).toByteArray())

    private fun ByteArrayOutputStream.time(ms: Long) = write(littleEndian((ms / 1000).coerceIn(0, 0xFFFFFFFF), 4))

    private fun ByteArrayOutputStream.text(text: String, max: Int) {
        val bytes = text.limitUtf8(max)
        write(bytes.size)
        write(bytes)
    }
}
