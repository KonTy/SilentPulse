package com.silentpulse.messenger.feature.assistant

import android.app.Activity
import android.content.Intent
import androidx.core.content.ContextCompat
import com.silentpulse.messenger.feature.drivemode.VoiceServices

/**
 * Starts the voice assistant listening at once. For a hardware button: the manifest lets only the
 * system start it, and the caller decides what a locked phone allows.
 *
 * The service is started while this activity is in front, which Android requires for the microphone.
 */
class AssistantListenActivity : Activity() {

    override fun onResume() {
        super.onResume()
        if (VoiceServices.hasMicrophone(this)) {
            ContextCompat.startForegroundService(this,
                    Intent(this, VoiceAssistantService::class.java)
                            .setAction(VoiceAssistantService.ACTION_LISTEN))
        } else {
            VoiceServices.explainMissingMicrophone(this)
        }
        finish()
    }
}
