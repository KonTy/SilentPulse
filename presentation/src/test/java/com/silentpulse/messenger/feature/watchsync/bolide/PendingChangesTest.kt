package com.silentpulse.messenger.feature.watchsync.bolide

import com.silentpulse.messenger.feature.watchsync.source.DataKind
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test

class PendingChangesTest {
    private var awake = 0
    private val pending = PendingChanges(
        PendingChanges.Delays(PendingChanges.Delay(100, 400), PendingChanges.Delay(5_000, 20_000))
    ) {
        awake++
        AutoCloseable { awake-- }
    }

    private fun ms(since: Long) = (System.nanoTime() - since) / 1_000_000

    @Test
    fun `several changes make one batch after a quiet moment`() = runBlocking {
        val start = System.nanoTime()
        repeat(3) { pending.onChange(DataKind.NOTIFICATIONS, false) }
        assertEquals(1, awake)
        pending.next()!!.use { assertEquals(setOf(DataKind.NOTIFICATIONS), it.kinds) }
        assertTrue(ms(start) >= 99)
        assertEquals(0, awake)
        assertNull(withTimeoutOrNull(150) { pending.next() })
    }

    @Test
    fun `a flood cannot put it off for ever`() = runBlocking {
        val start = System.nanoTime()
        val batch = async { pending.next() }
        while (!batch.isCompleted && ms(start) < 3_000) {
            pending.onChange(DataKind.NOTIFICATIONS, false)
            delay(20)
        }
        assertTrue(ms(start) in 350..2_000)
        batch.await()!!.close()
    }

    @Test
    fun `calendar and contacts wait longer without keeping the phone awake, but not the user`() = runBlocking {
        pending.onChange(DataKind.CALENDAR, false)
        pending.onChange(DataKind.CONTACTS, false)
        assertEquals(0, awake)
        assertNull(withTimeoutOrNull(150) { pending.next() })
        pending.onChange(DataKind.CALENDAR, true)
        pending.onChange(DataKind.CALENDAR, false)
        assertEquals(setOf(DataKind.CALENDAR), withTimeoutOrNull(100) { pending.next() }?.kinds)
    }

    @Test
    fun `a new connection comes before everything and closing lets the phone sleep`() = runBlocking {
        pending.onChange(DataKind.NOTIFICATIONS, true)
        pending.onReconnectNeeded()
        assertNull(pending.next())
        pending.close()
        assertEquals(0, awake)
        pending.onChange(DataKind.NOTIFICATIONS, true)
        assertEquals(0, awake)
    }
}
