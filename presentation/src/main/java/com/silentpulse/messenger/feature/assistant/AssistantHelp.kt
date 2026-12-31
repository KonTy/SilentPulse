package com.silentpulse.messenger.feature.assistant

/** What the assistant says when the user asks what is possible. */
object AssistantHelp {
    // "What can I do in Seattle" is a question for the web
    private val whatCanIDo = Regex("\\bwhat (?:else )?(?:can|could) (?:you|i|we) (?:do|say|ask)(?: here| now| with (?:this|you))?[?.! ]*$")

    fun isRequest(command: String): Boolean {
        val lower = command.lowercase()
        return whatCanIDo.containsMatchIn(lower) || "available commands" in lower ||
            ("help" in lower && !WebQuestion.looksLikeQuestion(command))
    }

    fun text(appNames: List<String>): String {
        val apps = if (appNames.isEmpty()) "" else
            " I can also talk to ${appNames.joinToString(", ")}. Say the app name in your command."
        return "Here is what I can do. " + topics.joinToString(" ") + apps
    }

    private val topics = listOf(
        "General questions: ask any what, who, where, when, or how question. Your next question can refer to the answer.",
        "To change the subject, say new conversation.",
        "To delete everything the web searches stored on this phone, say delete everything.",
        "To stop a long answer, press Stop reading in the notification.",
        "Navigation: say navigate to, or directions to, followed by a destination. Say stop navigation to end.",
        "Weather: say weather in a city, or what is the weather.",
        "Drive time: say how long to, followed by a destination.",
        "Music: say play music followed by a song or artist. Say resume to continue paused media.",
        "Audiobooks: say listen to book or open voice.",
        "Notifications and Email: say read my notifications, or read my email. Then say skip, reply, repeat, dismiss, or stop.",
        "Messaging: say read my SMS or read my texts to hear unread messages. Say send text to a contact name, or text a contact name, to compose and send a message. Say reply when reading a notification to reply with voice confirmation.",
        "Stock prices: say stock price followed by Microsoft, Apple, crude oil, gold, bitcoin, or a ticker.",
        "Apps: say open or close followed by an app name."
    )
}
