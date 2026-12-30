package com.silentpulse.messenger.common.util

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.File

/**
 * Keeps the last few crashes on the phone, so that their cause can still be found after the cache was cleared.
 * Reports never leave the phone. They leave out exception messages, which can contain message text.
 */
class CrashReports(private val dir: File, private val version: String) {

    /** The previous end of this process, if Android 11+ recorded one. */
    class LastExit(val timestamp: Long, val reason: Int, val crashed: Boolean, val nativeTrace: () -> ByteArray?)

    fun recordException(time: Long, thread: String, error: Throwable) = write("$time-exception.txt") {
        writeText(buildString {
            appendLine("version $version, thread $thread")
            var cause: Throwable? = error
            var depth = 0
            while (cause != null && depth++ < MAX_CAUSES) {
                appendLine(cause.javaClass.name)
                cause.stackTrace.forEach { appendLine("    at $it") }
                cause = cause.cause
            }
        })
    }

    /** @param wiped the cache files that existed at the time, one of which may be the damaged one */
    fun recordRecovery(time: Long, exit: LastExit?, wiped: List<File>) {
        write("$time-cache.txt") {
            writeText(buildString {
                appendLine("version $version, exit reason ${exit?.reason}, at ${exit?.timestamp}")
                wiped.take(MAX_FILES).forEach { appendLine("${it.length()} ${it.lastModified()} ${it.path}") }
            })
        }
        exit?.nativeTrace?.invoke()?.let { trace -> write("$time-native.pb") { writeBytes(trace) } }
    }

    private fun write(name: String, content: File.() -> Unit) {
        runCatching {
            dir.mkdirs()
            File(dir, name).content()
            dir.listFiles().orEmpty().sortedByDescending { it.name }.drop(MAX_REPORTS).forEach { it.delete() }
        }
    }

    companion object {
        private const val MAX_REPORTS = 12
        private const val MAX_CAUSES = 5
        private const val MAX_FILES = 500
        private const val MAX_TRACE_BYTES = 2_000_000L

        fun lastExit(context: Context): LastExit? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) runCatching { readLastExit(context) }.getOrNull() else null

        @RequiresApi(Build.VERSION_CODES.R)
        private fun readLastExit(context: Context): LastExit? {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val exit = manager.getHistoricalProcessExitReasons(null, 0, 5)
                .firstOrNull { it.processName == context.packageName } ?: return null
            val native = exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE
            return LastExit(
                exit.timestamp, exit.reason,
                crashed = native || exit.reason == ApplicationExitInfo.REASON_CRASH ||
                    exit.reason == ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
                nativeTrace = {
                    if (!native) null else exit.traceInputStream?.use { input ->
                        input.readBytes().takeIf { it.size <= MAX_TRACE_BYTES }
                    }
                }
            )
        }
    }
}
