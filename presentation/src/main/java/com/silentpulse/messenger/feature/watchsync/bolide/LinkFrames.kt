package com.silentpulse.messenger.feature.watchsync.bolide

import java.io.ByteArrayOutputStream

/** Cuts messages into Bluetooth writes and joins them again. The first byte of each says where it belongs. */
internal object LinkFrames {
    const val MAX_MESSAGE = 65_536

    private const val SINGLE: Byte = 0
    private const val START: Byte = 1
    private const val CONTINUE: Byte = 2
    private const val END: Byte = 3

    fun split(message: ByteArray, frameSize: Int): List<ByteArray> {
        require(frameSize > 1)
        require(message.size <= MAX_MESSAGE) { "message of ${message.size} bytes" }
        val part = frameSize - 1
        if (message.size <= part) return listOf(byteArrayOf(SINGLE) + message)
        return (message.indices step part).map { from ->
            val to = minOf(from + part, message.size)
            val place = if (from == 0) START else if (to == message.size) END else CONTINUE
            byteArrayOf(place) + message.copyOfRange(from, to)
        }
    }

    class Joiner {
        private val data = ByteArrayOutputStream()
        private var started = false

        /** The message once [frame] completes it. Frames that do not belong to a started message are dropped. */
        fun add(frame: ByteArray): ByteArray? {
            val place = frame.firstOrNull() ?: return null
            if (place == SINGLE || place == START) {
                data.reset()
                started = true
            }
            if (!started || place !in SINGLE..END) return null
            data.write(frame, 1, frame.size - 1)
            if (data.size() > MAX_MESSAGE) {
                data.reset()
                started = false
                return null
            }
            if (place != SINGLE && place != END) return null
            started = false
            return data.toByteArray()
        }
    }
}
