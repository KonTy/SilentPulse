package com.silentpulse.messenger.feature.watchsync.source

import com.silentpulse.messenger.feature.watchsync.source.PhoneChanges.Pace
import org.junit.Assert.*
import org.junit.Test

class NotificationFilterTest {
    private var time = 0L
    private val filter = NotificationFilter { time }
    private var excluded = emptySet<String>()

    private fun pace(event: NotificationEvent) = filter.pace(event) { it.isSendable && it.packageName !in excluded }
    private fun posted(key: String, content: Int, app: String = "chat", sendable: Boolean = true) =
        pace(NotificationEvent.Posted(key, app, sendable, content))

    @Test
    fun `posting the same again every second is never worth a look`() {
        assertEquals(Pace.SOON, posted("a", 1))
        repeat(3_600) {
            time += 1_000
            assertNull(posted("a", 1))
        }
        assertEquals(Pace.SOON, posted("a", 2))
    }

    @Test
    fun `an app that changes all the time soon waits, others do not`() {
        var quick = 0
        repeat(3_600) {
            time += 1_000
            if (posted("noisy", it, "noisy") == Pace.SOON) quick++
        }
        assertTrue("$quick", quick in 10..150)
        assertEquals(Pace.LATER, posted("noisy", -1, "noisy"))
        assertEquals(Pace.SOON, posted("a", 1))
    }

    @Test
    fun `many changes at one moment count once`() {
        repeat(30) { assertEquals(Pace.SOON, posted("n$it", it)) }
        time += 10_000
        repeat(30) { assertEquals(Pace.SOON, pace(NotificationEvent.Removed("n$it", "chat"))) }
        time += 10_000
        assertEquals(Pace.SOON, posted("a", 1))
    }

    @Test
    fun `removing one thing does not wake the filter for another`() {
        posted("download", 1, "web", sendable = false)
        posted("a", 1)
        assertEquals(Pace.SOON, pace(NotificationEvent.Removed("a", "chat")))
        assertNull(posted("download", 2, "web", sendable = false))
        assertNull(pace(NotificationEvent.Removed("download", "web")))
    }

    @Test
    fun `excluded apps stay quiet, and what stops being shown is cleared without hurry`() {
        excluded = setOf("bank")
        assertEquals(Pace.LATER, posted("b", 1, "bank"))
        assertNull(posted("b", 2, "bank"))
        posted("song", 1)
        assertEquals(Pace.LATER, posted("song", 1, sendable = false))
        assertNull(posted("song", 2, sendable = false))
        assertEquals(Pace.SOON, posted("song", 1))
        assertEquals(Pace.SOON, pace(NotificationEvent.Refreshed))
    }
}
