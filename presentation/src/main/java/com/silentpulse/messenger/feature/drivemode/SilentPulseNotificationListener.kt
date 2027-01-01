package com.silentpulse.messenger.feature.drivemode

import android.Manifest
import android.app.Notification
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.silentpulse.messenger.feature.drivemode.SpeechLog as Log
import androidx.core.content.ContextCompat
import com.silentpulse.messenger.BuildConfig
import com.silentpulse.messenger.feature.assistant.ConfirmSendWorkflow
import com.silentpulse.messenger.feature.watchsync.source.NotificationEvent
import com.silentpulse.messenger.injection.appComponent
import com.silentpulse.messenger.model.Message
import com.silentpulse.messenger.repository.MessageRepository
import io.realm.Realm
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import com.silentpulse.messenger.feature.drivemode.SpeechDiagnostics as Timber
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import javax.inject.Inject

/** Snapshot of a notification for voice presentation by the assistant. */
data class NotifSnapshot(
    val packageName: String,
    val key: String,
    val appName: String,
    val title: String,
    val text: String,
    val hasReplyAction: Boolean
)

/** ETA info scraped from a live navigation app notification. */
data class NavEtaInfo(
    val appName: String,
    /** Raw notification title, e.g. "3 min · 1.2 km" or "Turn left in 500 m" */
    val title: String,
    /** All available notification strings joined, e.g. "3 min · 1.2 km · Arriving 3:45 PM" */
    val text: String
)

class SilentPulseNotificationListener : NotificationListenerService() {

    /** TTS + language-detection, shared pattern with [VoiceAssistantService]. */
    private lateinit var voiceInteractor: VoiceInteractor
    private var listenerConnected = false

    @Inject lateinit var messageRepo: MessageRepository
    @Inject lateinit var sttEngineFactory: SttEngineFactory
    @Inject lateinit var microphone: MicrophoneArbiter

    // Voice command state machine
    private enum class ListenState { IDLE, READING, AWAITING_COMMAND, AWAITING_REPLY_TEXT }
    private var listenState = ListenState.IDLE
        set(value) {
            field = value
            if (value == ListenState.IDLE) endConversation()
        }
    private class IncomingMessage(val sbn: StatusBarNotification, val sender: String, val text: String)
    /** The latest message that arrived while the assistant was in a conversation. */
    private var waitingMessage: IncomingMessage? = null
    private val stopWaiting = Runnable { waitingMessage?.let { startReading(it, force = true) } }
    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == WidgetPrefs.KEY_NOTIF_READER && !isDriveModeEnabled()) stopReading()
    }
    private val microphoneListener: () -> Unit = {
        if (microphone.holder == null) waitingMessage?.let { startReading(it) }
    }
    private var pendingNotification: StatusBarNotification? = null
    /** Non-null while the confirm-before-send workflow is active. */
    private var confirmWorkflow: ConfirmSendWorkflow? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    // Deduplication: track last-spoken notification key + timestamp
    private val recentlySpoken = HashMap<String, Long>()
    private val DEDUP_WINDOW_MS = 4_000L

    // ── Retry & loop guards ────────────────────────────────────────────────
    /** Counts ALL voice command attempts (error + unrecognized) for the current notification. */
    private var totalVoiceAttempts = 0
    /** Absolute cap: after this many failed attempts for one notification, give up. */
    private val MAX_VOICE_ATTEMPTS = 5
    /** Delay (ms) after TTS finishes before starting the microphone — prevents TTS echo bleed. */
    private val STT_START_DELAY_MS = 800L
    /** How long a message waits for the assistant before it is read anyway. */
    private val MAX_ASSISTANT_WAIT_MS = 60_000L

    // ── Persistent STT engine — avoids reloading the 488 MB model each time ──
    private var cachedSttEngine: SttEngine? = null
    /** Monotonically incrementing session ID — stale callbacks are discarded. */
    private var sttSessionId = 0



    companion object {
        private val storedNotifications = ConcurrentHashMap<String, StatusBarNotification>()

        fun getStoredNotification(key: String): StatusBarNotification? = storedNotifications[key]

        fun getStoredReplyAction(key: String): Notification.Action? {
            val sbn = storedNotifications[key] ?: return null
            val notification = sbn.notification ?: return null
            notification.actions?.forEach { action ->
                if (action.remoteInputs != null && action.remoteInputs.isNotEmpty()) return action
            }
            return null
        }

        fun clearStoredNotification(key: String) { storedNotifications.remove(key) }
        fun clearAllStoredNotifications() { storedNotifications.clear() }


        /** Live instance — set in onCreate, cleared in onDestroy. */
        @Volatile var sInstance: SilentPulseNotificationListener? = null

        private val _connected = MutableStateFlow<SilentPulseNotificationListener?>(null)

        /** The instance that may read notifications now, null until Android has connected it. */
        val connected: StateFlow<SilentPulseNotificationListener?> = _connected

        /** Told of every change while a watch is connected; otherwise empty. */
        val observers: MutableSet<(NotificationEvent) -> Unit> = CopyOnWriteArraySet()

        private inline fun tellObservers(event: () -> NotificationEvent) {
            if (observers.isNotEmpty()) event().let { told -> observers.forEach { it(told) } }
        }

        /**
         * Find the active nav notification from [pkg] and fire its Stop action.
         * @return true if a stop action was found and fired.
         */
        fun fireStopNavAction(pkg: String): Boolean =
            sInstance?.stopNavForPkg(pkg) ?: false

        /** Scan ALL active notifications for any nav app's Stop action. */
        fun fireStopAnyNav(): Boolean =
            sInstance?.stopAnyNavigation() ?: false

        /**
         * Scrape the active navigation notification to get ETA / arrival time.
         * Works with OsmAnd (net.osmand*), Organic Maps (app.organicmaps*), and
         * Google Maps (com.google.android.apps.maps).
         *
         * OsmAnd example:  title="3 min · 1.2 km"  text="Arriving at 3:45 PM"
         * Google Maps:     title="Arriving at 3:45 PM"  bigText="15 min (8.2 km)"
         *
         * @return [NavEtaInfo] if a navigation notification is active, null otherwise.
         */
        fun getNavEta(context: Context): NavEtaInfo? {
            val instance = sInstance ?: return null
            if (!instance.listenerConnected) return null
            val navPackages = setOf(
                "com.google.android.apps.maps",
                "net.osmand", "net.osmand.plus", "net.osmand.dev",
                "app.organicmaps", "app.organicmaps.debug"
            )
            val sbns = try { instance.activeNotifications } catch (_: Exception) { return null }
            for (sbn in sbns) {
                if (sbn.packageName !in navPackages) continue
                val extras = sbn.notification?.extras ?: continue
                val title    = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()    ?: ""
                val text     = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()     ?: ""
                val bigText  = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString() ?: ""
                val subText  = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString() ?: ""
                val infoText = extras.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString()?: ""
                // Skip notifications with nothing useful
                if (title.isBlank() && text.isBlank() && bigText.isBlank()) continue
                val appLabel = try {
                    val ai = context.packageManager.getApplicationInfo(sbn.packageName, 0)
                    context.packageManager.getApplicationLabel(ai).toString()
                } catch (_: Exception) { sbn.packageName }
                // Combine all non-blank strings with " · " separator
                val combined = listOf(title, text.ifBlank { bigText }, subText, infoText)
                    .filter { it.isNotBlank() }
                    .joinToString(" · ")
                Timber.d("Navigation notification found")
                return NavEtaInfo(appLabel, title, combined)
            }
            return null
        }

        /**
         * Whisper commonly hallucinates short phrases when given silence or noise.
         * These should NOT be treated as a valid voice command.
         */
        private val HALLUCINATION_PATTERNS = setOf(
            "[blank_audio]", "blank audio", "(soft music)", "(music)",
            "thank you", "thanks for watching", "thank you for watching",
            "you", "the", "bye", "subtitles by", "subscribe", "[music]",
            "so", "uh", "um", "hmm", "huh", "oh",
            "thanks", "okay", "yes", "no"
        )
    }


    /** Called by companion [fireStopNavAction] to stop navigation for [pkg]. */
    fun stopNavForPkg(pkg: String): Boolean {
        if (!listenerConnected) return false
        val sbns = try { getActiveNotifications() } catch (_: Exception) { return false }
        val navSbn = sbns.firstOrNull { it.packageName == pkg } ?: return false
        val actions = navSbn.notification?.actions ?: return false
        val stopAction = actions.firstOrNull { action ->
            val title = action.title?.toString()?.lowercase() ?: ""
            title.contains("stop") || title.contains("end") ||
            title.contains("exit") || title.contains("close")
        } ?: actions.firstOrNull()
        return try { stopAction?.actionIntent?.send(); stopAction != null }
        catch (_: Exception) { false }
    }

    /**
     * Scan ALL active notifications for any known nav app and fire its Stop action.
     * Used when the user says "stop navigation" without specifying which app.
     */
    fun stopAnyNavigation(): Boolean {
        if (!listenerConnected) return false
        val navPackages = setOf(
            "com.google.android.apps.maps",
            "net.osmand", "net.osmand.plus", "net.osmand.dev",
            "app.organicmaps", "app.organicmaps.debug"
        )
        val sbns = try { getActiveNotifications() } catch (_: Exception) { return false }
        for (sbn in sbns) {
            if (sbn.packageName !in navPackages) continue
            val actions = sbn.notification?.actions ?: continue
            val stopAction = actions.firstOrNull { action ->
                val title = action.title?.toString()?.lowercase() ?: ""
                title.contains("stop") || title.contains("end") ||
                title.contains("exit") || title.contains("close")
            } ?: actions.firstOrNull() ?: continue
            return try { stopAction.actionIntent?.send(); true }
            catch (_: Exception) { false }
        }
        return false
    }

    // ── Lifecycle ────────────────────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        appComponent.inject(this)
        sInstance = this
        microphone.addListener(microphoneListener)
        prefs().registerOnSharedPreferenceChangeListener(settingsListener)
        Timber.d("Drive Mode listener: onCreate")
        voiceInteractor = VoiceInteractor(applicationContext, onFailure = { stopReading() })
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        listenerConnected = true
        _connected.value = this
        tellObservers { NotificationEvent.Refreshed }
        // Invalidate any cached STT engine so the factory picks the right engine
        // (fixes stale Whisper cache after preference/code changes)
        stopReading()
        Timber.d("Drive Mode listener: CONNECTED")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        listenerConnected = false
        _connected.value = null
        stopReading()
        Timber.w("Drive Mode listener: DISCONNECTED - requesting rebind")
        requestRebind(ComponentName(this, SilentPulseNotificationListener::class.java))
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        Timber.d("Drive Mode: notification posted")
        if (sbn == null) return
        tellObservers { NotificationEvent.posted(sbn) }

        storedNotifications[sbn.key] = sbn
        if (storedNotifications.size > 50) {
            storedNotifications.keys.firstOrNull()?.let { storedNotifications.remove(it) }
        }

        Timber.d("Drive Mode: notification received; state=$listenState")
        if (!isDriveModeEnabled()) return
        if (!ReadableNotifications.shouldRead(
                sbn.packageName, packageName,
                readAll = prefs().getBoolean("drive_mode_read_all_notif", false),
                readSms = prefs().getBoolean("drive_mode_read_sms", true)
            )) return

        // Skip ongoing / foreground-service notifications (e.g. VoiceAssistantService, Drive Mode itself)
        val flags = sbn.notification?.flags ?: 0
        if (flags and Notification.FLAG_ONGOING_EVENT != 0 || flags and Notification.FLAG_FOREGROUND_SERVICE != 0) {
            Timber.d("Drive Mode: skipping ongoing/foreground notification")
            return
        }

        // Only repeats what the notifications of its group already say
        if (flags and Notification.FLAG_GROUP_SUMMARY != 0) return

        // If already reading or listening, ignore the duplicate notification
        if (listenState != ListenState.IDLE) {
            Timber.d("Drive Mode: busy (state=$listenState), ignoring duplicate notification")
            return
        }

        // Deduplicate - same notification key within 4 seconds means a spurious update
        val now = System.currentTimeMillis()
        val lastSpoken = recentlySpoken[sbn.key]
        if (lastSpoken != null && now - lastSpoken < DEDUP_WINDOW_MS) {
            Timber.d("Drive Mode: dedup skip")
            return
        }
        recentlySpoken[sbn.key] = now
        // Trim old entries to avoid unbounded growth
        recentlySpoken.entries.removeAll { now - it.value > 60_000L }

        val extras = sbn.notification?.extras ?: return
        val sender = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.takeIf { it.isNotBlank() } ?: return
        // EXTRA_BIG_TEXT has full message for expanded notifications; fall back to EXTRA_TEXT
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))
            ?.toString()?.takeIf { it.isNotBlank() } ?: return

        startReading(IncomingMessage(sbn, sender, text))
    }

    /** Reads [message] aloud, or waits for the assistant to finish its conversation first. */
    private fun startReading(message: IncomingMessage, force: Boolean = false) {
        // It may have been turned off while the message was waiting
        if (!isDriveModeEnabled()) {
            waitingMessage = null
            return
        }
        if (!microphone.claim(MicrophoneArbiter.User.DRIVE_MODE, force)) {
            if (waitingMessage == null) mainHandler.postDelayed(stopWaiting, MAX_ASSISTANT_WAIT_MS)
            waitingMessage = message
            return
        }
        mainHandler.removeCallbacks(stopWaiting)
        waitingMessage = null
        val sbn = message.sbn
        val appName = getAppName(sbn.packageName)
        Timber.d("Drive Mode: SPEAKING")

        // Cancel any ongoing listening session for a previous message
        stopListeningNow()
        pendingNotification = sbn
        Timber.d("Drive Mode: listenState → READING")
        listenState = ListenState.READING  // block duplicate notifications during TTS
        totalVoiceAttempts = 0  // reset for this new notification

        val readAloud = "Message from ${message.sender} via $appName. ${message.text}"
        if (isVoiceReplyEnabled()) {
            // Pre-load STT engine while TTS speaks
            ensureSttEngine()
            // Read the message, then prompt for a voice command
            speak(readAloud) {
                mainHandler.post {
                    speak("Say dismiss, delete, reply, repeat, or stop.") {
                        mainHandler.postDelayed({ startCommandListening() }, STT_START_DELAY_MS)
                    }
                }
            }
        } else {
            speak(readAloud) {
                mainHandler.post { listenState = ListenState.IDLE }
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        super.onNotificationRemoved(sbn)
        if (sbn != null) tellObservers { NotificationEvent.Removed(sbn.key, sbn.packageName) }
        sbn?.key?.let { clearStoredNotification(it) }
        if (waitingMessage?.sbn?.key == sbn?.key) waitingMessage = null
    }

    override fun onDestroy() {
        super.onDestroy()
        sInstance = null
        _connected.value = null
        prefs().unregisterOnSharedPreferenceChangeListener(settingsListener)
        microphone.removeListener(microphoneListener)
        mainHandler.removeCallbacksAndMessages(null)
        waitingMessage = null
        stopListeningNow()
        listenState = ListenState.IDLE
        // DriveModeMicService is persistent — do NOT stop it here
        cachedSttEngine?.shutdown()
        cachedSttEngine = null
        voiceInteractor.destroy()
        clearAllStoredNotifications()
    }

    // ── TTS helpers ────────────────────────────────────────────────────────

    /** Speak text; delegates to [VoiceInteractor] which handles locale detection and switching. */
    private fun speak(text: String, onDone: (() -> Unit) = {}) {
        voiceInteractor.speak(text, onDone)
    }

    // detectLocaleByScript() moved to VoiceInteractor — single authoritative copy.

            // ── Voice command state machine ────────────────────────────────────────

    private fun startCommandListening() {
        if (listenState == ListenState.IDLE) return
        if (!hasRecordPermission()) {
            speak("Microphone permission is required for voice commands.")
            listenState = ListenState.IDLE
            return
        }

        // Absolute attempt cap — prevents infinite loops of ANY kind
        totalVoiceAttempts++
        if (totalVoiceAttempts > MAX_VOICE_ATTEMPTS) {
            Timber.w("Drive Mode: max voice attempts ($MAX_VOICE_ATTEMPTS) reached, giving up")
            speak("Voice commands not available right now.") {
                mainHandler.post {
                    listenState = ListenState.IDLE
                    totalVoiceAttempts = 0
                }
            }
            return
        }

        Timber.d("Drive Mode: listenState → AWAITING_COMMAND")
        listenState = ListenState.AWAITING_COMMAND
        Timber.d("Drive Mode STT: starting command listen (attempt $totalVoiceAttempts/$MAX_VOICE_ATTEMPTS)")
        startSttListening { recognized ->
            handleCommandResult(recognized)
        }
    }

    /**
     * Returns true if the transcribed text looks like a Whisper hallucination
     * (phantom output generated from silence or background noise).
     */
    private fun isHallucination(text: String): Boolean {
        val cleaned = text.trim().lowercase()
            .removeSuffix(".")
            .removeSuffix(",")
            .trim()
        if (cleaned.length < 2) return true
        return HALLUCINATION_PATTERNS.any { cleaned == it }
    }

    /**
     * Simple Levenshtein edit-distance check.
     * Returns true if [a] and [b] are within [maxDist] edits of each other.
     * Used for fuzzy voice command matching (Whisper often mishears short words).
     */
    private fun fuzzyMatch(a: String, b: String, maxDist: Int): Boolean {
        if (a == b) return true
        if (kotlin.math.abs(a.length - b.length) > maxDist) return false
        val dp = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) dp[i][0] = i
        for (j in 0..b.length) dp[0][j] = j
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                dp[i][j] = minOf(dp[i-1][j] + 1, dp[i][j-1] + 1, dp[i-1][j-1] + cost)
            }
            // Early exit: if entire row exceeds maxDist, no point continuing
            if (dp[i].min()!! > maxDist) return false
        }
        return dp[a.length][b.length] <= maxDist
    }

    private fun handleCommandResult(text: String) {
        Timber.d("Drive Mode command recognized")

        // ── Confirm-send workflow intercept ──────────────────────────────────
        // While a confirm workflow is active (user just dictated a reply and we
        // are waiting for yes / no / read back / dictate again) every STT result
        // must be routed here instead of the normal command handler.
        if (confirmWorkflow?.isActive == true) {
            confirmWorkflow!!.handleInput(text)
            return
        }

        val lower = text.lowercase().trim()

        // Filter Whisper hallucinations — treat as silence
        if (isHallucination(text)) {
            Timber.d("Drive Mode: ignoring probable hallucination")
            retryOrGiveUp("I did not hear anything. Say dismiss, delete, reply, repeat, or stop.")
            return
        }

        // Fuzzy match: Whisper often mishears short commands.
        // Use word-level edit-distance matching for the 5 commands.
        val words = lower.replace(Regex("[^a-z\\s]"), "").split("\\s+".toRegex()).filter { it.isNotEmpty() }
        val matchesDismiss = lower.contains("dismiss") || lower.contains("skip") || lower.contains("next") ||
            words.any { fuzzyMatch(it, "dismiss", 3) || fuzzyMatch(it, "skip", 2) || fuzzyMatch(it, "next", 2) }
        val matchesDelete = lower.contains("delete") || words.any { fuzzyMatch(it, "delete", 2) }
        val matchesReply = lower.contains("reply") || lower.contains("respond") ||
            words.any { fuzzyMatch(it, "reply", 2) || fuzzyMatch(it, "respond", 3) }
        val matchesRead = lower.contains("read") || lower.contains("repeat") ||
            words.any { fuzzyMatch(it, "read", 2) || fuzzyMatch(it, "repeat", 2) }
        val matchesStop = lower.contains("stop") || lower.contains("done") || lower.contains("cancel") || lower.contains("enough") ||
            words.any { fuzzyMatch(it, "stop", 2) || fuzzyMatch(it, "done", 2) || fuzzyMatch(it, "cancel", 3) }

        Timber.d("Drive Mode: match results: dismiss=$matchesDismiss delete=$matchesDelete reply=$matchesReply read=$matchesRead stop=$matchesStop")
        when {
            matchesDismiss -> {
                Timber.d("Drive Mode: → DISMISS")
                totalVoiceAttempts = 0
                pendingNotification?.key?.let { cancelNotification(it) }
                pendingNotification = null
                listenState = ListenState.IDLE
                speak("Message dismissed.")
            }
            matchesDelete -> {
                Timber.d("Drive Mode: → DELETE")
                totalVoiceAttempts = 0
                val sbn = pendingNotification
                pendingNotification = null
                listenState = ListenState.IDLE
                if (sbn != null) {
                    cancelNotification(sbn.key)
                    if (sbn.packageName == applicationContext.packageName) {
                        deleteOwnSmsMessages(sbn.id.toLong())
                    }
                }
                speak("Message deleted.")
            }
            matchesReply -> {
                Timber.d("Drive Mode: → REPLY")
                totalVoiceAttempts = 0
                speak("What would you like to say?") {
                    mainHandler.postDelayed({ startReplyListening() }, STT_START_DELAY_MS)
                }
            }
            matchesRead -> {
                Timber.d("Drive Mode: → READ/REPEAT")
                // Re-read the message
                totalVoiceAttempts = 0
                val sbn = pendingNotification
                if (sbn != null) {
                    val extras = sbn.notification?.extras
                    val sender = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: "Unknown"
                    val body = (extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)
                        ?: extras?.getCharSequence(Notification.EXTRA_TEXT))?.toString() ?: ""
                    speak("$sender said: $body. Say dismiss, delete, reply, repeat, or stop.") {
                        mainHandler.postDelayed({ startCommandListening() }, STT_START_DELAY_MS)
                    }
                } else {
                    speak("No message to read.") {
                        mainHandler.post { listenState = ListenState.IDLE }
                    }
                }
            }
            matchesStop -> {
                Timber.d("Drive Mode: → STOP")
                // Stop: leave notification in place, go idle — user can read it later
                totalVoiceAttempts = 0
                pendingNotification = null
                listenState = ListenState.IDLE
                speak("Stopped. Notification is still there for you to read later.")
            }
            else -> {
                // Unrecognized command — DO NOT reset totalVoiceAttempts
                Timber.d("Drive Mode: unrecognized command, re-prompting")
                retryOrGiveUp("I heard \"${text.take(30)}\". Say dismiss, delete, reply, repeat, or stop.")
            }
        }
    }

    /**
     * Speaks the prompt and retries STT, or gives up if max attempts reached.
     * Does NOT reset [totalVoiceAttempts]. Keeps [listenState] as AWAITING_COMMAND
     * during the TTS prompt to block duplicate notifications.
     */
    private fun retryOrGiveUp(prompt: String) {
        Timber.d("Drive Mode: retryOrGiveUp attempt=$totalVoiceAttempts/$MAX_VOICE_ATTEMPTS")
        if (totalVoiceAttempts >= MAX_VOICE_ATTEMPTS) {
            Timber.w("Drive Mode: giving up after $totalVoiceAttempts attempts")
            speak("Voice commands not available right now.") {
                mainHandler.post {
                    listenState = ListenState.IDLE
                    totalVoiceAttempts = 0
                }
            }
        } else {
            // Speak the prompt then restart
            speak(prompt) {
                mainHandler.postDelayed({ startCommandListening() }, STT_START_DELAY_MS)
            }
        }
    }

    private fun startReplyListening() {
        if (listenState == ListenState.IDLE) return
        if (!hasRecordPermission()) {
            speak("Microphone permission required.")
            listenState = ListenState.IDLE
            return
        }
        Timber.d("Drive Mode: listenState → AWAITING_REPLY_TEXT")
        listenState = ListenState.AWAITING_REPLY_TEXT
        Timber.d("Drive Mode STT: starting reply-text listen")
        startSttListening { replyText ->
            handleReplyText(replyText)
        }
    }

    private fun handleReplyText(replyText: String) {
        Timber.d("Drive Mode reply received")
        // Filter hallucinations in reply mode too
        if (isHallucination(replyText)) {
            speak("I did not hear your reply. Please try again, or say dismiss.") {
                mainHandler.postDelayed({ startCommandListening() }, STT_START_DELAY_MS)
            }
            return
        }
        val sbn = pendingNotification
        if (sbn == null) {
            listenState = ListenState.IDLE
            speak("No pending message to reply to.")
            return
        }
        val sender = sbn.notification?.extras
            ?.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: "contact"
        // Keep listenState at AWAITING_COMMAND so new notifications are blocked
        // while the user is confirming the reply.
        listenState = ListenState.AWAITING_COMMAND
        confirmWorkflow = ConfirmSendWorkflow(
            speak    = { text, onDone -> speak(text, onDone ?: {}) },
            startStt = { mainHandler.postDelayed({ startCommandListening() }, STT_START_DELAY_MS) },
            onSend   = { text ->
                confirmWorkflow = null
                val sent = tryInlineReply(sbn.key, text)
                pendingNotification = null
                listenState = ListenState.IDLE
                speak(if (sent) "Reply sent." else "Failed to send reply. Please try again or reply manually.")
            },
            onCancel = {
                confirmWorkflow = null
                // Notification still pending — let user pick another action.
                speak("Reply cancelled. Say dismiss, delete, reply, repeat, or stop.") {
                    mainHandler.postDelayed({ startCommandListening() }, STT_START_DELAY_MS)
                }
            }
        )
        confirmWorkflow!!.startWithText(sender, replyText)
    }

    /**
     * Deletes unread SMS messages in [threadId] from our own database.
     * Runs on a background thread; safe to call from any thread.
     */
    private fun deleteOwnSmsMessages(threadId: Long) {
        Thread {
            try {
                val messageIds = Realm.getDefaultInstance().use { realm ->
                    realm.where(Message::class.java)
                        .equalTo("threadId", threadId)
                        .equalTo("read", false)
                        .findAll()
                        .map { it.id }
                        .toLongArray()
                }
                if (messageIds.isNotEmpty()) {
                    messageRepo.deleteMessages(*messageIds)
                    Timber.d("Drive Mode: deleted ${messageIds.size} message(s)")
                } else {
                    Timber.d("Drive Mode: no unread messages found")
                }
            } catch (e: Exception) {
                Timber.e("Drive Mode: failed to delete messages")
            }
        }.start()
    }

    /** Public: VoiceAssistantService can use this to reply during notification reading. */
    fun tryInlineReply(notificationKey: String, replyText: String): Boolean {
        return try {
            val replyAction = getStoredReplyAction(notificationKey) ?: run {
                Timber.w("No inline reply action")
                return false
            }
            val remoteInputs = replyAction.remoteInputs ?: return false
            if (remoteInputs.isEmpty()) return false

            val remoteInput = remoteInputs[0]
            val intent = Intent()
            val bundle = Bundle()
            bundle.putCharSequence(remoteInput.resultKey, replyText)
            RemoteInput.addResultsToIntent(remoteInputs, intent, bundle)
            replyAction.actionIntent.send(applicationContext, 0, intent)
            Timber.d("Inline reply sent")
            true
        } catch (e: Exception) {
            Timber.e("Inline reply failed")
            false
        }
    }

    // ── Microphone access ────────────────────────────────────────────
    // DriveModeMicService runs persistently while Drive Mode is enabled,
    // started from the Activity (foreground context). We do NOT start/stop
    // it per-recording because Android 14+ blocks starting a foreground
    // service with MICROPHONE type from a background context.

    private fun startMicService() {
        // No-op: DriveModeMicService is managed by Activity / MainActivity
    }

    private fun stopMicService() {
        // No-op: DriveModeMicService stays alive while Drive Mode is on
    }

    // ── STT via SttEngine (Whisper) — persistent engine, model stays loaded ──

    /**
     * Starts speech recognition using the cached STT engine (model stays in memory).
     * Uses a session ID to discard stale callbacks from cancelled sessions.
     */
    /**
     * Pre-loads the STT engine in the background so it's
     * ready when we actually need to record. Call this during TTS playback.
     */
    private fun ensureSttEngine() {
        if (cachedSttEngine != null) return
        try {
            Log.d("DriveModeTTS", "ensureSttEngine: pre-loading STT engine during TTS")
            cachedSttEngine = sttEngineFactory.create()
            Timber.d("ensureSttEngine: created ${cachedSttEngine?.javaClass?.simpleName}")
        } catch (e: Exception) {
            Timber.e("Failed to pre-load STT engine")
        }
    }


        private fun startSttListening(onResult: (String) -> Unit) {
        // Start foreground mic service so Android unsilences the microphone
        startMicService()

        // Stop any in-flight recording but keep the engine & model in memory
        cachedSttEngine?.stopListening()
        val sessionId = ++sttSessionId

        // Lazily create the engine (model loads once, reused across all listens)
        if (cachedSttEngine == null) {
            Log.d("DriveModeTTS", "startSttListening: creating STT engine (first time)")
            try {
                cachedSttEngine = sttEngineFactory.create()
            } catch (e: Exception) {
                Timber.e("Failed to create STT engine")
                speak("Speech recognition is not available.") {
                    mainHandler.post { listenState = ListenState.IDLE }
                }
                return
            }
        }

        val engine = cachedSttEngine!!
        Timber.d("Drive Mode STT: using ${engine.javaClass.simpleName} (session $sessionId)")

        engine.startListening(
            onResult = { recognizedText ->
                // Discard stale callbacks from cancelled sessions
                if (sessionId != sttSessionId) {
                    Timber.d("Drive Mode STT: stale session $sessionId (current=$sttSessionId), ignoring result")
                    return@startListening
                }
                Timber.d("STT result received")
                if (recognizedText.isNotBlank()) {
                    mainHandler.post {
                        if (sessionId != sttSessionId) return@post
                        stopMicService()
                        onResult(recognizedText)
                    }
                } else {
                    // Empty result - treat like no match
                    mainHandler.post {
                        if (sessionId != sttSessionId) return@post
                        if (listenState == ListenState.AWAITING_COMMAND) {
                            retryOrGiveUp("Say dismiss, delete, reply, repeat, or stop.")
                        } else if (listenState == ListenState.AWAITING_REPLY_TEXT) {
                            speak("I did not hear your reply. Say dismiss to cancel.") {
                                mainHandler.postDelayed({ startCommandListening() }, STT_START_DELAY_MS)
                            }
                        } else {
                            listenState = ListenState.IDLE
                        }
                    }
                }
            },
            onError = { errorCode ->
                // Discard stale callbacks from cancelled sessions
                if (sessionId != sttSessionId) {
                    Timber.d("Drive Mode STT: stale session $sessionId (current=$sttSessionId), ignoring error")
                    return@startListening
                }
                Log.e("DriveModeTTS", "STT error: $errorCode (attempt $totalVoiceAttempts/$MAX_VOICE_ATTEMPTS)")
                Timber.e("STT error: $errorCode")
                mainHandler.post {
                    if (sessionId != sttSessionId) return@post
                    stopMicService()
                    val userMsg = when (errorCode) {
                        "mic_silenced" ->
                            "Microphone is not available. Please open SilentPulse to activate Drive Mode mic."
                        "whisper_no_model_path" ->
                            "Whisper model path is not configured. Open settings to set it up."
                        "whisper_model_load_failed" ->
                            "Failed to load the Whisper model. Check the path in settings."
                        "speech_timeout", "no_match" ->
                            "I did not hear anything. Say dismiss, delete, reply, repeat, or stop."
                        "network_error", "server_error", "server_disconnected" ->
                            "Offline speech model is not available. Download it in Android settings."
                        "permission_denied" ->
                            "Microphone permission is required."
                        "recognition_unavailable" ->
                            "Speech recognition is not available on this device."
                        else -> SpeechFailure.message(errorCode)
                    }

                    val retryable = (errorCode == "speech_timeout" || errorCode == "no_match") && errorCode != "mic_silenced"
                    if (retryable) {
                        // Silent restart on first attempt — no wasted time speaking
                        retryOrGiveUp(userMsg)
                    } else {
                        // Non-retryable error — bail out
                        confirmWorkflow?.reset()
                        confirmWorkflow = null
                        SpeechFailure.show(this@SilentPulseNotificationListener, errorCode)
                        speak(userMsg) {
                            mainHandler.post { listenState = ListenState.IDLE }
                        }
                    }
                }
            }
        )
    }

    /** Public: cancel a notification by key; usable from VoiceAssistantService. */
    fun dismissNotification(key: String) {
        try { cancelNotification(key) } catch (_: Exception) {}
        clearStoredNotification(key)
    }

    /**
     * Returns a snapshot of currently active non-ongoing notifications, suitable
     * for the voice assistant to read aloud. Skips our own ongoing notification
     * and silent/grouped children that have no useful text.
     */
    fun getVoiceAssistantNotifications(): List<NotifSnapshot> {
        if (!listenerConnected) return emptyList()
        val sbns = try { getActiveNotifications() } catch (_: Exception) { return emptyList() }
        val ownPkg = applicationContext.packageName
        return sbns.mapNotNull { sbn ->
            val flags = sbn.notification?.flags ?: 0
            if (flags and android.app.Notification.FLAG_ONGOING_EVENT != 0) return@mapNotNull null
            if (flags and android.app.Notification.FLAG_FOREGROUND_SERVICE != 0) return@mapNotNull null
            // Skip our own notifications, but allow debug test channel through in debug builds
            val isDebugTest = BuildConfig.DEBUG &&
                sbn.notification?.channelId == "debug_test_channel"
            if (sbn.packageName == ownPkg && !isDebugTest) return@mapNotNull null
            val extras = sbn.notification?.extras ?: return@mapNotNull null
            val title = extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val text = (extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(android.app.Notification.EXTRA_TEXT))
                ?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val appName = getAppName(sbn.packageName)
            val hasReplyAction = sbn.notification?.actions?.any { it.remoteInputs?.isNotEmpty() == true } == true
            NotifSnapshot(sbn.packageName, sbn.key, appName, title, text, hasReplyAction)
        }
    }

    /** Forgets everything about the current message, so that nothing said later can still apply to it. */
    private fun endConversation() {
        sttSessionId++
        cachedSttEngine?.stopListening()
        pendingNotification = null
        confirmWorkflow?.reset()
        confirmWorkflow = null
        totalVoiceAttempts = 0
        microphone.release(MicrophoneArbiter.User.DRIVE_MODE)
    }

    private fun stopListeningNow() {
        // Stop recording but keep the engine alive (model stays in memory)
        cachedSttEngine?.stopListening()
        stopMicService()
    }

    /**
     * Public hard-reset: immediately tear down all in-flight TTS, STT, pending
     * handler callbacks, and state machine — as if the notification reader had
     * just been freshly started.  Called from the widget OFF button and the QS tile.
     */
    fun stopReading() {
        Timber.d("Drive Mode: stopReading() — hard reset")
        // Cancel all pending postDelayed work (STT retries, start-command delays, etc.)
        mainHandler.removeCallbacksAndMessages(null)
        // Tear down the cached STT engine so the next session loads fresh.
        cachedSttEngine?.stopListening()
        cachedSttEngine?.shutdown()
        cachedSttEngine = null
        // Reset all state machine variables.
        waitingMessage = null
        listenState = ListenState.IDLE
        recentlySpoken.clear()
        // interrupt() stops TTS and fires the resume lambda on the main thread.
        voiceInteractor.interrupt()
    }

    // ── Preference helpers ────────────────────────────────────────────────

    private fun prefs() = applicationContext.getSharedPreferences(
        "${applicationContext.packageName}_preferences", Context.MODE_PRIVATE
    )

    private fun isDriveModeEnabled(): Boolean = try {
        prefs().getBoolean("drive_mode_enabled", false)
    } catch (e: Exception) { false }

    private fun isVoiceReplyEnabled(): Boolean = try {
        prefs().getBoolean("drive_mode_voice_reply", false)
    } catch (e: Exception) { false }

    // ── App metadata ────────────────────────────────────────────────────────

    private fun getAppName(packageName: String): String = when (packageName) {
        "org.thoughtcrime.securesms"   -> "Signal"
        "com.whatsapp"                 -> "WhatsApp"
        "org.telegram.messenger"       -> "Telegram"
        "com.facebook.orca"            -> "Messenger"
        "com.google.android.apps.messaging",
        "com.android.messaging"        -> "SMS"
        "com.microsoft.teams"          -> "Teams"
        "com.microsoft.office.outlook" -> "Outlook"
        "eu.faircode.email"            -> "FairMail"
        "com.fsck.k9"                  -> "K-9 Mail"
        "com.google.android.gm"       -> "Gmail"
        "ch.protonmail.android"        -> "ProtonMail"
        "com.tutao.tutanota"           -> "Tutanota"
        applicationContext.packageName -> "SMS"
        else -> try {
            val appInfo = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(appInfo).toString()
        } catch (e: Exception) { packageName }
    }

    private fun hasRecordPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
}
