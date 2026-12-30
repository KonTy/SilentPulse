package com.silentpulse.messenger.feature.addressbook

import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import android.provider.ContactsContract.CommonDataKinds.Website
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class ContactVCardsTest {
    private val postal = PostalParts("1 Main St; Apt 2", "PO 7", "Old Town", "Springfield", "IL", "62701", "USA")
    private val full = ContactRecord(
        name = ContactName("Dr.", "Zoë", "Q", "O'Brien, Smith", "Jr."),
        nickname = "Zed",
        company = "Acme; Sons, Inc",
        department = "R&D",
        jobTitle = "Engineer",
        note = "line one\nline two, with comma",
        details = listOf(
            ContactDetail(DetailKind.PHONE, "+1 555-0100", Phone.TYPE_MOBILE),
            ContactDetail(DetailKind.PHONE, "555-0101", Phone.TYPE_HOME),
            ContactDetail(DetailKind.PHONE, "555-0102", Phone.TYPE_WORK),
            ContactDetail(DetailKind.PHONE, "555-0103", Phone.TYPE_WORK_MOBILE),
            ContactDetail(DetailKind.PHONE, "555-0104", Phone.TYPE_FAX_WORK),
            ContactDetail(DetailKind.PHONE, "555-0105", Phone.TYPE_MAIN),
            ContactDetail(DetailKind.PHONE, "555-0106", Phone.TYPE_OTHER),
            ContactDetail(DetailKind.PHONE, "555-0107", Phone.TYPE_CUSTOM, "Boat"),
            ContactDetail(DetailKind.EMAIL, "z@example.org", Email.TYPE_HOME),
            ContactDetail(DetailKind.EMAIL, "z@work.example", Email.TYPE_WORK),
            ContactDetail(DetailKind.ADDRESS, postal.formatted, StructuredPostal.TYPE_WORK, postal = postal),
            ContactDetail(DetailKind.WEBSITE, "https://example.org/?a=1&b=2", Website.TYPE_BLOG),
            ContactDetail(DetailKind.EVENT, "1980-02-29", Event.TYPE_BIRTHDAY),
            ContactDetail(DetailKind.EVENT, "2005-06-07", Event.TYPE_ANNIVERSARY),
            ContactDetail(DetailKind.RELATION, "Sam", Relation.TYPE_SPOUSE)
        ),
        ims = listOf(ImHandle("xmpp", "z@jabber.example")),
        starred = true
    )

    private fun export(vararg contacts: Pair<ContactRecord, ByteArray?>): ByteArray {
        val output = ByteArrayOutputStream()
        ContactVCardWriter(output).use { writer -> contacts.forEach { writer.write(it.first, it.second) } }
        return output.toByteArray()
    }

    private fun import(bytes: ByteArray): List<ImportedContact> =
        ContactVCardReader(bytes.inputStream()).use { reader -> generateSequence { reader.next() }.toList() }

    private fun import(vararg lines: String) = import(lines.joinToString("\r\n", postfix = "\r\n").toByteArray())

    @Test
    fun `export and import preserve every supported field`() {
        assertEquals(full, import(export(full to null)).single().record)
    }

    @Test
    fun `photo bytes survive a round trip`() {
        val photo = ByteArray(5000) { it.toByte() }
        val contact = import(export(full.copy(hasPhoto = true) to photo)).single()
        assertArrayEquals(photo, contact.photo)
        assertTrue(contact.record.hasPhoto)
    }

    @Test
    fun `yearless birthday survives a round trip`() {
        val record = ContactRecord(ContactName(given = "Ann"),
            details = listOf(ContactDetail(DetailKind.EVENT, "--02-29", Event.TYPE_BIRTHDAY)))
        assertEquals(record, import(export(record to null)).single().record)
    }

    @Test
    fun `contacts without a personal name do not gain an invented one`() {
        val company = ContactRecord(company = "Acme")
        val phone = ContactRecord(details = listOf(ContactDetail(DetailKind.PHONE, "555-0100")))
        assertEquals(listOf(company, phone), import(export(company to null, phone to null)).map { it.record })
    }

    @Test
    fun `reads quoted printable vCard 2_1`() {
        val record = import("BEGIN:VCARD", "VERSION:2.1",
            "N;CHARSET=UTF-8;ENCODING=QUOTED-PRINTABLE:M=C3=BCller;J=C3=B6rg;;;",
            "TEL;CELL;PREF:+49 170 1234567", "TEL;WORK;FAX:030 1", "END:VCARD").single().record
        assertEquals(ContactName(given = "Jörg", family = "Müller"), record.name)
        assertEquals(listOf(Phone.TYPE_MOBILE, Phone.TYPE_FAX_WORK), record.details.map { it.type })
    }

    @Test
    fun `reads vCard 4 telephone URIs and yearless birthdays`() {
        val record = import("BEGIN:VCARD", "VERSION:4.0", "FN:Jane Roe",
            "TEL;VALUE=uri;TYPE=\"voice,home\":tel:+1-555-0100", "BDAY:--0412", "END:VCARD").single().record
        assertEquals("Jane Roe", record.name.full)
        assertEquals(Phone.TYPE_HOME, record.details.first { it.kind == DetailKind.PHONE }.type)
        assertEquals("--04-12", record.details.first { it.kind == DetailKind.EVENT }.value)
    }

    @Test
    fun `reads Apple labels`() {
        val record = import("BEGIN:VCARD", "VERSION:3.0", "N:Roe;Jane;;;", "FN:Jane Roe",
            "item1.TEL:555-0100", "item1.X-ABLabel:Cabin",
            "item2.URL:https://example.org", "item2.X-ABLabel:_\$!<HomePage>!\$_", "END:VCARD").single().record
        assertEquals("Cabin", record.details[0].label)
        assertEquals(Phone.TYPE_CUSTOM, record.details[0].type)
        assertEquals(Website.TYPE_HOMEPAGE, record.details[1].type)
    }

    @Test
    fun `byte order mark, empty cards and non vCard files are tolerated`() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        assertEquals("Zoë", import(bom + export(full to null)).single().record.name.given)
        assertTrue(import("BEGIN:VCARD", "VERSION:3.0", "END:VCARD").isEmpty())
        assertTrue(import("name,phone", "Ann,555").isEmpty())
        assertTrue(import(ByteArray(0)).isEmpty())
    }

    @Test
    fun `provider rows round trip and merge accounts`() {
        val rows = ContactRows.fromRecord(full).mapIndexed { index, columns ->
            val address = columns["mimetype"] == StructuredPostal.CONTENT_ITEM_TYPE
            // The provider fills in the formatted address from its parts.
            val values = columns + if (address) mapOf("data1" to postal.formatted) else emptyMap()
            ContactRow(index.toLong(), 1, columns["mimetype"] as String, values.mapValues { it.value?.toString() })
        }
        val copies = rows + rows.map { it.copy(id = it.id + 100, rawContactId = 2) }
        val merged = ContactRows.toRecord(copies, starred = true)
        assertEquals(full, merged.copy(details = merged.details.map { it.copy(dataId = null) }))
    }

    @Test
    fun `only contacts with nothing new are duplicates`() {
        val duplicates = ContactDuplicates()
        duplicates.add(full)
        val number = ContactDetail(DetailKind.PHONE, "+15550100")
        assertTrue(duplicates.contains(full))
        assertTrue(duplicates.contains(ContactRecord(full.name, details = listOf(number))))
        assertFalse(duplicates.contains(full.copy(details = full.details + number.copy(value = "999"))))
        assertFalse(duplicates.contains(full.copy(note = "different")))
        assertFalse(duplicates.contains(full.copy(hasPhoto = true)))
        assertFalse(duplicates.contains(full.copy(details = full.details + number.copy(type = Phone.TYPE_WORK))))
        assertFalse(duplicates.contains(full.copy(details = full.details +
            ContactDetail(DetailKind.EVENT, "1980-02-29", Event.TYPE_ANNIVERSARY))))
        assertFalse(duplicates.contains(full.copy(details = full.details +
            ContactDetail(DetailKind.WEBSITE, "https://example.org/?A=1&b=2", Website.TYPE_BLOG))))
        duplicates.add(ContactRecord(ContactName(given = "Plain")))
        assertFalse(duplicates.contains(ContactRecord(ContactName(given = "Plain"), starred = true)))
        assertFalse(duplicates.contains(full.copy(name = ContactName(given = "Someone"))))
    }

    @Test
    fun `dates parse with and without a year`() {
        assertEquals(Triple(1999, 12, 31), ContactVCards.parseDate("19991231"))
        assertEquals(Triple(null, 1, 2), ContactVCards.parseDate("--01-02"))
        assertNull(ContactVCards.parseDate("1999-13-01"))
        assertNull(ContactVCards.parseDate("spring"))
        assertNull(ContactVCards.parseDate("2025-02-29"))
        assertNull(ContactVCards.parseDate("2024-04-31"))
        assertEquals(Triple(null, 2, 29), ContactVCards.parseDate("--02-29"))
    }

    @Test
    fun `a photo is a duplicate only when it looks the same`() {
        val image = IntArray(144) { it * 0x010101 }
        val recompressed = IntArray(144) { it * 0x010101 + 0x020102 }
        val duplicates = ContactDuplicates()
        duplicates.add(full.copy(hasPhoto = true)) { image }
        assertTrue(duplicates.contains(full.copy(hasPhoto = true), recompressed))
        assertFalse(duplicates.contains(full.copy(hasPhoto = true), IntArray(144) { 0xFFFFFF }))
        assertFalse(duplicates.contains(full.copy(hasPhoto = true), null))
        assertTrue(duplicates.contains(full))
    }

    @Test
    fun `an exported contact is recognized when imported again`() {
        val odd = full.copy(details = listOf(
            ContactDetail(DetailKind.PHONE, "5", 99), ContactDetail(DetailKind.PHONE, "6", Phone.TYPE_CUSTOM, "Mobile"),
            ContactDetail(DetailKind.RELATION, "Kim", Relation.TYPE_CUSTOM), ContactDetail(DetailKind.EVENT, "spring", 99)))
        val duplicates = ContactDuplicates()
        duplicates.add(odd)
        assertTrue(duplicates.contains(import(export(odd to null)).single().record))
    }

    @Test
    fun `names, nicknames and jobs from every linked account are exported`() {
        fun row(id: Long, type: String, vararg values: Pair<String, String>) = ContactRow(id, id, type, mapOf(*values))
        val name = android.provider.ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE
        val job = android.provider.ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE
        val record = ContactRows.toRecord(listOf(
            row(1, name, "data2" to "Ann"), row(2, name, "data2" to "Annie"),
            row(3, job, "data1" to "Acme", "data4" to "Boss"), row(4, job, "data1" to "Club", "data4" to "Chair")))
        assertEquals(listOf("Annie"), record.otherNicknames)
        assertEquals(listOf(Job("Club", "", "Chair")), record.otherJobs)
        val copy = import(export(record to null)).single().record
        assertEquals("Boss", copy.jobTitle)
        assertEquals(record.otherJobs, copy.otherJobs)
        assertTrue("Annie" in listOf(copy.nickname) + copy.otherNicknames)
    }

    @Test
    fun `labels and relations keep punctuation and line breaks`() {
        val record = ContactRecord(ContactName(given = "Ann"), details = listOf(
            ContactDetail(DetailKind.PHONE, "1", Phone.TYPE_CUSTOM, "Boat, red; \\ big"),
            ContactDetail(DetailKind.RELATION, "Sam, Jr.\nor Max", Relation.TYPE_SPOUSE)))
        assertEquals(record, import(export(record to null)).single().record)
    }

    @Test
    fun `reads vCard 4 relations`() {
        val record = import("BEGIN:VCARD", "VERSION:4.0", "FN:Ann", "RELATED;TYPE=spouse;VALUE=text:Sam", "END:VCARD")
            .single().record
        assertEquals(ContactDetail(DetailKind.RELATION, "Sam", Relation.TYPE_SPOUSE), record.details.single())
    }

    @Test
    fun `old files are read in the encoding they name or the usual Windows one`() {
        fun read(charset: String, name: String, parameter: String): String {
            val bytes = "BEGIN:VCARD\r\nVERSION:2.1\r\nN$parameter:$name;;;;\r\nEND:VCARD\r\n".toByteArray(charset(charset))
            val detected = ContactVCardReader.detectCharset { bytes.inputStream() }
            return ContactVCardReader(bytes.inputStream(), detected).use { it.next()!!.record.name.family }
        }
        assertEquals("Müller", read("UTF-8", "Müller", ""))
        assertEquals("Müller", read("windows-1252", "Müller", ""))
        assertEquals("Иванов", read("windows-1251", "Иванов", ";CHARSET=windows-1251"))
    }

    @Test
    fun `an endless contact is refused`() {
        val endless = object : java.io.InputStream() {
            private val head = "BEGIN:VCARD\r\nVERSION:3.0\r\nNOTE:".toByteArray()
            private var position = 0
            override fun read() = if (position < head.size) head[position++].toInt() else 'x'.code
        }
        org.junit.Assert.assertThrows(java.io.IOException::class.java) { ContactVCardReader(endless).use { it.next() } }
    }

    @Test
    fun `hidden values stop a row from being deleted`() {
        val type = android.provider.ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE
        assertTrue(ContactRows.hasHiddenValues(ContactRow(1, 1, type, mapOf("data1" to "Acme", "data9" to "Room 4"))))
        assertFalse(ContactRows.hasHiddenValues(ContactRow(1, 1, type, mapOf("data1" to "Acme", "data4" to "Boss"))))
    }

    @Test
    fun `saving touches only the details that changed`() {
        val kept = ContactDetail(DetailKind.PHONE, "1", dataId = 1)
        val changed = ContactDetail(DetailKind.PHONE, "2", dataId = 2)
        val removed = ContactDetail(DetailKind.EMAIL, "a@b.c", dataId = 3)
        val added = ContactDetail(DetailKind.PHONE, "4")
        val changes = DetailChanges.between(listOf(kept, changed, removed), listOf(kept, changed.copy(value = "22"), added))
        assertEquals(listOf(added), changes.added)
        assertEquals(listOf(changed.copy(value = "22")), changes.updated)
        assertEquals(listOf(3L), changes.removed)
    }
}
