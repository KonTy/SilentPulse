package com.silentpulse.messenger.feature.watchsync.source

import android.app.Notification
import org.junit.Assert.*
import org.junit.Test
import java.util.TimeZone

class PhoneDataTest {
    private fun notification(
        key: String, app: String = "chat", title: String = "Ann", text: String = "Hi", time: Long = 1,
        group: String = key, flags: Int = 0
    ) = ActiveNotification(key, app, title, text, time, group, flags)

    private fun select(vararg active: ActiveNotification, excluded: Set<String> = emptySet(), hide: Boolean = false) =
        NotificationSelection.select(active.toList(), excluded, hide) { "App $it" }

    @Test
    fun `newest come first and the number is limited`() {
        val selected = select(*Array(60) { notification("n$it", time = it.toLong()) })
        assertEquals(50, selected.size)
        assertEquals(59L, selected.first().timeMs)
        assertEquals(10L, selected.last().timeMs)
    }

    @Test
    fun `ongoing, local, empty and excluded notifications stay on the phone`() {
        assertEquals(emptyList<PhoneNotification>(), select(
            notification("a", flags = Notification.FLAG_ONGOING_EVENT),
            notification("b", flags = Notification.FLAG_FOREGROUND_SERVICE),
            notification("c", flags = Notification.FLAG_LOCAL_ONLY),
            notification("d", title = "", text = ""),
            notification("e", app = "bank"),
            excluded = setOf("bank")
        ))
    }

    @Test
    fun `a summary counts only without the notifications it sums up`() {
        val summary = notification("s", title = "2 messages", group = "g", flags = Notification.FLAG_GROUP_SUMMARY)
        assertEquals(listOf("Ann"), select(summary, notification("a", group = "g")).map { it.title })
        assertEquals(listOf("2 messages"), select(summary).map { it.title })
    }

    @Test
    fun `hidden text leaves the app and the title`() {
        val shown = select(notification("a"), hide = true).single()
        assertEquals("App chat", shown.app)
        assertEquals("Ann", shown.title)
        assertEquals("", shown.text)
    }

    @Test
    fun `the id is stable and does not reveal the key`() {
        val first = select(notification("0|chat|+4912345|1")).single()
        val updated = select(notification("0|chat|+4912345|1", text = "New", time = 9)).single()
        assertEquals(first.id, updated.id)
        assertTrue(first.id.matches(Regex("[0-9a-f]{16}")))
    }

    @Test
    fun `long text is cut without splitting an emoji`() {
        val text = select(notification("a", text = "x".repeat(499) + "😀😀")).single().text
        assertEquals("x".repeat(499), text)
        assertEquals("x😀", "x😀y".limit(3))
        assertEquals("x", "x😀y".limit(2))
    }

    @Test
    fun `bytes are cut between characters in every script`() {
        assertEquals("שלו", String("שלום".limitUtf8(7)))
        assertEquals("a", String("a😀".limitUtf8(4)))
        assertEquals("a😀", String("a😀".limitUtf8(5)))
        assertEquals("", String("😀".limitUtf8(3)))
    }

    @Test
    fun `numbers of a contact are joined and repeated ones dropped`() {
        val contacts = ContactCollector().apply {
            add(1, "Ann", "+49 170 123")
            add(2, null, "112")
            add(1, "Ann", "+49170123")
            add(1, "Ann", "555")
            add(3, "Nobody", " ")
        }.toList()
        assertEquals(listOf(PhoneContact("Ann", listOf("+49 170 123", "555")), PhoneContact("112", listOf("112"))), contacts)
    }

    @Test
    fun `contacts stop at the limit`() {
        val collector = ContactCollector()
        repeat(ContactCollector.MAX) { assertTrue(collector.add(it.toLong(), "N$it", "$it")) }
        assertTrue(collector.add(0, "N0", "second number"))
        assertFalse(collector.add(99_999, "Late", "1"))
        assertEquals(ContactCollector.MAX, collector.toList().size)
    }

    @Test
    fun `days follow the clock across daylight saving`() {
        val berlin = TimeZone.getTimeZone("Europe/Berlin")
        val noon = 1_774_692_000_000 // 28 March 2026, 11:00; the clocks go forward that night
        val day = CalendarDays.midnight(noon, 1, berlin)
        assertEquals(23 * 3_600_000L, CalendarDays.midnight(noon, 2, berlin) - day)
    }

    @Test
    fun `today in UTC terms is the local day`() {
        val lateInNewYork = 1_774_749_600_000 // 29 March 2026, 02:00 UTC, still the 28th in New York
        val utc = TimeZone.getTimeZone("UTC")
        val midnight29 = CalendarDays.midnight(lateInNewYork, 0, utc)
        assertEquals(midnight29, CalendarDays.utcToday(lateInNewYork, utc))
        assertEquals(midnight29 - 86_400_000, CalendarDays.utcToday(lateInNewYork, TimeZone.getTimeZone("America/New_York")))
    }
}
