package com.silentpulse.messenger.feature.watchsync

import com.silentpulse.messenger.feature.watchsync.source.DataKind
import org.junit.Assert.*
import org.junit.Test

class WatchSyncPreferencesTest {
    private val memory = MemoryPreferences()
    private val preferences = WatchSyncPreferences(memory)
    private val key = "0123456789abcdefABCDEF9876543210".repeat(2)

    @Test
    fun `everything is off at first`() {
        assertFalse(preferences.bolideEnabled)
        assertFalse(preferences.garminEnabled)
        assertNull(preferences.watch)
        assertNull(preferences.garminKey)
        assertTrue(DataKind.values().none(preferences::sends))
    }

    @Test
    fun `only a whole key is accepted and white space does not matter`() {
        assertFalse(preferences.setGarminKey("12 34"))
        assertFalse(preferences.setGarminKey("x".repeat(64)))
        assertFalse(preferences.setGarminKey(key + "0"))
        assertNull(preferences.garminKey)
        assertTrue(preferences.setGarminKey(" " + key.chunked(8).joinToString(" ") + "\n"))
        assertEquals(32, preferences.garminKey!!.size)
    }

    @Test
    fun `another key forgets what the former watch app held`() {
        preferences.markDelivered("16-aaaaaaaa")
        preferences.setGarminKey(key)
        assertFalse(preferences.isDelivered("16-aaaaaaaa"))
    }

    @Test
    fun `a delivered item replaces the one of its kind only`() {
        preferences.markDelivered("16-aaaaaaaa")
        preferences.markDelivered("17-bbbbbbbb")
        preferences.markDelivered("16-cccccccc")
        assertFalse(preferences.isDelivered("16-aaaaaaaa"))
        assertTrue(preferences.isDelivered("16-cccccccc"))
        assertTrue(preferences.isDelivered("17-bbbbbbbb"))
    }

    @Test
    fun `a success clears the problem and a problem keeps the last success`() {
        preferences.bolideFailed(SyncProblem.NOT_FOUND)
        preferences.bolideSynced(5, setOf(DataKind.CALENDAR))
        assertNull(preferences.bolideProblem)
        assertEquals(setOf(DataKind.CALENDAR), preferences.bolideNotSent)
        preferences.bolideFailed(SyncProblem.INTERRUPTED)
        assertEquals(5L, preferences.bolideLastSync)
        assertEquals(SyncProblem.INTERRUPTED, preferences.bolideProblem)
    }

    @Test
    fun `another watch starts without the results of the former`() {
        preferences.bolideSynced(5, setOf(DataKind.CALENDAR))
        preferences.watch = WatchSyncPreferences.Watch("AA:BB:CC:DD:EE:FF", "Watch")
        assertEquals(0L, preferences.bolideLastSync)
        assertTrue(preferences.bolideNotSent.isEmpty())
    }
}
