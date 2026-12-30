/*
 * Copyright (C) 2017 Moez Bhatti <moez.bhatti@gmail.com>
 *
 * This file is part of QKSMS.
 *
 * QKSMS is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * QKSMS is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with QKSMS.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.silentpulse.messenger.model

import android.telephony.PhoneNumberUtils
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockStatic
import org.mockito.junit.MockitoJUnitRunner
import java.util.Locale

@RunWith(MockitoJUnitRunner::class)
class RecipientTest {

    private lateinit var recipient: Recipient

    @Before
    fun setUp() {
        recipient = Recipient()
    }

    private fun getDisplayName(formattedNumber: String?): String {
        return mockStatic(PhoneNumberUtils::class.java).use { utils ->
            utils.`when`<String?> {
                PhoneNumberUtils.formatNumber(recipient.address, Locale.getDefault().country)
            }.thenReturn(formattedNumber)

            recipient.getDisplayName()
        }
    }

    @Test
    fun `recipient should have default values`() {
        assertEquals(0L, recipient.id)
        assertEquals("", recipient.address)
        assertNull(recipient.contact)
    }

    @Test
    fun `getDisplayName should return contact name when available`() {
        val contact = Contact().apply {
            name = "John Doe"
        }
        recipient.contact = contact
        recipient.address = "1234567890"
        
        assertEquals("John Doe", recipient.getDisplayName())
    }

    @Test
    fun `getDisplayName should return formatted address when contact is null`() {
        recipient.contact = null
        recipient.address = "1234567890"

        assertEquals("(123) 456-7890", getDisplayName(formattedNumber = "(123) 456-7890"))
    }

    @Test
    fun `getDisplayName should return formatted address when contact name is blank`() {
        recipient.address = "1234567890"

        recipient.contact = Contact(name = "")
        assertEquals("(123) 456-7890", getDisplayName(formattedNumber = "(123) 456-7890"))

        recipient.contact = Contact(name = "   ")
        assertEquals("(123) 456-7890", getDisplayName(formattedNumber = "(123) 456-7890"))
    }

    @Test
    fun `getDisplayName should return raw address when it can't be formatted`() {
        recipient.contact = null
        recipient.address = "INFO"

        assertEquals("INFO", getDisplayName(formattedNumber = null))
    }

    @Test
    fun `getDisplayName should return empty when contact is null and address is empty`() {
        recipient.contact = null
        recipient.address = ""

        assertEquals("", getDisplayName(formattedNumber = null))
    }

    @Test
    fun `recipient should allow setting all properties`() {
        val contact = Contact().apply {
            name = "Jane Smith"
        }
        
        recipient.id = 123L
        recipient.address = "5555555555"
        recipient.contact = contact
        
        assertEquals(123L, recipient.id)
        assertEquals("5555555555", recipient.address)
        assertEquals(contact, recipient.contact)
    }
}
