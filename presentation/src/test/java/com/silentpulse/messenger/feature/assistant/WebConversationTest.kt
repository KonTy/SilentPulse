package com.silentpulse.messenger.feature.assistant

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebConversationTest {
    private var now = 0L
    private val conversation = WebConversation { now }

    @Test
    fun `stays open while an answer is read, and for a while after`() {
        assertFalse(conversation.isOpen)
        conversation.answering()
        now += 3 * WebConversation.LONGEST_SILENCE_MS
        assertTrue(conversation.isOpen)
        conversation.waiting()
        now += WebConversation.LONGEST_SILENCE_MS - 1
        assertTrue(conversation.isOpen)
        conversation.waiting()
        now += 1
        assertFalse("other commands do not prolong it", conversation.isOpen)
    }

    @Test
    fun `can be ended at any time`() {
        conversation.answering()
        conversation.end()
        conversation.waiting()
        assertFalse(conversation.isOpen)
    }
}
