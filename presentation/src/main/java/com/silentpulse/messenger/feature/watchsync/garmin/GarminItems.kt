package com.silentpulse.messenger.feature.watchsync.garmin

import com.silentpulse.messenger.feature.watchsync.source.CalendarDays
import com.silentpulse.messenger.feature.watchsync.source.CalendarEvent
import com.silentpulse.messenger.feature.watchsync.source.PhoneContact
import com.silentpulse.messenger.feature.watchsync.source.PhoneData
import com.silentpulse.messenger.feature.watchsync.source.PhoneNotification
import com.silentpulse.messenger.feature.watchsync.source.limitUtf8
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.TimeZone

/** Something the watch should hold. Changed content makes another [hash] and so another [name]. */
internal class GarminItem(val kind: Int, val content: ByteArray) {
    val hash: ByteArray = MessageDigest.getInstance("SHA-256").digest(content).copyOf(4)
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

    /** What can be read now, in the order the watch fetches it. */
    suspend fun read(data: PhoneData, nowMs: Long, zone: TimeZone): List<GarminItem> {
        val midnight = CalendarDays.midnight(nowMs, 0, zone)
        return listOfNotNull(
            data.notifications()?.let(::notifications),
            // From midnight, as today's all-day events may have started before now
            data.calendar(midnight, CalendarDays.midnight(nowMs, CALENDAR_DAYS, zone))
                ?.let { calendar(it, nowMs, zone) },
            data.contacts()?.let(::contacts)
        )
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

    fun calendar(events: List<CalendarEvent>, nowMs: Long, zone: TimeZone): GarminItem {
        val today = CalendarDays.utcToday(nowMs, zone)
        val shown = events.filter { it.endMs > if (it.allDay) today else nowMs }.take(MAX_EVENTS)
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
        val entries = ByteArrayOutputStream()
        var count = 0
        for ((name, number) in contacts.asSequence().flatMap { c -> c.numbers.asSequence().map { c.name to it } }) {
            val entry = ByteArrayOutputStream().apply {
                text(name, 40)
                text(number, 24)
            }
            if (GarminProtocol.sealedSize(2 + entries.size() + entry.size()) > MAX_SEALED) break
            entry.writeTo(entries)
            count++
        }
        return item(CONTACTS) {
            write(littleEndian(count.toLong(), 2))
            entries.writeTo(this)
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
