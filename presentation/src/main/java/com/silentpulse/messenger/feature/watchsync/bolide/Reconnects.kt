package com.silentpulse.messenger.feature.watchsync.bolide

import com.silentpulse.messenger.feature.watchsync.WatchSyncPreferences

/**
 * How long to leave a live watch alone after its connection broke. Kept with the watch, so one that keeps
 * failing cannot keep the phone busy, however it fails, whoever noticed it and however often the app restarts.
 */
internal class Reconnects(private val watch: WatchSyncPreferences.BolidePairing, private val now: () -> Long) {

    private companion object {
        /** A connection that lasted this long was a good one. */
        const val STABLE_MS = 5 * 60_000L
        /** About three minutes in all, in which a watch can restart its sync. */
        const val QUICK = 6
        const val FIRST_MS = 3_000L
        const val SLOW_MS = 30 * 60_000L
        const val SLOWEST_MS = 4 * 60 * 60_000L
        /** A watch seen again after this has probably been away. */
        const val AWAY_MS = 10 * 60_000L
    }

    /** The quick tries are used up. */
    val isSlow get() = watch.breaks.count > QUICK

    /** Whether a watch that appears may cut a pause short even if it was not seen leaving. */
    val allowsAppearance get() = watch.breaks.let { it.count == 0 || now() - it.lastAt >= AWAY_MS }

    fun ended(liveMs: Long) {
        watch.breaks = if (liveMs >= STABLE_MS) WatchSyncPreferences.Breaks()
        else WatchSyncPreferences.Breaks(watch.breaks.count + 1, now())
    }

    /** The user asked for a connection. */
    fun reset() {
        if (watch.breaks.count > 0) watch.breaks = WatchSyncPreferences.Breaks()
    }

    /** Before the next connection. */
    fun pauseLeft(): Long {
        val (count, lastAt) = watch.breaks
        val pause = when {
            count == 0 -> 0
            count <= QUICK -> FIRST_MS shl count - 1
            else -> minOf(SLOW_MS shl minOf(count - QUICK - 1, 3), SLOWEST_MS)
        }
        return (lastAt + pause - now()).coerceIn(0, pause) // The clock may have been changed.
    }
}
