package com.silentpulse.messenger.feature.watchsync.bolide

import com.silentpulse.messenger.feature.watchsync.SyncException
import com.silentpulse.messenger.feature.watchsync.SyncProblem
import com.silentpulse.messenger.feature.watchsync.source.CalendarWindow
import com.silentpulse.messenger.feature.watchsync.source.DataKind
import com.silentpulse.messenger.feature.watchsync.source.PhoneData
import com.silentpulse.messenger.feature.watchsync.source.PostTimes
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.TimeZone

/** Whole messages to and from the watch. Both functions throw [SyncException] once the link is gone. */
internal interface LinkChannel {
    suspend fun send(message: ByteArray)
    suspend fun receive(): ByteArray
}

/** [notSent] is what could not be read on the phone or was [refused] by the watch. */
internal data class LinkReport(
    val watchName: String?, val sent: Set<DataKind>, val notSent: Set<DataKind>, val refused: Set<DataKind> = emptySet()
)

/** The watch does not want to stay connected any more, which is no failure. */
internal class LeftLive : Exception()

/** The phone's side of one connection. Sends only what differs from what the watch holds. */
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
        /** What the watch said before the connection broke is here already. */
        const val LAST_WORDS_MS = 100L
    }

    private val held = HashMap<String, String>()
    private val notSent = LinkedHashSet<DataKind>()
    private val refused = LinkedHashSet<DataKind>()
    private var watchName: String? = null
    private var isLive = false
    private val postTimes = PostTimes()

    /**
     * Sends everything once, [first] before the rest. [onMode] is told before anything is read whether the
     * watch will take [update]s after it. From then on everything here throws [LeftLive] once it will not.
     */
    suspend fun sync(first: DataKind? = null, onMode: (isLive: Boolean) -> Unit = {}): LinkReport {
        channel.send(LinkMessages.hello(now(), zone().id))
        val hello = answer { it as? WatchMessage.Hello }
        if (hello.version != LinkMessages.VERSION) {
            throw SyncException(SyncProblem.OTHER_VERSION, "link version ${hello.version}")
        }
        held += hello.digests
        watchName = hello.name
        isLive = hello.live
        onMode(isLive)
        return orLeftLive {
            val sent = send(setOfNotNull(first) + DataKind.values())
            complete()
            report(sent)
        }
    }

    /** Sends those of [kinds] that changed. Without any, the watch hears nothing. */
    suspend fun update(kinds: Set<DataKind>): LinkReport = orLeftLive {
        val sent = send(kinds)
        // Also after a refused set, as the watch stays busy until it hears that this is all
        if (sent.isNotEmpty() || refused.any { it in kinds }) complete()
        report(sent)
    }

    /** A connection that broke while sending may have left the reason for it unread. */
    private suspend fun orLeftLive(send: suspend () -> LinkReport): LinkReport = try {
        send()
    } catch (e: SyncException) {
        if (isLive) withTimeoutOrNull(LAST_WORDS_MS) {
            try {
                idle()
            } catch (_: SyncException) {
            }
        }
        throw e
    }

    private fun report(sent: Set<DataKind>) = LinkReport(watchName, sent, notSent.toSet(), refused.toSet())

    /** Ends only by throwing, once the connection is gone or is not to stay. All else the watch says is skipped. */
    suspend fun idle(): Nothing {
        while (true) {
            val message = channel.receive()
            try {
                heed(LinkMessages.parse(message))
            } catch (_: IOException) {
            }
        }
    }

    private fun heed(message: WatchMessage?) {
        if (isLive && message == WatchMessage.LeavesLive) throw LeftLive()
    }

    private suspend fun send(kinds: Set<DataKind>): Set<DataKind> {
        val sent = LinkedHashSet<DataKind>()
        for (kind in kinds) {
            val set = read(kind)
            refused -= kind
            notSent -= kind
            when {
                set == null -> notSent += kind
                set.digest == held[kind.wireName] -> Unit
                send(set) -> {
                    held[kind.wireName] = set.digest
                    sent += kind
                }
                else -> {
                    refused += kind
                    notSent += kind
                }
            }
        }
        return sent
    }

    private suspend fun complete() {
        channel.send(LinkMessages.syncComplete())
        val end = answer { message -> (message as? WatchMessage.Ack)?.takeIf { it.of == LinkMessages.SYNC_COMPLETE } }
        if (!end.ok) throw SyncException(SyncProblem.WATCH_ERROR, "the watch did not accept the sync")
    }

    private suspend fun read(kind: DataKind): LinkSet? = when (kind) {
        DataKind.NOTIFICATIONS -> data.notifications(postTimes)?.let(LinkMessages::notifications)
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
        while (found == null) found = parse(channel.receive())?.also(::heed)?.let(pick)
        found
    } ?: throw SyncException(SyncProblem.INTERRUPTED, "no answer from the watch")

    private fun parse(message: ByteArray): WatchMessage? = try {
        LinkMessages.parse(message)
    } catch (e: IOException) {
        throw SyncException(SyncProblem.WATCH_ERROR, "unreadable answer: ${e.message}")
    }
}
