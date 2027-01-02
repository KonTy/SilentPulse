package com.silentpulse.messenger.feature.watchsync.bolide

import com.silentpulse.messenger.feature.watchsync.source.CalendarEvent
import com.silentpulse.messenger.feature.watchsync.source.DataKind
import com.silentpulse.messenger.feature.watchsync.source.PhoneContact
import com.silentpulse.messenger.feature.watchsync.source.PhoneNotification
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import okio.Buffer
import java.io.IOException

/** One kind of data, ready to send. The watch repeats [digest] later to say that it holds exactly this. */
internal class LinkSet(val kind: DataKind, val digest: String, val messages: List<ByteArray>)

internal sealed interface WatchMessage {
    /** With [live] the watch wants to stay connected and get every change. */
    data class Hello(
        val version: Int, val name: String?, val digests: Map<String, String>, val live: Boolean
    ) : WatchMessage
    data class Ack(val of: String, val digest: String?, val ok: Boolean) : WatchMessage
    /** A live watch goes back to syncing at times of its own and is about to disconnect. */
    object LeavesLive : WatchMessage
}

/** The JSON of link protocol version 1. */
internal object LinkMessages {
    const val VERSION = 1
    const val SYNC_COMPLETE = "sync_complete"
    private const val APP = "silentpulse"

    /** Leaves room for the fields around the items in a page of 32 KB and a message of 64 KB. */
    private const val PAGE_ITEMS = 32_768 - 512
    private const val MESSAGE_ITEMS = LinkFrames.MAX_MESSAGE - 512

    fun hello(timeMs: Long, zone: String) = message("hello") {
        name("v").value(VERSION.toLong())
        name("app").value(APP)
        name("time_ms").value(timeMs)
        name("tz").value(zone)
    }

    fun syncComplete() = message(SYNC_COMPLETE) {}

    /** There are no pages for notifications, so the oldest stay behind when they do not fit one message. */
    fun notifications(notifications: List<PhoneNotification>): LinkSet {
        val items = pages(notifications.map(::item), MESSAGE_ITEMS).first()
        val digest = digest(items)
        return LinkSet(DataKind.NOTIFICATIONS, digest, listOf(
            message(DataKind.NOTIFICATIONS.wireName, items) { name("digest").value(digest) }
        ))
    }

    fun calendar(events: List<CalendarEvent>, fromMs: Long, toMs: Long) =
        paged(DataKind.CALENDAR, events.map(::item)) {
            name("from_ms").value(fromMs)
            name("to_ms").value(toMs)
        }

    fun contacts(contacts: List<PhoneContact>) = paged(DataKind.CONTACTS, contacts.map(::item)) {}

    /** Null for messages this version does not know. */
    fun parse(message: ByteArray): WatchMessage? {
        val fields = try {
            JsonReader.of(Buffer().write(message)).readJsonValue() as? Map<*, *>
        } catch (e: RuntimeException) { // Moshi's JsonDataException
            throw IOException("malformed message", e)
        } ?: throw IOException("not an object")
        return when (fields["type"]) {
            "hello_ack" -> WatchMessage.Hello(
                version = (fields["v"] as? Double)?.toInt() ?: 0,
                name = fields["name"] as? String,
                digests = (fields["digests"] as? Map<*, *>).orEmpty().entries.mapNotNull { (kind, digest) ->
                    if (kind is String && digest is String) kind to digest else null
                }.toMap(),
                live = fields["live"] == true
            )
            "ack" -> WatchMessage.Ack(
                of = fields["of"] as? String ?: return null,
                digest = fields["digest"] as? String,
                ok = fields["ok"] == true
            )
            "watch_state" -> if (fields["live"] == false) WatchMessage.LeavesLive else null
            else -> null
        }
    }

    private fun item(notification: PhoneNotification) = json {
        name("id").value(notification.id)
        name("app").value(notification.app)
        name("title").value(notification.title)
        name("text").value(notification.text)
        name("time_ms").value(notification.timeMs)
        name("silent").value(notification.silent)
    }

    private fun item(event: CalendarEvent) = json {
        name("id").value(event.id)
        name("title").value(event.title)
        name("start_ms").value(event.startMs)
        name("end_ms").value(event.endMs)
        name("all_day").value(event.allDay)
        name("location").value(event.location)
        name("description").value(event.description)
    }

    private fun item(contact: PhoneContact) = json {
        name("name").value(contact.name)
        name("numbers").beginArray()
        contact.numbers.forEach { value(it) }
        endArray()
    }

    private fun paged(kind: DataKind, items: List<ByteArray>, fields: JsonWriter.() -> Unit): LinkSet {
        val digest = digest(items)
        val pages = pages(items, PAGE_ITEMS)
        return LinkSet(kind, digest, pages.mapIndexed { index, page ->
            message(kind.wireName, page) {
                name("digest").value(digest)
                fields()
                name("page").value(index.toLong())
                name("pages").value(pages.size.toLong())
            }
        })
    }

    /** At least one page, so that an empty set is sent too. */
    private fun pages(items: List<ByteArray>, maxBytes: Int): List<List<ByteArray>> {
        val pages = mutableListOf(mutableListOf<ByteArray>())
        var size = 0
        for (item in items) {
            if (size + item.size + 1 > maxBytes && pages.last().isNotEmpty()) {
                pages += mutableListOf<ByteArray>()
                size = 0
            }
            pages.last() += item
            size += item.size + 1
        }
        return pages
    }

    private fun digest(items: List<ByteArray>): String =
        Buffer().apply { items.forEach { write(it).writeByte('\n'.code) } }.sha256().hex().take(16)

    private fun message(
        type: String, items: List<ByteArray>? = null, fields: JsonWriter.() -> Unit
    ): ByteArray = json {
        name("type").value(type)
        fields()
        if (items != null) {
            name("items").valueSink().use { sink ->
                sink.writeByte('['.code)
                items.forEachIndexed { index, item ->
                    if (index > 0) sink.writeByte(','.code)
                    sink.write(item)
                }
                sink.writeByte(']'.code)
            }
        }
    }

    private fun json(fields: JsonWriter.() -> Unit): ByteArray {
        val out = Buffer()
        JsonWriter.of(out).beginObject().apply(fields).endObject()
        return out.readByteArray()
    }
}
