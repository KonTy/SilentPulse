package com.silentpulse.messenger.feature.watchsync.source

/** At most [max] UTF-16 units, without leaving half an emoji behind. */
internal fun String.limit(max: Int): String = when {
    length <= max -> this
    this[max - 1].isHighSurrogate() -> substring(0, max - 1)
    else -> substring(0, max)
}

/** At most [max] bytes of UTF-8, cut between characters. */
internal fun String.limitUtf8(max: Int): ByteArray {
    val bytes = toByteArray()
    if (bytes.size <= max) return bytes
    var end = max
    while (end > 0 && bytes[end].toInt() and 0xC0 == 0x80) end--
    return bytes.copyOf(end)
}
