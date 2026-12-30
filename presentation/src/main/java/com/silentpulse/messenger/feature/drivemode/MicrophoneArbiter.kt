package com.silentpulse.messenger.feature.drivemode

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lets only one feature hold a spoken conversation at a time, because the assistant and Drive Mode would
 * otherwise hear each other's answers. Waiting for the wake word does not count as a conversation.
 *
 * For use on the main thread only.
 */
@Singleton
class MicrophoneArbiter @Inject constructor() {
    enum class User { ASSISTANT, DRIVE_MODE }

    var holder: User? = null
        private set
    private val listeners = mutableListOf<() -> Unit>()

    /** Returns false when the other feature is busy, unless [force] is set to take over from it. */
    fun claim(user: User, force: Boolean = false): Boolean {
        if (holder == user) return true
        if (holder != null && !force) return false
        change(user)
        return true
    }

    /** Does nothing unless [user] is the holder. */
    fun release(user: User) {
        if (holder == user) change(null)
    }

    /** [listener] runs after every change and should look at [holder], which another listener may have changed again. */
    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: () -> Unit) {
        listeners -= listener
    }

    private fun change(user: User?) {
        holder = user
        listeners.toList().forEach { it() }
    }
}
