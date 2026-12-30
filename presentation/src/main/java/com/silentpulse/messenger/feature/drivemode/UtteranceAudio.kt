package com.silentpulse.messenger.feature.drivemode

/** Collects samples without boxing them. Once [capacity] is reached, the oldest are dropped. */
class UtteranceAudio(private val capacity: Int) {
    private var samples = ShortArray(minOf(capacity, INITIAL_SIZE))
    private var start = 0
    var size = 0
        private set

    fun append(source: ShortArray, count: Int) {
        grow(size + count)
        for (index in maxOf(0, count - capacity) until count) {
            samples[(start + size) % samples.size] = source[index]
            if (size < capacity) size++ else start = (start + 1) % samples.size
        }
    }

    fun clear() {
        start = 0
        size = 0
    }

    fun toArray(from: Int = 0): ShortArray = ShortArray(size - from) { samples[(start + from + it) % samples.size] }

    private fun grow(needed: Int) {
        if (needed <= samples.size || samples.size == capacity) return
        // Not full yet, so nothing has wrapped around
        samples = samples.copyOf(minOf(capacity, maxOf(needed, samples.size * 2)))
    }

    private companion object {
        const val INITIAL_SIZE = 16_000
    }
}
