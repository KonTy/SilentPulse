package com.silentpulse.messenger.feature.watchsync.source

import android.app.Notification
import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.CancellationSignal
import com.silentpulse.messenger.feature.watchsync.MemoryPreferences
import com.silentpulse.messenger.feature.watchsync.WatchSyncPreferences
import com.silentpulse.messenger.feature.watchsync.bolide.FakePhoneData
import com.silentpulse.messenger.feature.watchsync.garmin.GarminItems
import com.silentpulse.messenger.feature.watchsync.garmin.u16
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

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
    fun `one only posted again keeps its time and takes no place from another`() {
        val times = PostTimes()
        fun shown(vararg active: ActiveNotification) = select(*times.steady(active.toList()).toTypedArray())
        val others = Array(50) { notification("n$it", time = 100L + it) }
        val old = notification("old", time = 1)
        val first = shown(old, *others)
        assertEquals(first, shown(old.copy(timeMs = 500), *others))
        val changed = shown(old.copy(timeMs = 600, text = "Bye"), *others)
        assertEquals(600L, changed.first().timeMs)
        assertEquals(50, changed.size)
        shown(*others)
        assertEquals("gone and back", 700L, shown(old.copy(timeMs = 700, text = "Bye"), *others).first().timeMs)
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
        val contacts = ContactCollector { _, _ -> true }.apply {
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
        val collector = ContactCollector { _, _ -> true }
        repeat(ContactCollector.MAX) { assertTrue(collector.add(it.toLong(), "N$it", "$it")) }
        assertTrue(collector.add(0, "N0", "second number"))
        assertFalse(collector.add(99_999, "Late", "1"))
        assertEquals(ContactCollector.MAX, collector.toList().size)
    }

    private fun holds(window: CalendarWindow, start: Long, end: Long, allDay: Boolean) =
        window.holds(CalendarEvent("1", "", start, end, allDay, "", ""))

    @Test
    fun `all-day events follow their dates and timed ones the local clock`() {
        for (name in listOf("Pacific/Honolulu", "Pacific/Kiritimati", "UTC", "Asia/Kolkata", "America/New_York")) {
            val zone = TimeZone.getTimeZone(name)
            val jan1 = 1_798_761_600_000 // 1 January 2027, 00:00 UTC
            val localJan1 = jan1 - zone.getOffset(jan1)
            for (now in listOf(localJan1, localJan1 + day - 1)) {
                val window = CalendarWindow(now, 0, 14, zone)
                fun allDay(date: Int) = holds(window, jan1 + (date - 1) * day, jan1 + date * day, true)
                assertEquals(name, listOf(false, true, true, false), listOf(0, 1, 14, 15).map(::allDay))
                fun hour(start: Long) = holds(window, localJan1 + start, localJan1 + start + 3_600_000, false)
                assertEquals(name, listOf(false, true, true, false),
                    listOf(-3_600_000, 0, 14 * day - 1, 14 * day).map(::hour))
                assertTrue(window.queryFromMs <= minOf(jan1, localJan1))
                assertTrue(window.queryToMs >= maxOf(jan1, localJan1) + 14 * day)
            }
        }
    }

    @Test
    fun `a window across daylight saving keeps whole days`() {
        val noon = 1_774_692_000_000 // 28 March 2026, 11:00 in Berlin; the clocks go forward that night
        val window = CalendarWindow(noon, 0, 2, TimeZone.getTimeZone("Europe/Berlin"))
        assertEquals(47 * 3_600_000L, window.toMs - window.fromMs)
        val march30 = 1_774_828_800_000
        assertTrue(holds(window, march30 - day, march30, true))
        assertFalse(holds(window, march30, march30 + day, true))
    }

    @Test
    fun `an event without length counts at its moment`() {
        val window = CalendarWindow(1_798_761_600_000, 0, 1, TimeZone.getTimeZone("UTC"))
        assertTrue(holds(window, window.fromMs, window.fromMs, false))
        assertFalse(holds(window, window.toMs, window.toMs, false))
    }

    @Test
    fun `what is switched off is empty even without permission`() = runBlocking {
        val preferences = WatchSyncPreferences(MemoryPreferences())
        val context = mock(Context::class.java)
        val calendar = mock(CalendarSource::class.java)
        val window = CalendarWindow(0, 0, 1, TimeZone.getTimeZone("UTC"))
        `when`(calendar.read(window)).thenReturn(null)
        val data = phoneData(preferences, calendar, ContactSource(context))
        preferences.setSends(DataKind.CALENDAR, true)
        assertNull(data.calendar(window))
        preferences.setSends(DataKind.CALENDAR, false)
        assertEquals(emptyList<CalendarEvent>(), data.calendar(window))
        assertEquals(emptyList<PhoneNotification>(), data.notifications())
        assertEquals(emptyList<PhoneContact>(), data.contacts())
    }

    private fun phoneData(
        preferences: WatchSyncPreferences, calendar: CalendarSource, contacts: ContactSource,
        limits: SelectedPhoneData.Limits = SelectedPhoneData.Limits.GARMIN
    ) = SelectedPhoneData(
        preferences, NotificationSource(mock(Context::class.java)), calendar, contacts, limits, { AutoCloseable {} }, { time }
    )

    private var time = 0L
    private fun timed(limitMs: Long, keepMs: Long) =
        TimedRead<String>(limitMs, keepMs, { AutoCloseable {} }, { time })

    @Test
    fun `a stuck source is given up and can be read again once it is free`() = runBlocking {
        val timed = timed(100, 0)
        val stuck = CountDownLatch(1)
        assertNull(timed.read(1) { stuck.await(); "late" })
        var asked = false
        assertNull(timed.read(1) { asked = true; "second" })
        assertFalse(asked)
        stuck.countDown()
        assertEquals("third", timed.read(1) { "third" })
        assertNull(timed.read(1) { throw IllegalStateException() })
        assertEquals("fourth", timed.read(1) { "fourth" })
    }

    @Test
    fun `contacts that take six seconds reach both watches`() = runBlocking {
        val preferences = WatchSyncPreferences(MemoryPreferences()).apply { setSends(DataKind.CONTACTS, true) }
        val reads = AtomicInteger()
        val contacts = mock(ContactSource::class.java) {
            reads.incrementAndGet()
            Thread.sleep(6_000)
            listOf(PhoneContact("Ann", listOf("1")))
        }
        fun data(limits: SelectedPhoneData.Limits) =
            phoneData(preferences, mock(CalendarSource::class.java), contacts, limits)
        val bolide = async(Dispatchers.Default) { data(SelectedPhoneData.Limits.BOLIDE).contacts() }
        val garmin = data(SelectedPhoneData.Limits.GARMIN)
        assertNull(garmin.contacts())
        assertEquals("Ann", garmin.contacts()?.single()?.name)
        assertEquals("Ann", bolide.await()?.single()?.name)
        assertEquals(2, reads.get())
    }

    @Test
    fun `a late result serves one equal request in time`() = runBlocking {
        val timed = timed(50, 1_000)
        suspend fun late(request: Int) {
            val done = CompletableDeferred<Unit>()
            assertNull(timed.read(request) { delay(150); "late".also { done.complete(Unit) } })
            done.await()
        }
        late(1)
        assertEquals("late", timed.read(1) { "new" })
        assertEquals("new", timed.read(1) { "new" })
        late(1)
        assertEquals("other request", "new", timed.read(2) { "new" })
        late(1)
        time += 1_000
        assertEquals("too old", "new", timed.read(1) { "new" })
    }

    @Test
    fun `a read whose watch left goes on for the next one`() = runBlocking {
        val timed = timed(5_000, 1_000)
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val left = launch { timed.read(1) { started.complete(Unit); gate.await(); "first" } }
        started.await()
        left.cancelAndJoin()
        gate.complete(Unit)
        assertEquals("first", timed.read(1) { "second" })
    }

    private fun rows(cursor: Cursor): Context {
        val resolver = mock(ContentResolver::class.java) { cursor }
        return mock(Context::class.java) { resolver }
    }

    @Test
    fun `cancelling stops between two rows`() = runBlocking {
        val cursor = mock(Cursor::class.java)
        `when`(cursor.moveToNext()).thenReturn(true)
        var rows = 0
        mockConstruction(CancellationSignal::class.java).use { signals ->
            launch {
                readRows(rows(cursor), mock(Uri::class.java), emptyArray(), null, "") {
                    if (++rows == 3) cancel()
                    rows < 100
                }
            }.join()
            verify(signals.constructed().single()).cancel()
        }
        assertEquals(3, rows)
        verify(cursor).close()
    }

    @Test
    fun `Garmin reads only the contacts that fit`() = runBlocking {
        var read = 0
        val data = object : PhoneData by FakePhoneData() {
            override suspend fun contacts(more: (String, String) -> Boolean): List<PhoneContact> {
                val collector = ContactCollector(more)
                do read++ while (collector.add(read.toLong(), "Contact $read", "+49 170 $read"))
                return collector.toList()
            }
        }
        val item = GarminItems.read(data, 0, TimeZone.getTimeZone("UTC")).items.last()
        assertEquals(read - 1, item.content.u16(0))
        assertTrue(read in 100..400)
    }

    @Test
    fun `a day begins at its first moment where the clocks change at midnight`() {
        fun window(now: Long, zone: String) = CalendarWindow(now, 0, 1, TimeZone.getTimeZone(zone))
        // 4 November 2018 began at 01:00 in Sao Paulo
        val saoPaulo = window(1_541_343_600_000, "America/Sao_Paulo")
        assertEquals(1_541_300_400_000, saoPaulo.fromMs)
        assertEquals(1_541_383_200_000, saoPaulo.toMs)
        val dayBefore = window(1_541_257_200_000, "America/Sao_Paulo")
        assertEquals(1_541_300_400_000, dayBefore.toMs)
        // 4 November 2018 had two midnights in Havana
        val havana = window(1_541_343_600_000, "America/Havana")
        assertEquals(1_541_304_000_000, havana.fromMs)
        assertEquals(1_541_394_000_000, havana.toMs)
    }

    private val day = 86_400_000L
}
