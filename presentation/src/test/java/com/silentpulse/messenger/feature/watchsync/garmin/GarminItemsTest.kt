package com.silentpulse.messenger.feature.watchsync.garmin

import com.silentpulse.messenger.feature.watchsync.bolide.FakePhoneData
import com.silentpulse.messenger.feature.watchsync.source.CalendarEvent
import com.silentpulse.messenger.feature.watchsync.source.DataKind
import com.silentpulse.messenger.feature.watchsync.source.PhoneContact
import com.silentpulse.messenger.feature.watchsync.source.PhoneNotification
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TimeZone

class GarminItemsTest {
    private val now = 1_798_796_672_000
    private val utc = TimeZone.getTimeZone("UTC")
    private val day = 86_400_000L

    private fun GarminItem.reader() = ByteBuffer.wrap(content).order(ByteOrder.LITTLE_ENDIAN)
    private fun ByteBuffer.text() = String(ByteArray(get().toInt() and 0xFF).also(::get))
    private fun event(title: String, start: Long, end: Long, allDay: Boolean = false) =
        CalendarEvent("1/$start", title, start, end, allDay, "Room", "not sent")

    @Test
    fun `notifications are short and the newest fifteen`() {
        val item = GarminItems.notifications(List(20) {
            PhoneNotification("$it", "A".repeat(30), "ש".repeat(40), "😀".repeat(60), now - it, false)
        })
        val reader = item.reader()
        assertEquals(15, reader.get().toInt())
        repeat(15) {
            assertEquals((now - it) / 1000, reader.int.toLong() and 0xFFFFFFFF)
            assertEquals("A".repeat(24), reader.text())
            assertEquals("ש".repeat(30), reader.text())
            assertEquals("😀".repeat(40), reader.text())
        }
        assertFalse(reader.hasRemaining())
    }

    @Test
    fun `past events are left out but all-day ones last the whole local day`() {
        val today = now - now % day
        val reader = GarminItems.calendar(listOf(
            event("Today", today, today + day, allDay = true),
            event("Over", now - 2000, now - 1000),
            event("Running", now - 1000, now + 1000)
        ), now).reader()
        assertEquals(2, reader.get().toInt())
        assertEquals(today / 1000, reader.int.toLong() and 0xFFFFFFFF)
        reader.int
        assertEquals(1, reader.get().toInt())
        assertEquals("Today", reader.text())
        assertEquals("Room", reader.text())
        reader.long
        assertEquals(0, reader.get().toInt())
        assertEquals("Running", reader.text())
    }

    @Test
    fun `at most forty events`() {
        val item = GarminItems.calendar(List(50) { event("E$it", now + it, now + 1000 + it) }, now)
        assertEquals(40, item.content[0].toInt())
    }

    @Test
    fun `contacts list each number and stay within the size limit`() {
        val few = GarminItems.contacts(listOf(PhoneContact("Ann", listOf("1", "2")))).reader()
        assertEquals(2, few.short.toInt())
        assertEquals(listOf("Ann", "1", "Ann", "2"), List(4) { few.text() })

        val many = GarminItems.contacts(List(2_000) { PhoneContact("Contact $it", listOf("+49 170 $it")) })
        val sealed = GarminProtocol(ByteArray(32)).seal(many)
        assertEquals(GarminProtocol.sealedSize(many.content.size), sealed.size)
        assertTrue(sealed.size in 5_900..GarminItems.MAX_SEALED)
        val reader = many.reader()
        repeat(reader.short.toInt()) { reader.text(); reader.text() }
        assertFalse(reader.hasRemaining())
    }

    @Test
    fun `empty data counts zero and unreadable data has no item`() = runBlocking {
        val snapshot = GarminItems.read(FakePhoneData(contacts = null), now, utc)
        val items = snapshot.items
        assertEquals(setOf(DataKind.CONTACTS), snapshot.notSent)
        assertEquals(listOf(16, 17), items.map { it.kind })
        assertTrue(items.all { it.content.contentEquals(byteArrayOf(0)) })
        assertArrayEquals(byteArrayOf(0, 0), GarminItems.contacts(emptyList()).content)
    }

    @Test
    fun `a day after the last one takes no place`() = runBlocking {
        val honolulu = TimeZone.getTimeZone("Pacific/Honolulu")
        val jan15 = 1_798_761_600_000 + 14 * day
        val data = FakePhoneData(events = listOf(event("Later", jan15, jan15 + day, allDay = true)))
        val noonJan1 = 1_798_761_600_000 + 22 * 3_600_000
        assertEquals(0, GarminItems.read(data, noonJan1, honolulu).items[1].content[0].toInt())
    }

    @Test
    fun `empty items of two kinds are two items`() {
        val notifications = GarminItems.notifications(emptyList())
        val calendar = GarminItems.calendar(emptyList(), now)
        assertArrayEquals(notifications.content, calendar.content)
        assertFalse(notifications.hash.contentEquals(calendar.hash))
    }

    @Test
    fun `only changed content changes the name`() {
        val contact = PhoneContact("Ann", listOf("1"))
        assertEquals(GarminItems.contacts(listOf(contact)).name, GarminItems.contacts(listOf(contact)).name)
        assertNotEquals(GarminItems.contacts(listOf(contact)).name, GarminItems.contacts(emptyList()).name)
    }
}
