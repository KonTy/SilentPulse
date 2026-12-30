package com.silentpulse.messenger.feature.assistant

import com.silentpulse.messenger.feature.assistant.WakeWordMatcher.HeardWord
import com.silentpulse.messenger.feature.drivemode.OwnSpeech
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StopPhrasesTest {
    private fun heard(vararg words: String, confidence: Double = 1.0) = words.map { HeardWord(it, confidence) }

    @Test
    fun `stops for the user but not for the app's own voice`() {
        assertTrue(StopPhrases.isIn(heard("[unk]", "stop", "reading")) { false })
        assertFalse(StopPhrases.isIn(heard("stop", "reading")) { it == "stop" })
        assertFalse(StopPhrases.isIn(heard("stop", confidence = 0.6)) { false })
        assertFalse(StopPhrases.isIn(heard("top", "reading")) { false })
    }

    @Test
    fun `knows when the app said a word itself`() {
        OwnSpeech.begin("The bus stops here, then it goes on.")
        assertTrue("without timing, the whole text counts", OwnSpeech.saidRecently("stop", now = 0))
        OwnSpeech.word("The", now = 100)
        assertFalse(OwnSpeech.saidRecently("stop", now = 200))
        OwnSpeech.word("stops", now = 1_000)
        assertTrue(OwnSpeech.saidRecently("stop", now = 3_000))
        assertFalse(OwnSpeech.saidRecently("stop", now = 9_000))
    }
}
