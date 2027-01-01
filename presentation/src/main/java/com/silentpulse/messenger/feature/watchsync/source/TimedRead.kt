package com.silentpulse.messenger.feature.watchsync.source

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Reads one source on a thread of its own and gives up after [limitMs], even when the source ignores
 * the cancelling. As long as it is stuck, later reads give up too, without taking another thread.
 */
internal class TimedRead(private val limitMs: Long) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inUse = Mutex()

    /** Null when [source] has nothing to tell, fails or takes too long. */
    suspend fun <T : Any> read(source: suspend () -> T?): T? {
        val reading = scope.async {
            inUse.withLock {
                try {
                    source()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: RuntimeException) {
                    null
                }
            }
        }
        try {
            return withTimeoutOrNull(limitMs) { reading.await() }
        } finally {
            reading.cancel()
        }
    }
}
