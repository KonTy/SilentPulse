package com.silentpulse.messenger.feature.watchsync.bolide

import com.silentpulse.messenger.feature.watchsync.MemoryPreferences
import com.silentpulse.messenger.feature.watchsync.SyncException
import com.silentpulse.messenger.feature.watchsync.SyncProblem
import com.silentpulse.messenger.feature.watchsync.WatchSyncPreferences
import com.silentpulse.messenger.feature.watchsync.releaseEach
import com.silentpulse.messenger.feature.watchsync.source.CalendarEvent
import com.silentpulse.messenger.feature.watchsync.source.DataKind
import com.silentpulse.messenger.feature.watchsync.source.PhoneChanges
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class BolideSyncTest {
    private val log: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val preferences = WatchSyncPreferences(MemoryPreferences())
    private val links = ArrayDeque<Link>()
    private val awake = AtomicInteger()
    private val radio = object : BolideRadio {
        override val isPaired = true
        override fun link(): BolideLink = links.removeFirst()
        override fun keepAwake(limitMs: Long): AutoCloseable {
            awake.incrementAndGet()
            val open = AtomicBoolean(true)
            return AutoCloseable { if (open.getAndSet(false)) awake.decrementAndGet() }
        }
    }
    private val data = FakePhoneData()
    private val listeners = CopyOnWriteArrayList<PhoneChanges.Listener>()
    private val changes = object : PhoneChanges {
        override fun observe(listener: PhoneChanges.Listener): AutoCloseable {
            listeners += listener
            return AutoCloseable { listeners -= listener }
        }
    }
    private val time = AtomicLong(1_000_000)
    private val quick = PendingChanges.Delays(PendingChanges.Delay(30, 120), PendingChanges.Delay(60, 240))
    private val sync = BolideSync(preferences, data, radio, changes, quick, retryMs = 5) { time.get() }

    private fun eventually(what: String, check: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000
        while (!check()) {
            assertTrue("$what: $log", System.nanoTime() < end)
            Thread.sleep(2)
        }
    }

    @Test
    fun `sync now starts only after the waiting link has closed`() {
        val closing = CountDownLatch(1)
        links += Link("wait", connects = false) { closing.await(5, TimeUnit.SECONDS) }
        links += Link("now")
        sync.start(BolideSync.Trigger.WAIT)
        eventually("waiting") { "wait connect" in log && sync.state.value == BolideSync.State.WAITING }
        sync.start(BolideSync.Trigger.USER)
        Thread.sleep(50)
        assertFalse("now connect" in log)
        closing.countDown()
        eventually("synced") { preferences.bolideLastSync > 0 && sync.state.value == BolideSync.State.IDLE }
        assertEquals(listOf("wait connect", "wait close", "now connect", "now close"), log.toList())
        assertNull(preferences.bolideProblem)
        eventually("asleep") { awake.get() == 0 }
    }

    @Test
    fun `a second request while a sync runs is ignored`() {
        val gate = CompletableDeferred<Unit>()
        links += Link("one", gate = gate)
        sync.start(BolideSync.Trigger.USER)
        eventually("connecting") { log.isNotEmpty() }
        sync.start(BolideSync.Trigger.USER)
        sync.start(BolideSync.Trigger.WAIT)
        gate.complete(Unit)
        eventually("synced") { preferences.bolideLastSync > 0 && sync.state.value == BolideSync.State.IDLE }
        assertEquals(listOf("one connect", "one close"), log.toList())
    }

    @Test
    fun `stopping closes the link and reports nothing`() {
        links += Link("wait", connects = false)
        sync.start(BolideSync.Trigger.WAIT)
        eventually("waiting") { log.isNotEmpty() }
        sync.stop()
        eventually("closed") { "wait close" in log && sync.state.value == BolideSync.State.IDLE }
        assertNull(preferences.bolideProblem)
    }

    @Test
    fun `a sync with a former watch reports nothing`() {
        val gate = CompletableDeferred<Unit>()
        links += Link("one", gate = gate)
        sync.start(BolideSync.Trigger.USER)
        eventually("connecting") { log.isNotEmpty() }
        preferences.watch = WatchSyncPreferences.Watch("AA:BB:CC:DD:EE:FF", "Other")
        gate.complete(Unit)
        eventually("done") { "one close" in log && sync.state.value == BolideSync.State.IDLE }
        assertEquals(0L, preferences.bolideLastSync)
        assertNull(preferences.bolideProblem)
    }

    @Test
    fun `a refused end is a problem, not a sync`() {
        links += Link("one", acceptsEnd = false)
        sync.start(BolideSync.Trigger.USER)
        eventually("failed") { preferences.bolideProblem == SyncProblem.WATCH_ERROR }
        assertEquals(0L, preferences.bolideLastSync)
    }

    @Test
    fun `a link that fails to close still frees the phone`() {
        links += Link("one") { throw IllegalStateException() }
        sync.start(BolideSync.Trigger.USER)
        eventually("synced") { preferences.bolideLastSync > 0 && sync.state.value == BolideSync.State.IDLE }
        eventually("asleep") { awake.get() == 0 }
    }

    @Test
    fun `every release step runs`() {
        releaseEach({ throw SecurityException() }, { log += "second" })
        assertEquals(listOf("second"), log)
    }

    private fun goLive(link: Link, trigger: BolideSync.Trigger = BolideSync.Trigger.USER) {
        links += link
        sync.start(trigger)
        eventually("live") { sync.state.value == BolideSync.State.LIVE && awake.get() == 0 }
        link.sent.clear()
    }

    private fun events(title: String) = listOf(
        CalendarEvent("1", title, System.currentTimeMillis(), System.currentTimeMillis() + 60_000, false, "", "")
    )

    @Test
    fun `a live watch gets changes over the same connection while the phone may sleep in between`() {
        val link = Link("one", live = true)
        goLive(link)
        assertTrue(preferences.bolideLive)
        data.events = events("Lunch")
        repeat(20) { listeners.single().onChange(DataKind.CALENDAR, false) }
        eventually("sent") { link.sent == listOf("calendar", "sync_complete") && awake.get() == 0 }
        listeners.single().onChange(DataKind.NOTIFICATIONS, false)
        eventually("looked") { awake.get() > 0 }
        eventually("nothing new") { awake.get() == 0 }
        assertEquals(2, link.sent.size)
        sync.start(BolideSync.Trigger.APPEARED)
        sync.start(BolideSync.Trigger.WAIT)
        assertEquals(listOf("one connect"), log.toList())

        sync.stop()
        eventually("closed") { "one close" in log && sync.state.value == BolideSync.State.IDLE }
        assertTrue(listeners.isEmpty())
        assertNull(preferences.bolideProblem)
    }

    @Test
    fun `a live watch that leaves is waited for, and may return to its schedule`() {
        val link = Link("one", live = true)
        goLive(link)
        time.addAndGet(60_000)
        val gate = CompletableDeferred<Unit>()
        links += Link("two", gate = gate)
        link.lose()
        eventually("waiting") { "two connect patiently" in log && sync.state.value == BolideSync.State.WAITING }
        assertTrue(listeners.isEmpty())
        assertNull(preferences.bolideProblem)
        assertTrue(preferences.bolideLive)
        gate.complete(Unit)
        eventually("done") { "two close" in log && sync.state.value == BolideSync.State.IDLE }
        assertFalse(preferences.bolideLive)
        assertTrue(listeners.isEmpty())
    }

    @Test
    fun `a watch seen right after a live connection is connected at once`() {
        val link = Link("one", live = true)
        goLive(link)
        link.lose()
        eventually("waiting") { sync.state.value == BolideSync.State.WAITING }
        goLive(Link("two", live = true), BolideSync.Trigger.APPEARED)
        assertTrue("two connect" in log)
    }

    @Test
    fun `a live watch whose sync restarts is tried again, but not for ever`() {
        val link = Link("one", live = true)
        goLive(link)
        repeat(4) { links += Link("gone", hasService = false) }
        links += Link("back", live = true)
        link.lose()
        eventually("back") { "back connect" in log && sync.state.value == BolideSync.State.LIVE }
        assertNull(preferences.bolideProblem)

        val last = Link("last", live = true)
        sync.stop()
        eventually("idle") { sync.state.value == BolideSync.State.IDLE }
        goLive(last)
        repeat(40) { links += Link("gone", hasService = false) }
        last.lose()
        eventually("given up") { preferences.bolideProblem == SyncProblem.NO_SYNC_SERVICE }
        assertEquals(40 - 6 * 3, links.size)
    }

    @Test
    fun `a new time connects again`() {
        val link = Link("one", live = true)
        goLive(link)
        time.addAndGet(60_000)
        links += Link("two", live = true)
        listeners.single().onReconnectNeeded()
        eventually("again") { "two connect patiently" in log && sync.state.value == BolideSync.State.LIVE }
        assertEquals(1, listeners.size)
    }

    @Test
    fun `a change during the first sync is not lost`() {
        val gate = CompletableDeferred<Unit>()
        val link = Link("one", live = true, beforeEnd = gate)
        links += link
        sync.start(BolideSync.Trigger.USER)
        eventually("reading") { "contacts" in link.sent }
        data.events = events("Late")
        listeners.single().onChange(DataKind.CALENDAR, true)
        gate.complete(Unit)
        eventually("sent") { link.sent.count { it == "calendar" } == 2 }
    }

    private inner class Link(
        private val name: String, private val connects: Boolean = true,
        private val gate: CompletableDeferred<Unit> = CompletableDeferred(Unit),
        private val acceptsEnd: Boolean = true, private val live: Boolean = false, private val hasService: Boolean = true,
        private val beforeEnd: CompletableDeferred<Unit> = CompletableDeferred(Unit),
        private val onClose: () -> Unit = {}
    ) : BolideLink {
        private val answers = Channel<String>(Channel.UNLIMITED)
        val sent: MutableList<String> = CopyOnWriteArrayList()

        fun lose() = answers.close(SyncException(SyncProblem.INTERRUPTED, "gone"))

        override suspend fun connect(patiently: Boolean) {
            log += if (patiently && name == "two") "$name connect patiently" else "$name connect"
            if (!connects) awaitCancellation()
            gate.await()
        }

        override suspend fun bond() = Unit
        override suspend fun open() {
            if (!hasService) throw SyncException(SyncProblem.NO_SYNC_SERVICE, "missing")
        }
        override fun rest() = Unit

        override suspend fun send(message: ByteArray) {
            val text = String(message)
            fun field(name: String) = Regex("\"$name\":\"([^\"]*)\"").find(text)?.groupValues?.get(1)
            val type = field("type")
            sent += type.orEmpty()
            if (type == "sync_complete") beforeEnd.await()
            answers.send(if (type == "hello") """{"type":"hello_ack","v":1,"digests":{},"live":$live}"""
            else """{"type":"ack","of":"$type","digest":"${field("digest")}","ok":${type != "sync_complete" || acceptsEnd}}""")
        }

        override suspend fun receive() = answers.receive().toByteArray()

        override fun close() {
            onClose()
            log += "$name close"
        }
    }
}
