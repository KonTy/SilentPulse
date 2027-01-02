package com.silentpulse.messenger.feature.watchsync.bolide

import com.silentpulse.messenger.feature.watchsync.MemoryPreferences
import com.silentpulse.messenger.feature.watchsync.PrivacyGate
import com.silentpulse.messenger.feature.watchsync.SyncException
import com.silentpulse.messenger.feature.watchsync.SyncProblem
import com.silentpulse.messenger.feature.watchsync.WatchSyncPreferences
import com.silentpulse.messenger.feature.watchsync.releaseEach
import com.silentpulse.messenger.feature.watchsync.source.CalendarEvent
import com.silentpulse.messenger.feature.watchsync.source.DataKind
import com.silentpulse.messenger.feature.watchsync.source.PhoneChanges
import com.silentpulse.messenger.feature.watchsync.source.PhoneChanges.Pace
import com.silentpulse.messenger.feature.watchsync.source.PhoneContact
import com.silentpulse.messenger.feature.watchsync.source.PhoneNotification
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
    private val preferences = WatchSyncPreferences(MemoryPreferences()).apply { bolideEnabled = true }
    private val links = ArrayDeque<Link>()
    private var isNoticed = true
    private val awake = AtomicInteger()
    private val pauses = CopyOnWriteArrayList<Long>()
    private val longPause = Channel<Unit>()
    private val radio = object : BolideRadio {
        override val isPaired = true
        override val noticesWatch get() = isNoticed
        override fun link(): BolideLink = links.removeFirst()
        override fun keepAwake(limitMs: Long): AutoCloseable {
            awake.incrementAndGet()
            val open = AtomicBoolean(true)
            return AutoCloseable { if (open.getAndSet(false)) awake.decrementAndGet() }
        }

        /** Short ones pass at once, long ones when the test says so. */
        override suspend fun pause(ms: Long) {
            pauses += ms
            if (ms >= 30 * 60_000) longPause.receive()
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
    private val quick = PendingChanges.Delays(
        PendingChanges.Delay(30, 120), PendingChanges.Delay(60, 240), PendingChanges.Delay(60, 240), retryMs = 40
    )
    private var limits = BolideSync.Limits(waitMs = 60_000, appearMs = 50)
    private val sync = newSync()

    private fun newSync() = BolideSync(preferences, data, radio, changes, quick, limits, now = time::get) { time.get() }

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
        repeat(20) { listeners.single().onChange(DataKind.CALENDAR, Pace.LATER) }
        eventually("sent") { link.sent == listOf("calendar", "sync_complete") && awake.get() == 0 }
        listeners.single().onChange(DataKind.NOTIFICATIONS, Pace.SOON)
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
        time.addAndGet(300_000)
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
        time.addAndGet(300_000)
        links += Link("away", connects = false)
        link.lose()
        eventually("waiting") { "away connect" in log }
        goLive(Link("two", live = true), BolideSync.Trigger.APPEARED)
        assertTrue("two connect" in log)
    }

    @Test
    fun `a live watch whose sync restarts is tried again, then rarely, without giving up`() {
        val link = Link("one", live = true)
        goLive(link)
        repeat(7) { links += Link("gone", hasService = false) }
        link.lose()
        eventually("slow") { pauses.size == 7 && links.size == 1 }
        assertEquals(listOf(3_000L, 6_000, 12_000, 24_000, 48_000, 96_000, 1_800_000), pauses)
        assertNull(preferences.bolideProblem)
        longPause.trySend(Unit)
        eventually("slower") { pauses.size == 8 }
        assertEquals(3_600_000L, pauses.last())
        assertEquals(SyncProblem.NO_SYNC_SERVICE, preferences.bolideProblem)
        assertEquals(0, awake.get())
        links += Link("back", live = true)
        longPause.trySend(Unit)
        eventually("back") { sync.state.value == BolideSync.State.LIVE }
        assertNull(preferences.bolideProblem)
    }

    @Test
    fun `a watch that goes live and leaves again and again is left alone, also when it appears`() {
        val first = Link("one", live = true)
        goLive(first)
        repeat(6) { links += Link("brief", live = true, leavesAfterSync = true) }
        first.lose()
        eventually("slow") { pauses.size == 7 && links.isEmpty() }
        assertEquals(1_800_000L, pauses.last())
        repeat(5) { sync.start(BolideSync.Trigger.APPEARED) }
        Thread.sleep(50)
        assertEquals(7, pauses.size)

        time.addAndGet(600_000) // It was really away.
        links += Link("again", live = true, leavesAfterSync = true)
        sync.start(BolideSync.Trigger.APPEARED)
        eventually("no fresh budget") { pauses.size == 8 }
        assertEquals(3_600_000L, pauses.last())

        goLive(Link("asked for", live = true))
    }

    @Test
    fun `an app that Android started again goes on with a live watch only`() {
        preferences.bolideEnabled = false
        sync.resumeLive()
        preferences.bolideEnabled = true
        sync.resumeLive()
        assertEquals(BolideSync.State.IDLE, sync.state.value)
        preferences.bolidePairing.synced(5, emptySet(), live = true)
        links += Link("one", live = true)
        sync.resumeLive()
        eventually("live") { sync.state.value == BolideSync.State.LIVE }
        assertEquals(listOf("one connect"), log.toList())
    }

    @Test
    fun `what the watch refused is offered again`() {
        val link = Link("one", live = true)
        goLive(link)
        data.contacts = listOf(PhoneContact("Ann", listOf("1")))
        link.refuses = "contacts"
        listeners.single().onChange(DataKind.CONTACTS, Pace.LATER)
        eventually("refused") { DataKind.CONTACTS in preferences.bolideNotSent }
        link.refuses = null
        eventually("taken") { preferences.bolideNotSent.isEmpty() }
        assertEquals("sync_complete", link.sent.last())
    }

    private fun tightening(isLive: Boolean, tighten: () -> Unit) {
        preferences.setSends(DataKind.CONTACTS, true)
        data.contacts = List(2_000) { PhoneContact("Contact number $it", listOf("+49 170 $it")) }
        val stuck = Link("one", live = isLive)
        val next = Link("two", live = isLive)
        if (isLive) {
            data.contacts = emptyList()
            goLive(stuck)
            data.contacts = List(2_000) { PhoneContact("Contact number $it", listOf("+49 170 $it")) }
            stuck.stopsAfterPages = 1
            links += next
            listeners.single().onChange(DataKind.CONTACTS, Pace.LATER)
        } else {
            stuck.stopsAfterPages = 1
            links += stuck
            links += next
            sync.start(BolideSync.Trigger.USER)
        }
        eventually("half sent") { stuck.sent.count { it == "contacts" } == 2 }
        data.contacts = emptyList()
        tighten()
        eventually("closed") { "one close" in log }
        assertEquals("nothing more on the old link", "contacts", stuck.sent.last())
        eventually("again") { "sync_complete" in next.sent }
        assertEquals(listOf("hello", "contacts"), next.sent.take(2))
        assertEquals(1, next.sent.count { it == "contacts" })
        assertNull(preferences.bolideProblem)
    }

    @Test
    fun `switching a category off breaks off a live transfer at once`() =
        tightening(isLive = true) { preferences.setSends(DataKind.CONTACTS, false) }

    @Test
    fun `switching a category off breaks off a scheduled transfer at once`() =
        tightening(isLive = false) { preferences.setSends(DataKind.CONTACTS, false) }

    @Test
    fun `choosing to send more breaks nothing off`() {
        val gate = CompletableDeferred<Unit>()
        links += Link("one", beforeEnd = gate)
        sync.start(BolideSync.Trigger.USER)
        eventually("sending") { links.isEmpty() && sync.state.value == BolideSync.State.SYNCING }
        preferences.setSends(DataKind.CALENDAR, true)
        gate.complete(Unit)
        eventually("synced") { preferences.bolideLastSync > 0 && sync.state.value == BolideSync.State.IDLE }
        assertEquals(listOf("one connect", "one close"), log.toList())
    }

    @Test
    fun `a choice between two frames stops the very next one`() {
        for ((name, choose) in listOf<Pair<String, () -> Unit>>(
            "hide" to { preferences.hideText = true },
            "exclude" to { preferences.excludedApps = setOf("chat") },
            "off" to { preferences.setSends(DataKind.NOTIFICATIONS, false) }
        )) {
            data.notifications = listOf(PhoneNotification("1", "Chat", "Ann", "secret", 1, false))
            val link = Link(name)
            val next = Link("$name again")
            link.afterFrame = { type ->
                if (type == "notifications") {
                    link.afterFrame = {}
                    data.notifications = emptyList()
                    choose() // In the middle of sending, so nothing else could stop it
                }
            }
            links += link
            links += next
            sync.start(BolideSync.Trigger.USER)
            eventually(name) { "sync_complete" in next.sent && sync.state.value == BolideSync.State.IDLE }
            assertEquals(listOf("hello", "hello", "notifications"), link.frames)
            assertTrue(next.sent.contains("notifications"))
        }
    }

    @Test
    fun `notifications that could not be read for a moment reach the watch without another change`() {
        val link = Link("one", live = true)
        goLive(link)
        data.notifications = null
        listeners.single().onChange(DataKind.NOTIFICATIONS, Pace.SOON)
        eventually("not read") { DataKind.NOTIFICATIONS in preferences.bolideNotSent }
        data.notifications = listOf(PhoneNotification("1", "Chat", "Ann", "Hi", 1, false))
        eventually("sent") { "notifications" in link.sent && preferences.bolideNotSent.isEmpty() }
    }

    @Test
    fun `a long pause goes on after the app was restarted, but not for another watch`() {
        preferences.bolideEnabled = true
        preferences.watch = WatchSyncPreferences.Watch("AA:BB:CC:DD:EE:FF", "One")
        repeat(7) { links += Link("brief", live = true, leavesAfterSync = true) }
        sync.start(BolideSync.Trigger.USER)
        eventually("slow") { pauses.lastOrNull() == 1_800_000L }
        sync.stop()
        eventually("stopped") { sync.state.value == BolideSync.State.IDLE }

        time.addAndGet(300_000)
        val restarted = newSync()
        restarted.resumeLive()
        eventually("goes on") { pauses.last() == 1_500_000L }
        Thread.sleep(50)
        assertEquals(1_500_000L, pauses.last())
        restarted.stop()
        eventually("stopped") { restarted.state.value == BolideSync.State.IDLE }

        preferences.watch = WatchSyncPreferences.Watch("11:22:33:44:55:66", "Two")
        val count = pauses.size
        links += Link("two", live = true)
        restarted.start(BolideSync.Trigger.WAIT)
        eventually("live") { restarted.state.value == BolideSync.State.LIVE }
        assertEquals(count, pauses.size)
    }

    /** An Instant watch that failed until the phone leaves it alone for half an hour. */
    private fun failUntilSlow() {
        repeat(7) { links += Link("brief", live = true, leavesAfterSync = true) }
        sync.start(BolideSync.Trigger.USER)
        eventually("slow") { pauses.lastOrNull() == 1_800_000L && links.isEmpty() }
    }

    @Test
    fun `a watch that left Instant is not missed when it comes for its scheduled sync`() {
        failUntilSlow()
        sync.disappeared()
        sync.start(BolideSync.Trigger.APPEARED)
        Thread.sleep(50)
        assertEquals("only the broken connection", 7, log.count { it == "brief connect" })

        sync.disappeared()
        time.addAndGet(60_000)
        links += Link("scheduled")
        sync.start(BolideSync.Trigger.APPEARED)
        eventually("synced") { "scheduled close" in log && sync.state.value == BolideSync.State.IDLE }
        assertFalse(preferences.bolideLive)
        assertEquals(WatchSyncPreferences.Breaks().count, preferences.bolidePairing.breaks.count)
        assertEquals(7, pauses.size)
    }

    @Test
    fun `it is not missed after the app was restarted either`() {
        failUntilSlow()
        sync.stop()
        eventually("stopped") { sync.state.value == BolideSync.State.IDLE }
        val restarted = newSync()
        restarted.resumeLive()
        eventually("pausing") { pauses.size == 8 }
        links += Link("scheduled")
        restarted.start(BolideSync.Trigger.APPEARED)
        eventually("synced") { "scheduled close" in log && restarted.state.value == BolideSync.State.IDLE }
        assertEquals(8, pauses.size)
    }

    @Test
    fun `a new presence brings one try, not more`() {
        failUntilSlow()
        sync.disappeared()
        time.addAndGet(60_000)
        links += Link("again", live = true, leavesAfterSync = true)
        repeat(5) { sync.start(BolideSync.Trigger.APPEARED) }
        eventually("longer") { pauses.lastOrNull() == 3_600_000L }
        repeat(5) { sync.start(BolideSync.Trigger.APPEARED) }
        Thread.sleep(50)
        assertEquals(8, pauses.size)
    }

    @Test
    fun `leaving Instant counts even when that sync breaks off`() {
        failUntilSlow()
        sync.disappeared()
        time.addAndGet(60_000)
        repeat(3) { links += Link("scheduled", acceptsEnd = false) }
        sync.start(BolideSync.Trigger.APPEARED)
        eventually("failed") { "scheduled close" in log && sync.state.value == BolideSync.State.IDLE }
        assertFalse(preferences.bolideLive)
        assertEquals(0, preferences.bolidePairing.breaks.count)
    }

    @Test
    fun `where nobody notices the watch, its service waits again instead of a long pause`() {
        isNoticed = false
        repeat(7) { links += Link("brief", live = true, leavesAfterSync = true) }
        sync.start(BolideSync.Trigger.USER)
        eventually("left to the service") { links.isEmpty() && sync.state.value == BolideSync.State.IDLE }
        assertEquals(6, pauses.size)
        eventually("asleep") { awake.get() == 0 }
        links += Link("scheduled")
        sync.start(BolideSync.Trigger.WAIT)
        eventually("synced") { "scheduled close" in log && sync.state.value == BolideSync.State.IDLE }
        assertEquals(6, pauses.size)
        assertFalse(preferences.bolideLive)
    }

    @Test
    fun `no frame follows once the watch is removed, replaced or switched off`() {
        for ((name, retire) in listOf<Pair<String, () -> Unit>>(
            "removed" to { preferences.watch = null },
            "replaced" to { preferences.watch = WatchSyncPreferences.Watch("11:22:33:44:55:66", "Two") },
            "off" to { preferences.bolideEnabled = false }
        )) {
            preferences.watch = WatchSyncPreferences.Watch("AA:BB:CC:DD:EE:FF", "One")
            preferences.bolideEnabled = true
            val link = Link(name)
            link.afterFrame = { type ->
                if (type == "notifications") {
                    link.afterFrame = {}
                    retire()
                }
            }
            links += link
            sync.start(BolideSync.Trigger.USER)
            eventually(name) { "$name close" in log && sync.state.value == BolideSync.State.IDLE }
            assertEquals(listOf("hello", "hello", "notifications"), link.frames)
            assertNull(preferences.bolideProblem)
        }
    }

    @Test
    fun `a watch switched off while it connects hears nothing at all`() {
        val gate = CompletableDeferred<Unit>()
        val link = Link("one", gate = gate)
        links += link
        sync.start(BolideSync.Trigger.USER)
        eventually("connecting") { log.isNotEmpty() }
        preferences.bolideEnabled = false
        gate.complete(Unit)
        eventually("closed") { "one close" in log && sync.state.value == BolideSync.State.IDLE }
        assertTrue(link.frames.isEmpty())
    }

    private fun goAway(link: Link) {
        time.addAndGet(300_000)
        link.lose()
    }

    @Test
    fun `a watch told to be near several times gets one connection`() {
        val gate = CompletableDeferred<Unit>()
        links += Link("one", gate = gate)
        repeat(5) { sync.start(BolideSync.Trigger.APPEARED) }
        eventually("connecting") { log.isNotEmpty() }
        repeat(5) { sync.start(BolideSync.Trigger.APPEARED) }
        Thread.sleep(100)
        gate.complete(Unit)
        eventually("synced") { "one close" in log && sync.state.value == BolideSync.State.IDLE }
        assertEquals(listOf("one connect", "one close"), log.toList())
    }

    @Test
    fun `a waiting connection that succeeds is not replaced because Android tells of it`() {
        val first = Link("one", live = true)
        goLive(first)
        val gate = CompletableDeferred<Unit>()
        links += Link("two", live = true, gate = gate)
        goAway(first)
        eventually("waiting") { "two connect patiently" in log }
        repeat(3) { sync.start(BolideSync.Trigger.APPEARED) }
        gate.complete(Unit)
        eventually("live") { sync.state.value == BolideSync.State.LIVE }
        Thread.sleep(100)
        assertFalse("two close" in log)
        eventually("asleep") { awake.get() == 0 }
    }

    @Test
    fun `a waiting connection that does not succeed is replaced once`() {
        val first = Link("one", live = true)
        goLive(first)
        links += Link("away", connects = false)
        goAway(first)
        eventually("waiting") { "away connect" in log }
        links += Link("scheduled")
        repeat(3) { sync.start(BolideSync.Trigger.APPEARED) }
        eventually("synced") { "scheduled close" in log && sync.state.value == BolideSync.State.IDLE }
        assertEquals(listOf("away connect", "away close", "scheduled connect", "scheduled close"), log.drop(2))
        assertFalse(preferences.bolideLive)
    }

    @Test
    fun `a watch that left Instant without a word costs nothing and syncs as usual when it is back`() {
        limits = BolideSync.Limits(waitMs = 50, appearMs = 50)
        val sync = newSync()
        val first = Link("one", live = true)
        links += first
        sync.start(BolideSync.Trigger.USER)
        eventually("live") { sync.state.value == BolideSync.State.LIVE }
        links += Link("away", connects = false)
        goAway(first)
        eventually("nothing open") { "away close" in log && sync.state.value == BolideSync.State.IDLE }
        eventually("asleep") { awake.get() == 0 }
        assertTrue(listeners.isEmpty() && pauses.isEmpty())
        assertTrue(preferences.bolideLive)
        assertNull(preferences.bolideProblem)

        links += Link("scheduled")
        sync.start(BolideSync.Trigger.APPEARED)
        eventually("synced") { "scheduled close" in log && sync.state.value == BolideSync.State.IDLE }
        assertFalse(preferences.bolideLive)
    }

    private fun endsWithoutTrace() {
        eventually("closed") { "one close" in log && sync.state.value == BolideSync.State.IDLE }
        Thread.sleep(50)
        assertEquals(listOf("one connect", "one close"), log.toList())
        assertFalse(preferences.bolideLive)
        assertNull(preferences.bolideProblem)
        assertTrue(listeners.isEmpty() && pauses.isEmpty())
        eventually("asleep") { awake.get() == 0 }

        links += Link("scheduled")
        sync.start(BolideSync.Trigger.APPEARED)
        eventually("synced") { "scheduled close" in log }
    }

    private val leaving = """{"type":"watch_state","live":false}"""

    @Test
    fun `a watch that says it leaves Instant is let go`() {
        val link = Link("one", live = true)
        goLive(link)
        link.say(leaving)
        endsWithoutTrace()
    }

    @Test
    fun `also in the middle of an update`() {
        val link = Link("one", live = true)
        goLive(link)
        data.events = events("Lunch")
        link.afterFrame = { type -> if (type == "calendar") link.say(leaving) }
        listeners.single().onChange(DataKind.CALENDAR, Pace.AT_ONCE)
        endsWithoutTrace()
    }

    @Test
    fun `also during the first sync`() {
        val link = Link("one", live = true)
        link.afterFrame = { type -> if (type == "calendar") link.say(leaving) }
        links += link
        sync.start(BolideSync.Trigger.USER)
        endsWithoutTrace()
    }

    @Test
    fun `where nobody notices the watch the connection goes on waiting`() {
        isNoticed = false
        limits = BolideSync.Limits(waitMs = 50, appearMs = 50)
        val sync = newSync()
        links += Link("wait", connects = false)
        sync.start(BolideSync.Trigger.WAIT)
        Thread.sleep(200)
        assertEquals(listOf("wait connect"), log.toList())
        assertEquals(BolideSync.State.WAITING, sync.state.value)
        sync.stop()
    }

    @Test
    fun `a new time connects again`() {
        val link = Link("one", live = true)
        goLive(link)
        time.addAndGet(300_000)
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
        listeners.single().onChange(DataKind.CALENDAR, Pace.AT_ONCE)
        gate.complete(Unit)
        eventually("sent") { link.sent.count { it == "calendar" } == 2 }
    }

    private inner class Link(
        private val name: String, private val connects: Boolean = true,
        private val gate: CompletableDeferred<Unit> = CompletableDeferred(Unit),
        private val acceptsEnd: Boolean = true, private val live: Boolean = false, private val hasService: Boolean = true,
        private val leavesAfterSync: Boolean = false,
        private val beforeEnd: CompletableDeferred<Unit> = CompletableDeferred(Unit),
        private val onClose: () -> Unit = {}
    ) : BolideLink {
        private val answers = Channel<String>(Channel.UNLIMITED)
        val sent: MutableList<String> = CopyOnWriteArrayList()

        @Volatile var refuses: String? = null
        @Volatile var stopsAfterPages = Int.MAX_VALUE

        fun say(message: String) = answers.trySend(message)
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

        val frames: MutableList<String> = CopyOnWriteArrayList()
        @Volatile var afterFrame: (type: String) -> Unit = {}

        override suspend fun send(message: ByteArray, permit: PrivacyGate.Permit) {
            val text = String(message)
            fun field(name: String) = Regex("\"$name\":\"([^\"]*)\"").find(text)?.groupValues?.get(1)
            val type = field("type")
            repeat(2) {
                permit.ifValid { frames += type.orEmpty() } ?: throw permit.ended()
                afterFrame(type.orEmpty())
            }
            sent += type.orEmpty()
            if (type == "sync_complete") beforeEnd.await()
            if (type == "contacts" && stopsAfterPages-- == 0) awaitCancellation()
            answers.send(if (type == "hello") """{"type":"hello_ack","v":1,"digests":{},"live":$live}"""
            else """{"type":"ack","of":"$type","digest":"${field("digest")}","ok":${(type != "sync_complete" || acceptsEnd) && type != refuses}}""")
            if (type == "sync_complete" && leavesAfterSync) lose()
        }

        override suspend fun receive() = answers.receive().toByteArray()

        override fun close() {
            onClose()
            log += "$name close"
        }
    }
}
