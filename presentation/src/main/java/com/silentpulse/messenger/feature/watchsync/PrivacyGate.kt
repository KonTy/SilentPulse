package com.silentpulse.messenger.feature.watchsync

import com.silentpulse.messenger.feature.watchsync.source.DataKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** The user chose to send less of [kind] than when this data was read. */
internal class PrivacyTightened(val kind: DataKind) : Exception()

/**
 * Makes a choice to send less count at once. What was read before it has a [Permit] of an older
 * generation, and each single Bluetooth write asks for that under the same lock the choice is made with.
 */
class PrivacyGate {
    private var generation = 0
    private var tightened: DataKind? = null
    private val observers = LinkedHashSet<() -> Unit>()

    /** When this returns, nothing read before is written any more. */
    @Synchronized
    fun tighten(kind: DataKind, save: () -> Unit) {
        generation++
        tightened = kind
        save()
        observers.toList().forEach { it() }
    }

    /** For changes of who may be sent anything. */
    @Synchronized
    fun whileNothingIsSent(change: () -> Unit) = change()

    /** What one pairing needs to send. Worth nothing once [isInUse] is false. */
    inner class Access(private val isInUse: () -> Boolean) {
        /** Taken before the choices are read. */
        fun permit() = synchronized(this@PrivacyGate) { Permit(generation, isInUse) }

        /** [onTightened] has to be quick. */
        fun observe(onTightened: () -> Unit): AutoCloseable = synchronized(this@PrivacyGate) {
            observers += onTightened
            AutoCloseable { synchronized(this@PrivacyGate) { observers -= onTightened } }
        }
    }

    inner class Permit internal constructor(private val of: Int, private val isInUse: () -> Boolean) {

        /** Null, without calling [write], when the user has chosen to send less since, or nothing at all. */
        fun <T : Any> ifValid(write: () -> T): T? = synchronized(this@PrivacyGate) {
            if (of == generation && isInUse()) write() else null
        }

        /** Why it is not valid. Without its pairing there is nothing to go on with. */
        internal fun ended(): Exception = synchronized(this@PrivacyGate) {
            tightened?.takeIf { of != generation && isInUse() }?.let(::PrivacyTightened)
                ?: CancellationException("not in use any more")
        }

        /** Breaks [block] off and throws [PrivacyTightened] as soon as this is not valid any more. */
        internal suspend fun <T> run(block: suspend () -> T): T = coroutineScope {
            val running = async(start = CoroutineStart.LAZY) { block() }
            val watching = Access(isInUse).observe { running.cancel() }
            try {
                check()
                running.await().also { check() }
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                check()
                throw e
            } finally {
                watching.close()
                running.cancel()
            }
        }

        private fun check() {
            ifValid { } ?: throw ended()
        }
    }
}
