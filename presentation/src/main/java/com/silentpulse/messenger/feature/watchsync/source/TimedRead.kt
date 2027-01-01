package com.silentpulse.messenger.feature.watchsync.source

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Reads one source on a thread of its own and waits at most [limitMs] for it, even when the source
 * ignores the cancelling. A slower read may go on for the next request, which gets its result if it
 * comes within [keepMs] of the start. While a source is stuck, no second thread is taken.
 */
internal class TimedRead<T : Any>(
    private val limitMs: Long,
    private val keepMs: Long,
    private val keepAwake: () -> AutoCloseable,
    private val elapsed: () -> Long
) {
    private class Reading<T>(val request: Any, val startedAt: Long) {
        lateinit var result: Deferred<T?>
        @Volatile var failed = false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inUse = Mutex()
    private var current: Reading<T>? = null

    /** Null when [source] has nothing to tell, fails or takes too long. Only an equal [request] gets a late result. */
    suspend fun read(request: Any, source: suspend () -> T?): T? {
        val reading = reading(request, source)
        var value: T? = null
        try {
            value = withTimeoutOrNull(limitMs) { reading.result.await() }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive() // Otherwise another request took its place.
        } finally {
            if (value != null || reading.failed || keepMs == 0L) forget(reading)
            else scope.launch {
                delay(keepMs)
                forget(reading)
            }
        }
        return value
    }

    @Synchronized
    private fun reading(request: Any, source: suspend () -> T?): Reading<T> {
        current?.let {
            if (it.request == request && !it.failed && elapsed() - it.startedAt < maxOf(limitMs, keepMs)) return it
            it.result.cancel()
        }
        val reading = Reading<T>(request, elapsed())
        reading.result = scope.async {
            inUse.withLock { keepAwake().use { readSafely(source) } }.also { reading.failed = it == null }
        }
        current = reading
        return reading
    }

    private suspend fun readSafely(source: suspend () -> T?): T? = try {
        source()
    } catch (e: CancellationException) {
        throw e
    } catch (_: RuntimeException) {
        null
    }

    @Synchronized
    private fun forget(reading: Reading<T>) {
        reading.result.cancel()
        if (current === reading) current = null
    }
}
