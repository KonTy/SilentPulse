#include <jni.h>
#include <sys/auxv.h>
#include <asm/hwcap.h>

#include <cstring>
#include <string>

#include "transcribe.h"

namespace {

// Native messages could contain what the user said
void discard_log(transcribe_log_level, const char *, void *) {}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_silentpulse_cohere_CohereNative_isSupported(JNIEnv *, jobject) {
    constexpr unsigned long needed = HWCAP_ASIMDDP | HWCAP_ASIMDHP | HWCAP_FPHP;
    return (getauxval(AT_HWCAP) & needed) == needed;
}

/** Returns 0 if the file is no model this library can run. */
JNIEXPORT jlong JNICALL
Java_com_silentpulse_cohere_CohereNative_open(JNIEnv *env, jobject, jstring path, jint threads) {
    transcribe_log_set(discard_log, nullptr);
    transcribe_init_backends_default();

    transcribe_model_load_params load;
    transcribe_model_load_params_init(&load);
    load.backend = TRANSCRIBE_BACKEND_CPU;
    transcribe_session_params params;
    transcribe_session_params_init(&params);
    params.n_threads = threads;

    const char *file = env->GetStringUTFChars(path, nullptr);
    if (file == nullptr) return 0;
    transcribe_session *session = nullptr;
    const transcribe_status status = transcribe_open(file, &load, &params, &session);
    env->ReleaseStringUTFChars(path, file);
    if (status != TRANSCRIBE_OK) return 0;

    const char *architecture = transcribe_model_arch_string(transcribe_get_model(session));
    if (architecture == nullptr || std::strncmp(architecture, "cohere", 6) != 0) {
        transcribe_close(session);
        return 0;
    }
    return reinterpret_cast<jlong>(session);
}

/** Returns UTF-8, because JNI strings use a different encoding. Null means that it failed. */
JNIEXPORT jbyteArray JNICALL
Java_com_silentpulse_cohere_CohereNative_transcribe(
        JNIEnv *env, jobject, jlong handle, jfloatArray audio, jstring language) {
    auto *session = reinterpret_cast<transcribe_session *>(handle);
    const char *code = env->GetStringUTFChars(language, nullptr);
    if (code == nullptr) return nullptr;
    jfloat *samples = env->GetFloatArrayElements(audio, nullptr);
    if (samples == nullptr) {
        env->ReleaseStringUTFChars(language, code);
        return nullptr;
    }

    transcribe_run_params params;
    transcribe_run_params_init(&params);
    params.language = code;
    const transcribe_status status = transcribe_run(session, samples, env->GetArrayLength(audio), &params);
    env->ReleaseFloatArrayElements(audio, samples, JNI_ABORT);
    env->ReleaseStringUTFChars(language, code);

    std::string text;
    if (status == TRANSCRIBE_OK) {
        const char *result = transcribe_full_text(session);
        if (result != nullptr) text = result;
    } else if (status != TRANSCRIBE_ERR_INPUT_TOO_SHORT) {
        return nullptr;
    }
    const auto length = static_cast<jsize>(text.size());
    jbyteArray bytes = env->NewByteArray(length);
    if (bytes != nullptr) env->SetByteArrayRegion(bytes, 0, length, reinterpret_cast<const jbyte *>(text.data()));
    return bytes;
}

JNIEXPORT void JNICALL
Java_com_silentpulse_cohere_CohereNative_close(JNIEnv *, jobject, jlong handle) {
    transcribe_close(reinterpret_cast<transcribe_session *>(handle));
}

}  // extern "C"
