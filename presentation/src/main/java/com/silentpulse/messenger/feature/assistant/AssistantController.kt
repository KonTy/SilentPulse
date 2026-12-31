package com.silentpulse.messenger.feature.assistant

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.jakewharton.rxbinding2.view.clicks
import com.jakewharton.rxbinding2.widget.checkedChanges
import com.silentpulse.cohere.CohereModel
import com.silentpulse.messenger.R
import com.silentpulse.messenger.feature.drivemode.DriveModeWidgetProvider
import com.silentpulse.messenger.feature.drivemode.VoiceServices
import com.silentpulse.messenger.feature.drivemode.WidgetPrefs
import com.silentpulse.messenger.feature.drivemode.SpeechFailure
import com.silentpulse.messenger.common.base.QkController
import com.silentpulse.messenger.common.util.FilePicker
import com.silentpulse.messenger.injection.appComponent
import com.silentpulse.messenger.util.Preferences
import com.uber.autodispose.android.lifecycle.scope
import com.uber.autodispose.autoDispose
import io.reactivex.android.schedulers.AndroidSchedulers
import io.reactivex.schedulers.Schedulers
import java.io.File
import javax.inject.Inject

class AssistantController : QkController<AssistantView, AssistantState, AssistantPresenter>(), AssistantView {

    // ── Top toggle – Enable Offline Assistant ────────────────────────────────
    private val assistantEnableSwitch: SwitchCompat  get() = rootView!!.findViewById(R.id.assistantEnableSwitch)

    // ── Card 2 – STT ─────────────────────────────────────────────────────────
    private val sttCard: MaterialCardView         get() = rootView!!.findViewById(R.id.sttCard)
    private val sttEngineToggle: MaterialButtonToggleGroup get() = rootView!!.findViewById(R.id.sttEngineToggle)
    private val googleSttSection: LinearLayout    get() = rootView!!.findViewById(R.id.googleSttSection)
    private val voskSection: LinearLayout         get() = rootView!!.findViewById(R.id.voskSection)
    private val voskDownloadRow: LinearLayout     get() = rootView!!.findViewById(R.id.voskDownloadRow)
    private val voskImportRow: LinearLayout       get() = rootView!!.findViewById(R.id.voskImportRow)
    private val voskModelRow: LinearLayout        get() = rootView!!.findViewById(R.id.voskModelRow)
    private val voskModelSummary: TextView        get() = rootView!!.findViewById(R.id.voskModelSummary)
    private val whisperSelection: TextView        get() = rootView!!.findViewById(R.id.whisperSelection)
    private val cohereSection: LinearLayout get() = rootView!!.findViewById(R.id.cohereSection)
    private val cohereDownloadRow: LinearLayout get() = rootView!!.findViewById(R.id.cohereDownloadRow)
    private val cohereImportRow: LinearLayout get() = rootView!!.findViewById(R.id.cohereImportRow)
    private val cohereModelSummary: TextView get() = rootView!!.findViewById(R.id.cohereModelSummary)
    private var renderingEngineSelection = false

    // ── Card 3 – TTS ─────────────────────────────────────────────────────────
    private val ttsCard: MaterialCardView         get() = rootView!!.findViewById(R.id.ttsCard)
    private val ttsEngineToggle: MaterialButtonToggleGroup get() = rootView!!.findViewById(R.id.ttsEngineToggle)
    private val googleTtsSection: LinearLayout    get() = rootView!!.findViewById(R.id.googleTtsSection)
    private val kokoroSection: LinearLayout       get() = rootView!!.findViewById(R.id.kokoroSection)
    private val kokoroDownloadRow: LinearLayout   get() = rootView!!.findViewById(R.id.kokoroDownloadRow)
    private val kokoroImportRow: LinearLayout     get() = rootView!!.findViewById(R.id.kokoroImportRow)
    private val kokoroModelRow: LinearLayout      get() = rootView!!.findViewById(R.id.kokoroModelRow)
    private val kokoroModelSummary: TextView      get() = rootView!!.findViewById(R.id.kokoroModelSummary)
    private val kokoroSpeakerRow: LinearLayout    get() = rootView!!.findViewById(R.id.kokoroSpeakerRow)
    private val kokoroSpeakerSummary: TextView    get() = rootView!!.findViewById(R.id.kokoroSpeakerSummary)
    private val kokoroSpeedRow: LinearLayout      get() = rootView!!.findViewById(R.id.kokoroSpeedRow)
    private val kokoroSpeedSummary: TextView      get() = rootView!!.findViewById(R.id.kokoroSpeedSummary)

    // ── Card 4 – Behavior ────────────────────────────────────────────────────
    private val behaviorCard: MaterialCardView    get() = rootView!!.findViewById(R.id.behaviorCard)
    private val changeKeywordRow: LinearLayout    get() = rootView!!.findViewById(R.id.changeKeywordRow)
    private val currentKeywordSummary: TextView   get() = rootView!!.findViewById(R.id.currentKeywordSummary)
    private val voiceReplySwitch: SwitchCompat    get() = rootView!!.findViewById(R.id.voiceReplySwitch)
    private val timeoutRow: LinearLayout          get() = rootView!!.findViewById(R.id.timeoutRow)
    private val timeoutSummary: TextView          get() = rootView!!.findViewById(R.id.timeoutSummary)
    private val retryRow: LinearLayout            get() = rootView!!.findViewById(R.id.retryRow)
    private val retrySummary: TextView            get() = rootView!!.findViewById(R.id.retrySummary)
    private val announcementsRow: LinearLayout    get() = rootView!!.findViewById(R.id.announcementsRow)
    private val announcementsSummary: TextView    get() = rootView!!.findViewById(R.id.announcementsSummary)

    @Inject override lateinit var presenter: AssistantPresenter
    @Inject lateinit var context: Context
    @Inject lateinit var prefs: Preferences

    init {
        appComponent.inject(this)
        layoutRes = R.layout.assistant_controller
    }

    override fun onAttach(view: View) {
        super.onAttach(view)
        presenter.bindIntents(this)
        setTitle(R.string.title_offline_assistant)
        showBackButton(true)

        // ── Top toggle: Enable Offline Assistant ─────────────────────────────

        assistantEnableSwitch.checkedChanges()
            .skipInitialValue()
            .autoDispose(scope())
            .subscribe { enabled ->
                if (enabled) {
                    if (androidx.core.content.ContextCompat.checkSelfPermission(
                            context, android.Manifest.permission.RECORD_AUDIO
                        ) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        activity?.let {
                            androidx.core.app.ActivityCompat.requestPermissions(
                                it, arrayOf(android.Manifest.permission.RECORD_AUDIO), 444
                            )
                        }
                        assistantEnableSwitch.isChecked = false
                        return@subscribe
                    }
                    if (!checkVoiceAssistantPrerequisites()) {
                        assistantEnableSwitch.isChecked = false
                        return@subscribe
                    }
                    prefs.driveModeWakeWordEnabled.set(true)
                    VoiceServices.start(context, VoiceAssistantService::class.java)
                } else {
                    prefs.driveModeWakeWordEnabled.set(false)
                    context.stopService(Intent(context, VoiceAssistantService::class.java))
                }
                WidgetPrefs.broadcastStateChanged(context)
                DriveModeWidgetProvider.refreshAll(context)
            }

        // ── Card 2: STT engine toggle ─────────────────────────────────────────

        sttEngineToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || renderingEngineSelection) return@addOnButtonCheckedListener
            val engine = when (checkedId) {
                R.id.sttBtnVosk -> "vosk"
                R.id.sttBtnWhisper -> "whisper"
                R.id.sttBtnCohere -> "cohere"
                else             -> "android"
            }
            prefs.driveModeSttEngine.set(engine)
            googleSttSection.isVisible = (engine == "android")
            voskSection.isVisible      = (engine == "vosk")
            whisperSelection.isVisible = (engine == "whisper")
            cohereSection.isVisible    = (engine == "cohere")
        }

        cohereDownloadRow.clicks()
            .autoDispose(scope())
            .subscribe {
                startActivity(Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://huggingface.co/handy-computer/cohere-transcribe-2.0-nano-gguf/tree/main")))
            }

        cohereImportRow.clicks()
            .autoDispose(scope())
            .subscribe { startActivityForResult(FilePicker.open(), RC_COHERE_MODEL) }

        voskDownloadRow.clicks()
            .autoDispose(scope())
            .subscribe {
                startActivity(Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://alphacephei.com/vosk/models")))
            }

        voskImportRow.clicks()
            .autoDispose(scope())
            .subscribe { openZipPicker(RC_VOSK_ZIP) }

        voskModelRow.clicks()
            .autoDispose(scope())
            .subscribe { showVoskModelPicker() }

        // ── Card 3: TTS engine toggle ─────────────────────────────────────────

        ttsEngineToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || renderingEngineSelection) return@addOnButtonCheckedListener
            val engine = when (checkedId) {
                R.id.ttsBtnKokoro -> "kokoro"
                else              -> "android"
            }
            if (engine == "kokoro" && prefs.driveModeTtsEngine.get() != "kokoro") {
                SpeechFailure.show(context, "kokoro_privacy_unavailable")
                renderEngineChoice(ttsEngineToggle, R.id.ttsBtnAndroid)
                return@addOnButtonCheckedListener
            }
            prefs.driveModeTtsEngine.set(engine)
            googleTtsSection.isVisible = (engine == "android")
            kokoroSection.isVisible    = (engine == "kokoro")
        }

        kokoroDownloadRow.clicks()
            .autoDispose(scope())
            .subscribe {
                startActivity(Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://github.com/thewh1teagle/kokoro-onnx/releases")))
            }

        kokoroImportRow.clicks()
            .autoDispose(scope())
            .subscribe { openZipPicker(RC_KOKORO_ZIP) }

        kokoroModelRow.clicks()
            .autoDispose(scope())
            .subscribe { showKokoroModelPicker() }

        kokoroSpeakerRow.clicks()
            .autoDispose(scope())
            .subscribe { showKokoroSpeakerPicker(prefs.driveModeKokoroSpeakerId.get()) }

        kokoroSpeedRow.clicks()
            .autoDispose(scope())
            .subscribe { showKokoroSpeedPicker(prefs.driveModeKokoroSpeed.get()) }

        listOf(kokoroDownloadRow, kokoroImportRow, kokoroModelRow, kokoroSpeakerRow, kokoroSpeedRow)
            .forEach { it.isVisible = false }

        // ── Card 4: Behavior ─────────────────────────────────────────────────

        voiceReplySwitch.checkedChanges()
            .skipInitialValue()
            .autoDispose(scope())
            .subscribe { prefs.driveModeVoiceReplyEnabled.set(it) }

        timeoutRow.clicks()
            .autoDispose(scope())
            .subscribe { showTimeoutPicker(prefs.driveModeReplyTimeoutSecs.get()) }

        retryRow.clicks()
            .autoDispose(scope())
            .subscribe { showRetryLimitPicker(prefs.driveModeMaxSttRetries.get()) }

        announcementsRow.clicks()
            .autoDispose(scope())
            .subscribe { showAnnouncementsLimitPicker(prefs.driveModeMaxAnnouncements.get()) }

        changeKeywordRow.clicks()
            .autoDispose(scope())
            .subscribe { showChangeKeywordDialog() }
    }

    private fun renderEngineChoice(group: MaterialButtonToggleGroup, id: Int) {
        if (group.checkedButtonId == id) return
        renderingEngineSelection = true
        try {
            group.check(id)
        } finally {
            renderingEngineSelection = false
        }
    }

    override fun render(state: AssistantState) {
        val enabled = state.driveModeWakeWordEnabled

        // Top toggle
        assistantEnableSwitch.isChecked = enabled

        // Cards 2–4 visible iff assistant enabled
        sttCard.isVisible      = enabled
        ttsCard.isVisible      = enabled
        behaviorCard.isVisible = enabled

        if (enabled) {
            // STT engine
            val sttBtnToCheck = when (state.sttEngine) {
                "vosk" -> R.id.sttBtnVosk
                "whisper" -> R.id.sttBtnWhisper
                "cohere" -> R.id.sttBtnCohere
                else -> R.id.sttBtnGoogle
            }
            rootView!!.findViewById<View>(R.id.sttBtnWhisper).isEnabled =
                state.sttEngine == "whisper" || File(prefs.driveModeWhisperModelPath.get()).isFile
            renderEngineChoice(sttEngineToggle, sttBtnToCheck)
            googleSttSection.isVisible = state.sttEngine == "android"
            voskSection.isVisible      = state.sttEngine == "vosk"
            whisperSelection.isVisible = state.sttEngine == "whisper"
            cohereSection.isVisible    = state.sttEngine == "cohere"
            cohereModelSummary.text = when {
                !CohereModel.isSupported -> context.getString(R.string.speech_cohere_unsupported)
                state.cohereModelName.isEmpty() -> context.getString(R.string.speech_cohere_no_model)
                else -> state.cohereModelName
            }
            voskModelSummary.text = state.voskModelName

            // TTS engine
            val ttsIsKokoro = state.ttsEngine == "kokoro"
            val ttsBtnToCheck = if (ttsIsKokoro) R.id.ttsBtnKokoro else R.id.ttsBtnAndroid
            renderEngineChoice(ttsEngineToggle, ttsBtnToCheck)
            googleTtsSection.isVisible = !ttsIsKokoro
            kokoroSection.isVisible    = ttsIsKokoro

            if (ttsIsKokoro) {
                kokoroModelSummary.text = state.kokoroModelName
                val spkId = prefs.driveModeKokoroSpeakerId.get()
                kokoroSpeakerSummary.text = "Voice $spkId"
                val speed = prefs.driveModeKokoroSpeed.get().toFloatOrNull() ?: 1.0f
                kokoroSpeedSummary.text = "%.1f\u00d7".format(speed) + if (speed == 1.0f) " (normal)" else ""
            }

            // Behavior
            val currentWord = WidgetPrefs.getWakeWord(context)
            showKeyword(currentWord)

            voiceReplySwitch.isChecked = state.driveModeVoiceReplyEnabled
            timeoutRow.isVisible       = state.driveModeVoiceReplyEnabled
            timeoutSummary.text        = state.driveModeTimeoutSummary
            retryRow.isVisible         = state.driveModeVoiceReplyEnabled
            retrySummary.text          = state.driveModeMaxRetriesSummary

            val maxAnn = prefs.driveModeMaxAnnouncements.get()
            announcementsSummary.text = if (maxAnn == 1) "1 time" else "$maxAnn times"
        }
    }

    // ── File picker ──────────────────────────────────────────────────────────

    private fun openZipPicker(requestCode: Int) {
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                // Accept zip files across different MIME types
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                    "application/zip",
                    "application/x-zip-compressed",
                    "application/octet-stream"
                ))
            },
            requestCode
        )
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != android.app.Activity.RESULT_OK) return
        val uri = data?.data ?: return

        when (requestCode) {
            RC_VOSK_ZIP -> importModelAsync(uri, "vosk") { path ->
                prefs.driveModeVoskModelPath.set(path)
                Toast.makeText(context, "Vosk model imported", Toast.LENGTH_SHORT).show()
            }
            RC_COHERE_MODEL -> importCohereModel(uri)
            RC_KOKORO_ZIP -> importModelAsync(uri, "kokoro") { path ->
                prefs.driveModeKokoroModelDir.set(path)
                Toast.makeText(context, "Kokoro model imported", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun importCohereModel(uri: Uri) {
        val ctx = context
        Toast.makeText(ctx, R.string.speech_cohere_importing, Toast.LENGTH_LONG).show()
        // Not bound to this screen, because leaving it should not lose a long import
        io.reactivex.Single
            .fromCallable { ModelImporter.importFile(ctx, uri, "cohere") { CohereModel(it).close() } }
            .subscribeOn(Schedulers.io())
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe({ file ->
                prefs.driveModeCohereModelPath.set(file.absolutePath)
                Toast.makeText(ctx, R.string.speech_cohere_imported, Toast.LENGTH_SHORT).show()
            }, {
                Toast.makeText(ctx, R.string.speech_cohere_import_failed, Toast.LENGTH_LONG).show()
            })
    }

    /**
     * Extract zip on a background thread, then set the pref and show a toast on main thread.
     */
    private fun importModelAsync(uri: Uri, subDir: String, onDone: (String) -> Unit) {
        val ctx = context
        Toast.makeText(ctx, "Importing model…", Toast.LENGTH_SHORT).show()
        io.reactivex.Observable
            .fromCallable { ModelImporter.importZip(ctx, uri, subDir) }
            .subscribeOn(Schedulers.io())
            .observeOn(AndroidSchedulers.mainThread())
            .autoDispose(scope())
            .subscribe({ path ->
                if (path != null) {
                    onDone(path)
                } else {
                    Toast.makeText(ctx, "Import failed — check the file is a valid .zip", Toast.LENGTH_LONG).show()
                }
            }, { e ->
                Toast.makeText(ctx, "Import error: ${e.message}", Toast.LENGTH_LONG).show()
            })
    }

    // ── Vosk model picker ────────────────────────────────────────────────────

    private fun showVoskModelPicker() {
        val ctx = activity ?: return
        val models = ModelImporter.listModels(context, "vosk")
        if (models.isEmpty()) {
            MaterialAlertDialogBuilder(ctx)
                .setTitle("Vosk Models")
                .setMessage("No Vosk models imported yet.\n\nTap 'Browse Vosk models' to download one, then use 'Import model (.zip)' to install it.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val currentPath = prefs.driveModeVoskModelPath.get()
        val labels = models.map { it.first }.toTypedArray()
        val currentIndex = models.indexOfFirst { it.second == currentPath }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(ctx)
            .setTitle("Select Vosk Model")
            .setSingleChoiceItems(labels, currentIndex) { dialog, which ->
                prefs.driveModeVoskModelPath.set(models[which].second)
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ── Kokoro model picker ──────────────────────────────────────────────────

    private fun showKokoroModelPicker() {
        val ctx = activity ?: return
        val models = ModelImporter.listModels(context, "kokoro")
        if (models.isEmpty()) {
            MaterialAlertDialogBuilder(ctx)
                .setTitle("Kokoro Voice Models")
                .setMessage("No Kokoro models imported yet.\n\nTap 'Browse Kokoro voices' to download one, then use 'Import voice model (.zip)' to install it.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val currentPath = prefs.driveModeKokoroModelDir.get()
        val labels = models.map { it.first }.toTypedArray()
        val currentIndex = models.indexOfFirst { it.second == currentPath }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(ctx)
            .setTitle("Select Kokoro Voice")
            .setSingleChoiceItems(labels, currentIndex) { dialog, which ->
                prefs.driveModeKokoroModelDir.set(models[which].second)
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ── Kokoro speaker picker ─────────────────────────────────────────────────

    private fun showKokoroSpeakerPicker(current: Int) {
        val ctx = activity ?: return
        // kokoro-en-v0_19 has 10 speakers (0-9)
        val labels = (0..9).map { "Voice $it" }.toTypedArray()
        MaterialAlertDialogBuilder(ctx)
            .setTitle("Select Speaker")
            .setSingleChoiceItems(labels, current.coerceIn(0, 9)) { dialog, which ->
                prefs.driveModeKokoroSpeakerId.set(which)
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ── Kokoro speed picker ───────────────────────────────────────────────────

    private fun showKokoroSpeedPicker(current: String) {
        val ctx = activity ?: return
        val speeds = arrayOf("0.7", "0.85", "1.0", "1.1", "1.2", "1.4", "1.6")
        val labels = arrayOf("0.7\u00d7 (slow)", "0.85\u00d7", "1.0\u00d7 (normal)",
            "1.1\u00d7", "1.2\u00d7", "1.4\u00d7", "1.6\u00d7 (fast)")
        val currentIndex = speeds.indexOfFirst { it == current }.coerceAtLeast(2)
        MaterialAlertDialogBuilder(ctx)
            .setTitle("Speech Speed")
            .setSingleChoiceItems(labels, currentIndex) { dialog, which ->
                prefs.driveModeKokoroSpeed.set(speeds[which])
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ── Shared pickers (kept from original) ─────────────────────────────────

    override fun showTimeoutPicker(currentSecs: Int) {
        val labels = context.resources.getStringArray(R.array.drive_mode_timeout_labels)
        val values = context.resources.getIntArray(R.array.drive_mode_timeout_values)
        val currentIndex = values.indexOfFirst { it == currentSecs }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(activity!!)
            .setTitle(R.string.settings_drive_mode_timeout_title)
            .setSingleChoiceItems(labels, currentIndex) { dialog, which ->
                prefs.driveModeReplyTimeoutSecs.set(values[which])
                dialog.dismiss()
            }
            .setNegativeButton(R.string.button_cancel, null)
            .show()
    }

    override fun showRetryLimitPicker(currentRetries: Int) {
        val labels = arrayOf("No retries", "1 retry", "2 retries", "3 retries", "5 retries")
        val values = intArrayOf(0, 1, 2, 3, 5)
        val currentIndex = values.indexOfFirst { it == currentRetries }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(activity!!)
            .setTitle(R.string.settings_drive_mode_retry_title)
            .setSingleChoiceItems(labels, currentIndex) { dialog, which ->
                prefs.driveModeMaxSttRetries.set(values[which])
                dialog.dismiss()
            }
            .setNegativeButton(R.string.button_cancel, null)
            .show()
    }

    override fun showTtsEnginePicker(current: String) {
        // Deprecated — engine is now selected via inline toggle in the TTS card.
        // This method is kept to satisfy the AssistantView interface contract.
    }

    private fun showAnnouncementsLimitPicker(currentMax: Int) {
        val labels = arrayOf("1 time (no repeat)", "2 times", "3 times", "5 times", "Unlimited")
        val values = intArrayOf(1, 2, 3, 5, 999)
        val currentIndex = values.indexOfFirst { it == currentMax }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(activity!!)
            .setTitle("Max repeats per message")
            .setSingleChoiceItems(labels, currentIndex) { dialog, which ->
                prefs.driveModeMaxAnnouncements.set(values[which])
                dialog.dismiss()
            }
            .setNegativeButton(R.string.button_cancel, null)
            .show()
    }

    // ── Notification access ──────────────────────────────────────────────────
    private fun showChangeKeywordDialog() {
        val ctx = activity ?: return
        val input = android.widget.EditText(ctx).apply {
            val current = WidgetPrefs.getWakeWord(context)
            setText(current)
            hint = "e.g. computer, jarvis, hey"
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            setPadding(48, 32, 48, 8)
            selectAll()
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle("Change trigger word")
            .setMessage("Choose a longer English word that rarely comes up in conversation. Invented words and names may not be recognised.")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val word = WakeWordMatcher.normalize(input.text.toString())
                if (!WakeWordMatcher.isUsable(word)) {
                    Toast.makeText(ctx, "Use a word of at least 3 letters, without digits or symbols", Toast.LENGTH_LONG).show()
                } else {
                    WakeWordVocabulary.check(ctx, word) { unknown ->
                        if (activity == null || activity!!.isFinishing) return@check
                        if (unknown.isNullOrEmpty()) saveKeyword(word) else showUnknownKeyword(unknown)
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showUnknownKeyword(unknown: List<String>) {
        MaterialAlertDialogBuilder(activity ?: return)
            .setTitle("SilentPulse can’t hear that word")
            .setMessage("The offline speech model doesn’t know ‘${unknown.joinToString(" ")}’, so it would never respond. Your trigger word hasn’t changed.")
            .setPositiveButton("Choose another") { _, _ -> showChangeKeywordDialog() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showKeyword(word: String) {
        currentKeywordSummary.text = "Current word: $word"
    }

    private fun saveKeyword(word: String) {
        WidgetPrefs.setWakeWord(context, word)
        if (view != null) showKeyword(word)

        // Restart the service if it’s running so it picks up the new word
        VoiceServices.stop(context, VoiceAssistantService::class.java)
        if (prefs.driveModeWakeWordEnabled.get()) VoiceServices.start(context, VoiceAssistantService::class.java)
        Toast.makeText(context, "Trigger word set to ‘$word’", Toast.LENGTH_SHORT).show()
    }
    // ── Voice assistant prerequisites check ────────────────────────────────

    /**
     * Checks that all apps required for the voice assistant are installed.
     * Shows a dialog with an "Install" button (opens the user's default store)
     * if anything is missing. Returns true only when all prerequisites are met.
     */
    private fun checkVoiceAssistantPrerequisites(): Boolean {
        data class Dep(val label: String, val packageId: String)
        val required = listOf(
            Dep("Google Text-to-Speech", "com.google.android.tts")
        )
        val missing = required.filter { dep ->
            try {
                context.packageManager.getPackageInfo(dep.packageId, 0)
                false
            } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                true
            }
        }
        if (missing.isEmpty()) return true

        val ctx = activity ?: return true // no window to show dialog — allow anyway
        val bulletList = missing.joinToString(separator = "\n") { "  \u2022 ${it.label}" }
        val message = "The voice assistant needs the following app(s) to work:\n\n" +
                bulletList +
                "\n\nTap \"Install\" to open the app store, then come back and enable the assistant."

        MaterialAlertDialogBuilder(ctx)
            .setTitle("Missing requirement")
            .setMessage(message)
            .setPositiveButton("Install") { _, _ -> openInStore(missing.first().packageId) }
            .setNegativeButton("Cancel", null)
            .show()
        return false
    }

    /** Opens [packageId] in the device's default app store (Aurora, Play, etc.). */
    private fun openInStore(packageId: String) {
        val marketUri = Uri.parse("market://details?id=$packageId")
        val webUri    = Uri.parse("https://play.google.com/store/apps/details?id=$packageId")
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, marketUri))
        } catch (_: android.content.ActivityNotFoundException) {
            context.startActivity(Intent(Intent.ACTION_VIEW, webUri))
        }
    }

    companion object {
        private const val RC_VOSK_ZIP   = 1003
        private const val RC_KOKORO_ZIP = 1004
        private const val RC_COHERE_MODEL = 1005
    }
}
