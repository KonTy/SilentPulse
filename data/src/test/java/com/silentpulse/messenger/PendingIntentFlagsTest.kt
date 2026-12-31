/*
 * Tests to verify that all PendingIntent calls include FLAG_IMMUTABLE or FLAG_MUTABLE
 * as required by Android 12+ (API 31+).
 */
package com.silentpulse.messenger

import android.app.PendingIntent
import org.junit.Test
import org.junit.Assert.*
import java.io.File

/**
 * Static analysis test that scans source files for PendingIntent calls
 * and verifies they include FLAG_IMMUTABLE or FLAG_MUTABLE.
 */
class PendingIntentFlagsTest {

    private val projectRoot = findProjectRoot()

    private fun findProjectRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".")
        while (dir.parentFile != null) {
            if (File(dir, "settings.gradle").exists()) return dir
            dir = dir.parentFile
        }
        return File(".")
    }

    @Test
    fun `all PendingIntent getBroadcast calls include immutability flag`() {
        assertPendingIntentFlagsPresent("getBroadcast")
    }

    @Test
    fun `all PendingIntent getActivity calls include immutability flag`() {
        assertPendingIntentFlagsPresent("getActivity")
    }

    @Test
    fun `all PendingIntent getService calls include immutability flag`() {
        assertPendingIntentFlagsPresent("getService")
    }

    @Test
    fun `all TaskStackBuilder calls include immutability flag`() {
        assertFlagsPresent(Regex("""\w*[sS]tackBuilder\w*\s*\.\s*getPendingIntent\("""))
    }

    private fun assertPendingIntentFlagsPresent(methodName: String) =
        assertFlagsPresent(Regex("""PendingIntent\s*\.\s*$methodName\("""))

    /** Checks all arguments of each call, however many lines they take. */
    private fun assertFlagsPresent(call: Regex) {
        val violations = mutableListOf<String>()
        projectRoot.walkTopDown().onEnter { it.name !in listOf("whisper_cpp", "transcribe_cpp") }.filter { it.isFile }
            .filter { it.extension in listOf("kt", "java") }
            .filter { !it.path.contains("/test/") }
            .filter { !it.path.contains("/androidTest/") }
            .filter { !it.path.contains("/build/") }
            .forEach { file ->
                val source = file.readText()
                call.findAll(source).forEach { match ->
                    val arguments = argumentsAt(source, match.range.last)
                    if ("FLAG_IMMUTABLE" !in arguments && "FLAG_MUTABLE" !in arguments) {
                        val line = source.substring(0, match.range.first).count { it == '\n' } + 1
                        violations.add("${file.relativeTo(projectRoot)}:$line: ${match.value} missing FLAG_IMMUTABLE/FLAG_MUTABLE")
                    }
                }
            }

        assertTrue(
            "PendingIntent calls missing immutability flags:\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }

    private fun argumentsAt(source: String, open: Int): String {
        var depth = 0
        for (index in open until source.length) {
            if (source[index] == '(') depth++
            if (source[index] == ')' && --depth == 0) return source.substring(open, index)
        }
        return source.substring(open)
    }
}
