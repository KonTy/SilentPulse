package com.silentpulse.messenger.feature.watchsync.bolide

import com.silentpulse.messenger.feature.watchsync.source.DataKind
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import com.silentpulse.messenger.feature.watchsync.source.PhoneChanges.Pace
import org.junit.Assert.*
import org.junit.Test

class PendingChangesTest {
    private var awake = 0
    private val pending = PendingChanges(
        PendingChanges.Delays(
            PendingChanges.Delay(100, 400), PendingChanges.Delay(5_000, 20_000), PendingChanges.Delay(5_000, 20_000),
            retryMs = 20
        )
    ) {
        awake++
        AutoCloseable { awake-- }
    }

    private fun ms(since: Long) = (System.nanoTime() - since) / 1_000_000

    @Test
    fun `several changes make one batch after a quiet moment`() = runBlocking {
        val start = System.nanoTime()
        repeat(3) { pending.onChange(DataKind.NOTIFICATIONS, Pace.SOON) }
        assertEquals(1, awake)
        assertEquals(setOf(DataKind.NOTIFICATIONS), pending.next())
        assertTrue(ms(start) >= 99)
        assertEquals("until the caller took over", 1, awake)
        pending.onChange(DataKind.NOTIFICATIONS, Pace.SOON)
        pending.taken()
        assertEquals("the newer change", 1, awake)
        pending.next()
        pending.taken()
        assertEquals(0, awake)
        assertNull(withTimeoutOrNull(150) { pending.next() })
    }

    @Test
    fun `a flood cannot put it off for ever`() = runBlocking {
        val start = System.nanoTime()
        val batch = async { pending.next() }
        while (!batch.isCompleted && ms(start) < 3_000) {
            pending.onChange(DataKind.NOTIFICATIONS, Pace.SOON)
            delay(20)
        }
        assertTrue(ms(start) in 350..2_000)
        assertEquals(setOf(DataKind.NOTIFICATIONS), batch.await())
    }

    @Test
    fun `calendar and contacts wait longer without keeping the phone awake, but not the user`() = runBlocking {
        pending.onChange(DataKind.CALENDAR, Pace.LATER)
        pending.onChange(DataKind.CONTACTS, Pace.LATER)
        assertEquals(0, awake)
        assertNull(withTimeoutOrNull(150) { pending.next() })
        pending.onChange(DataKind.CALENDAR, Pace.AT_ONCE)
        pending.onChange(DataKind.CALENDAR, Pace.LATER)
        assertEquals(setOf(DataKind.CALENDAR), withTimeoutOrNull(100) { pending.next() })
    }

    @Test
    fun `a new connection comes before everything and closing lets the phone sleep`() = runBlocking {
        pending.onChange(DataKind.NOTIFICATIONS, Pace.AT_ONCE)
        pending.onReconnectNeeded()
        assertNull(pending.next())
        pending.close()
        assertEquals(0, awake)
        pending.onChange(DataKind.NOTIFICATIONS, Pace.AT_ONCE)
        assertEquals(0, awake)
    }

    @Test
    fun `a batch nobody took does not keep the phone awake`() = runBlocking {
        pending.onChange(DataKind.NOTIFICATIONS, Pace.AT_ONCE)
        pending.next()
        assertEquals(1, awake)
        pending.close()
        assertEquals(0, awake)
    }

    @Test
    fun `a busy app does not keep the phone awake or delay others`() = runBlocking {
        pending.onChange(DataKind.NOTIFICATIONS, Pace.LATER)
        assertEquals(0, awake)
        assertNull(withTimeoutOrNull(150) { pending.next() })
        pending.onChange(DataKind.NOTIFICATIONS, Pace.SOON)
        pending.onChange(DataKind.NOTIFICATIONS, Pace.LATER)
        assertEquals(setOf(DataKind.NOTIFICATIONS), withTimeoutOrNull(1_000) { pending.next() })
    }

    @Test
    fun `what was refused is tried again later and later, a few times`() = runBlocking {
        val contacts = setOf(DataKind.CONTACTS)
        val refused = LinkReport(null, emptySet(), contacts, contacts)
        val start = System.nanoTime()
        repeat(4) {
            pending.afterSending(refused)
            assertEquals(contacts, withTimeoutOrNull(5_000) { pending.next() })
        }
        assertTrue(ms(start) >= 20 + 100 + 500 + 2_500 - 4)
        pending.afterSending(refused)
        assertNull(withTimeoutOrNull(150) { pending.next() })
        assertEquals(0, awake)
        pending.onChange(DataKind.CONTACTS, Pace.AT_ONCE)
        assertEquals("a change is always worth a try", contacts, withTimeoutOrNull(1_000) { pending.next() })
        pending.afterSending(LinkReport(null, contacts, emptySet()))
        pending.afterSending(refused)
        assertEquals(contacts, withTimeoutOrNull(1_000) { pending.next() })
    }

    @Test
    fun `notifications that could not be read go along with the next batch when the retries are over`() = runBlocking {
        val kind = setOf(DataKind.NOTIFICATIONS)
        val unread = LinkReport(null, emptySet(), kind)
        repeat(4) {
            pending.afterSending(unread)
            assertEquals(kind, withTimeoutOrNull(5_000) { pending.next() })
        }
        pending.afterSending(unread)
        assertNull(withTimeoutOrNull(100) { pending.next() })
        pending.onChange(DataKind.CALENDAR, Pace.AT_ONCE)
        assertEquals(listOf(DataKind.CALENDAR, DataKind.NOTIFICATIONS), withTimeoutOrNull(1_000) { pending.next() }?.toList())
    }
}
