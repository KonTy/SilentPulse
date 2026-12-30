package com.silentpulse.messenger.feature.assistant

/**
 * Follows an answer while a web page is still writing it, and hands out every sentence once, as soon as it is finished.
 *
 * @param marksEnd whether this page says when its answer is complete. Otherwise it is once nothing changes any more.
 */
class AnswerCollector(private val marksEnd: Boolean, private val startedAt: Long) {
    enum class End {
        COMPLETE,
        /** The page stopped writing without finishing. */
        PARTIAL,
        /** There was no answer at all. */
        NONE
    }

    class Update(val texts: List<String>, val end: End?)

    private var blocks = emptyList<String>()
    private var changedAt = startedAt
    /** How many sentences of each block were handed out. */
    private val handedOut = mutableListOf<Int>()
    private val longSentences = mutableListOf<Set<String>>()

    fun add(snapshot: AnswerSnapshot?, now: Long): Update {
        val current = snapshot?.takeUnless { it.stale }
        if (current != null && current.blocks != blocks) {
            blocks = current.blocks
            changedAt = now
        }
        val unchanged = now - changedAt
        val end = when {
            blocks.isEmpty() -> End.NONE.takeIf {
                now - startedAt > NO_ANSWER_MS || (current?.complete == true && unchanged > EMPTY_ANSWER_MS)
            }
            current?.complete == true -> End.COMPLETE
            !marksEnd && unchanged > SETTLED_MS -> End.COMPLETE
            unchanged > STALLED_MS || now - startedAt > LONGEST_MS -> End.PARTIAL
            else -> null
        }
        return Update(finishedTexts(all = end != null), end)
    }

    private fun finishedTexts(all: Boolean): List<String> = blocks.mapIndexedNotNull { index, block ->
        if (index == handedOut.size) handedOut += 0
        val sentences = AnswerText.sentences(block)
        val finished = if (all || index < blocks.lastIndex) sentences else {
            // More words may still be added to the last sentence, and unfinished formatting still turns into words
            sentences.dropLast(1).takeWhile { sentence -> UNFINISHED_FORMATTING.none { it in sentence } }
        }
        val fresh = finished.drop(handedOut[index]).filterNot(::isRepeated)
        handedOut[index] = maxOf(handedOut[index], finished.size)
        AnswerText.toSpeech(fresh.joinToString(" ")).takeIf { text -> text.any(Char::isLetterOrDigit) }
    }

    /** Pages sometimes write the same answer twice, with small differences. */
    private fun isRepeated(sentence: String): Boolean {
        val words = sentence.lowercase().split(notInWords).filterTo(mutableSetOf()) { it.isNotEmpty() }
        if (words.size < LONG_SENTENCE_WORDS) return false
        val repeated = longSentences.any { words.intersect(it).size >= SAME_WORDS * minOf(words.size, it.size) }
        longSentences += words
        return repeated
    }

    private companion object {
        /** Brave was seen to think for half a minute before writing a long answer. */
        const val NO_ANSWER_MS = 90_000L
        const val EMPTY_ANSWER_MS = 5_000L
        const val SETTLED_MS = 2_500L
        /** Pages were seen to pause for about a second. Slow connections need far more. */
        const val STALLED_MS = 30_000L
        const val LONGEST_MS = 300_000L
        const val LONG_SENTENCE_WORDS = 12
        const val SAME_WORDS = 0.8
        val notInWords = Regex("[^\\p{L}\\p{N}]+")
        val UNFINISHED_FORMATTING = listOf("**", "`", "$$", "](")
    }
}
