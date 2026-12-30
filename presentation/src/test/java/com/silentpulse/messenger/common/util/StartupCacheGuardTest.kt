package com.silentpulse.messenger.common.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StartupCacheGuardTest {
    @get:Rule val tmp = TemporaryFolder()

    private val cacheDir by lazy { tmp.newFolder("cache") }
    private val codeCacheDir by lazy { tmp.newFolder("code_cache") }
    private val stateDir by lazy { File(tmp.root, "no_backup/startup-guard") }

    private fun guard() = StartupCacheGuard(stateDir, listOf(cacheDir, codeCacheDir))

    private fun seedCorruptCache(): List<File> {
        val shader = File(codeCacheDir, "com.android.skia.shaders_cache").apply { writeBytes(byteArrayOf(0x7f, 0, 0)) }
        val glide = File(cacheDir, "image_manager_disk_cache/journal").apply {
            parentFile!!.mkdirs()
            writeText("libcore.io.DiskLruCache\nCORRUPT")
        }
        return listOf(shader, glide)
    }

    @Test
    fun `start after a crash wipes corrupt cache but keeps pending MMS files`() {
        val corrupt = seedCorruptCache()
        val pendingSend = File(cacheDir, "send.123.dat").apply { writeText("pdu") }
        val pendingDownload = File(cacheDir, "download.456.dat").apply { writeText("pdu") }

        guard().apply { onProcessStart(); recordCrash() }

        assertTrue(guard().onProcessStart())
        corrupt.forEach { assertFalse(it.path, it.exists()) }
        assertFalse(File(cacheDir, "image_manager_disk_cache").exists())
        assertTrue(pendingSend.exists())
        assertTrue(pendingDownload.exists())
    }

    @Test
    fun `repeated unfinished starts from native crashes trigger recovery`() {
        val corrupt = seedCorruptCache()

        assertFalse(guard().onProcessStart())
        assertFalse(guard().onProcessStart())
        corrupt.forEach { assertTrue(it.exists()) }

        assertTrue(guard().onProcessStart())
        corrupt.forEach { assertFalse(it.exists()) }
    }

    @Test
    fun `healthy starts never touch the cache`() {
        val corrupt = seedCorruptCache()

        repeat(5) {
            val guard = guard()
            assertFalse(guard.onProcessStart())
            guard.markHealthy()
        }
        corrupt.forEach { assertTrue(it.exists()) }
    }

    @Test
    fun `corrupt guard state does not crash startup`() {
        stateDir.mkdirs()
        File(stateDir, "unfinished_starts").writeBytes(byteArrayOf(-1, 0, 42))

        assertFalse(guard().onProcessStart())
        assertEquals("1", File(stateDir, "unfinished_starts").readText())
    }

    @Test
    fun `starts that the system ended early do not wipe the cache`() {
        val corrupt = seedCorruptCache()

        repeat(5) { assertFalse(guard().onProcessStart(lastExitCrashed = false)) }
        corrupt.forEach { assertTrue(it.exists()) }
    }

    @Test
    fun `a native crash wipes the cache at the next start and reports what was in it`() {
        val corrupt = seedCorruptCache()
        File(cacheDir, "send.123.dat").writeText("pdu")
        var reported = emptyList<File>()

        assertTrue(guard().onProcessStart(lastExitCrashed = true) { reported = it })

        assertEquals(corrupt.toSet(), reported.toSet())
        corrupt.forEach { assertFalse(it.exists()) }
    }

    @Test
    fun `crash reports name the code but not the message text, and only the latest are kept`() {
        val dir = File(tmp.root, "reports")
        val reports = CrashReports(dir, "1.0")
        (100L until 130L).forEach {
            reports.recordException(it, "main", IllegalStateException("private text", RuntimeException("secret")))
        }

        assertEquals(12, dir.listFiles()!!.size)
        val report = File(dir, "129-exception.txt").readText()
        assertTrue(report.contains("java.lang.IllegalStateException"))
        assertTrue(report.contains("StartupCacheGuardTest"))
        assertFalse(report.contains("private text") || report.contains("secret"))
    }
}
