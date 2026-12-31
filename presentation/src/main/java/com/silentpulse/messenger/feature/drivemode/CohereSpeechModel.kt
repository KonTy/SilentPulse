package com.silentpulse.messenger.feature.drivemode

import com.silentpulse.cohere.CohereModel
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

/** Cohere Transcribe. In noise it understands far more than the other engines. */
class CohereSpeechModel(file: File) : SpeechModel {
    private val model = CohereModel(file)
    private val thread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    override suspend fun transcribe(samples: FloatArray): String = withContext(thread) { model.transcribe(samples) }

    /** The model is closed only after a transcription that is still running. */
    override fun close() {
        thread.executor.execute(model::close)
        thread.close()
    }
}
