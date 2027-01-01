package com.silentpulse.messenger.feature.watchsync.bolide

import com.silentpulse.messenger.feature.watchsync.source.DataKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** The user chose to send less of [kind] while data was on its way, which was broken off. */
internal class PrivacyTightened(val kind: DataKind) : Exception()

/** Breaks off a running transfer as soon as the user chooses to send less. */
internal class PrivacyGuard {
    private var transfer: Job? = null
    private var tightened: DataKind? = null

    @Synchronized
    fun tighten(kind: DataKind) {
        val running = transfer ?: return // The next one reads the new choice.
        if (tightened == null) tightened = kind
        running.cancel()
    }

    /** Throws [PrivacyTightened] when [block] was broken off. Nothing may be sent on the same link after that. */
    suspend fun <T> run(block: suspend () -> T): T = coroutineScope {
        val running = async(start = CoroutineStart.LAZY) { block() }
        synchronized(this@PrivacyGuard) { transfer = running }
        try {
            running.await().also { throwIfTightened() }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            throwIfTightened()
            throw e
        } finally {
            synchronized(this@PrivacyGuard) { transfer = null }
        }
    }

    @Synchronized
    private fun throwIfTightened() {
        tightened?.let { throw PrivacyTightened(it) }
    }
}
