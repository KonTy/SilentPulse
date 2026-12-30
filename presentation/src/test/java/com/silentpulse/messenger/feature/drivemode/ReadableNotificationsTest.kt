package com.silentpulse.messenger.feature.drivemode

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadableNotificationsTest {
    private fun read(app: String, readAll: Boolean = false, readSms: Boolean = true) =
        ReadableNotifications.shouldRead(app, "own", readAll, readSms)

    @Test
    fun `texts follow their own switch, whatever else is read`() {
        assertTrue(read("own"))
        assertFalse(read("own", readSms = false))
        assertFalse(read("com.android.messaging", readAll = true, readSms = false))
    }

    @Test
    fun `other apps are read only if they are messengers or everything is read`() {
        assertTrue(read("com.whatsapp", readSms = false))
        assertFalse(read("com.example.game"))
        assertTrue(read("com.example.game", readAll = true))
    }
}
