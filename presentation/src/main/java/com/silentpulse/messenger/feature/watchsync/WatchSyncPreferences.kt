package com.silentpulse.messenger.feature.watchsync

import android.content.Context
import android.content.SharedPreferences
import com.silentpulse.messenger.feature.watchsync.garmin.DeliveredItems
import com.silentpulse.messenger.feature.watchsync.garmin.GarminProtocol
import com.silentpulse.messenger.feature.watchsync.source.DataKind
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import javax.inject.Inject
import javax.inject.Singleton

/** Settings and last results of the watch sync. Kept apart from the app's settings, so no backup includes the key. */
@Singleton
class WatchSyncPreferences(private val preferences: SharedPreferences) {

    @Inject constructor(context: Context) : this(
        context.getSharedPreferences("watch_sync", Context.MODE_PRIVATE)
    )

    private companion object {
        const val EXCLUDED_APPS = "excluded_apps"
        const val HIDE_TEXT = "hide_text"
    }

    /** Fires on the main thread after each change. */
    val changes: Flow<Unit> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(Unit) }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        awaitClose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    /** Every choice to send less goes through this. */
    val privacy = PrivacyGate()

    /** Calls [onChange] with the kind whose choices the user changed, until what it returns is closed. */
    fun observeChoices(onChange: (DataKind) -> Unit): AutoCloseable {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                EXCLUDED_APPS, HIDE_TEXT -> onChange(DataKind.NOTIFICATIONS)
                else -> DataKind.values().firstOrNull { sendKey(it) == key }?.let(onChange)
            }
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        return AutoCloseable { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    data class Watch(val address: String, val name: String)

    var bolideEnabled: Boolean
        get() = preferences.getBoolean("bolide_enabled", false)
        set(value) = privacy.whileNothingIsSent { edit { putBoolean("bolide_enabled", value) } }

    var watch: Watch?
        get() = preferences.getString("bolide_address", null)?.let { address ->
            Watch(address, preferences.getString("bolide_name", null) ?: address)
        }
        set(value) = changePairing {
            if (!value?.address.equals(watch?.address, ignoreCase = true)) bolidePairing = BolidePairing()
            edit {
                putString("bolide_address", value?.address)
                putString("bolide_name", value?.name)
                remove("bolide_last_sync")
                remove("bolide_live")
                remove("bolide_problem")
                remove("bolide_not_sent")
                remove("bolide_breaks")
                remove("bolide_broke_at")
            }
        }

    /** Takes the results of syncs with the watch chosen now. */
    @get:Synchronized
    var bolidePairing = BolidePairing()
        private set

    val bolideLastSync: Long get() = preferences.getLong("bolide_last_sync", 0)

    /** At the last sync the watch asked to stay connected. */
    val bolideLive: Boolean get() = preferences.getBoolean("bolide_live", false)

    val bolideProblem: SyncProblem?
        get() = preferences.getString("bolide_problem", null)?.let { name ->
            SyncProblem.values().firstOrNull { it.name == name }
        }

    /** What the last sync left out because it could not be read or the watch refused it. */
    val bolideNotSent: Set<DataKind> get() = kinds("bolide_not_sent")

    /** How often a live connection broke in a row, and when it last did. */
    data class Breaks(val count: Int = 0, val lastAt: Long = 0)

    /** Once another watch is chosen, what this one still reports is dropped. */
    inner class BolidePairing internal constructor() {
        val access = privacy.Access { bolideEnabled && bolidePairing === this }

        fun synced(time: Long, notSent: Set<DataKind>, live: Boolean = false) = save {
            putLong("bolide_last_sync", time)
            putBoolean("bolide_live", live)
            putStringSet("bolide_not_sent", notSent.mapTo(HashSet()) { it.name })
            remove("bolide_problem")
        }

        /** The watch syncs at times of its own, so what became of the connections before is of no interest. */
        fun notLive() = save {
            putBoolean("bolide_live", false)
            remove("bolide_breaks")
        }

        var breaks: Breaks
            get() = Breaks(preferences.getInt("bolide_breaks", 0), preferences.getLong("bolide_broke_at", 0))
            set(value) = save {
                putInt("bolide_breaks", value.count)
                putLong("bolide_broke_at", value.lastAt)
            }

        fun failed(problem: SyncProblem) = save { putString("bolide_problem", problem.name) }

        private fun save(change: SharedPreferences.Editor.() -> Unit) = synchronized(this@WatchSyncPreferences) {
            if (bolidePairing === this) edit(change)
        }
    }

    var garminEnabled: Boolean
        get() = preferences.getBoolean("garmin_enabled", false)
        set(value) = privacy.whileNothingIsSent { edit { putBoolean("garmin_enabled", value) } }

    val garminKey: ByteArray?
        get() = preferences.getString("garmin_key", null)?.let(GarminProtocol::parseKey)

    /** False when [text] is not a key. Another key means another watch app, which holds nothing yet. */
    fun setGarminKey(text: String): Boolean {
        if (GarminProtocol.parseKey(text) == null) return false
        saveGarminKey(text.filterNot(Char::isWhitespace).lowercase())
        return true
    }

    fun removeGarminKey() = saveGarminKey(null)

    private fun saveGarminKey(key: String?) = changePairing {
        edit {
            putString("garmin_key", key)
            remove("garmin_delivered")
            remove("garmin_last_sync")
            remove("garmin_not_sent")
        }
        garminPairing = garminKey?.let(::GarminPairing)
    }

    /** What belongs to the key in use; null without one. */
    @get:Synchronized
    var garminPairing: GarminPairing? = garminKey?.let(::GarminPairing)
        private set

    val garminLastSync: Long get() = preferences.getLong("garmin_last_sync", 0)

    val garminNotSent: Set<DataKind> get() = kinds("garmin_not_sent")

    /** Once another key is set, this one knows of nothing delivered and what it still reports is dropped. */
    inner class GarminPairing internal constructor(val key: ByteArray) : DeliveredItems {
        val access = privacy.Access { garminEnabled && garminPairing === this }

        fun synced(time: Long, notSent: Set<DataKind>) = ifCurrent {
            edit {
                putLong("garmin_last_sync", time)
                putStringSet("garmin_not_sent", notSent.mapTo(HashSet()) { it.name })
            }
        }

        override fun isDelivered(name: String): Boolean {
            ifCurrent { return name in delivered() }
            return false
        }

        override fun markDelivered(name: String) = ifCurrent {
            val kind = name.substringBefore('-')
            val kept = delivered().filterTo(HashSet()) { it.substringBefore('-') != kind }
            edit { putStringSet("garmin_delivered", kept + name) }
        }

        override fun forgetDelivered() = ifCurrent { edit { remove("garmin_delivered") } }

        private fun delivered() = preferences.getStringSet("garmin_delivered", null).orEmpty()

        private inline fun ifCurrent(action: () -> Unit) = synchronized(this@WatchSyncPreferences) {
            if (garminPairing === this) action()
        }
    }

    fun sends(kind: DataKind) = preferences.getBoolean(sendKey(kind), false)

    fun setSends(kind: DataKind, on: Boolean) = choose(kind, isTighter = !on) { putBoolean(sendKey(kind), on) }

    private fun sendKey(kind: DataKind) = "send_${kind.wireName}"

    var excludedApps: Set<String>
        get() = preferences.getStringSet(EXCLUDED_APPS, null).orEmpty().toSet()
        set(value) = choose(DataKind.NOTIFICATIONS, isTighter = !excludedApps.containsAll(value)) {
            putStringSet(EXCLUDED_APPS, value)
        }

    var hideText: Boolean
        get() = preferences.getBoolean(HIDE_TEXT, false)
        set(value) = choose(DataKind.NOTIFICATIONS, isTighter = value) { putBoolean(HIDE_TEXT, value) }

    private fun kinds(key: String): Set<DataKind> {
        val names = preferences.getStringSet(key, null).orEmpty()
        return DataKind.values().filterTo(LinkedHashSet()) { it.name in names }
    }

    /** Always in this order, as a write asks for the pairing while it holds the first lock. */
    private fun changePairing(change: () -> Unit) =
        privacy.whileNothingIsSent { synchronized(this, change) }

    private fun choose(kind: DataKind, isTighter: Boolean, change: SharedPreferences.Editor.() -> Unit) =
        if (isTighter) privacy.tighten(kind) { edit(change) } else edit(change)

    private inline fun edit(change: SharedPreferences.Editor.() -> Unit) =
        preferences.edit().apply(change).apply()
}
