package com.silentpulse.messenger.feature.watchsync.garmin

import com.silentpulse.messenger.feature.watchsync.MemoryPreferences
import com.silentpulse.messenger.feature.watchsync.WatchSyncPreferences
import com.silentpulse.messenger.feature.watchsync.bolide.FakePhoneData
import com.silentpulse.messenger.feature.watchsync.source.CalendarEvent
import com.silentpulse.messenger.feature.watchsync.source.DataKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class GarminHostTest {
    private val key = ByteArray(32) { it.toByte() }
    private val preferences = WatchSyncPreferences(MemoryPreferences()).apply {
        garminEnabled = true
        setGarminKey(key.joinToString("") { "%02x".format(it) })
    }
    private val scope = CoroutineScope(Dispatchers.Default)
    private val radio = FakeRadio()
    private val synced = LinkedBlockingQueue<Set<DataKind>>()
    private val now = System.currentTimeMillis()
    private val data = FakePhoneData(
        events = listOf(CalendarEvent("1/1", "Lunch", now + 1_000, now + 60_000, false, "", ""))
    )

    @After
    fun stop() = scope.cancel()

    private fun host(
        limits: GarminHost.Limits = GarminHost.Limits(),
        read: suspend () -> GarminItems.Snapshot = { GarminItems.read(data, now, TimeZone.getDefault()) }
    ) = scope.launch {
        val pairing = preferences.garminPairing!!
        GarminHost(key, radio, pairing, pairing.access, limits, read, onWaiting = {}, onSynced = { synced.put(it) }).run()
    }.also { radio.started() }

    private fun eventually(what: String, check: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000
        while (!check()) {
            assertTrue(what, System.nanoTime() < end)
            Thread.sleep(2)
        }
    }

    @Test
    fun `clearing the calendar reaches a watch that holds empty notifications`() {
        host()
        val watch = Watch("a")
        assertEquals(listOf(16, 17, 18), watch.sync())
        assertTrue(watch.held.getValue(17).size > 1)
        data.events = emptyList()
        assertEquals(listOf(17), watch.sync())
        assertArrayEquals(byteArrayOf(0), watch.held.getValue(17))
        assertEquals(emptyList<Int>(), watch.sync())
        assertEquals(emptySet<DataKind>(), synced.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun `another device cannot disturb a transfer`() {
        host()
        val watch = Watch("a")
        watch.hello()
        watch.readReply()
        watch.subscribe()
        val first = watch.fetch(0)
        val other = Watch("b")
        assertEquals(0, other.readReply()!!.size)
        assertNull(other.write(other.fetchFrame(0)))
        other.write(ByteArray(20))
        radio.listener.onConnectionChanged("b")
        radio.listener.onSent("b", true)
        assertEquals(19, watch.readReply()!!.size)
        radio.listener.onSent("a", true)
        assertEquals(first.size - 2, radio.part("a").u16(0))
    }

    @Test
    fun `nothing of a connection is left after it ends`() {
        host()
        val watch = Watch("a")
        watch.hello()
        watch.readReply()
        watch.subscribe()
        watch.fetch(0)
        radio.listener.onConnectionChanged("a")
        radio.listener.onSent("a", true)
        assertEquals(0, watch.readReply()!!.size)
        assertNull(watch.write(watch.fetchFrame(0)))
        assertTrue(radio.parts.isEmpty())
        assertEquals(listOf(16, 17, 18), watch.sync())
    }

    @Test
    fun `a slow source holds up only the reply that needs it`() {
        val gate = CompletableDeferred<Unit>()
        host { gate.await(); GarminItems.read(data, now, TimeZone.getDefault()) }
        val watch = Watch("a")
        watch.hello()
        val reply = watch.requestReply()
        assertEquals(0, Watch("b").readReply()!!.size)
        assertFalse(radio.isAnswered(reply))
        gate.complete(Unit)
        assertEquals(19, radio.answer(reply)!!.size)
    }

    @Test
    fun `data for a connection that ended is thrown away`() {
        val gate = CompletableDeferred<Unit>()
        host { gate.await(); GarminItems.Snapshot(emptyList(), emptySet()) }
        val watch = Watch("a")
        watch.hello()
        radio.listener.onConnectionChanged("a")
        gate.complete(Unit)
        assertEquals(0, watch.readReply()!!.size)
        assertNull(synced.poll(100, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `what could not be read is reported and stays on the watch`() {
        host()
        val watch = Watch("a")
        watch.sync()
        synced.clear()
        data.events = null
        assertEquals(emptyList<Int>(), watch.sync())
        assertEquals(setOf(DataKind.CALENDAR), synced.poll(5, TimeUnit.SECONDS))
        assertTrue(watch.held.getValue(17).size > 1)
    }

    /** The watch is disconnected, refused until that is done, and then goes on where it stopped. */
    private fun failedSend(limits: GarminHost.Limits = GarminHost.Limits(), fail: (Watch) -> Unit) {
        host(limits)
        val watch = Watch("a")
        watch.hello()
        watch.readReply()
        watch.subscribe()
        fail(watch)
        assertEquals("a", radio.disconnected.poll(5, TimeUnit.SECONDS))
        radio.listener.onSent("a", true)
        assertNull(watch.readReply())
        assertNull(watch.write(watch.fetchFrame(0)))
        assertTrue(radio.parts.isEmpty())

        radio.listener.onConnectionChanged("a")
        watch.hello()
        watch.subscribe()
        watch.readReply()
        assertEquals(18, watch.fetch(18).u16(0))
        assertTrue(radio.parts.isEmpty())
        radio.listener.onSent("a", true)
        assertEquals(36, radio.part("a").u16(0))
        assertTrue(radio.disconnected.isEmpty())
    }

    @Test
    fun `a notification Android refuses ends the connection`() = failedSend { watch ->
        radio.acceptsParts = false
        assertNotNull(watch.write(watch.fetchFrame(0)))
        eventually("refused") { radio.disconnected.isNotEmpty() }
        radio.acceptsParts = true
    }

    @Test
    fun `a notification that fails ends the connection`() = failedSend { watch ->
        watch.fetch(0)
        radio.listener.onSent("a", false)
    }

    @Test
    fun `a notification that is never confirmed ends the connection, and a late word counts for nothing`() =
        failedSend(GarminHost.Limits(sendMs = 300)) { watch -> watch.fetch(0) }

    @Test
    fun `choosing to send less ends a transfer, which then brings what may be sent`() {
        val radios = CopyOnWriteArrayList<FakeRadio>()
        val server = GarminServer(preferences, data, { true }, { radio.also { radios += it } })
        server.open()
        eventually("waiting") { server.state.value == GarminServer.State.WAITING }
        val watch = Watch("a")
        watch.hello()
        watch.subscribe()
        watch.readReply()
        watch.fetch(0)
        preferences.setSends(DataKind.CALENDAR, true)
        assertNotNull(watch.readReply())
        data.events = emptyList()
        preferences.setSends(DataKind.CALENDAR, false)
        assertEquals("a", radio.disconnected.poll(5, TimeUnit.SECONDS))
        assertNull(watch.write(watch.fetchFrame(18)))
        watch.sync()
        assertArrayEquals(byteArrayOf(0), watch.held.getValue(17))
        server.close()
    }

    private fun noPartAfter(choose: () -> Unit) {
        host()
        val watch = Watch("a")
        watch.hello()
        watch.subscribe()
        watch.readReply()
        watch.fetch(0)
        radio.blockNextAnswer()
        scope.launch { radio.listener.onRead("b", radio.nextRequest(), 0) }
        eventually("busy") { radio.blocked }
        // Ahead of everything the choice adds to the queue
        radio.listener.onSent("a", true)
        radio.listener.onWrite("a", radio.nextRequest(), watch.fetchFrame(18))
        val reply = watch.requestReply()
        choose()
        radio.unblock()
        assertEquals("a", radio.disconnected.poll(5, TimeUnit.SECONDS))
        assertNull(radio.answer(reply))
        assertTrue(radio.parts.isEmpty())
    }

    @Test
    fun `no part follows a choice to send less, even when it was asked for before`() =
        noPartAfter { preferences.hideText = true }

    @Test
    fun `no part follows once the key is deleted`() = noPartAfter { preferences.removeGarminKey() }

    @Test
    fun `no part follows once there is another key`() = noPartAfter { preferences.setGarminKey("ab".repeat(32)) }

    @Test
    fun `no part follows once Garmin is switched off`() = noPartAfter { preferences.garminEnabled = false }

    @Test
    fun `a receipt under a former key does not count for the next watch`() {
        host()
        val former = Watch("a")
        former.hello()
        former.subscribe()
        val reply = former.readReply()!!
        preferences.setGarminKey("ab".repeat(32))
        former.confirm(reply.copyOfRange(7, 11))
        val name = "16-" + reply.copyOfRange(7, 11).joinToString("") { "%02x".format(it) }
        assertEquals(GarminItems.notifications(emptyList()).name, name)
        assertFalse(preferences.garminPairing!!.isDelivered(name))
    }

    @Test
    fun `a radio that never answers or fails is closed`() {
        for (fail in listOf<(FakeRadio) -> Unit>({}, { it.listener.onServiceAdded(false) }, {
            it.listener.onServiceAdded(true)
            it.listener.onAdvertising(false)
        })) {
            val broken = FakeRadio(answers = false)
            val job = scope.launch {
                val pairing = preferences.garminPairing!!
                val limits = GarminHost.Limits(startMs = 200)
                GarminHost(key, broken, pairing, pairing.access, limits, { error("") }, {}, {}).run()
            }
            broken.opened.poll(5, TimeUnit.SECONDS)
            fail(broken)
            eventually("closed") { broken.closed && job.isCompleted }
        }
    }

    @Test
    fun `a flood of requests is refused`() {
        radio.blockNextAnswer()
        host(GarminHost.Limits(requests = 3))
        val requests = List(20) { radio.nextRequest() }
        scope.launch { radio.listener.onRead("a", requests[0], 0) }
        eventually("blocked") { radio.blocked }
        requests.drop(1).forEach { radio.listener.onRead("a", it, 0) }
        assertNull(radio.answer(requests.last()))
        radio.unblock()
        assertEquals(0, radio.answer(requests[1])!!.size)
    }

    @Test
    fun `the server starts once, and again only for another key or after a failure`() {
        val radios = CopyOnWriteArrayList<FakeRadio>()
        val server = GarminServer(preferences, data, { true }, {
            assertTrue("one radio at a time", radios.all { it.closed })
            FakeRadio().also { radios += it }
        })
        server.open()
        eventually("waiting") { server.state.value == GarminServer.State.WAITING }
        server.open()
        server.open()
        Thread.sleep(50)
        assertEquals(1, radios.size)
        assertFalse(radios[0].closed)

        preferences.setGarminKey("ab".repeat(32))
        server.open()
        eventually("second") { radios.size == 2 && server.state.value == GarminServer.State.WAITING }

        radios[1].listener.onServiceAdded(false)
        eventually("failed") { server.state.value == GarminServer.State.UNAVAILABLE && radios[1].closed }
        eventually("third") { server.open(); radios.size == 3 && server.state.value == GarminServer.State.WAITING }

        server.close()
        eventually("off") { server.state.value == GarminServer.State.OFF && radios[2].closed }
        val advertised = radios[2].advertised
        radios.forEach { it.listener.onServiceAdded(true); it.listener.onAdvertising(true) }
        Thread.sleep(50)
        assertEquals(advertised, radios[2].advertised)
        assertEquals(GarminServer.State.OFF, server.state.value)
    }

    @Test
    fun `closing stops a read that is under way`() {
        val reading = CompletableDeferred<Unit>()
        val job = host { reading.complete(Unit); awaitCancellation() }
        Watch("a").hello()
        eventually("reading") { reading.isCompleted }
        job.cancel()
        eventually("closed") { radio.closed && job.isCompleted }
    }

    /** The Garmin app's side, which looks items up by their hash alone as Inbox.mc does. */
    private inner class Watch(private val peer: String) {
        val held = HashMap<Int, ByteArray>()
        private val hashes = HashMap<Int, String>()
        private var session = 0

        fun write(frame: ByteArray): ByteArray? {
            val id = radio.nextRequest()
            radio.listener.onWrite(peer, id, frame)
            return radio.answer(id)
        }

        fun requestReply() = radio.nextRequest().also { radio.listener.onRead(peer, it, 0) }
        fun readReply() = radio.answer(requestReply())

        fun subscribe() {
            val id = radio.nextRequest()
            radio.listener.onSubscribe(peer, id, true)
            assertNotNull(radio.answer(id))
        }

        fun fetchFrame(offset: Int) = byteArrayOf(-2, -1) + littleEndian(offset.toLong(), 2)

        fun fetch(offset: Int): ByteArray {
            assertNotNull(write(fetchFrame(offset)))
            return radio.part(peer)
        }

        fun hello() {
            session++
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, 0, 16, "AES"), IvParameterSpec(ByteArray(16)))
            val body = cipher.doFinal(byteArrayOf(12, 1, 0))
            val signed = byteArrayOf(0x4D, 0x43, 1, 0) + littleEndian(session.toLong(), 2) +
                littleEndian(body.size.toLong(), 2) + ByteArray(16) + body
            (signed + mac(signed).copyOf(16)).toList().chunked(18).forEachIndexed { index, part ->
                assertNotNull(write(littleEndian(index.toLong(), 2) + part.toByteArray()))
            }
        }

        fun confirm(hash: ByteArray) {
            val signed = "AK".toByteArray() + littleEndian(session.toLong(), 2) + hash
            assertNotNull(write(byteArrayOf(-1, -1) + hash + mac(signed).copyOf(8)))
        }

        /** A whole connection. Returns the kinds it had to download. */
        fun sync(): List<Int> {
            val fetched = ArrayList<Int>()
            radio.listener.onConnectionChanged(peer)
            hello()
            subscribe()
            while (true) {
                val reply = readReply()!!
                if (reply.size == 15) break
                val hash = reply.copyOfRange(7, 11)
                val name = hash.joinToString("") { "%02x".format(it) }
                if (name !in hashes.values) {
                    val (kind, content) = download()
                    fetched += kind
                    held[kind] = content
                    hashes[kind] = name
                }
                confirm(hash)
            }
            radio.listener.onConnectionChanged(peer)
            return fetched
        }

        private fun download(): Pair<Int, ByteArray> {
            var sealed = ByteArray(0)
            var part = fetch(0)
            while (true) {
                assertEquals(sealed.size, part.u16(0))
                sealed += part.copyOfRange(2, part.size)
                radio.listener.onSent(peer, true)
                if (sealed.size >= 24 && sealed.size == 24 + sealed.u16(6) + 16) break
                part = radio.part(peer)
            }
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, 0, 16, "AES"), IvParameterSpec(sealed, 8, 16))
            return sealed[3].toInt() to cipher.doFinal(sealed, 24, sealed.size - 40)
        }

        private fun mac(bytes: ByteArray) = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, 16, 16, "HmacSHA256"))
            doFinal(bytes)
        }
    }
}
