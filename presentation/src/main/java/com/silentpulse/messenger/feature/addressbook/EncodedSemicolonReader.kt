package com.silentpulse.messenger.feature.addressbook

import java.io.Reader

/**
 * Keeps encoded semicolons in old vCard 2.1 names, addresses and companies apart from the ones that separate fields.
 *
 * In "N;ENCODING=QUOTED-PRINTABLE:Smith=3BJones;Ann" the family name is "Smith;Jones", but the parser decodes the
 * text before splitting it. Such semicolons are therefore escaped here. Everything else passes through unchanged.
 */
internal class EncodedSemicolonReader(source: Reader) : Reader() {
    private val source = source.buffered()
    private val output = StringBuilder()
    private var position = 0
    private var lineStart = true

    override fun read(buffer: CharArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (position == output.length) {
            output.setLength(0)
            position = 0
            if (!fill()) return -1
        }
        val count = minOf(length, output.length - position)
        output.toString().toCharArray(buffer, offset, position, position + count)
        position += count
        return count
    }

    override fun close() = source.close()

    private fun fill(): Boolean {
        if (lineStart) {
            readUntil(MAX_HEADER) { it == ':' || it == '\n' }
            if (STRUCTURED.matches(output)) {
                val value = output.length
                // A line ending in "=" continues on the next one
                readUntil(MAX_VALUE) { it == '\n' && !output.trimEnd('\r', '\n').endsWith('=') }
                escape(value)
            }
        } else readUntil(BLOCK) { it == '\n' }
        lineStart = output.endsWith('\n')
        return output.isNotEmpty()
    }

    private fun readUntil(limit: Int, end: (Char) -> Boolean) {
        repeat(limit) {
            val next = source.read()
            if (next < 0) return
            output.append(next.toChar())
            if (end(next.toChar())) return
        }
    }

    private fun escape(from: Int) {
        val text = output.substring(from)
        // Some programs encode the separators as well, and then nothing tells them apart
        if (';' !in text) return
        output.setLength(from)
        output.append(text.replace(ENCODED, "\\\\;"))
    }

    private companion object {
        const val MAX_HEADER = 200
        const val MAX_VALUE = 20_000
        const val BLOCK = 8192
        val STRUCTURED = Regex("(?:[\\w-]+\\.)?(?:N|ADR|ORG);[^:]*QUOTED-PRINTABLE[^:]*:", RegexOption.IGNORE_CASE)
        val ENCODED = Regex("(?:=5C)?=3B", RegexOption.IGNORE_CASE)
    }
}
