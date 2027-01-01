package com.silentpulse.messenger.feature.watchsync.garmin

/** The Bluetooth a [GarminHost] needs. A peer is the address of a connected device. */
internal interface GarminRadio {

    /** Called on any thread. */
    interface Listener {
        fun onServiceAdded(ok: Boolean)
        fun onAdvertising(ok: Boolean)
        /** Connected or disconnected: either way, nothing from before counts any more. */
        fun onConnectionChanged(peer: String)
        /** [frame] is null for a write that is not supported. Without [requestId] no answer is expected. */
        fun onWrite(peer: String, requestId: Int?, frame: ByteArray?)
        fun onRead(peer: String, requestId: Int, offset: Int)
        fun onSubscribe(peer: String, requestId: Int?, on: Boolean)
        fun onSent(peer: String, ok: Boolean)
    }

    /** False when the phone cannot do this at all; otherwise [Listener.onServiceAdded] follows. */
    fun open(listener: Listener): Boolean
    fun advertise()
    /** Null refuses the request. */
    fun respond(peer: String, requestId: Int, value: ByteArray?, offset: Int = 0)
    /** When true, [Listener.onSent] follows. */
    fun notify(peer: String, part: ByteArray): Boolean
    /** Gives up this app's use of the link. [Listener.onConnectionChanged] follows once it is gone. */
    fun disconnect(peer: String)
    fun close()
}
