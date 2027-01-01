package com.silentpulse.messenger.feature.watchsync.bolide

import com.silentpulse.messenger.feature.watchsync.PrivacyGate
import com.silentpulse.messenger.feature.watchsync.SyncException
import com.silentpulse.messenger.feature.watchsync.SyncProblem
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class WatchCheckTest {
    private val log = ArrayList<String>()

    private inner class Link(private val fails: String? = null, private val how: suspend () -> Unit = {}) : BolideLink {
        private suspend fun step(name: String) {
            log += name
            if (name == fails) how()
        }

        override suspend fun connect(patiently: Boolean) = step(if (patiently) "wait" else "connect")
        override suspend fun bond() = step("bond")
        override suspend fun open() = step("open")
        override suspend fun send(message: ByteArray, permit: PrivacyGate.Permit) = step("send")
        override suspend fun receive(): ByteArray = awaitCancellation()
        override fun rest() = Unit
        override fun close() { log += "close" }
    }

    private fun check(link: Link, limitMs: Long = 5_000) = runBlocking { WatchCheck(limitMs) { link }.run("AA") {} }

    @Test
    fun `a watch is connected once and sent nothing`() {
        assertNull(check(Link()))
        assertEquals(listOf("connect", "bond", "open", "close"), log)
    }

    @Test
    fun `every failure closes the only connection`() {
        for ((step, problem) in listOf(
            "connect" to SyncProblem.NOT_FOUND, "bond" to SyncProblem.NOT_PAIRED, "open" to SyncProblem.NO_SYNC_SERVICE
        )) {
            log.clear()
            assertEquals(problem, check(Link(step) { throw SyncException(problem, "") }))
            assertEquals(1, log.count { it == "connect" })
            assertEquals("close", log.last())
        }
        assertEquals(SyncProblem.NO_PERMISSION, check(Link("connect") { throw SecurityException() }))
    }

    @Test
    fun `a device that never answers is given up`() {
        assertEquals(SyncProblem.INTERRUPTED, check(Link("open") { awaitCancellation() }, limitMs = 50))
        assertEquals("close", log.last())
    }

    @Test
    fun `cancelling closes the connection`() = runBlocking {
        val job = launch { WatchCheck { Link("bond") { awaitCancellation() } }.run("AA") {} }
        while ("bond" !in log) yield()
        job.cancelAndJoin()
        assertEquals("close", log.last())
    }
}
