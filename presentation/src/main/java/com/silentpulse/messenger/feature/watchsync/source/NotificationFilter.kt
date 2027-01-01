package com.silentpulse.messenger.feature.watchsync.source

import android.service.notification.StatusBarNotification

/** What the notification listener reports. */
sealed interface NotificationEvent {
    /** Everything may have changed. */
    object Refreshed : NotificationEvent
    /** Posted for the first time or again. [content] tells only whether what it says is the same as before. */
    class Posted(
        val key: String, val packageName: String, val isSendable: Boolean, val content: Int
    ) : NotificationEvent
    class Removed(val key: String, val packageName: String) : NotificationEvent

    companion object {
        fun posted(sbn: StatusBarNotification): NotificationEvent {
            val (title, text) = sbn.visibleText()
            val isSendable = (sbn.notification?.flags ?: 0) and NotificationSelection.NEVER == 0
            return Posted(sbn.key, sbn.packageName, isSendable, 31 * title.hashCode() + text.hashCode())
        }
    }
}

/**
 * Decides which notification events are worth a look at all notifications. Those a watch never shows, such as
 * the progress of a download, and those posted again unchanged are not. An app that keeps changing its
 * notifications soon has to wait, without holding up the other apps.
 */
internal class NotificationFilter(private val elapsed: () -> Long) {

    private companion object {
        const val QUICK_CHANGES = 10
        const val QUICK_CHANGE_EVERY_MS = 180_000L
        /** Changes this close together go to the watch as one. */
        const val TOGETHER_MS = 4_000L
    }

    private class Budget(var left: Int, var since: Long, var spentAt: Long? = null)

    /** The content of each notification a watch may show, null for the others. */
    private val known = HashMap<String, Int?>()
    private val budgets = HashMap<String, Budget>()

    /** Null when a watch would show the same as before. */
    @Synchronized
    fun pace(
        event: NotificationEvent, isWanted: (NotificationEvent.Posted) -> Boolean
    ): PhoneChanges.Pace? = when (event) {
        NotificationEvent.Refreshed -> {
            known.clear()
            PhoneChanges.Pace.SOON
        }
        is NotificationEvent.Posted -> {
            val content = event.content.takeIf { isWanted(event) }
            val isSame = event.key in known && known[event.key] == content
            known[event.key] = content
            // The first time it may replace something the watch still shows, which is not urgent
            if (isSame) null else if (content == null) PhoneChanges.Pace.LATER else spend(event.packageName)
        }
        is NotificationEvent.Removed -> {
            val wasShown = event.key !in known || known[event.key] != null
            known -= event.key
            if (wasShown) spend(event.packageName) else null
        }
    }

    private fun spend(app: String): PhoneChanges.Pace {
        val now = elapsed()
        val budget = budgets.getOrPut(app) { Budget(QUICK_CHANGES, now) }
        if (budget.spentAt?.let { now - it < TOGETHER_MS } == true) return PhoneChanges.Pace.SOON
        val earned = (now - budget.since) / QUICK_CHANGE_EVERY_MS
        if (earned > 0) {
            budget.left = minOf(budget.left + earned, QUICK_CHANGES.toLong()).toInt()
            budget.since += earned * QUICK_CHANGE_EVERY_MS
        }
        if (budget.left == 0) return PhoneChanges.Pace.LATER
        budget.left--
        budget.spentAt = now
        return PhoneChanges.Pace.SOON
    }
}
