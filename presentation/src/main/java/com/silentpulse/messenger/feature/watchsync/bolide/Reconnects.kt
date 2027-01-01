package com.silentpulse.messenger.feature.watchsync.bolide

/**
 * How long to leave a live watch alone after its connection broke. Shared by everything that connects, so a
 * watch that keeps failing cannot keep the phone busy, however it fails and whoever noticed it.
 */
internal class Reconnects(private val elapsed: () -> Long) {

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

    private var broken = 0
    private var brokenAt = 0L

    /** The quick tries are used up. */
    @get:Synchronized
    val isSlow get() = broken > QUICK

    /** The pause before the next connection, after one that stayed live for [liveMs]. */
    @Synchronized
    fun pauseAfter(liveMs: Long): Long {
        brokenAt = elapsed()
        if (liveMs >= STABLE_MS) {
            broken = 0
            return 0
        }
        broken++
        return if (!isSlow) FIRST_MS shl broken - 1
        else minOf(SLOW_MS shl minOf(broken - QUICK - 1, 3), SLOWEST_MS)
    }

    /** Whether a watch that appears may cut a pause short. */
    @Synchronized
    fun allowsAppearance() = broken == 0 || elapsed() - brokenAt >= AWAY_MS

    /** The user asked for it. */
    @Synchronized
    fun reset() {
        broken = 0
    }
}
