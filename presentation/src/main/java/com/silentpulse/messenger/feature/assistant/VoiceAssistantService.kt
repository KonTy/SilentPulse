package com.silentpulse.messenger.feature.assistant

import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import com.silentpulse.messenger.feature.drivemode.MicrophoneArbiter
import com.silentpulse.messenger.feature.drivemode.SpeechLog as Log
import com.silentpulse.messenger.feature.drivemode.SpeechFailure
import com.silentpulse.messenger.feature.drivemode.AndroidTtsEngine
import com.silentpulse.messenger.feature.drivemode.DriveModeWidgetProvider
import com.silentpulse.messenger.feature.drivemode.NotifSnapshot
import com.silentpulse.messenger.feature.drivemode.SttEngine
import com.silentpulse.messenger.feature.drivemode.VoiceInteractor
import com.silentpulse.messenger.feature.drivemode.WidgetPrefs
import com.silentpulse.messenger.injection.appComponent
import java.util.Locale

private const val TAG = "VoiceAssistantSvc"

/**
 * Offline voice assistant — the "ears and mouth" of the SilentPulse ecosystem.
 *
 * ## Two-phase listening:
 *   **Phase 1 — Vosk keyword spotter (silent, low-CPU):**
 *   [VoskWakeWordDetector] runs Vosk with a grammar constrained to just
 *   the wake word and some decoys.  It reads raw PCM via AudioRecord — zero beeps,
 *   zero SpeechRecognizer restarts, minimal battery drain.
 *
 *   **Phase 2 — STT (one-shot):**
 *   When Vosk hears the wake word, it releases the mic and hands off to Android's
 *   [SpeechRecognizer] for a single free-form recognition pass.  The recognizer
 *   plays its natural beep — **this is the "ready" signal the user hears**.
 *   After the result (or error), STT shuts down and we return to Phase 1.
 *
 * This eliminates the infinite beep loop caused by restarting SpeechRecognizer
 * every 5 seconds as a fake always-on detector.
 *
 * Speech uses installed offline engines. Network policy in this app does not
 * firewall the separate Android speech-provider process.
 */
class VoiceAssistantService : Service(), TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null
    private var ttsInitializationListener: TextToSpeech.OnInitListener? = null
    private var ttsReady = false
    private var sttEngine: SttEngine? = null
    private lateinit var voiceInteractor: VoiceInteractor
    @Volatile private var isListening = false
    @Volatile private var destroyed = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var commandRouter: CommandRouter
    private lateinit var weatherHandler: WeatherCommandHandler
    private lateinit var navigationHandler: NavigationCommandHandler
    private lateinit var driveTimeHandler: DriveTimeHandler
    private lateinit var generalQueryHandler: GeneralQueryHandler
    private lateinit var webAiSearchScraper: WebAiSearchScraper
    private val webConversation = WebConversation(android.os.SystemClock::elapsedRealtime)
    private lateinit var braveSearchHandler: BraveSearchHandler
    private lateinit var stockQueryHandler: StockQueryHandler
    private lateinit var musicHandler: MusicCommandHandler
    private lateinit var notifReaderHandler: NotificationReaderHandler
    private lateinit var smsCommandHandler: SmsCommandHandler
    private lateinit var timeHandler: TimeHandler
    private lateinit var outlookHandler: OutlookCommandHandler

    // ── Notification reading state ─────────────────────────────────────────
    private var notifReaderActive           = false
    private var notifReaderAwaitingReply    = false
    private var notifReaderList: List<NotifSnapshot> = emptyList()
    private var notifReaderIndex            = 0

    // ── SMS reading state ──────────────────────────────────────────────────
    private var smsReadingList: List<SmsCommandHandler.SmsMessage> = emptyList()
    private var smsReadingIndex = 0

    // ── Outlook reading state ──────────────────────────────────────────────
    private var outlookReadingActive       = false
    private var outlookReadingList: List<OutlookWebScraper.EmailPreview> = emptyList()
    private var outlookReadingIndex        = 0
    private var outlookAwaitingReply       = false
    private var outlookAwaitingForward     = false

    // ── Compose / confirm-send workflow (reused for SMS + notif replies) ────────
    /** Non-null while we are in the dictate→confirm loop. Takes priority over all routing. */
    private var confirmWorkflow: ConfirmSendWorkflow? = null

    /**
     * Counts how many consecutive STT attempts returned an empty command
     * (user said the wake word with no follow-up) or a no_match error.
     * Reset to 0 on any real command or when returning to wake-word detection.
     * Capped at MAX_STT_RETRIES — then we go back to wake word and stop prompting.
     */
    private var sttRetryCount = 0

    private val companionRequest = CompanionRequestTracker()
    private var wakeWordDetector: VoskWakeWordDetector? = null
    private var voskModelReady = false
    private var speechFailure: String? = null
    private var announced = false
    /** A button asked to listen now, before speech was ready. */
    private var listenRequested = false
    /** Changes whenever listening for a command ends, so that late results from it are ignored. */
    private var commandToken = 0
    private var wakeWordFailures = 0
    /** Changes whenever a conversation ends. See [whileCurrent]. */
    @Volatile private var conversation = 0
    private val microphone by lazy { appComponent.microphoneArbiter() }
    /** True between conversations, also while the wake word cannot be heard because Drive Mode is talking. */
    private var waitingForWakeWord = false
    private val microphoneListener: () -> Unit = {
        when (microphone.holder) {
            MicrophoneArbiter.User.DRIVE_MODE -> yieldToDriveMode()
            null -> if (waitingForWakeWord) startWakeWordDetection()
            MicrophoneArbiter.User.ASSISTANT -> Unit
        }
    }
    private val settingsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key?.startsWith("drivemode_stt") == true || key?.startsWith("drivemode_vosk") == true ||
            key?.startsWith("drivemode_whisper") == true) {
            mainHandler.removeCallbacks(reloadSttEngine)
            mainHandler.postDelayed(reloadSttEngine, SETTINGS_DELAY_MS)
        }
    }
    private val reloadSttEngine = Runnable {
        if (destroyed) return@Runnable
        val failed = speechFailure
        stopCommand()
        sttEngine?.shutdown()
        initSttEngine()
        // A speech output failure is unrelated to this setting
        if (failed != null && voiceInteractor.isReady) speechFailure = null
        refreshAssistantNotification()
        resumeWakeWord()
    }
    private var companionReplyTimeout: Runnable? = null

    companion object {
        /** Listen for one command now, as if the wake word had been said. */
        const val ACTION_LISTEN = "com.silentpulse.messenger.action.LISTEN"
        const val ACTION_REFRESH_ASSISTANT_NOTIFICATION = "com.silentpulse.messenger.action.REFRESH_ASSISTANT_NOTIFICATION"
        const val WAKE_WORD_DEFAULT = "bubblegum"
        /** Returns the currently configured wake word (read from prefs at call time). */
        fun getWakeWord(ctx: Context): String =
            com.silentpulse.messenger.feature.drivemode.WidgetPrefs.getWakeWord(ctx)

        /** Max consecutive empty-command / no-match retries before giving up. */
        private const val MAX_STT_RETRIES = 2

        /** Delay before retrying after a fatal STT error. */
        private const val ERROR_RETRY_DELAY_MS = 2_000L
        private const val MAX_RETRY_DELAY_MS = 60_000L
        private const val SETTINGS_DELAY_MS = 500L
        /** Usually another app is using the microphone for a moment, so listening for the wake word continues. */
        private val MICROPHONE_ERRORS = setOf("audio_error", "mic_silenced", "vosk_error")
    }

    // ── Broadcast receiver for TTS replies from target apps ───────────────────

    private val ttsReplyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == CommandRouter.ACTION_TTS_REPLY) {
                val senderUid = if (android.os.Build.VERSION.SDK_INT >= 34) sentFromUid.takeIf { it >= 0 } else null
                val authorized = commandRouter.acceptReply(
                    intent.getStringExtra(CommandRouter.EXTRA_SESSION_ID),
                    intent.getStringExtra(CommandRouter.EXTRA_REPLY_NONCE),
                    senderUid
                ) ?: return
                val active = companionRequest.current()
                if (active?.sessionId != authorized.sessionId || active.targetPackage != authorized.packageName) {
                    Log.w(TAG, "Ignoring companion reply outside its active conversation")
                    return
                }
                cancelCompanionReplyTimeout()
                val spokenText = intent.getStringExtra(CommandRouter.EXTRA_SPOKEN_TEXT)
                if (spokenText.isNullOrBlank()) {
                    cancelCompanionInteraction()
                    Log.w(TAG, "Approved companion returned an empty voice response")
                    speak("The approved app did not provide a response.") { resumeWakeWord() }
                    return
                }
                companionRequest.complete(authorized.sessionId)
                Log.d("SP_XAPP", "[TTS_REPLY] one-shot response accepted")
                speak(spokenText) {
                    // Companion hints cannot activate the microphone for another turn.
                    resumeWakeWord()
                }
            }
        }
    }
    // ── Broadcast receiver for schema replies from target apps ────────────────
    private val schemaReplyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == CommandRouter.ACTION_REPORT_SCHEMA) {
                val senderUid = if (android.os.Build.VERSION.SDK_INT >= 34) sentFromUid.takeIf { it >= 0 } else null
                commandRouter.acceptSchemaReply(
                    intent.getStringExtra(CommandRouter.EXTRA_SESSION_ID),
                    intent.getStringExtra(CommandRouter.EXTRA_REPLY_NONCE),
                    senderUid
                ) ?: return
                cancelCompanionReplyTimeout()
                val schemaJson = intent.getStringExtra(CommandRouter.EXTRA_SCHEMA_JSON)
                if (schemaJson.isNullOrBlank()) {
                    Log.w(TAG, "Approved companion returned an empty command schema")
                    speak("The approved app did not provide its commands.") { resumeWakeWord() }
                    return
                }
                Log.d(TAG, "Schema reply received")
                speak("Available commands: $schemaJson") { resumeWakeWord() }
            }
        }
    }
    // ── Broadcast receiver for widget "Next notification" button ──────────────
    private val nextNotifReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != WidgetPrefs.ACTION_NEXT_NOTIFICATION) return
            Log.d(TAG, "nextNotifReceiver: advance notif reader")
            if (notifReaderActive && notifReaderList.isNotEmpty() && beginConversation()) {
                notifReaderIndex++
                readCurrentNotification()
            }
        }
    }

    // ── Broadcast receiver for widget "Stop speaking" button ──────────────────
    private val stopSpeakingReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != WidgetPrefs.ACTION_STOP_SPEAKING) return
            stopSpeaking()
        }
    }

    private fun stopSpeaking() {
        Log.d(TAG, "Stop speaking and resume wake word")
        cancelCompanionInteraction()
        stopCommand()
        voiceInteractor.interrupt { resumeWakeWord() }
    }

    private fun cancelCompanionReplyTimeout() {
        companionReplyTimeout?.let(mainHandler::removeCallbacks)
        companionReplyTimeout = null
    }

    private fun cancelCompanionInteraction() {
        cancelCompanionReplyTimeout()
        if (::commandRouter.isInitialized) commandRouter.clearPendingReplies()
        companionRequest.clear()
    }

    private fun scheduleCompanionReplyTimeout() {
        cancelCompanionReplyTimeout()
        lateinit var timeout: Runnable
        timeout = Runnable {
            if (destroyed || companionReplyTimeout !== timeout) return@Runnable
            cancelCompanionInteraction()
            speak("The approved app did not respond. Open it and try again.") { resumeWakeWord() }
        }
        companionReplyTimeout = timeout
        mainHandler.postDelayed(timeout, CompanionRequestTracker.TIMEOUT_MS)
    }

    private fun companionUnavailable() {
        cancelCompanionInteraction()
        speak("Say a complete command with Grafium or Microcore. The approved app must be installed, updated, and signed with the same key.") {
            resumeWakeWord()
        }
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────
    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "onCreate()")
        DriveModeWidgetProvider.refreshAll(this)
        voiceInteractor = VoiceInteractor(
            this,
            onFailure = ::handleTtsFailure,
            onReady = { maybeStartListening() },
            createPlatformEngine = { listener ->
                // Preserve the service init callback while the shared engine owns
                // offline voice selection, speaking, and shutdown of this instance.
                ttsInitializationListener = listener
                val preferred = AndroidTtsEngine.preferredEnginePackage(this)
                if (preferred != null) {
                    tts = TextToSpeech(this, this, preferred)
                } else {
                    tts = TextToSpeech(this, this)
                }
                requireNotNull(tts)
            }
        )
        commandRouter = CommandRouter(applicationContext)
        commandRouter.refreshApps()
        weatherHandler = WeatherCommandHandler(applicationContext)
        navigationHandler = NavigationCommandHandler(applicationContext)
        driveTimeHandler = DriveTimeHandler(applicationContext)
        generalQueryHandler = GeneralQueryHandler(applicationContext)
        webAiSearchScraper  = WebAiSearchScraper(applicationContext)
        braveSearchHandler  = BraveSearchHandler(applicationContext)
        stockQueryHandler  = StockQueryHandler(applicationContext)
        musicHandler       = MusicCommandHandler(applicationContext)
        notifReaderHandler = NotificationReaderHandler(applicationContext)
        smsCommandHandler  = SmsCommandHandler(applicationContext)
        timeHandler        = TimeHandler()
        outlookHandler     = OutlookCommandHandler(applicationContext)
        val filter = IntentFilter().apply {
            addAction(CommandRouter.ACTION_TTS_REPLY)
        }
        androidx.core.content.ContextCompat.registerReceiver(
            this, ttsReplyReceiver, filter,
            androidx.core.content.ContextCompat.RECEIVER_EXPORTED
        )
        androidx.core.content.ContextCompat.registerReceiver(
            this, schemaReplyReceiver, IntentFilter(CommandRouter.ACTION_REPORT_SCHEMA),
            androidx.core.content.ContextCompat.RECEIVER_EXPORTED
        )
        androidx.core.content.ContextCompat.registerReceiver(
            this, nextNotifReceiver,
            IntentFilter(WidgetPrefs.ACTION_NEXT_NOTIFICATION),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )
        androidx.core.content.ContextCompat.registerReceiver(
            this, stopSpeakingReceiver,
            IntentFilter(WidgetPrefs.ACTION_STOP_SPEAKING),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )
        WidgetPrefs.getPrefs(this).registerOnSharedPreferenceChangeListener(settingsListener)
        microphone.addListener(microphoneListener)
        initSttEngine()
        initVoskModel()
    }

    private fun buildAssistantNotification(): android.app.Notification {
        val channelId = com.silentpulse.messenger.common.util.NotificationManagerImpl.DEFAULT_CHANNEL_ID
        val overlayMissing = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            !Settings.canDrawOverlays(this)
        if (speechFailure != null) {
            SpeechFailure.message(speechFailure!!)
        } else if (overlayMissing) {
            Log.w(TAG, "Overlay permission missing; Android 14+ background navigation launch will be blocked")
        }
        val overlayIntent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val overlayPendingIntent = PendingIntent.getActivity(
            this,
            700,
            overlayIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = androidx.core.app.NotificationCompat.Builder(this, channelId)
            .setContentTitle("SilentPulse Assistant")
            .setContentText(
                if (speechFailure != null) {
                    SpeechFailure.message(requireNotNull(speechFailure))
                } else if (overlayMissing) {
                    "Tap Enable overlay to allow background navigation launch"
                } else {
                    "Listening for wake word\u2026"
                }
            )
            .setSmallIcon(com.silentpulse.messenger.R.drawable.ic_assistant_black_24dp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(androidx.core.app.NotificationCompat.CATEGORY_SERVICE)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
            .setForegroundServiceBehavior(androidx.core.app.NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(if (overlayMissing) overlayPendingIntent else null)

        if (overlayMissing) {
            builder.addAction(0, "Enable overlay", overlayPendingIntent)
        }

        val stopSpeaking = PendingIntent.getBroadcast(
            this,
            701,
            Intent(WidgetPrefs.ACTION_STOP_SPEAKING).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        builder.addAction(0, "Stop reading", stopSpeaking)

        return builder.build()
    }

    private fun refreshAssistantNotification() {
        val notification = buildAssistantNotification()
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                startForeground(777, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(777, notification)
            }
        } catch (e: SecurityException) {
            // Android 14+ blocks microphone FGS when started from background
            // (e.g. after force-stop + widget toggle).  Gracefully stop instead of crashing.
            Log.e(TAG, "Cannot start microphone foreground service from background")
            stopSelf()
        } catch (e: IllegalStateException) {
            // Android 12+ reports the same restriction this way
            Log.e(TAG, "Foreground service start not allowed")
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "onStartCommand()")
        val sp = applicationContext.getSharedPreferences(
            "${applicationContext.packageName}_preferences", Context.MODE_PRIVATE
        )
        val enabled = sp.getBoolean("drive_mode_wake_word", false)
        val listen = intent?.action == ACTION_LISTEN
        if (!enabled && !listen) {
            Log.d(TAG, "Wake word disabled — stopping self")
            // Android ends the whole app if a service it started this way stops without showing its notification
            refreshAssistantNotification()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_REFRESH_ASSISTANT_NOTIFICATION) {
            Log.d(TAG, "Refreshing assistant notification")
        }
        refreshAssistantNotification()
        if (listen) {
            listenRequested = true
            if (announced) listenNow()
        }
        // START_STICKY: if the service is killed (crash, OOM), Android will
        // restart it automatically — preserving always-on wake word detection.
        return if (enabled) START_STICKY else START_NOT_STICKY
    }
    /**
     * Start listening only when both TTS *and* Vosk model are ready.
     * Whichever init (TTS via VoiceInteractor.onReady, or Vosk via onModelReady)
     * finishes last triggers the actual start.
     */
    private fun maybeStartListening() {
        if (destroyed) return
        ttsReady = ::voiceInteractor.isInitialized && voiceInteractor.isReady
        Log.d(TAG, "maybeStartListening() ttsReady=$ttsReady voskModelReady=$voskModelReady")
        if (announced) return
        if (ttsReady && voskModelReady) {
            announced = true
            speechFailure = null
            if (listenRequested) {
                listenNow()
                return
            }
            val word = WidgetPrefs.getWakeWord(this@VoiceAssistantService)
            if (beginConversation()) speak("Voice assistant ready. Say $word to activate.") { startWakeWordDetection() }
        }
    }

    private fun listenNow() {
        listenRequested = false
        if (destroyed) return
        speechFailure?.let { speak(SpeechFailure.message(it)) { resumeWakeWord() }; return }
        if (isListening) return
        cancelCompanionInteraction()
        voiceInteractor.interrupt()
        stopCommand()
        if (beginConversation()) speak("Yes?") { startSttOneShot() }
    }

    override fun onInit(status: Int) {
        if (destroyed) return
        val listener = ttsInitializationListener
        if (listener != null) {
            listener.onInit(status)
        } else {
            Log.e(TAG, "Offline TTS initialization callback is missing")
            handleTtsFailure("tts_init_failed")
        }
    }

    private fun handleTtsFailure(code: String) {
        if (destroyed) return
        speechFailure = code
        ttsReady = false
        isListening = false
        stopCommand()
        wakeWordDetector?.stop()
        cancelCompanionInteraction()
        refreshAssistantNotification()
    }
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        Log.d(TAG, "onDestroy()")
        destroyed = true
        microphone.removeListener(microphoneListener)
        stopCommand()
        cancelCompanionInteraction()
        // Cancel all pending postDelayed callbacks (error retries, etc.) before
        // any async engine teardown so they cannot re-enter after destroy.
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
        // The setting stays as the user left it: Android can stop the service for its own reasons.
        WidgetPrefs.getPrefs(this).unregisterOnSharedPreferenceChangeListener(settingsListener)
        WidgetPrefs.broadcastStateChanged(this)
        DriveModeWidgetProvider.refreshAll(this)
        // Tear down all engines — WebViews, STT, wake-word, TTS
        wakeWordDetector?.destroy()
        wakeWordDetector = null
        sttEngine?.shutdown()
        sttEngine = null
        voiceInteractor.destroy()
        tts = null
        ttsInitializationListener = null
        ttsReady = false
        companionRequest.clear()
        webAiSearchScraper.destroy()
        try { unregisterReceiver(ttsReplyReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(schemaReplyReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(nextNotifReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(stopSpeakingReceiver) } catch (_: Exception) {}
    }
    // ── Vosk model init ───────────────────────────────────────────────────────
    private fun initVoskModel() {
        wakeWordDetector = VoskWakeWordDetector(this,
            com.silentpulse.messenger.feature.drivemode.WidgetPrefs.getWakeWord(this))
        wakeWordDetector!!.init(
            onModelReady = {
                if (destroyed) return@init
                Log.d(TAG, "Vosk model ready")
                if (wakeWordDetector?.canHearWakeWord() == false) reportWakeWordFailure("wake_word_unknown") else {
                    voskModelReady = true
                    maybeStartListening()
                }
            },
            onModelError = {
                if (destroyed) return@init
                Log.e(TAG, "Vosk model failed")
                reportWakeWordFailure("wake_word_unavailable")
            }
        )
    }
    private fun reportWakeWordFailure(code: String) {
        speechFailure = code
        refreshAssistantNotification()
        if (microphone.holder == null) speak(SpeechFailure.message(code))
    }
    // ── Phase 1: Vosk keyword spotter (silent, no beeps, low CPU) ───────────
    private fun startWakeWordDetection() {
        waitingForWakeWord = false
        microphone.release(MicrophoneArbiter.User.ASSISTANT)
        if (destroyed || !voiceInteractor.isReady || !voskModelReady || speechFailure != null) return
        waitingForWakeWord = true
        if (microphone.holder != null) return
        Log.d(TAG, "Starting Vosk wake word detection")
        wakeWordDetector?.start(
            onDetected = { detection ->
                if (destroyed || !beginConversation()) return@start
                wakeWordFailures = 0
                sttRetryCount = 0
                answerWakeWord(detection)
            },
            onError = {
                if (destroyed) return@start
                // Another app may be using the microphone. Keep trying quietly, less and less often.
                val delay = (ERROR_RETRY_DELAY_MS shl wakeWordFailures.coerceAtMost(5)).coerceAtMost(MAX_RETRY_DELAY_MS)
                wakeWordFailures++
                mainHandler.removeCallbacks(retryWakeWord)
                mainHandler.postDelayed(retryWakeWord, delay)
            }
        )
    }
    private fun answerWakeWord(detection: VoskWakeWordDetector.Detection) {
        if (detection.command != null) {
            Log.d(TAG, "Wake word detected together with a command")
            routeCommand(detection.command)
        } else {
            Log.d(TAG, "Wake word detected — switching to STT")
            // Give an immediate audio cue so user knows to speak their command.
            speak("Yes?") { startSttOneShot() }
        }
    }

    private val retryWakeWord = Runnable { if (waitingForWakeWord) startWakeWordDetection() }

    /** Returns false when Drive Mode is talking to the user. The wake word is then heard again afterwards. */
    private fun beginConversation(): Boolean {
        waitingForWakeWord = !microphone.claim(MicrophoneArbiter.User.ASSISTANT)
        stopWakeWordDetection()
        return !waitingForWakeWord
    }

    private fun stopWakeWordDetection() {
        mainHandler.removeCallbacks(retryWakeWord)
        wakeWordDetector?.stop()
    }

    /** Wraps the callback of a slow request, so that its answer is dropped if the conversation has ended meanwhile. */
    private fun <T> whileCurrent(block: (T) -> Unit): (T) -> Unit {
        val started = conversation
        return { value -> if (!destroyed && conversation == started) block(value) }
    }
    private fun <A, B> whileCurrentPair(block: (A, B) -> Unit): (A, B) -> Unit {
        val started = conversation
        return { first, second -> if (!destroyed && conversation == started) block(first, second) }
    }
    private fun whileCurrentRun(block: () -> Unit): () -> Unit {
        val check = whileCurrent<Unit> { block() }
        return { check(Unit) }
    }

    private fun yieldToDriveMode() {
        stopWakeWordDetection()
        if (waitingForWakeWord) return
        // Drive Mode only takes over from a conversation that has gone on for too long
        cancelCompanionInteraction()
        stopCommand()
        voiceInteractor.interrupt()
        waitingForWakeWord = true
    }

    /** Ends command recognition and every unfinished conversation, so the next command starts afresh. */
    private fun stopCommand() {
        conversation++
        commandToken++
        isListening = false
        sttRetryCount = 0
        sttEngine?.stopListening()
        webAiSearchScraper.cancel()
        webConversation.waiting()
        confirmWorkflow?.reset()
        confirmWorkflow = null
        smsReadingList  = emptyList()
        smsReadingIndex = 0
        notifReaderActive = false
        notifReaderAwaitingReply = false
        notifReaderList = emptyList()
        outlookReadingActive = false
        outlookAwaitingReply = false
        outlookAwaitingForward = false
        waitingForWakeWord = false
        microphone.release(MicrophoneArbiter.User.ASSISTANT)
    }
    private fun resumeWakeWord() {
        // Started for one command by a button, with the wake word switched off.
        if (!destroyed && !WidgetPrefs.isVoiceAstEnabled(this)) {
            stopCommand()
            stopSelf()
            return
        }
        if (destroyed || !voiceInteractor.isReady || !voskModelReady || speechFailure != null) return
        Log.d(TAG, "Resuming Vosk wake word detection")
        stopCommand()
        startWakeWordDetection()
    }
    // ── Phase 2: One-shot SpeechRecognizer (single beep, then done) ─────────
    private fun initSttEngine() {
        Log.d(TAG, "Creating selected offline STT engine")
        sttEngine = appComponent.sttEngineFactory().create()
    }
    private fun startSttOneShot() {
        if (destroyed || isListening || !voiceInteractor.isReady || speechFailure != null) return
        val engine = sttEngine ?: run {
            Log.w(TAG, "startSttOneShot() ABORTED — no STT engine")
            speak("Speech recognition unavailable.") { resumeWakeWord() }
            return
        }
        if (!beginConversation()) return
        isListening = true
        val token = ++commandToken
        Log.d(TAG, "STT one-shot — listening for command")
        engine.startListening(
            onResult = { transcript ->
                if (destroyed || speechFailure != null || token != commandToken) return@startListening
                commandToken++
                isListening = false
                // Stop the engine immediately — kills the internal continuation
                // restart so it can't fire a spurious no_match error callback.
                engine.stopListening()
                Log.d(TAG, "STT result received")
                // Strip any leading the wake word in case the user said it again
                // or it bled over from the wake word.
                val command = transcript
                    .lowercase(Locale.getDefault())
                    .removePrefix(getWakeWord(this@VoiceAssistantService))
                    .trim()
                    .removeSuffix(".")
                    .trim()
                if (command.isNotEmpty()) {
                    sttRetryCount = 0
                    routeCommand(command)
                } else {
                    // User only said the wake word again or something unintelligible.
                    // Allow up to MAX_STT_RETRIES re-prompts then give up.
                    sttRetryCount++
                    if (sttRetryCount < MAX_STT_RETRIES) {
                        speak("I'm listening.") { startSttOneShot() }
                    } else {
                        cancelCompanionInteraction()
                        speak("Going back to wake word.") { resumeWakeWord() }
                    }
                }
            },
            onError = { errorCode ->
                if (destroyed || token != commandToken) return@startListening
                commandToken++
                isListening = false
                engine.stopListening()
                if (errorCode in listOf("no_match", "speech_timeout", "recognizer_busy")) {
                    sttRetryCount++
                    if (sttRetryCount < MAX_STT_RETRIES) {
                        Log.d(TAG, "STT $errorCode — retry $sttRetryCount/$MAX_STT_RETRIES")
                        speak("I didn't catch that. Try again.") { startSttOneShot() }
                    } else {
                        cancelCompanionInteraction()
                        Log.d(TAG, "STT $errorCode — max retries reached, resuming wake word")
                        speak("I didn't catch that. Say ${getWakeWord(this@VoiceAssistantService)} to try again.") {
                            resumeWakeWord()
                        }
                    }
                } else if (errorCode in MICROPHONE_ERRORS) {
                    cancelCompanionInteraction()
                    speak("The microphone isn't available right now. Say ${getWakeWord(this@VoiceAssistantService)} to try again.") {
                        resumeWakeWord()
                    }
                } else {
                    Log.e(TAG, "STT unavailable — waiting for user to correct settings")
                    speechFailure = errorCode
                    stopCommand()
                    cancelCompanionInteraction()
                    refreshAssistantNotification()
                    SpeechFailure.show(this@VoiceAssistantService, errorCode)
                    speak(SpeechFailure.message(errorCode)) {
                        // A button's one command: do not stay behind with the wake word off.
                        if (!WidgetPrefs.isVoiceAstEnabled(this)) resumeWakeWord()
                    }
                }
            }
        )
    }
    private fun routeCompanionCommand(command: String, lower: String): Boolean {
        val onlinePrefix = lower.startsWith("brave ") || lower.startsWith("bing ") ||
            lower.startsWith("being ") || lower.startsWith("leo ")
        val appManagement = Regex(
            "^(?:please\\s+)?(?:open|launch|start|close|quit|kill)\\s+" +
                "(?:the\\s+)?(?:grafium|micro\\s*core)(?:\\s+app)?[.!?]?$"
        ).matches(lower)
        if (onlinePrefix || appManagement) return false

        val route = commandRouter.route(command)
        val appDirected = route != null || commandRouter.isCompanionCommand(command)
        if (appDirected && (lower.contains("commands in") || lower.contains("what can") && lower.contains("do"))) {
            cancelCompanionInteraction()
            if (route == null) {
                speak("I'm not sure which approved app you mean.") { resumeWakeWord() }
            } else {
                val declared = commandRouter.declaredCommandPrefixes(route.targetPackage)
                if (declared.isNotEmpty()) {
                    // Grafium's signed manifest supplies safe help without its legacy schema broadcast.
                    speak("${route.appLabel} commands include: ${declared.distinct().take(12).joinToString(", ")}.") {
                        resumeWakeWord()
                    }
                } else {
                    speak("Asking ${route.appLabel} for its commands.") {
                        if (commandRouter.requestSchema(route.targetPackage)) scheduleCompanionReplyTimeout()
                        else companionUnavailable()
                    }
                }
            }
            return true
        }
        if (route != null) {
            cancelCompanionInteraction()
            val sessionId = companionRequest.begin(route.targetPackage, route.appLabel)
            speak("Sending to ${route.appLabel}.") {
                if (commandRouter.dispatch(route, sessionId)) {
                    Log.d("SP_XAPP", "[DISPATCH] command dispatched")
                    scheduleCompanionReplyTimeout()
                } else {
                    companionUnavailable()
                }
            }
            return true
        }
        if (appDirected) {
            if (commandRouter.isPrivateHealthCommand(command)) {
                speak("Health commands stay on your device. Say Microcore followed by a supported command.") {
                    resumeWakeWord()
                }
            } else {
                companionUnavailable()
            }
            return true
        }
        return false
    }

    // ── Command routing ───────────────────────────────────────────────────────
    private fun routeCommand(command: String) {
        Log.d(TAG, "Routing command")
        if (android.util.Log.isLoggable("SP_ROUTE", android.util.Log.VERBOSE)) {
            Log.v("SP_ROUTE", "[ROUTE] command received")
        }
        val c = command.lowercase(Locale.getDefault())
        // ── 0a. Confirm-send workflow intercept ────────────────────────────────────
        // Handles: notification reply confirmation, SMS compose confirmation.
        // Must come before the notifReader block because the workflow replaces
        // notifReaderAwaitingReply once the user has dictated the reply text.
        if (confirmWorkflow?.isActive == true) {
            confirmWorkflow!!.handleInput(command)
            return
        }
        // ── 0b. SMS reading mode intercept ─────────────────────────────────────
        if (smsReadingList.isNotEmpty() && smsReadingIndex > 0) {
            handleSmsReadingCommand(c)
            return
        }
        // ── 0c. Outlook reading mode intercept ─────────────────────────────────
        if (outlookReadingActive) {
            if (outlookAwaitingReply) handleOutlookReplyText(command)
            else if (outlookAwaitingForward) handleOutlookForwardRecipient(command)
            else handleOutlookReadingCommand(c)
            return
        }
        // ── 0. Notification reading mode intercept ────────────────
        if (notifReaderActive) {
            if (notifReaderAwaitingReply) handleNotifReplyText(command)
            else handleNotifReaderCommand(c)
            return
        }
        cancelCompanionInteraction()
        // App-directed journal/health text must be handled before weather/search
        // handlers, even when the approved companion is missing or outdated.
        if (routeCompanionCommand(command, c)) return
        // The rest of the sentence may contain words that belong to other commands
        WebQuestion.addressed(command)?.let { return handleWebRequest(it) }
        // ── 2. Built-in: time queries ──────────────────────────────────
        if (timeHandler.isTimeCommand(c)) {
            Log.d(TAG, "Time command detected")
            val response = timeHandler.getTimeResponse(command)
            speak(response) { resumeWakeWord() }
            return
        }
        // ── 3. Built-in: weather queries ─────────────────────────────────
        if (weatherHandler.isWeatherCommand(c)) {
            Log.d(TAG, "Weather command detected")
            val isCorridorQuery = Regex("(?:along|on)\\s+i-?\\d+").containsMatchIn(c)
            if (isCorridorQuery) {
                speak("Fetching corridor weather. Stand by.") {
                    weatherHandler.fetchAndSpeak(
                        command = c,
                        onResult  = whileCurrent { finalText -> speak(finalText) { resumeWakeWord() } },
                        onSegment = whileCurrent { cityText  -> speakQueued(cityText) }
                    )
                }
            } else {
                speak("Checking the weather. One moment.") {
                    weatherHandler.fetchAndSpeak(
                        command  = c,
                        onResult = whileCurrent { weatherText -> speak(weatherText) { resumeWakeWord() } }
                    )
                }
            }
            return
        }
        // ── 3. Built-in: stop navigation ────────────────────────────
        if (navigationHandler.isStopNavigationCommand(c)) {
            Log.d(TAG, "Stop navigation command detected")
            navigationHandler.stopNavigation(command, whileCurrentPair { text, onDone ->
                speak(text) { onDone?.invoke(); resumeWakeWord() }
            })
            return
        }
        // ── 3b. Built-in: current route ETA / arrival time ─────────────────
        if (navigationHandler.isEtaCommand(c)) {
            Log.d(TAG, "Nav ETA command detected")
            navigationHandler.handleEta(whileCurrentPair { text, onDone ->
                speak(text) { onDone?.invoke(); resumeWakeWord() }
            })
            return
        }
        // ── 4. Built-in: navigation / directions ───────────────────────
        if (navigationHandler.isNavigationCommand(c)) {
            Log.d(TAG, "Navigation command detected")
            navigationHandler.handleNavigation(command, whileCurrentPair { text, onDone ->
                Log.d(TAG, "Navigation speech callback received")
                speak(text) { onDone?.invoke(); resumeWakeWord() }
            })
            return
        }
        // ── 4. Built-in: drive time queries ────────────────────────────────
        if (driveTimeHandler.isDriveTimeCommand(c)) {
            Log.d(TAG, "Drive time command detected")
            speak("Calculating drive time. One moment.") {
                driveTimeHandler.fetchAndSpeak(c, whileCurrent { result ->
                    speak(result) { resumeWakeWord() }
                })
            }
            return
        }
        // ── 4b. Resume any media session ───────────────────────────────────────────
        if (musicHandler.isResumeCommand(c)) {
            musicHandler.resumeMedia()
            speak("Resuming.") { resumeWakeWord() }
            return
        }
        // ── 4c. Audiobook via Voice app ──────────────────────────────────────────────
        if (musicHandler.isBookCommand(c)) {
            speak("Opening your audiobook.") {
                musicHandler.handleBook(command, whileCurrent { result -> speak(result) { resumeWakeWord() } })
            }
            return
        }
        // ── 4d. Music playback via VLC ────────────────────────────────────────────────
        if (musicHandler.isMusicCommand(c)) {
            speak("Searching your music library.") {
                musicHandler.handlePlay(command, whileCurrent { result -> speak(result) { resumeWakeWord() } })
            }
            return
        }
        // ── 4e. Read notifications ───────────────────────────────────────────────────────
        if (notifReaderHandler.isReadNotificationsCommand(c)) {
            startNotificationReading()
            return
        }
        // ── 4f. Read unread emails only ─────────────────────────────────────
        if (notifReaderHandler.isReadEmailCommand(c)) {
            startEmailReading()
            return
        }
        // ── 4f½. Outlook login ─────────────────────────────────────────────
        if (outlookHandler.isOutlookLoginCommand(c)) {
            speak("Opening Outlook login.") {
                val intent = android.content.Intent(this, OutlookVerificationActivity::class.java)
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                resumeWakeWord()
            }
            return
        }
        // ── 4f¾. Read Outlook inbox ────────────────────────────────────────
        if (outlookHandler.isOutlookCommand(c)) {
            startOutlookReading()
            return
        }
        // ── 4g. Read unread SMS ──────────────────────────────────────────────
        if (smsCommandHandler.isReadSmsCommand(c)) {
            startSmsReading()
            return
        }
        // ── 4h. Send SMS / text someone ──────────────────────────────────────
        if (smsCommandHandler.isSendSmsCommand(c)) {
            handleSendSmsCommand(c)
            return
        }
        // ── 4. Built-in: "what apps can you talk to?" ───────────────────────
        if (c.contains("what apps") || c.contains("which apps") || c.contains("who can you talk to")) {
            commandRouter.refreshApps()
            val names = commandRouter.getAppNames()
            val text = if (names.isEmpty()) {
                "I don't see any assistant-capable apps installed."
            } else {
                "I can talk to: ${names.joinToString(", ")}."
            }
            speak(text) { resumeWakeWord() }
            return
        }
        // "How do I start a garden" opens no app, but "can you open maps" does
        val isQuestion = WebQuestion.looksLikeQuestion(command) && !Regex("^(?:can|could|would|will) you ").containsMatchIn(c)
        // ── 3. Built-in: help ────────────────────────────────────────────────
        if (c.contains("what can you do") || c.contains("available commands") || (c.contains("help") && !isQuestion)) {
            commandRouter.refreshApps()
            val names = commandRouter.getAppNames()
            val appList = if (names.isNotEmpty()) {
                " I can also talk to ${names.joinToString(", ")}. Say the app name in your command."
            } else ""
            speak("Here is what I can do. Navigation: say navigate to, or directions to, followed by a destination. Say stop navigation to end. Weather: say weather in a city, or what is the weather. Drive time: say how long to, followed by a destination. Music: say play music followed by a song or artist. Say resume to continue paused media. Audiobooks: say listen to book or open voice. Notifications and Email: say read my notifications, or read my email. Then say skip, reply, repeat, dismiss, or stop. Messaging: say read my SMS or read my texts to hear unread messages. Say send text to a contact name, or text a contact name, to compose and send a message. Say reply when reading a notification to reply with voice confirmation. Stock prices: say stock price followed by Microsoft, Apple, crude oil, gold, bitcoin, or a ticker. General questions: ask any what, who, where, when, or how question. Your next question can refer to the answer. Say new conversation to change the subject, or clear history to erase it. Apps: say open or close followed by an app name.$appList") {
                resumeWakeWord()
            }
            return
        }
        // ── 4a. Built-in: "close <app>" / "quit <app>" / "kill <app>" ──────────
        if (!isQuestion && (c.contains("close ") || c.contains("quit ") || c.contains("kill "))) {
            val appName = c
                .replace(Regex("^.*(close|quit|kill)\\s+"), "")
                .trim()
            if (appName.isNotEmpty()) {
                closeApp(appName)
                return
            }
        }
        // ── 4. Built-in: "open <app>" / "launch <app>" ───────────────────────
        if (!isQuestion && (c.contains("open ") || c.contains("launch ") || c.contains("start "))) {
            val appName = c
                .replace(Regex("^.*(open|launch|start)\\s+"), "")
                .trim()
            // Intercept "open/launch google maps" — launch Google Maps directly
            if (appName.contains("google maps") || appName == "google map") {
                val pm = packageManager
                val googleMapsPkg = "com.google.android.apps.maps"
                val mapsInstalled = try { pm.getPackageInfo(googleMapsPkg, 0); true }
                    catch (_: Exception) { false }
                if (mapsInstalled) {
                    val intent = pm.getLaunchIntentForPackage(googleMapsPkg)?.apply {
                        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    speak("Opening Google Maps.") {
                        try {
                            if (intent != null) {
                                val pi = android.app.PendingIntent.getActivity(
                                    this@VoiceAssistantService, 10, intent,
                                    android.app.PendingIntent.FLAG_IMMUTABLE or
                                    android.app.PendingIntent.FLAG_CANCEL_CURRENT
                                )
                                val opts = android.app.ActivityOptions.makeBasic().apply {
                                    setPendingIntentBackgroundActivityStartMode(
                                        android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                                    )
                                }
                                pi.send(this@VoiceAssistantService, 0, null, null, null, null, opts.toBundle())
                            }
                        } catch (e: Exception) { Log.e(TAG, "Google Maps open failed") }
                        resumeWakeWord()
                    }
                } else {
                    speak("Google Maps is not installed.") { resumeWakeWord() }
                }
                return
            }
            if (appName.isNotEmpty()) {
                launchApp(appName)
                return
            }
        }
        // ── 6b. Stock price query ───────────────────────────────────────────────
        if (stockQueryHandler.isStockQuery(c)) {
            Log.d(TAG, "Stock query detected")
            speak("Looking up the stock price.") {
                stockQueryHandler.fetchPrice(command, whileCurrent { answer ->
                    speak(answer) { resumeWakeWord() }
                })
            }
            return
        }
        // ── 7. General knowledge queries ──────────────────────────────────────
        // Anything that didn't match above — try Brave AI, fall back to DDG/Wikipedia
        // During a web conversation that includes "and his wife", which is no question on its own
        if (WebQuestion.looksLikeQuestion(command) || webConversation.isOpen) {
            Log.d(TAG, "General query — trying Brave AI")
            speak("Let me look that up.") {
                askWeb(command, WebAiSearchScraper.Source.LEO) {
                    Log.d(TAG, "No web answer — falling back to DuckDuckGo")
                    generalQueryHandler.fetchAndSpeak(command, whileCurrent { answer ->
                        speak(answer) { resumeWakeWord() }
                    })
                }
            }
            return
        }
        // ── 9. No app matched — tell the user ────────────────────────────────
        Log.d(TAG, "No app matched")
        speak("Sorry, I don't know how to handle that. Say open and an app name, or try an assistant command.") {
            resumeWakeWord()
        }
    }
    // ── Notification reading ───────────────────────────────────────────────
    private fun startNotificationReading() {
        Log.d(TAG, "startNotificationReading()")
        notifReaderList  = notifReaderHandler.fetchNotifications()
        notifReaderIndex = 0
        if (notifReaderList.isEmpty()) {
            speak("You have no notifications.") { resumeWakeWord() }
            return
        }
        notifReaderActive = true
        val count = notifReaderList.size
        val countSuffix = if (count > 1) "s" else ""
        speak("You have $count notification$countSuffix.") { readCurrentNotification() }
    }

    private fun startEmailReading() {
        Log.d(TAG, "startEmailReading()")
        notifReaderList  = notifReaderHandler.fetchEmailNotifications()
        notifReaderIndex = 0
        if (notifReaderList.isEmpty()) {
            speak("You have no unread emails.") { resumeWakeWord() }
            return
        }
        notifReaderActive = true
        val count = notifReaderList.size
        val countSuffix = if (count > 1) "s" else ""
        speak("You have $count unread email$countSuffix.") { readCurrentNotification() }
    }

    private fun readCurrentNotification() {
        Log.d(TAG, "readCurrentNotification() index=$notifReaderIndex/${notifReaderList.size}")
        if (notifReaderIndex >= notifReaderList.size) {
            Log.d(TAG, "notifReader: all done, no more notifications")
            notifReaderActive = false
            speak("No more notifications.") { resumeWakeWord() }
            return
        }
        val item   = notifReaderList[notifReaderIndex]
        val text   = notifReaderHandler.formatForSpeech(item, notifReaderIndex + 1, notifReaderList.size)
        val prompt = notifReaderHandler.promptForCommands(item)
        speak("$text. $prompt") { startSttOneShot() }
    }
    private fun handleNotifReaderCommand(c: String) {
        Log.d(TAG, "Notification command received; index=$notifReaderIndex/${notifReaderList.size}")
        val item = notifReaderList.getOrNull(notifReaderIndex)
        when {
            notifReaderHandler.isDismissCommand(c) -> {
                Log.d(TAG, "notifReader: DELETE")
                if (item != null) notifReaderHandler.dismiss(item.key)
                notifReaderIndex++
                speak("Deleted.") { readCurrentNotification() }
            }
            notifReaderHandler.isReplyCommand(c) -> {
                Log.d(TAG, "notifReader: REPLY (hasReplyAction=${item?.hasReplyAction})")
                if (item == null || !item.hasReplyAction) {
                    speak("This notification doesn't support replies. Say delete or repeat.") { startSttOneShot() }
                } else {
                    notifReaderAwaitingReply = true
                    speak("What would you like to say?") { startSttOneShot() }
                }
            }
            notifReaderHandler.isRepeatCommand(c) -> {
                Log.d(TAG, "notifReader: REPEAT")
                readCurrentNotification()
            }
            else -> {
                Log.d(TAG, "notifReader: UNRECOGNIZED command")
                val hint = if (item?.hasReplyAction == true)
                    "Say reply, delete, or repeat."
                else "Say delete or repeat."
                speak(hint) { startSttOneShot() }
            }
        }
    }
    private fun handleNotifReplyText(replyText: String) {
        Log.d(TAG, "Starting reply confirmation workflow")
        notifReaderAwaitingReply = false
        val item = notifReaderList.getOrNull(notifReaderIndex) ?: run {
            notifReaderActive = false; resumeWakeWord(); return
        }
        // Run confirm-send workflow instead of sending immediately.
        // The user already dictated the text; jump straight to the confirm prompt.
        confirmWorkflow = ConfirmSendWorkflow(
            speak   = ::speak,
            startStt = ::startSttOneShot,
            onSend  = { text ->
                confirmWorkflow = null
                val sent = notifReaderHandler.sendReply(item.key, text)
                notifReaderIndex++
                speak(if (sent) "Sent." else "Couldn't send the reply.") { readCurrentNotification() }
            },
            onCancel = {
                confirmWorkflow = null
                val prompt = notifReaderHandler.promptForCommands(item)
                speak("Reply cancelled. $prompt") { startSttOneShot() }
            }
        )
        confirmWorkflow!!.startWithText(item.title ?: "contact", replyText)
    }

    // ── SMS helpers ───────────────────────────────────────────────────────────

    /**
     * Reads all unread SMS messages aloud one by one, then resumes wake word.
     * No per-message voice commands (reading only — use "send text to [name]" to reply).
     */
    private fun startSmsReading() {
        val messages = smsCommandHandler.fetchUnreadSms()
        if (messages.isEmpty()) {
            speak("You have no unread text messages.") { resumeWakeWord() }
            return
        }
        smsReadingList  = messages
        smsReadingIndex = 0
        val count = messages.size
        val s = if (count > 1) "s" else ""
        speak("You have $count unread text message$s.") { readNextSms() }
    }

    private fun readNextSms() {
        if (smsReadingIndex >= smsReadingList.size) {
            speak("No more messages.") { resumeWakeWord() }
            return
        }
        val msg  = smsReadingList[smsReadingIndex++]
        val text = smsCommandHandler.formatSmsForSpeech(msg, smsReadingIndex, smsReadingList.size)
        speak(text) {
            smsCommandHandler.markAsRead(msg)  // mark read as soon as TTS finishes
            isListening = false  // ensure audio-focus release doesn't leave guard stuck
            startSttOneShot()
        }
    }

    private fun handleSmsReadingCommand(c: String) {
        val msg = smsReadingList.getOrNull(smsReadingIndex - 1)  // the just-read message
        when {
            c.contains("next") || c.contains("skip") -> readNextSms()
            c.contains("delete") || c.contains("remove") -> {
                if (msg != null && smsCommandHandler.deleteSms(msg)) {
                    speak("Deleted.") { readNextSms() }
                } else if (msg != null) {
                    speak("Couldn't delete. You may need to set SilentPulse as your default SMS app.") { readNextSms() }
                } else {
                    readNextSms()
                }
            }
            c.contains("stop") || c.contains("done") || c.contains("cancel") || c.contains("exit") -> {
                smsReadingList  = emptyList()
                smsReadingIndex = 0
                speak("Stopped.") { resumeWakeWord() }
            }
            c.contains("repeat") || c.contains("again") || c.contains("replay") -> {
                smsReadingIndex--
                readNextSms()
            }
            else -> speak("Say next, delete, repeat, or stop.") {
                isListening = false
                startSttOneShot()
            }
        }
    }

    // ── Outlook reading methods ───────────────────────────────────────────────

    private fun startOutlookReading() {
        if (!outlookHandler.isReady) {
            speak("You need to log in to Outlook first. Opening the login page now.") {
                val intent = android.content.Intent(this, OutlookVerificationActivity::class.java)
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                resumeWakeWord()
            }
            return
        }
        speak("Checking your Outlook inbox.") {}
        outlookHandler.fetchInbox(5, whileCurrent { emails ->
            if (emails.isEmpty()) {
                speak("I couldn't fetch your inbox. Your session may have expired. Try saying outlook again, or re-login.") { resumeWakeWord() }
                return@whileCurrent
            }
            outlookReadingList   = emails
            outlookReadingIndex  = 0
            outlookReadingActive = true
            val count = emails.size
            val s = if (count > 1) "s" else ""
            speak("You have $count email$s in your inbox.") { readNextOutlookEmail() }
        })
    }

    private fun readNextOutlookEmail() {
        if (outlookReadingIndex >= outlookReadingList.size) {
            outlookReadingActive = false
            speak("No more emails.") { resumeWakeWord() }
            return
        }
        val email = outlookReadingList[outlookReadingIndex]
        val text = outlookHandler.formatForSpeech(email, outlookReadingIndex + 1, outlookReadingList.size)
        val prompt = outlookHandler.promptForCommands()
        speak("$text $prompt") {
            isListening = false
            startSttOneShot()
        }
    }

    private fun handleOutlookReadingCommand(c: String) {
        Log.d(TAG, "Outlook command received; index=$outlookReadingIndex/${outlookReadingList.size}")
        val email = outlookReadingList.getOrNull(outlookReadingIndex)
        when {
            outlookHandler.isNextCommand(c) -> {
                outlookReadingIndex++
                readNextOutlookEmail()
            }
            outlookHandler.isDeleteCommand(c) -> {
                if (email != null) {
                    // Click into the email first, then delete
                    val report = whileCurrent<Boolean> { ok ->
                        outlookReadingIndex++
                        speak(if (ok) "Deleted." else "Couldn't delete.") {
                            outlookHandler.goBackToInbox(whileCurrentRun { readNextOutlookEmail() })
                        }
                    }
                    outlookHandler.readFullBody(email.index) { _ ->
                        outlookHandler.deleteCurrentEmail(report)
                    }
                } else {
                    outlookReadingIndex++
                    readNextOutlookEmail()
                }
            }
            outlookHandler.isReplyCommand(c) -> {
                outlookAwaitingReply = true
                speak("What would you like to reply?") { startSttOneShot() }
            }
            outlookHandler.isForwardCommand(c) -> {
                outlookAwaitingForward = true
                speak("Who would you like to forward this to?") { startSttOneShot() }
            }
            outlookHandler.isReadBodyCommand(c) -> {
                if (email != null) {
                    speak("Reading email.") {}
                    outlookHandler.readFullBody(email.index, whileCurrent { body ->
                        if (body != null) {
                            // Limit to first ~500 chars for TTS sanity
                            val trimmed = if (body.length > 500) body.take(500) + "... That's the summary." else body
                            speak(trimmed) {
                                speak(outlookHandler.promptForCommands()) {
                                    isListening = false
                                    startSttOneShot()
                                }
                            }
                        } else {
                            speak("I couldn't read the full email. ${outlookHandler.promptForCommands()}") {
                                isListening = false
                                startSttOneShot()
                            }
                        }
                    })
                } else {
                    speak("No email selected.") { readNextOutlookEmail() }
                }
            }
            outlookHandler.isRepeatCommand(c) -> readNextOutlookEmail()
            outlookHandler.isStopCommand(c) -> {
                outlookReadingActive = false
                outlookReadingList   = emptyList()
                outlookReadingIndex  = 0
                speak("Stopped.") { resumeWakeWord() }
            }
            else -> speak("Say next, reply, delete, forward, read, repeat, or stop.") {
                isListening = false
                startSttOneShot()
            }
        }
    }

    private fun handleOutlookReplyText(replyText: String) {
        outlookAwaitingReply = false
        val email = outlookReadingList.getOrNull(outlookReadingIndex) ?: run {
            outlookReadingActive = false; resumeWakeWord(); return
        }
        confirmWorkflow = ConfirmSendWorkflow(
            speak    = ::speak,
            startStt = ::startSttOneShot,
            onSend   = { text ->
                confirmWorkflow = null
                speak("Sending reply.") {}
                // Click email, then reply
                val report = whileCurrent<Boolean> { ok ->
                    outlookReadingIndex++
                    speak(if (ok) "Reply sent." else "Couldn't send the reply.") {
                        outlookHandler.goBackToInbox(whileCurrentRun { readNextOutlookEmail() })
                    }
                }
                outlookHandler.readFullBody(email.index) { _ ->
                    outlookHandler.replyToCurrentEmail(text, report)
                }
            },
            onCancel = {
                confirmWorkflow = null
                speak("Reply cancelled. ${outlookHandler.promptForCommands()}") {
                    isListening = false
                    startSttOneShot()
                }
            }
        )
        confirmWorkflow!!.startWithText(email.sender, replyText)
    }

    private fun handleOutlookForwardRecipient(recipientName: String) {
        outlookAwaitingForward = false
        val email = outlookReadingList.getOrNull(outlookReadingIndex) ?: run {
            outlookReadingActive = false; resumeWakeWord(); return
        }
        speak("Forwarding email from ${email.sender} to $recipientName.") {}
        val report = whileCurrent<Boolean> { ok ->
            outlookReadingIndex++
            speak(if (ok) "Forwarded." else "Couldn't forward.") {
                outlookHandler.goBackToInbox(whileCurrentRun { readNextOutlookEmail() })
            }
        }
        outlookHandler.readFullBody(email.index) { _ ->
            outlookHandler.forwardCurrentEmail(recipientName, report)
        }
    }

    /**
     * Resolves the contact from [command], then starts a [ConfirmSendWorkflow]
     * that asks the user to dictate and confirm the message before sending.
     */
    private fun handleSendSmsCommand(command: String) {
        val recipientName = smsCommandHandler.extractRecipientName(command)
        if (recipientName.isBlank()) {
            speak("Who would you like to message?") { resumeWakeWord() }
            return
        }
        val contact = smsCommandHandler.resolveContact(recipientName)
        if (contact == null) {
            speak("I couldn't find $recipientName in your contacts.") { resumeWakeWord() }
            return
        }
        Log.d(TAG, "SMS recipient resolved")
        confirmWorkflow = ConfirmSendWorkflow(
            speak    = ::speak,
            startStt = ::startSttOneShot,
            onSend   = { text ->
                confirmWorkflow = null
                val sent = smsCommandHandler.sendSms(contact.number, text)
                speak(if (sent) "Message sent to ${contact.name}." else "Failed to send the message.") {
                    resumeWakeWord()
                }
            },
            onCancel = {
                confirmWorkflow = null
                speak("Message cancelled.") { resumeWakeWord() }
            }
        )
        confirmWorkflow!!.start(contact.name, "What would you like to say to ${contact.name}?")
    }

    // ── App launcher ─────────────────────────────────────────────────────────
    /**
     * Fuzzy-match an app name from the user's speech against installed apps
     * and launch it.  Uses Levenshtein distance for tolerance.
     */
    private fun launchApp(spokenName: String) {
        val pm = packageManager
        val launchableApps = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
        )
        data class Match(val label: String, val packageName: String, val distance: Int)
        val target = spokenName.lowercase(Locale.getDefault())
        val matches = launchableApps.mapNotNull { ri ->
            val label = ri.loadLabel(pm).toString()
            val labelLower = label.lowercase(Locale.getDefault())
            // Exact substring match gets distance 0
            val dist = if (labelLower.contains(target) || target.contains(labelLower)) {
                0
            } else {
                levenshtein(target, labelLower)
            }
            // Only consider reasonable matches (distance <= 40% of target length)
            if (dist <= (target.length * 0.4).toInt().coerceAtLeast(3)) {
                Match(label, ri.activityInfo.packageName, dist)
            } else null
        }.sortedBy { it.distance }
        val best = matches.firstOrNull()
        if (best != null) {
            val launchIntent = pm.getLaunchIntentForPackage(best.packageName)
            if (launchIntent != null) {
                Log.d(TAG, "Launching matched app")
                speak("Opening ${best.label}.") {
                    startActivity(launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    resumeWakeWord()
                }
            } else {
                speak("Found ${best.label} but can't launch it.") { resumeWakeWord() }
            }
        } else {
            speak("I couldn't find an app called $spokenName.") { resumeWakeWord() }
        }
    }
    /**
     * Fuzzy-match an app by name, dismiss it to the home screen, then kill it.
     * killBackgroundProcesses only works on background processes, so we first
     * send the device home (which backgrounds the target app) and then kill it
     * after a short delay.  For navigation apps we also fire the notification
     * stop action so turn-by-turn guidance stops cleanly.
     */
    private fun closeApp(spokenName: String) {
        val pm = packageManager
        val launchableApps = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
        )
        data class Match(val label: String, val packageName: String, val distance: Int)
        val target = spokenName.lowercase(Locale.getDefault())
        val matches = launchableApps.mapNotNull { ri ->
            val label = ri.loadLabel(pm).toString()
            val labelLower = label.lowercase(Locale.getDefault())
            val dist = if (labelLower.contains(target) || target.contains(labelLower)) 0
                       else levenshtein(target, labelLower)
            if (dist <= (target.length * 0.4).toInt().coerceAtLeast(3))
                Match(label, ri.activityInfo.packageName, dist)
            else null
        }.sortedBy { it.distance }
        val best = matches.firstOrNull()
        if (best == null) {
            speak("I couldn't find an app called $spokenName.") { resumeWakeWord() }
            return
        }
        Log.d(TAG, "Closing matched app")
        val navPackages = setOf(
            "com.google.android.apps.maps",
            "net.osmand", "net.osmand.plus", "net.osmand.dev",
            "app.organicmaps", "app.organicmaps.debug"
        )
        val isNavApp = best.packageName in navPackages
        speak("Closing ${best.label}.") {
            if (isNavApp) {
                // Fire the notification Stop action — ends turn-by-turn guidance.
                com.silentpulse.messenger.feature.drivemode.SilentPulseNotificationListener
                    .fireStopNavAction(best.packageName)
            }
            // Go home — pushes whatever is foreground to the background.
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try { startActivity(homeIntent) } catch (_: Exception) {}
            // Attempt background kill for all apps after the home transition.
            // Works for most apps; silently no-ops for system-protected ones (e.g. Google Maps).
            android.os.Handler(mainLooper).postDelayed({
                val am = getSystemService(android.app.ActivityManager::class.java)
                am?.killBackgroundProcesses(best.packageName)
                Log.d(TAG, "Background stop requested")
            }, 800)
            resumeWakeWord()
        }
    }
    private fun levenshtein(a: String, b: String): Int {
        val dp = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) dp[i][0] = i
        for (j in 0..b.length) dp[0][j] = j
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                dp[i][j] = minOf(dp[i - 1][j] + 1, dp[i][j - 1] + 1, dp[i - 1][j - 1] + cost)
            }
        }
        return dp[a.length][b.length]
    }
    // -- TTS helper --

    /**
     * Speak [text] and optionally run [onDone] when the utterance finishes.
     * Delegates to [VoiceInteractor] which handles locale detection, queuing,
     * and the canonical stop+resume pattern.
     *
     * This is the SINGLE TTS entry point for the entire service.
     * Every code path (notification reader, SMS reader, confirm workflow,
     * navigation, weather, general queries) calls this method.
     */
    private fun speak(text: String, onDone: (() -> Unit)? = null) {
        Log.d(TAG, "TTS speech requested")
        voiceInteractor.speak(text, onDone ?: {})
    }

    /**
     * Enqueue a TTS utterance after whatever is already playing.
     * Used for corridor weather so each city segment is spoken in sequence.
     * AndroidTtsEngine.speak() uses QUEUE_ADD so this is a plain delegation.
     */
    private fun speakQueued(text: String) {
        voiceInteractor.speak(text)
    }

    /** Reads an answer from the web aloud while the page is still writing it. */
    private fun askWeb(query: String, source: WebAiSearchScraper.Source, onNothing: () -> Unit) {
        val followUp = webConversation.isOpen
        // Only Brave can continue. Its older conversation would not know what Bing was asked in between.
        if (source == WebAiSearchScraper.Source.LEO) webConversation.answering() else webConversation.end()
        val finish = {
            webConversation.waiting()
            resumeWakeWord()
        }
        webAiSearchScraper.ask(query, source, followUp, onText = whileCurrent { speakQueued(it) }, onEnd = whileCurrent { end ->
            when (end) {
                AnswerCollector.End.NONE -> {
                    webConversation.end()
                    onNothing()
                }
                // The answer is still being read, so this waits for its end
                AnswerCollector.End.COMPLETE -> speak(" ", finish)
                AnswerCollector.End.PARTIAL -> speak("The rest of the answer didn't arrive.", finish)
            }
        })
    }

    private fun handleWebRequest(request: WebQuestion.Request) {
        when (request) {
            is WebQuestion.Request.Clear -> clearWebSession(request.source)
            WebQuestion.Request.NewConversation -> {
                webConversation.end()
                speak("Okay, new conversation. What would you like to know?") { startSttOneShot() }
            }
            is WebQuestion.Request.Ask -> when (request.source) {
                WebAiSearchScraper.Source.LEO -> askBrave(request.question)
                WebAiSearchScraper.Source.BING -> askBing(request.question)
            }
        }
    }

    private fun clearWebSession(source: WebAiSearchScraper.Source) = when (source) {
        WebAiSearchScraper.Source.LEO -> speak("Clearing Brave history.") {
            webConversation.end()
            webAiSearchScraper.clearLeoSession(whileCurrentRun {
                speak("Brave history cleared.") { resumeWakeWord() }
            })
        }
        WebAiSearchScraper.Source.BING -> speak("Clearing Bing session.") {
            webAiSearchScraper.clearBingSession(whileCurrentRun {
                speak("Bing session cleared. Say bing followed by your question to start fresh.") { resumeWakeWord() }
            })
        }
    }

    private fun askBrave(question: String) = speak("Asking Brave.") {
        askWeb(question, WebAiSearchScraper.Source.LEO) {
            speak("Brave didn't have an answer. Try rephrasing or say brave clear to start fresh.") { resumeWakeWord() }
        }
    }

    private fun askBing(question: String) = speak("Asking Bing.") {
        askWeb(question, WebAiSearchScraper.Source.BING) {
            speak("Bing has no answer. Asking Brave.") {
                askWeb(question, WebAiSearchScraper.Source.LEO) {
                    if (braveSearchHandler.hasApiKey()) {
                        braveSearchHandler.search(question, whileCurrent { answer -> speak(answer) { resumeWakeWord() } })
                    } else {
                        speak("I couldn't find an answer for that. Try rephrasing your question.") { resumeWakeWord() }
                    }
                }
            }
        }
    }
}
