package com.silentpulse.messenger.feature.assistant

import com.silentpulse.messenger.feature.assistant.WebAiSearchScraper.Source

/** Recognizes commands that are questions for the web. */
object WebQuestion {
    sealed class Request {
        data class Ask(val source: Source, val question: String) : Request()
        data class Clear(val sources: List<Source>) : Request()
        object NewConversation : Request()
    }

    /** Speech recognition often hears "being" for "bing". */
    private val sources = mapOf("brave" to Source.LEO, "bing" to Source.BING, "being" to Source.BING)

    private val clear = Regex(
        "(?:please )?(?:(?:clear|delete|reset|erase)(?: (?:the|my|your|all|everything|session|history|cookies|chat|data|conversation))*" +
            "|(?:start )?(?:a )?(?:new|fresh) (?:session|chat|conversation)|start fresh|fresh)"
    )

    private val newConversation =
        Regex("(?:please )?(?:(?:start |begin )?(?:a )?(?:new|fresh) (?:conversation|chat|topic)|start over)")

    private val clearHistory = Regex(
        "(?:please )?(?:clear|delete|erase) (?:everything|(?:all )?(?:(?:my|the) )?(?:(?:web|search|chat|conversation) )?(?:history|cookies|conversations?))"
    )

    private val openings = Regex(
        "(?:please )?(?:(?:what|who|where|when|how)(?:'s|’s|'re|’re|'d|’d|s)?|whose|why|which|is|are|was|were|do|does|did|can|could|should|" +
            "would|will|has|have|tell me|give me|explain|describe|define|compare|summarize|translate|calculate|" +
            "recommend|suggest|list|name|write|teach me|i want to know|i wonder)\\b.*"
    )

    /**
     * @return what to do with a command that is about the web conversation or names the page to ask, such as
     * "new conversation" or "brave why do cats purr"
     */
    fun addressed(command: String): Request? {
        val words = command.trim()
        val lower = words.lowercase().trimEnd('.')
        if (newConversation.matches(lower)) return Request.NewConversation
        if (clearHistory.matches(lower)) return Request.Clear(Source.values().toList())
        val source = sources[words.substringBefore(' ').trimEnd(',').lowercase()] ?: return null
        val question = words.substringAfter(' ', "").trim()
        return when {
            question.isEmpty() -> null
            clear.matches(question.lowercase().trimEnd('.')) -> Request.Clear(listOf(source))
            else -> Request.Ask(source, question)
        }
    }

    fun looksLikeQuestion(command: String): Boolean =
        '?' in command || openings.matches(command.trim().lowercase())
}
