package com.silentpulse.messenger.feature.assistant

import com.silentpulse.messenger.feature.assistant.WebAiSearchScraper.Source
import com.silentpulse.messenger.feature.assistant.WebQuestion.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebQuestionTest {
    @Test
    fun `a named page gets the whole question`() {
        assertEquals(Request.Ask(Source.LEO, "Write a detailed history of Rome"),
            WebQuestion.addressed("Brave write a detailed history of Rome".replace("write", "Write")))
        assertEquals(Request.Ask(Source.BING, "open source licenses"), WebQuestion.addressed("being open source licenses"))
        assertNull(WebQuestion.addressed("brave"))
        assertNull(WebQuestion.addressed("why are people brave"))
    }

    @Test
    fun `only a plain request clears the session`() {
        assertEquals(Request.Clear(listOf(Source.LEO)), WebQuestion.addressed("brave clear"))
        assertEquals(Request.Clear(listOf(Source.LEO)), WebQuestion.addressed("brave new session"))
        assertEquals(Request.Clear(listOf(Source.BING)), WebQuestion.addressed("bing delete cookies"))
        assertEquals(Request.Ask(Source.LEO, "how do i delete my account"), WebQuestion.addressed("brave how do i delete my account"))
        assertEquals(Request.Ask(Source.LEO, "clear skies tonight"), WebQuestion.addressed("brave clear skies tonight"))
    }

    @Test
    fun `starts a new conversation or erases the old ones`() {
        listOf("new conversation", "Start a new conversation.", "start over", "new chat")
            .forEach { assertEquals(it, Request.NewConversation, WebQuestion.addressed(it)) }
        listOf("delete everything", "clear history", "clear my history", "delete all cookies", "clear the conversation")
            .forEach { assertEquals(it, Request.Clear(listOf(Source.LEO, Source.BING)), WebQuestion.addressed(it)) }
        listOf("history of rome", "clear notifications", "delete", "start over the counter app")
            .forEach { assertNull(it, WebQuestion.addressed(it)) }
    }

    @Test
    fun `recognizes questions`() {
        listOf("give me fifty facts about space", "what's an atom", "whats an atom", "explain gravity", "please compare a and b",
            "how tall is everest", "did rome fall").forEach { assertTrue(it, WebQuestion.looksLikeQuestion(it)) }
        listOf("open spotify", "island music", "call mom", "however").forEach { assertFalse(it, WebQuestion.looksLikeQuestion(it)) }
    }
}
