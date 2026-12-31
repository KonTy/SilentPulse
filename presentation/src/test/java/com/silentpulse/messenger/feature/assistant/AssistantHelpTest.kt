package com.silentpulse.messenger.feature.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantHelpTest {
    @Test
    fun `recognizes a request for help`() {
        listOf("what can I do", "what can i do?", "What can you do", "so what can I say", "help", "help me")
            .forEach { assertTrue(it, AssistantHelp.isRequest(it)) }
        listOf("what can i do in seattle", "how do vitamins help", "what can you do about rust")
            .forEach { assertFalse(it, AssistantHelp.isRequest(it)) }
    }

    @Test
    fun `every command it names for web conversations works`() {
        val text = AssistantHelp.text(emptyList())
        listOf("new conversation" to WebQuestion.Request.NewConversation,
            "delete everything" to WebQuestion.Request.Clear(WebAiSearchScraper.Source.values().toList())
        ).forEach { (command, request) ->
            assertTrue(text.contains("say $command."))
            assertEquals(request, WebQuestion.addressed(command))
        }
        assertTrue(AssistantHelp.text(listOf("Grafium")).endsWith("I can also talk to Grafium. Say the app name in your command."))
    }
}
