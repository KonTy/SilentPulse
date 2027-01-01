package com.silentpulse.messenger.feature.watchsync

/** Why a sync did not finish, in terms the user can act on. */
enum class SyncProblem {
    BLUETOOTH_OFF,
    NO_PERMISSION,
    NOT_PAIRED,
    NOT_FOUND,
    NO_SYNC_SERVICE,
    INTERRUPTED,
    WATCH_ERROR,
    OTHER_VERSION
}

class SyncException(val problem: SyncProblem, message: String) : Exception(message)
