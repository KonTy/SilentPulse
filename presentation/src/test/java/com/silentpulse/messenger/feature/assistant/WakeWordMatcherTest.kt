package com.silentpulse.messenger.feature.assistant

import com.silentpulse.messenger.feature.assistant.WakeWordMatcher.HeardWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordMatcherTest {
    private fun heard(vararg words: Pair<String, Double>) = words.map { HeardWord(it.first, it.second) }

    @Test
    fun `hears the wake word anywhere in what was said`() {
        assertNotNull(WakeWordMatcher.find(heard("bubblegum" to 1.0), "bubblegum"))
        assertNotNull(WakeWordMatcher.find(heard("bubblegum" to 0.95, "the" to 0.3, "[unk]" to 1.0), "Bubblegum "))
        assertNotNull(WakeWordMatcher.find(heard("[unk]" to 1.0, "bubblegum" to 0.9), "bubblegum"))
    }

    @Test
    fun `ignores uncertain, unknown and other words`() {
        assertNull(WakeWordMatcher.find(heard("bubblegum" to 0.6), "bubblegum"))
        assertNull(WakeWordMatcher.find(heard("[unk]" to 1.0, "bubble" to 1.0), "bubblegum"))
        assertNull(WakeWordMatcher.find(emptyList(), "bubblegum"))
    }

    @Test
    fun `phrases need every word in order`() {
        assertNotNull(WakeWordMatcher.find(heard("the" to 1.0, "hey" to 1.0, "computer" to 1.0), "hey computer"))
        assertNull(WakeWordMatcher.find(heard("computer" to 1.0, "hey" to 1.0), "hey computer"))
        assertNull(WakeWordMatcher.find(heard("hey" to 1.0, "computer" to 0.4), "hey computer"))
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

    @Test
    fun `tells whether anything followed the wake word`() {
        assertEquals(2, WakeWordMatcher.find(heard("okay" to 1.0, "bubblegum" to 1.0), "bubblegum"))
        assertEquals(1, WakeWordMatcher.find(heard("bubblegum" to 1.0, "[unk]" to 1.0), "bubblegum"))
    }

    @Test
    fun `finds the command in an ordinary transcription`() {
        for (said in listOf("bubblegum what's the weather", "okay so bubble gum what's the weather", "bubble bubblegum what's the weather")) {
            assertEquals(said, "what's the weather", WakeWordMatcher.commandAfter(said, "Bubblegum"))
        }
        assertEquals("call mum", WakeWordMatcher.commandAfter("hey computer call mum", "hey computer"))
    }

    @Test
    fun `never acts on speech that only resembled the wake word`() {
        for (said in listOf("", "bubblegum", "bubble them what's the weather", "bubble", "the weather tomorrow")) {
            assertNull(said, WakeWordMatcher.commandAfter(said, "bubblegum"))
        }
    }
}
