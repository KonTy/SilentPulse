package com.silentpulse.messenger.feature.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnswerTextTest {
    @Test
    fun `removes what sounds wrong when read aloud`() {
        assertEquals("Costs about $30, see here.", AnswerText.toSpeech("**Costs** ~$30, see https://a.b/c?d=e here ."))
        assertEquals("Pure water boils at 100 °C", AnswerText.toSpeech("• Pure water  boils at 100 °C ✓"))
    }

    @Test
    fun `reads formulas as words`() {
        fun formula(source: String) = AnswerText.toSpeech("\uE000$source\uE001")
        assertEquals("x equals minus b plus or minus the square root of b squared minus 4 a c over 2 a",
            formula("x = \\frac{-b \\pm \\sqrt{b^2 - 4ac}}{2a}"))
        assertEquals("3 squared minus 5 times 3", formula("(3)^2 - 5(3)"))
        assertEquals("E equals m c squared", formula("E = mc^2"))
        assertEquals("x equals 3", formula("x = \\mathbf{3}"))
        assertEquals("", formula("\\left\\{"))
    }

    @Test
    fun `splits long texts without losing words`() {
        val text = (1..200).joinToString(" ") { "Sentence number $it is here." }
        val parts = AnswerText.split(text, 1_000)
        assertEquals(text, parts.joinToString(" "))
        assertTrue(parts.all { it.length <= 1_000 && it.endsWith(".") })
        assertEquals(listOf("aaaa", "aaaa", "aa"), AnswerText.split("a".repeat(10), 4))
        assertEquals(listOf("short"), AnswerText.split("short", 1_000))
    }
}
