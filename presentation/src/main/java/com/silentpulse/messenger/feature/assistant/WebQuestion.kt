package com.silentpulse.messenger.feature.assistant

import com.silentpulse.messenger.feature.assistant.WebAiSearchScraper.Source

/** Recognizes commands that are questions for the web. */
object WebQuestion {
    sealed class Request {
        data class Ask(val source: Source, val question: String) : Request()
        data class Clear(val source: Source) : Request()
    }

    /** Speech recognition often hears "being" for "bing". */
    private val sources = mapOf("brave" to Source.LEO, "bing" to Source.BING, "being" to Source.BING)

    private val clear = Regex(
        "(?:please )?(?:(?:clear|delete|reset|erase)(?: (?:the|my|your|all|session|history|cookies|chat|data|conversation))*" +
            "|(?:start )?(?:a )?(?:new|fresh) (?:session|chat|conversation)|start fresh|fresh)"
    )

    private val openings = Regex(
        "(?:please )?(?:(?:what|who|where|when|how)(?:'s|’s|'re|’re|'d|’d|s)?|whose|why|which|is|are|was|were|do|does|did|can|could|should|" +
            "would|will|has|have|tell me|give me|explain|describe|define|compare|summarize|translate|calculate|" +
            "recommend|suggest|list|name|write|teach me|i want to know|i wonder)\\b.*"
    )

    /** @return what to do with a command that names the web page to ask, such as "brave why do cats purr" */
    fun addressed(command: String): Request? {
        val words = command.trim()
        val source = sources[words.substringBefore(' ').trimEnd(',').lowercase()] ?: return null
        val question = words.substringAfter(' ', "").trim()
        return when {
            question.isEmpty() -> null
            clear.matches(question.lowercase().trimEnd('.')) -> Request.Clear(source)
            else -> Request.Ask(source, question)
        }
    }

    fun looksLikeQuestion(command: String): Boolean =
        '?' in command || openings.matches(command.trim().lowercase())
}
