package com.silentpulse.messenger.feature.watchsync

import timber.log.Timber

/** Runs every step, also after one that fails because Bluetooth or the permission is already gone. */
internal fun releaseEach(vararg steps: () -> Unit) = steps.forEach { step ->
    try {
        step()
    } catch (e: RuntimeException) {
        Timber.w("release: ${e.javaClass.simpleName}")
    }
}
