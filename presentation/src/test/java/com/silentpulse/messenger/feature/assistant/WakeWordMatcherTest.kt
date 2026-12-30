package com.silentpulse.messenger.feature.assistant

import com.silentpulse.messenger.feature.assistant.WakeWordMatcher.HeardWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordMatcherTest {
    private fun heard(vararg words: Pair<String, Double>) = words.map { HeardWord(it.first, it.second) }

    @Test
    fun `hears the wake word anywhere in what was said`() {
        assertTrue(WakeWordMatcher.matches(heard("bubblegum" to 1.0), "bubblegum"))
        assertTrue(WakeWordMatcher.matches(heard("bubblegum" to 0.95, "the" to 0.3, "[unk]" to 1.0), "Bubblegum "))
        assertTrue(WakeWordMatcher.matches(heard("[unk]" to 1.0, "bubblegum" to 0.9), "bubblegum"))
    }

    @Test
    fun `ignores uncertain, unknown and other words`() {
        assertFalse(WakeWordMatcher.matches(heard("bubblegum" to 0.6), "bubblegum"))
        assertFalse(WakeWordMatcher.matches(heard("[unk]" to 1.0, "bubble" to 1.0), "bubblegum"))
        assertFalse(WakeWordMatcher.matches(emptyList(), "bubblegum"))
    }

    @Test
    fun `phrases need every word in order`() {
        assertTrue(WakeWordMatcher.matches(heard("the" to 1.0, "hey" to 1.0, "computer" to 1.0), "hey computer"))
        assertFalse(WakeWordMatcher.matches(heard("computer" to 1.0, "hey" to 1.0), "hey computer"))
        assertFalse(WakeWordMatcher.matches(heard("hey" to 1.0, "computer" to 0.4), "hey computer"))
    }

    @Test
    fun `vocabulary has decoys and never lists the wake word twice`() {
        val words = WakeWordMatcher.vocabulary("Banana")
        assertEquals("banana", words.first())
        assertEquals(1, words.count { it == "banana" })
        assertTrue("[unk]" in words && words.size > 20)
    }

    @Test
    fun `rejects unusable wake words`() {
        assertTrue(WakeWordMatcher.isUsable("hey computer"))
        for (bad in listOf("", "ok", "r2d2", "a\"b\"c")) assertFalse(bad, WakeWordMatcher.isUsable(bad))
    }
}
