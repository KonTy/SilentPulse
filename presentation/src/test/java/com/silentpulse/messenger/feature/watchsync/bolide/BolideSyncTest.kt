package com.silentpulse.messenger.feature.watchsync.bolide

import com.silentpulse.messenger.feature.watchsync.MemoryPreferences
import com.silentpulse.messenger.feature.watchsync.SyncException
import com.silentpulse.messenger.feature.watchsync.SyncProblem
import com.silentpulse.messenger.feature.watchsync.WatchSyncPreferences
import com.silentpulse.messenger.feature.watchsync.releaseEach
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BolideSyncTest {
    private val log: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val preferences = WatchSyncPreferences(MemoryPreferences())
    private val links = ArrayDeque<Link>()
    private var awake = 0
    private val radio = object : BolideRadio {
        override val isPaired = true
        override fun link(): BolideLink = links.removeFirst()
        override fun keepAwake(limitMs: Long): AutoCloseable {
            awake++
            return AutoCloseable { awake-- }
        }
    }
    private val sync = BolideSync(preferences, FakePhoneData(), radio) { 1_000_000 }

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
        assertEquals(0, awake)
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
        assertEquals(0, awake)
    }

    @Test
    fun `every release step runs`() {
        releaseEach({ throw SecurityException() }, { log += "second" })
        assertEquals(listOf("second"), log)
    }

    private inner class Link(
        private val name: String, private val connects: Boolean = true,
        private val gate: CompletableDeferred<Unit> = CompletableDeferred(Unit),
        private val acceptsEnd: Boolean = true, private val onClose: () -> Unit = {}
    ) : BolideLink {
        private val answers = ArrayDeque<String>()

        override suspend fun connect(patiently: Boolean) {
            log += "$name connect"
            if (!connects) awaitCancellation()
            gate.await()
        }

        override suspend fun bond() = Unit
        override suspend fun open() = Unit

        override suspend fun send(message: ByteArray) {
            val text = String(message)
            fun field(name: String) = Regex("\"$name\":\"([^\"]*)\"").find(text)?.groupValues?.get(1)
            val type = field("type")
            answers += if (type == "hello") """{"type":"hello_ack","v":1,"digests":{}}"""
            else """{"type":"ack","of":"$type","digest":"${field("digest")}","ok":${type != "sync_complete" || acceptsEnd}}"""
        }

        override suspend fun receive() =
            answers.removeFirstOrNull()?.toByteArray() ?: throw SyncException(SyncProblem.INTERRUPTED, "silent")

        override fun close() {
            onClose()
            log += "$name close"
        }
    }
}
