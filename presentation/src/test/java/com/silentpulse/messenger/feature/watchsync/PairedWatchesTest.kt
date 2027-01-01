package com.silentpulse.messenger.feature.watchsync

import com.silentpulse.messenger.feature.watchsync.PairedWatches.Traits
import org.junit.Assert.*
import org.junit.Test

class PairedWatchesTest {
    private val known = Traits(setOf("0000a001-0000-0000-0000-00a57e401d05"), isLowEnergy = true, isAudio = false)
    private val unknown = Traits(emptySet(), isLowEnergy = true, isAudio = false)
    private val headphones = Traits(emptySet(), isLowEnergy = true, isAudio = true)
    private val car = Traits(emptySet(), isLowEnergy = false, isAudio = false)

    private fun among(vararg paired: Traits) = PairedWatches.among(paired.toList()) { it }

    @Test
    fun `a watch set up by the other app is offered alone`() {
        val found = among(headphones, unknown, known)
        assertEquals(listOf(known), found.devices)
        assertTrue(found.isSure)
    }

    @Test
    fun `without a sure one all that are possible are offered`() {
        val found = among(headphones, unknown, car)
        assertEquals(listOf(unknown), found.devices)
        assertFalse(found.isSure)
    }

    @Test
    fun `with none the phone has to search`() = assertTrue(among(headphones, car).devices.isEmpty())
}
