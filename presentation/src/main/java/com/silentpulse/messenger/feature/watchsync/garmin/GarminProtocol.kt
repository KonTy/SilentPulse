package com.silentpulse.messenger.feature.watchsync.garmin

import java.io.ByteArrayOutputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal class GarminProtocolException(message: String) : Exception(message)

/** A verified message from the watch app. */
internal class GarminMessage(val session: Int, private val records: ByteArray) {
    /** A watch app that holds nothing yet, or was told to start over. */
    val holdsNothing: Boolean get() = has(HOLDS_NOTHING)

    private fun has(type: Int): Boolean {
        var at = 0
        while (at + 2 <= records.size) {
            val end = at + 2 + (records[at + 1].toInt() and 0xFF)
            if (end > records.size) return false
            if (records[at].toInt() == type) return true
            at = end
        }
        return false
    }

    private companion object {
        const val HOLDS_NOTHING = 9
    }
}

internal fun ByteArray.u16(at: Int) = (this[at].toInt() and 0xFF) or ((this[at + 1].toInt() and 0xFF) shl 8)

internal fun littleEndian(value: Long, bytes: Int) = ByteArray(bytes) { (value shr (8 * it)).toByte() }

/**
 * The phone side of the Garmin companion's protocol, as in MicroCore.
 * Joins the 20-byte writes, then checks and decrypts the whole message.
 */
internal class GarminProtocol(private val key: ByteArray) {

    companion object {
        const val KEY_SIZE = 32
        private const val HEADER = 24
        private const val MAC = 16
        private const val BLOCK = 16

        /** Sequence numbers no message reaches, used for the other requests. */
        const val FETCH = 0xFFFE
        const val DELIVERED = 0xFFFF

        fun parseKey(text: String): ByteArray? {
            val hex = text.filterNot { it.isWhitespace() }
            if (hex.length != KEY_SIZE * 2 || hex.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) {
                return null
            }
            return ByteArray(KEY_SIZE) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }

        /** What [contentSize] bytes grow to once sealed. */
        fun sealedSize(contentSize: Int) = HEADER + (contentSize / BLOCK + 1) * BLOCK + MAC
    }

    init {
        require(key.size == KEY_SIZE)
    }

    private val data = ByteArrayOutputStream()
    private var expected = 0

    /** Returns the message once its last frame has arrived, null before that. */
    fun add(frame: ByteArray): GarminMessage? {
        if (frame.size < 3) throw GarminProtocolException("frame too short")
        val sequence = frame.u16(0)
        if (sequence == 0) {
            data.reset()
            expected = 0
        }
        if (sequence != expected) throw GarminProtocolException("expected frame $expected, got $sequence")
        expected++
        data.write(frame, 2, frame.size - 2)
        if (data.size() < HEADER) return null
        val all = data.toByteArray()
        val total = HEADER + all.u16(6) + MAC
        if (all.size > total) throw GarminProtocolException("message longer than announced")
        return if (all.size == total) open(all) else null
    }

    private fun open(all: ByteArray): GarminMessage {
        val end = all.size - MAC
        if (!MessageDigest.isEqual(hmac(all.copyOf(end)).copyOf(MAC), all.copyOfRange(end, all.size))) {
            throw GarminProtocolException("wrong key or damaged message")
        }
        if (all[0] != 'M'.code.toByte() || all[1] != 'C'.code.toByte() || all[2] != 1.toByte()) {
            throw GarminProtocolException("unknown message format")
        }
        val records = try {
            cipher(Cipher.DECRYPT_MODE, all.copyOfRange(8, HEADER)).doFinal(all, HEADER, end - HEADER)
        } catch (_: GeneralSecurityException) {
            throw GarminProtocolException("bad padding")
        }
        return GarminMessage(all.u16(4), records)
    }

    /**
     * Tells the watch that [session] arrived, the phone's time in seconds,
     * which its schedule follows, and the [item] to fetch next.
     */
    fun reply(session: Int, item: GarminItem?, timeMs: Long): ByteArray {
        val body = littleEndian(session.toLong(), 2) + 0 + littleEndian(timeMs / 1000, 4) +
            (item?.hash ?: ByteArray(0))
        return body + hmac("RP".toByteArray() + body).copyOf(8)
    }

    /**
     * [item] as the watch fetches it. The initialisation vector comes from the
     * content, so an interrupted transfer can go on in a later sync.
     */
    fun seal(item: GarminItem): ByteArray {
        val head = byteArrayOf('M'.code.toByte(), 'C'.code.toByte(), 2, item.kind.toByte()) + littleEndian(GARMIN_ITEM_ID, 2)
        val iv = hmac("IV".toByteArray() + head + item.content).copyOf(BLOCK)
        val body = cipher(Cipher.ENCRYPT_MODE, iv).doFinal(item.content)
        val signed = head + littleEndian(body.size.toLong(), 2) + iv + body
        return signed + hmac(signed).copyOf(MAC)
    }

    /** The hash of the item the watch confirms in [frame], null if not genuine. */
    fun delivered(session: Int, frame: ByteArray): ByteArray? {
        if (frame.size != 14) return null
        val hash = frame.copyOfRange(2, 6)
        val mac = hmac("AK".toByteArray() + littleEndian(session.toLong(), 2) + hash).copyOf(8)
        return if (MessageDigest.isEqual(mac, frame.copyOfRange(6, 14))) hash else null
    }

    private fun cipher(mode: Int, iv: ByteArray) = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
        init(mode, SecretKeySpec(key, 0, 16, "AES"), IvParameterSpec(iv))
    }

    private fun hmac(bytes: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, 16, 16, "HmacSHA256"))
        doFinal(bytes)
    }
}

/** SilentPulse sends one item of each kind, always with this id. */
internal const val GARMIN_ITEM_ID = 0L
