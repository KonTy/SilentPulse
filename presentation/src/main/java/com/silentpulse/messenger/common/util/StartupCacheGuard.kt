package com.silentpulse.messenger.common.util

import java.io.File

/**
 * Recovers from crash loops caused by corrupt cache contents (GPU shader caches in
 * code_cache, Glide/osmdroid disk caches, and other library state under cacheDir) by doing
 * what "Clear cache" in system Settings does, automatically.
 *
 * Each process start counts as unfinished until [markHealthy] runs. The caches are wiped
 * at the next start after a recorded uncaught exception, or after [maxUnfinishedStarts]
 * consecutive unfinished starts (native crashes can't be caught, so they show up only as
 * unfinished starts). Android 11+ reports how the app last stopped, which replaces that guess:
 * the system often ends a healthy app in the background within seconds. Pending MMS transfer files are kept because deleting them loses messages.
 */
class StartupCacheGuard(
    stateDir: File,
    private val cacheDirs: List<File>,
    private val maxUnfinishedStarts: Int = 2
) {
    private val stateDir = stateDir.apply { mkdirs() }
    private val unfinishedFile = File(this.stateDir, "unfinished_starts")
    private val crashFile = File(this.stateDir, "crashed")

    /**
     * Call first thing in Application.onCreate. Returns true if the caches were wiped.
     *
     * @param lastExitCrashed how the previous process ended, or null if Android can't tell
     * @param beforeWipe called with everything that is about to be deleted
     */
    fun onProcessStart(lastExitCrashed: Boolean? = null, beforeWipe: (List<File>) -> Unit = {}): Boolean {
        val unfinished = unfinishedFile.takeIf { it.isFile }
            ?.let { runCatching { it.readText().trim().toInt() }.getOrNull() }
            ?.coerceAtLeast(0)
            ?: 0
        val recover = crashFile.exists() || (lastExitCrashed ?: (unfinished >= maxUnfinishedStarts))
        if (recover) {
            runCatching {
                beforeWipe(cacheDirs.flatMap { dir -> dir.walkTopDown().filter { it.isFile && !isPendingMmsFile(it) }.toList() })
            }
            cacheDirs.forEach(::clearContents)
            crashFile.delete()
        }
        writeUnfinished(if (recover || lastExitCrashed == false) 1 else unfinished + 1)
        return recover
    }

    /** Call once the process has been up long enough to count as a successful start. */
    fun markHealthy() {
        unfinishedFile.delete()
    }

    /** Call from the uncaught exception handler, before delegating to the default one. */
    fun recordCrash() {
        runCatching { crashFile.createNewFile() }
    }

    private fun writeUnfinished(count: Int) {
        runCatching {
            val tmp = File(stateDir, "unfinished_starts.tmp")
            tmp.writeText(count.toString())
            if (!tmp.renameTo(unfinishedFile)) {
                unfinishedFile.delete()
                tmp.renameTo(unfinishedFile)
            }
        }
    }

    private fun clearContents(dir: File) {
        dir.listFiles()?.forEach { child ->
            if (!isPendingMmsFile(child)) child.deleteRecursively()
        }
    }

    // Written to cacheDir by android-smsmms (Transaction.kt, DownloadManager.java).
    private fun isPendingMmsFile(file: File): Boolean =
        file.isFile && file.name.endsWith(".dat") &&
            (file.name.startsWith("send.") || file.name.startsWith("download."))
}
