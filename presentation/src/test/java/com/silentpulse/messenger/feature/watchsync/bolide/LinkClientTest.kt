package com.silentpulse.messenger.feature.watchsync.bolide

import com.silentpulse.messenger.feature.watchsync.SyncException
import com.silentpulse.messenger.feature.watchsync.SyncProblem
import com.silentpulse.messenger.feature.watchsync.source.CalendarEvent
import com.silentpulse.messenger.feature.watchsync.source.DataKind
import com.silentpulse.messenger.feature.watchsync.source.PhoneContact
import com.silentpulse.messenger.feature.watchsync.source.PhoneNotification
import com.squareup.moshi.JsonReader
import com.squareup.moshi.Moshi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.util.TimeZone

class LinkClientTest {
    private val now = 1_798_796_672_927
    private val data = FakePhoneData(
        notifications = listOf(PhoneNotification("n1", "Chat", "אן", "שלום 😀 \"hi\"\n", now, false)),
        events = listOf(CalendarEvent("7/1", "Standup", now, now + 1, false, "Room", "")),
        contacts = listOf(PhoneContact("Ann", listOf("+49 170", "112")))
    )
    private val watch = Watch()

    private fun sync(watch: Watch = this.watch) = runBlocking {
        LinkClient(watch, data, answerMs = 200, now = { now }, zone = { TimeZone.getTimeZone("Europe/Berlin") }).sync()
    }

    private fun problem(block: () -> Unit) = assertThrows(SyncException::class.java) { block() }.problem

    @Test
    fun `a first sync sends everything and a second nothing`() {
        assertEquals(DataKind.values().toSet(), sync().sent)
        assertEquals("שלום 😀 \"hi\"\n", watch.items("notifications").single()["text"])
        assertEquals("Standup", watch.items("calendar").single()["title"])
        assertEquals(listOf("+49 170", "112"), watch.items("contacts").single()["numbers"])
        watch.received.clear()

        assertEquals(LinkReport("Test watch", emptySet(), emptySet()), sync())
        assertEquals(listOf("hello", "sync_complete"), watch.received.map { it["type"] })
    }

    private fun live(act: suspend (LinkClient) -> Unit) = runBlocking {
        watch.live = true
        val client = LinkClient(watch, data, answerMs = 200, now = { now }, zone = { TimeZone.getTimeZone("UTC") })
        var isLive = false
        client.sync(onMode = { isLive = true; assertEquals("before reading", 1, watch.received.size) })
        assertTrue(isLive)
        watch.received.clear()
        act(client)
    }

    @Test
    fun `a live watch gets only the sets that changed, each batch with an end`() = live { client ->
        val all = DataKind.values().toSet()
        assertTrue(client.update(all).sent.isEmpty())
        assertTrue(watch.received.isEmpty())
        data.events = emptyList()
        assertEquals(setOf(DataKind.CALENDAR), client.update(all).sent)
        assertEquals(listOf("calendar", "sync_complete"), watch.received.map { it["type"] })
        assertTrue(client.update(all).sent.isEmpty())
    }

    @Test
    fun `all updates of one connection share the times of the notifications`() = live { client ->
        data.usedTimes.clear()
        repeat(3) { client.update(setOf(DataKind.NOTIFICATIONS)) }
        assertEquals(1, data.usedTimes.size)
    }

    @Test
    fun `a live update that fails is tried again with the next one`() = live { client ->
        data.contacts = emptyList()
        watch.refuses = "contacts"
        assertEquals(setOf(DataKind.CONTACTS), client.update(setOf(DataKind.CONTACTS)).refused)
        assertEquals("the watch must hear that this was all",
            listOf("contacts", "sync_complete"), watch.received.map { it["type"] })
        assertEquals("another kind does not hide it",
            setOf(DataKind.CONTACTS), client.update(setOf(DataKind.CALENDAR)).notSent)
        watch.refuses = null
        assertEquals(LinkReport("Test watch", setOf(DataKind.CONTACTS), emptySet()),
            client.update(setOf(DataKind.CONTACTS)))
    }

    private fun leaves(act: suspend () -> Unit): Boolean = runBlocking {
        try {
            act()
            false
        } catch (_: LeftLive) {
            true
        }
    }

    @Test
    fun `only a live watch that says so leaves, and what is unknown is skipped`() = live { client ->
        val skipped = listOf(
            """{"type":"watch_state"}""", """{"type":"watch_state","live":true}""", """{"type":"watch_state","live":"false"}""",
            """{"type":"other","live":false}""", "nonsense"
        )
        skipped.forEach { watch.say(it) }
        watch.say("""{"type":"watch_state","live":false,"more":1}""")
        assertTrue(leaves { client.idle() })
        watch.live = false
        watch.chatter = """{"type":"watch_state","live":false}"""
        sync()
    }

    @Test
    fun `a live watch that leaves during an update is understood`() = live { client ->
        data.events = emptyList()
        watch.chatter = """{"type":"watch_state","live":false}"""
        assertTrue(leaves { client.update(setOf(DataKind.CALENDAR)) })
    }

    @Test
    fun `also when the connection breaks before its words are read`() = live { client ->
        data.events = emptyList()
        watch.say("""{"type":"watch_state","live":false}""")
        watch.breakAfter = 0
        assertTrue(leaves { client.update(setOf(DataKind.CALENDAR)) })
    }

    @Test
    fun `without live the watch is not asked for more`() = runBlocking {
        for (value in listOf(null, false, "true")) {
            watch.live = value
            LinkClient(watch, data, answerMs = 200).sync(onMode = { isLive -> assertFalse("$value", isLive) })
        }
    }

    @Test
    fun `hello carries the clock and the zone`() {
        sync()
        val hello = watch.received.first()
        assertEquals(mapOf("type" to "hello", "v" to 1.0, "app" to "silentpulse",
            "time_ms" to now.toDouble(), "tz" to "Europe/Berlin"), hello)
    }

    @Test
    fun `the calendar spans yesterday to thirty days ahead`() {
        sync()
        val calendar = watch.received.first { it["type"] == "calendar" }
        val from = (calendar["from_ms"] as Double).toLong()
        val to = (calendar["to_ms"] as Double).toLong()
        assertTrue(now - from in 86_400_000L..2 * 86_400_000L)
        assertEquals(32 * 86_400_000L, to - from)
    }

    @Test
    fun `an edited and a deleted event each send the calendar again`() {
        sync()
        data.events = data.events!!.map { it.copy(title = "Moved") }
        assertEquals(setOf(DataKind.CALENDAR), sync().sent)
        assertEquals("Moved", watch.items("calendar").single()["title"])
        data.events = emptyList()
        assertEquals(setOf(DataKind.CALENDAR), sync().sent)
        assertTrue(watch.items("calendar").isEmpty())
    }

    @Test
    fun `empty sets are sent once, so the watch clears what it had`() {
        data.notifications = emptyList()
        data.events = emptyList()
        data.contacts = emptyList()
        assertEquals(DataKind.values().toSet(), sync().sent)
        assertEquals(emptySet<DataKind>(), sync().sent)
    }

    @Test
    fun `what cannot be read leaves the watch's copy alone`() {
        sync()
        data.contacts = null
        data.notifications = null
        val report = sync()
        assertEquals(setOf(DataKind.NOTIFICATIONS, DataKind.CONTACTS), report.notSent)
        assertEquals(1, watch.items("contacts").size)
    }

    @Test
    fun `most contacts arrive in pages of at most 32 KB`() {
        data.contacts = List(2_000) { PhoneContact("Contact number $it 😀", listOf("+49 170 $it", "+49 171 $it")) }
        sync()
        assertEquals(2_000, watch.items("contacts").size)
        val pages = watch.sizes.getValue("contacts")
        assertTrue(pages.size > 3)
        assertTrue(pages.all { it <= 32_768 })
    }

    @Test
    fun `too much notification text leaves out the oldest`() {
        data.notifications = List(50) { PhoneNotification("n$it", "App", "T", "語".repeat(500), now - it, false) }
        sync()
        assertTrue(watch.sizes.getValue("notifications").single() <= LinkFrames.MAX_MESSAGE)
        val items = watch.items("notifications")
        assertTrue(items.size in 40..49)
        assertEquals("n0", items.first()["id"])
        assertTrue(sync().sent.isEmpty())
    }

    @Test
    fun `a broken connection is repeated as a whole without harm`() {
        data.contacts = List(2_000) { PhoneContact("Contact number $it", listOf("+49 170 $it")) }
        watch.breakAfter = 4
        assertEquals(SyncProblem.INTERRUPTED, problem { sync() })
        assertNull(watch.stored["contacts"])
        watch.breakAfter = Int.MAX_VALUE
        assertEquals(setOf(DataKind.CONTACTS), sync().sent)
        assertEquals(2_000, watch.items("contacts").size)
    }

    @Test
    fun `a watch that lost its data gets everything again`() {
        sync()
        assertEquals(DataKind.values().toSet(), sync(Watch()).sent)
    }

    @Test
    fun `a refused set is reported and the rest still goes`() {
        watch.refuses = "calendar"
        val report = sync()
        assertEquals(setOf(DataKind.CALENDAR), report.notSent)
        assertEquals(setOf(DataKind.NOTIFICATIONS, DataKind.CONTACTS), report.sent)
        assertEquals("sync_complete", watch.received.last()["type"])
    }

    @Test
    fun `a refused end is not a success`() {
        watch.acceptsEnd = false
        assertEquals(SyncProblem.WATCH_ERROR, problem { sync() })
    }

    @Test
    fun `another version ends the sync`() {
        watch.version = 2
        assertEquals(SyncProblem.OTHER_VERSION, problem { sync() })
        assertEquals(1, watch.received.size)
    }

    @Test
    fun `a silent watch does not hold the phone`() {
        watch.silent = true
        assertEquals(SyncProblem.INTERRUPTED, problem { sync() })
    }

    @Test
    fun `unknown messages and fields are ignored but garbage is an error`() {
        watch.chatter = """{"type":"weather","v":9}"""
        assertEquals(3, sync().sent.size)
        watch.chatter = "garbage"
        assertEquals(SyncProblem.WATCH_ERROR, problem { sync() })
    }

    /** The watch's side of the contract, kept apart from the code under test. */
    private class Watch : LinkChannel {
        val received = ArrayList<Map<*, *>>()
        val stored = HashMap<String, Pair<String, List<Map<*, *>>>>()
        val sizes = HashMap<String, MutableList<Int>>()
        var version = 1
        var silent = false
        var live: Any? = null
        var acceptsEnd = true
        var refuses: String? = null
        var chatter: String? = null
        var breakAfter = Int.MAX_VALUE
        private val answers = Channel<ByteArray>(Channel.UNLIMITED)
        private val pages = ArrayList<Map<*, *>>()
        private val json = Moshi.Builder().build().adapter(Any::class.java)

        fun say(message: String) = answers.trySend(message.toByteArray())

        fun items(kind: String) = stored.getValue(kind).second

        override suspend fun send(message: ByteArray) {
            if (received.size >= breakAfter) {
                received.clear()
                throw SyncException(SyncProblem.INTERRUPTED, "gone")
            }
            val fields = JsonReader.of(Buffer().write(message)).readJsonValue() as Map<*, *>
            received += fields
            if (silent) return
            chatter?.let { answers.send(it.toByteArray()) }
            when (val type = fields["type"] as String) {
                "hello" -> answer(mapOf(
                    "type" to "hello_ack", "v" to version, "name" to "Test watch", "battery" to 80, "extra" to null, "live" to live,
                    "digests" to stored.mapValues { it.value.first }
                ))
                "sync_complete" -> answer(mapOf("type" to "ack", "of" to type, "digest" to "", "ok" to acceptsEnd))
                else -> store(type, fields, message.size)
            }
        }

        @Suppress("UNCHECKED_CAST")
        private suspend fun store(type: String, fields: Map<*, *>, size: Int) {
            val page = fields["page"] as Double? ?: 0.0
            if (page == 0.0) {
                pages.clear()
                sizes[type] = ArrayList()
            }
            assertEquals(pages.size, page.toInt())
            pages += fields
            sizes.getValue(type) += size
            if (pages.size < (fields["pages"] as Double? ?: 1.0)) return
            val digest = fields["digest"] as String
            if (type == refuses) {
                answer(mapOf("type" to "ack", "of" to type, "digest" to digest, "ok" to false, "error" to "full"))
                return
            }
            stored[type] = digest to pages.flatMap { it["items"] as List<Map<*, *>> }
            answer(mapOf("type" to "ack", "of" to type, "digest" to digest, "ok" to true))
        }

        private suspend fun answer(message: Map<String, Any?>) = answers.send(json.toJson(message).toByteArray())

        override suspend fun receive() = answers.receive()
    }
}
