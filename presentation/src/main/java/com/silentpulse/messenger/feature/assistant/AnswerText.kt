package com.silentpulse.messenger.feature.assistant

/** Turns text from web pages into text that sounds right when read aloud. */
object AnswerText {
    private val sentenceEnd = Regex("(?<=[.!?…][\"”’)\\]]{0,2})\\s+(?=[\\p{Lu}\\p{N}\"“‘(\\[\uE000])")
    private val formula = Regex("\uE000([^\uE001]*)\uE001?")
    private val replacements = listOf(
        Regex("https?://\\S+") to " ",
        Regex("[*_`#]{2,}|[*`]") to "",
        Regex("[•◦‣⁃∙▪●✓✔✅❌]|[\\x{1F000}-\\x{1FAFF}\\x{2600}-\\x{26FF}\\x{FE0F}]") to "",
        Regex("[~≈]\\s*(?=[\\p{Sc}\\p{N}])") to "about ",
        Regex("\\s*[→⇒]\\s*") to ", ",
        Regex("(?<=\\p{N})\\s*×\\s*(?=\\p{N})") to " times ",
        Regex("≥\\s*") to "at least ",
        Regex("≤\\s*") to "at most ",
        Regex("\\s+") to " ",
        Regex(" (?=[.,;:!?])") to ""
    )

    fun sentences(block: String): List<String> = block.split(sentenceEnd)

    fun toSpeech(text: String): String {
        val spoken = formula.replace(text) { " " + FormulaText.toSpeech(it.groupValues[1]) + " " }
        return replacements.fold(spoken) { result, (pattern, replacement) -> result.replace(pattern, replacement) }.trim()
    }

    /** Splits [text] into parts of at most [limit] characters, between sentences or at least between words. */
    fun split(text: String, limit: Int): List<String> {
        val parts = mutableListOf<String>()
        var rest = text
        while (rest.length > limit) {
            val part = rest.take(limit)
            val end = (sentenceEnd.findAll(part).lastOrNull()?.range?.first ?: part.lastIndexOf(' ')).takeIf { it > 0 } ?: limit
            parts += rest.take(end)
            rest = rest.drop(end).trimStart()
        }
        return parts + rest
    }
}
