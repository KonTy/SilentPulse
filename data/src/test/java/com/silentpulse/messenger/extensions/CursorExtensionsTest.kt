package com.silentpulse.messenger.extensions

import android.database.Cursor
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify

class CursorExtensionsTest {
    private val cursor = mock(Cursor::class.java).also { `when`(it.count).thenReturn(2) }

    @Test
    fun `map closes the cursor after reading every row`() {
        assertEquals(listOf("row", "row"), cursor.map { "row" })
        verify(cursor).close()
    }

    @Test
    fun `map closes the cursor when a row cannot be read`() {
        runCatching { cursor.map { throw IllegalStateException() } }
        verify(cursor).close()
    }
}
