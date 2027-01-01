package com.silentpulse.messenger.feature.watchsync

import com.silentpulse.messenger.feature.watchsync.source.DataKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** The user chose to send less, of [kind] or of everything, than when this data was read. */
internal class PrivacyTightened(val kind: DataKind?) : Exception()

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
    fun tighten(kind: DataKind?, save: () -> Unit) {
        generation++
        tightened = kind
        save()
        observers.toList().forEach { it() }
    }

    /** Taken before the choices are read. */
    @Synchronized
    fun permit() = Permit(generation)

    /** [onTightened] has to be quick. */
    @Synchronized
    fun observe(onTightened: () -> Unit): AutoCloseable {
        observers += onTightened
        return AutoCloseable { synchronized(this) { observers -= onTightened } }
    }

    inner class Permit internal constructor(private val of: Int) {

        /** Null, without calling [write], when the user has chosen to send less since. */
        fun <T : Any> ifValid(write: () -> T): T? = synchronized(this@PrivacyGate) {
            if (of == generation) write() else null
        }

        internal fun tightened() = PrivacyTightened(synchronized(this@PrivacyGate) { tightened })

        /** Breaks [block] off and throws [PrivacyTightened] as soon as this is not valid any more. */
        internal suspend fun <T> run(block: suspend () -> T): T = coroutineScope {
            val running = async(start = CoroutineStart.LAZY) { block() }
            val watching = observe { running.cancel() }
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
            ifValid { } ?: throw tightened()
        }
    }
}
