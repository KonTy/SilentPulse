package com.silentpulse.messenger.feature.assistant

/** Reads the LaTeX source of simple formulas aloud, such as "x squared plus 2 over 3". */
internal object FormulaText {
    private val token = Regex("\\\\[a-zA-Z]+|\\\\.|\\p{N}+(?:[.,]\\p{N}+)*|\\S")
    /** "5(3)" means 5 times 3, but "f(x)" is no product. */
    private val multipliedBracket = Regex("(?<=[\\p{N})])\\s*\\(")
    private val words = mapOf(
        "+" to "plus", "-" to "minus", "−" to "minus", "=" to "equals", "<" to "is less than", ">" to "is greater than",
        "/" to "over", "*" to "times", "\\pm" to "plus or minus", "\\times" to "times", "\\cdot" to "times",
        "\\div" to "divided by", "\\le" to "is at most", "\\leq" to "is at most", "\\ge" to "is at least",
        "\\geq" to "is at least", "\\ne" to "is not", "\\neq" to "is not", "\\approx" to "is about", "\\to" to "to",
        "\\rightarrow" to "gives", "\\infty" to "infinity", "\\sum" to "the sum of", "\\int" to "the integral of",
        "\\%" to "percent", "\\circ" to "degrees", "\\ldots" to "and so on", "\\dots" to "and so on"
    )
    private val greek = ("alpha beta gamma delta epsilon theta lambda mu nu pi rho sigma tau phi chi psi omega").split(' ')

    fun toSpeech(source: String): String =
        Reader(token.findAll(source.replace(multipliedBracket, "\\\\times(")).map { it.value }.toList()).read().joinToString(" ")

    private class Reader(private val tokens: List<String>) {
        private var next = 0

        /** Reads up to the end, or to the bracket that closes the current group. */
        fun read(): List<String> {
            val result = mutableListOf<String>()
            while (next < tokens.size && tokens[next] != "}") result += item()
            next++
            return result
        }

        private fun item(): List<String> = when (val token = tokens.getOrNull(next++) ?: return emptyList()) {
            "{" -> read()
            "\\frac", "\\dfrac", "\\tfrac" -> argument() + "over" + argument()
            "\\sqrt" -> listOf("the square root of") + argument()
            "^" -> argument().let { power ->
                when (power) {
                    listOf("2") -> listOf("squared")
                    listOf("3") -> listOf("cubed")
                    listOf("degrees") -> power
                    else -> listOf("to the power of") + power
                }
            }
            "_" -> argument()
            else -> listOfNotNull(words[token] ?: token.takeIf { it.any(Char::isLetterOrDigit) }?.let(::name))
        }

        private fun argument(): List<String> = item()

        /** Formatting commands such as \\mathbf have no words of their own. */
        private fun name(token: String): String? =
            if (!token.startsWith("\\")) token else token.drop(1).lowercase().takeIf { it in greek || it in FUNCTIONS }
    }

    private val FUNCTIONS = setOf("sin", "cos", "tan", "log", "ln", "lim", "max", "min")
}
