package com.silentpulse.messenger.feature.watchsync.source

import android.app.Notification
import android.content.Context
import android.os.Build
import android.service.notification.NotificationListenerService.Ranking
import android.service.notification.NotificationListenerService.RankingMap
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import com.silentpulse.messenger.feature.drivemode.SilentPulseNotificationListener
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import okio.ByteString.Companion.encodeUtf8
import javax.inject.Inject

/** Reads the notification shade through the app's notification listener. */
class NotificationSource @Inject constructor(private val context: Context) {

    private companion object {
        /** Android connects the listener shortly after it starts the process. */
        const val LISTENER_WAIT_MS = 3_000L
        const val LOWEST_AUDIBLE = Notification.PRIORITY_DEFAULT
    }

    val allowed: Boolean
        get() = context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)

    suspend fun read(excludedApps: Set<String>, hideText: Boolean, times: PostTimes): List<PhoneNotification>? {
        if (!allowed) return null
        val listener = withTimeoutOrNull(LISTENER_WAIT_MS) {
            SilentPulseNotificationListener.connected.filterNotNull().first()
        } ?: return null
        val (active, ranking) = try {
            listener.activeNotifications.orEmpty() to listener.currentRanking
        } catch (_: RuntimeException) { // Disconnected, or access was just taken away.
            return null
        }
        val labels = HashMap<String, String>()
        return NotificationSelection.select(
            times.steady(active.mapNotNull { it.describe(ranking) }), excludedApps, hideText
        ) { app -> labels.getOrPut(app) { label(app) } }
    }

    /** The apps that show a notification right now. */
    fun activeApps(): Set<String> = try {
        SilentPulseNotificationListener.connected.value?.activeNotifications.orEmpty()
            .mapTo(HashSet()) { it.packageName }
    } catch (_: RuntimeException) {
        emptySet()
    }

    private fun StatusBarNotification.describe(ranking: RankingMap?): ActiveNotification? {
        val notification = notification ?: return null
        val (title, text) = visibleText()
        return ActiveNotification(
            key = key,
            packageName = packageName,
            title = title,
            text = text,
            timeMs = postTime,
            group = groupKey.orEmpty(),
            flags = notification.flags,
            silent = isSilent(notification, ranking)
        )
    }

    @Suppress("DEPRECATION") // Android 7 replaced the priority with the importance.
    private fun StatusBarNotification.isSilent(notification: Notification, ranking: RankingMap?): Boolean {
        val place = Ranking().takeIf { ranking?.getRanking(key, it) == true }
        if (place?.matchesInterruptionFilter() == false) return true
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && place != null) {
            place.importance < android.app.NotificationManager.IMPORTANCE_DEFAULT
        } else {
            notification.priority < LOWEST_AUDIBLE
        }
    }

    fun label(app: String): String = try {
        context.packageManager.run { getApplicationLabel(getApplicationInfo(app, 0)).toString() }
    } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
        app
    }
}

/** Title and text. */
internal fun StatusBarNotification.visibleText(): Pair<String, String> {
    val extras = notification?.extras ?: return "" to ""
    val text = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.takeIf { it.isNotBlank() }
        ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.takeIf { it.isNotBlank() }
        ?: extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.filterNotNull()?.joinToString("\n")
    return extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim() to
        text?.toString().orEmpty().trim()
}

internal data class ActiveNotification(
    val key: String,
    val packageName: String,
    val title: String,
    val text: String,
    val timeMs: Long,
    val group: String = "",
    val flags: Int = 0,
    val silent: Boolean = false
)

/** Remembers since when each notification says what it says. One posted again unchanged is no newer. */
class PostTimes {
    private var known = emptyMap<String, ActiveNotification>()

    @Synchronized
    internal fun steady(active: List<ActiveNotification>): List<ActiveNotification> {
        val steady = active.map { new ->
            val before = known[new.key]?.takeIf { it.title == new.title && it.text == new.text }
            if (before == null) new else new.copy(timeMs = before.timeMs)
        }
        known = steady.associateBy(ActiveNotification::key)
        return steady
    }
}

/** Decides which notifications a watch should show. */
internal object NotificationSelection {
    const val MAX = 50
    private const val MAX_APP = 60
    private const val MAX_TITLE = 200
    private const val MAX_TEXT = 500
    const val NEVER = Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE or
        Notification.FLAG_LOCAL_ONLY

    fun select(
        active: List<ActiveNotification>,
        excludedApps: Set<String>,
        hideText: Boolean,
        label: (String) -> String
    ): List<PhoneNotification> {
        val groups = active.filterNot { it.isSummary }.mapTo(HashSet()) { it.group }
        return active.asSequence()
            .filter { it.flags and NEVER == 0 && it.packageName !in excludedApps }
            .filter { it.title.isNotEmpty() || it.text.isNotEmpty() }
            // A summary only repeats what the notifications of its group already say
            .filterNot { it.isSummary && it.group in groups }
            .sortedWith(compareByDescending(ActiveNotification::timeMs).thenBy(ActiveNotification::key))
            .take(MAX)
            .map {
                PhoneNotification(
                    id = it.key.encodeUtf8().sha256().hex().take(16),
                    app = label(it.packageName).limit(MAX_APP),
                    title = it.title.limit(MAX_TITLE),
                    text = if (hideText) "" else it.text.limit(MAX_TEXT),
                    timeMs = it.timeMs,
                    silent = it.silent
                )
            }
            .toList()
    }

    private val ActiveNotification.isSummary get() = flags and Notification.FLAG_GROUP_SUMMARY != 0
}
