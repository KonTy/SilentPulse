package com.silentpulse.messenger.feature.drivemode

import com.silentpulse.messenger.feature.drivemode.MicrophoneArbiter.User.ASSISTANT
import com.silentpulse.messenger.feature.drivemode.MicrophoneArbiter.User.DRIVE_MODE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MicrophoneArbiterTest {
    private val arbiter = MicrophoneArbiter()

    @Test
    fun `only one feature talks at a time`() {
        assertTrue(arbiter.claim(ASSISTANT))
        assertTrue(arbiter.claim(ASSISTANT))
        assertFalse(arbiter.claim(DRIVE_MODE))
        arbiter.release(DRIVE_MODE)
        assertEquals(ASSISTANT, arbiter.holder)
        arbiter.release(ASSISTANT)
        assertTrue(arbiter.claim(DRIVE_MODE))
    }

    @Test
    fun `a stuck conversation can be taken over`() {
        arbiter.claim(ASSISTANT)
        assertTrue(arbiter.claim(DRIVE_MODE, force = true))
        arbiter.release(ASSISTANT)
        assertEquals(DRIVE_MODE, arbiter.holder)
    }

    @Test
    fun `a waiting feature can claim as soon as the other finishes`() {
        val seen = mutableListOf<MicrophoneArbiter.User?>()
        val waiting = { if (arbiter.holder == null) arbiter.claim(DRIVE_MODE); Unit }
        val watching = { seen += arbiter.holder; Unit }
        arbiter.claim(ASSISTANT)
        arbiter.addListener(waiting)
        arbiter.addListener(watching)
        arbiter.release(ASSISTANT)
        assertEquals(DRIVE_MODE, arbiter.holder)
        assertEquals(setOf<MicrophoneArbiter.User?>(DRIVE_MODE), seen.toSet())

        arbiter.removeListener(waiting)
        arbiter.release(DRIVE_MODE)
        assertNull(arbiter.holder)
    }
}
