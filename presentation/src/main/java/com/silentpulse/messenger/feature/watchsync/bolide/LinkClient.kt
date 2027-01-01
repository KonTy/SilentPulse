package com.silentpulse.messenger.feature.watchsync.bolide

import com.silentpulse.messenger.feature.watchsync.SyncException
import com.silentpulse.messenger.feature.watchsync.SyncProblem
import com.silentpulse.messenger.feature.watchsync.source.CalendarWindow
import com.silentpulse.messenger.feature.watchsync.source.DataKind
import com.silentpulse.messenger.feature.watchsync.source.PhoneData
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.TimeZone

/** Whole messages to and from the watch. Both functions throw [SyncException] once the link is gone. */
internal interface LinkChannel {
    suspend fun send(message: ByteArray)
    suspend fun receive(): ByteArray
}

/** [notSent] is what could not be read on the phone or was refused by the watch. */
internal data class LinkReport(val watchName: String?, val sent: Set<DataKind>, val notSent: Set<DataKind>)

/** The phone's side of one sync. Sends only what differs from what the watch says it holds. */
internal class LinkClient(
    private val channel: LinkChannel,
    private val data: PhoneData,
    private val answerMs: Long = 20_000,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> TimeZone = TimeZone::getDefault
) {
    private companion object {
        /** From yesterday to 30 days ahead. */
        const val CALENDAR_FIRST_DAY = -1
        const val CALENDAR_DAYS = 32
    }

    suspend fun sync(): LinkReport {
        channel.send(LinkMessages.hello(now(), zone().id))
        val hello = answer { it as? WatchMessage.Hello }
        if (hello.version != LinkMessages.VERSION) {
            throw SyncException(SyncProblem.OTHER_VERSION, "link version ${hello.version}")
        }
        val sent = LinkedHashSet<DataKind>()
        val notSent = LinkedHashSet<DataKind>()
        for (kind in DataKind.values()) {
            val set = read(kind)
            when {
                set == null -> notSent += kind
                set.digest == hello.digests[kind.wireName] -> Unit
                send(set) -> sent += kind
                else -> notSent += kind
            }
        }
        channel.send(LinkMessages.syncComplete())
        val end = answer { message -> (message as? WatchMessage.Ack)?.takeIf { it.of == LinkMessages.SYNC_COMPLETE } }
        if (!end.ok) throw SyncException(SyncProblem.WATCH_ERROR, "the watch did not accept the sync")
        return LinkReport(hello.name, sent, notSent)
    }

    private suspend fun read(kind: DataKind): LinkSet? = when (kind) {
        DataKind.NOTIFICATIONS -> data.notifications()?.let(LinkMessages::notifications)
        DataKind.CALENDAR -> {
            val window = CalendarWindow(now(), CALENDAR_FIRST_DAY, CALENDAR_DAYS, zone())
            data.calendar(window)?.let { LinkMessages.calendar(it, window.fromMs, window.toMs) }
        }
        DataKind.CONTACTS -> data.contacts()?.let(LinkMessages::contacts)
    }

    /** True once the watch has stored the whole set. */
    private suspend fun send(set: LinkSet): Boolean {
        set.messages.forEach { channel.send(it) }
        return answer { message ->
            (message as? WatchMessage.Ack)?.takeIf {
                it.of == set.kind.wireName && (!it.ok || it.digest == set.digest)
            }
        }.ok
    }

    /** Waits for the message [pick] accepts and skips all others. */
    private suspend fun <T : Any> answer(pick: (WatchMessage) -> T?): T = withTimeoutOrNull(answerMs) {
        var found: T? = null
        while (found == null) found = parse(channel.receive())?.let(pick)
        found
    } ?: throw SyncException(SyncProblem.INTERRUPTED, "no answer from the watch")

    private fun parse(message: ByteArray): WatchMessage? = try {
        LinkMessages.parse(message)
    } catch (e: IOException) {
        throw SyncException(SyncProblem.WATCH_ERROR, "unreadable answer: ${e.message}")
    }
}
