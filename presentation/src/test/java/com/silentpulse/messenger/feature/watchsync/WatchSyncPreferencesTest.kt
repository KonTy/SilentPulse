package com.silentpulse.messenger.feature.watchsync

import com.silentpulse.messenger.feature.watchsync.source.DataKind
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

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
    fun `only the user's choices are told, until closed`() {
        val told = ArrayList<DataKind>()
        val observing = preferences.observeChoices { told += it }
        preferences.setSends(DataKind.CALENDAR, true)
        preferences.setSends(DataKind.CALENDAR, true)
        preferences.excludedApps = setOf("bank")
        preferences.excludedApps = setOf("bank", "chat")
        preferences.excludedApps = setOf("chat")
        preferences.hideText = true
        preferences.setSends(DataKind.CALENDAR, false)
        preferences.bolidePairing.synced(5, emptySet(), live = true)
        val shown = DataKind.NOTIFICATIONS
        assertEquals(listOf(DataKind.CALENDAR, shown, shown, shown, shown, DataKind.CALENDAR), told)
        assertTrue(preferences.bolideLive)
        observing.close()
        preferences.hideText = false
        assertEquals(6, told.size)
        assertTrue(memory.listeners.isEmpty())
    }

    private fun ends(pairing: () -> PrivacyGate.Access, choose: () -> Unit): Boolean {
        val permit = pairing().permit()
        assertEquals(1, permit.ifValid { 1 })
        choose()
        return permit.ifValid { 1 } == null
    }

    private fun enable() {
        preferences.watch = WatchSyncPreferences.Watch("AA:BB:CC:DD:EE:FF", "Watch")
        preferences.setGarminKey(key)
        preferences.bolideEnabled = true
        preferences.garminEnabled = true
    }

    @Test
    fun `a permit ends with every choice to send less, and with no other`() {
        enable()
        preferences.excludedApps = setOf("bank")
        for (pairing in listOf({ preferences.bolidePairing.access }, { preferences.garminPairing!!.access })) {
            assertFalse(ends(pairing) { DataKind.values().forEach { preferences.setSends(it, true) } })
            assertFalse(ends(pairing) { preferences.excludedApps = emptySet() })
            assertFalse(ends(pairing) { preferences.hideText = false })
            for (kind in DataKind.values()) assertTrue(ends(pairing) { preferences.setSends(kind, false) })
            assertTrue(ends(pairing) { preferences.excludedApps = setOf("chat") })
            assertTrue(ends(pairing) { preferences.hideText = true })
        }
    }

    @Test
    fun `a permit ends with its own pairing or transport, and a new one is worth nothing either`() {
        val bolide = listOf<() -> Unit>(
            { preferences.bolideEnabled = false }, { preferences.watch = null },
            { preferences.watch = WatchSyncPreferences.Watch("11:22:33:44:55:66", "Other") }
        )
        val garmin = listOf<() -> Unit>(
            { preferences.garminEnabled = false }, { preferences.removeGarminKey() },
            { preferences.setGarminKey("0".repeat(64)) }
        )
        for (retire in bolide + garmin) {
            enable()
            val accesses = listOf(preferences.bolidePairing.access, preferences.garminPairing!!.access)
            val (own, other) = if (retire in bolide) accesses else accesses.reversed()
            val otherPermit = other.permit()
            assertTrue(ends({ own }, retire))
            assertNull(own.permit().ifValid { 1 })
            assertEquals(1, otherPermit.ifValid { 1 })
        }
    }

    @Test
    fun `no write comes after the choice, whatever the timing`() {
        val choices = listOf<() -> Unit>(
            { preferences.hideText = true }, { preferences.watch = null }, { preferences.bolideEnabled = false }
        )
        for (choose in choices) repeat(100) {
            enable()
            val permit = preferences.bolidePairing.access.permit()
            val chosen = AtomicBoolean()
            val wroteAfter = AtomicBoolean()
            val writer = thread {
                while (permit.ifValid { if (chosen.get()) wroteAfter.set(true) } != null) Unit
            }
            choose()
            chosen.set(true)
            writer.join()
            assertFalse(wroteAfter.get())
        }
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
        preferences.setGarminKey("0".repeat(64))
        val former = preferences.garminPairing!!
        former.markDelivered("16-aaaaaaaa")
        former.synced(5, setOf(DataKind.CALENDAR))
        preferences.setGarminKey(key)
        assertFalse(preferences.garminPairing!!.isDelivered("16-aaaaaaaa"))
        assertEquals(0L, preferences.garminLastSync)
        assertTrue(preferences.garminNotSent.isEmpty())
    }

    @Test
    fun `a former key cannot report any more, even when it is set again`() {
        preferences.setGarminKey(key)
        val former = preferences.garminPairing!!
        preferences.setGarminKey("0".repeat(64))
        preferences.setGarminKey(key)
        val current = preferences.garminPairing!!
        current.markDelivered("17-bbbbbbbb")
        former.markDelivered("16-aaaaaaaa")
        former.forgetDelivered()
        former.synced(5, emptySet())
        assertFalse(current.isDelivered("16-aaaaaaaa"))
        assertTrue(current.isDelivered("17-bbbbbbbb"))
        assertFalse(former.isDelivered("17-bbbbbbbb"))
        assertEquals(0L, preferences.garminLastSync)
        preferences.removeGarminKey()
        assertNull(preferences.garminPairing)
        current.markDelivered("17-bbbbbbbb")
        assertFalse("garmin_delivered" in memory)
    }

    @Test
    fun `a former watch cannot report any more, but a new name keeps the watch`() {
        val watch = WatchSyncPreferences.Watch("AA:BB:CC:DD:EE:FF", "Watch")
        preferences.watch = watch
        val former = preferences.bolidePairing
        preferences.watch = watch.copy(name = "Mine")
        former.synced(5, emptySet())
        assertEquals(5L, preferences.bolideLastSync)
        preferences.watch = null
        preferences.watch = watch
        former.synced(6, emptySet())
        former.failed(SyncProblem.NOT_FOUND)
        assertEquals(0L, preferences.bolideLastSync)
        assertNull(preferences.bolideProblem)
    }

    @Test
    fun `a key change waits for a receipt being written`() {
        repeat(200) {
            preferences.setGarminKey(key)
            val former = preferences.garminPairing!!
            val receipt = thread { former.markDelivered("16-aaaaaaaa") }
            preferences.setGarminKey("0".repeat(64))
            receipt.join()
            assertFalse(preferences.garminPairing!!.isDelivered("16-aaaaaaaa"))
        }
    }

    @Test
    fun `a delivered item replaces the one of its kind only`() {
        preferences.setGarminKey(key)
        val pairing = preferences.garminPairing!!
        pairing.markDelivered("16-aaaaaaaa")
        pairing.markDelivered("17-bbbbbbbb")
        pairing.markDelivered("16-cccccccc")
        assertFalse(pairing.isDelivered("16-aaaaaaaa"))
        assertTrue(pairing.isDelivered("16-cccccccc"))
        assertTrue(pairing.isDelivered("17-bbbbbbbb"))
    }

    @Test
    fun `a success clears the problem and a problem keeps the last success`() {
        preferences.bolidePairing.failed(SyncProblem.NOT_FOUND)
        preferences.bolidePairing.synced(5, setOf(DataKind.CALENDAR))
        assertNull(preferences.bolideProblem)
        assertEquals(setOf(DataKind.CALENDAR), preferences.bolideNotSent)
        preferences.bolidePairing.failed(SyncProblem.INTERRUPTED)
        assertEquals(5L, preferences.bolideLastSync)
        assertEquals(SyncProblem.INTERRUPTED, preferences.bolideProblem)
    }

    @Test
    fun `another watch starts without the results of the former`() {
        preferences.bolidePairing.synced(5, setOf(DataKind.CALENDAR))
        preferences.watch = WatchSyncPreferences.Watch("AA:BB:CC:DD:EE:FF", "Watch")
        assertEquals(0L, preferences.bolideLastSync)
        assertTrue(preferences.bolideNotSent.isEmpty())
    }
}
