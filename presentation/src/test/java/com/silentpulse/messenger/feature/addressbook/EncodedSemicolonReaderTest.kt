package com.silentpulse.messenger.feature.addressbook

import org.junit.Assert.assertEquals
import org.junit.Test

class EncodedSemicolonReaderTest {
    private fun filter(text: String) = EncodedSemicolonReader(text.reader()).readText()
    private fun name(line: String) = ContactVCardReader(
        "BEGIN:VCARD\r\nVERSION:2.1\r\n$line\r\nTEL;CELL:5550100\r\nEND:VCARD\r\n".byteInputStream()
    ).use { it.next()!!.record.name }

    @Test
    fun `an encoded semicolon stays inside its field`() {
        val name = name("N;CHARSET=UTF-8;ENCODING=QUOTED-PRINTABLE:Smith=3BJones;Ann;;;")
        assertEquals("Smith;Jones", name.family)
        assertEquals("Ann", name.given)
    }

    @Test
    fun `continued lines are read as one`() {
        val name = name("N;ENCODING=QUOTED-PRINTABLE:Smi=\r\nth=3bJones;Ann;;;")
        assertEquals("Smith;Jones", name.family)
        assertEquals("Ann", name.given)
    }

    @Test
    fun `encoded separators still separate`() {
        val name = name("N;ENCODING=QUOTED-PRINTABLE:Smith=3BAnn")
        assertEquals("Smith", name.family)
        assertEquals("Ann", name.given)
    }

    @Test
    fun `everything else is unchanged`() {
        val text = "BEGIN:VCARD\r\nN:A=3BB;C\r\nNOTE;ENCODING=QUOTED-PRINTABLE:a=3Bb;c\nPHOTO;ENCODING=BASE64:" +
            "QUJD=".repeat(10_000) + "\n\n no colon here " + "x".repeat(500) + "\nN;ENCODING=QUOTED-PRINTABLE:"
        assertEquals(text, filter(text))
        assertEquals("", filter(""))
    }
}
