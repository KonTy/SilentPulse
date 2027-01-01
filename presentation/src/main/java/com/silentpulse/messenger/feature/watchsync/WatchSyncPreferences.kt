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
class WatchSyncPreferences(private val preferences: SharedPreferences) : DeliveredItems {

    @Inject constructor(context: Context) : this(
        context.getSharedPreferences("watch_sync", Context.MODE_PRIVATE)
    )

    /** Fires on the main thread after each change. */
    val changes: Flow<Unit> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(Unit) }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        awaitClose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    data class Watch(val address: String, val name: String)

    var bolideEnabled: Boolean
        get() = preferences.getBoolean("bolide_enabled", false)
        set(value) = edit { putBoolean("bolide_enabled", value) }

    var watch: Watch?
        get() = preferences.getString("bolide_address", null)?.let { address ->
            Watch(address, preferences.getString("bolide_name", null) ?: address)
        }
        set(value) = edit {
            putString("bolide_address", value?.address)
            putString("bolide_name", value?.name)
            remove("bolide_last_sync")
            remove("bolide_problem")
            remove("bolide_not_sent")
        }

    val bolideLastSync: Long get() = preferences.getLong("bolide_last_sync", 0)

    val bolideProblem: SyncProblem?
        get() = preferences.getString("bolide_problem", null)?.let { name ->
            SyncProblem.values().firstOrNull { it.name == name }
        }

    /** What the last sync left out because it could not be read or the watch refused it. */
    val bolideNotSent: Set<DataKind> get() = kinds("bolide_not_sent")

    fun bolideSynced(time: Long, notSent: Set<DataKind>) = edit {
        putLong("bolide_last_sync", time)
        putStringSet("bolide_not_sent", notSent.mapTo(HashSet()) { it.name })
        remove("bolide_problem")
    }

    fun bolideFailed(problem: SyncProblem) = edit { putString("bolide_problem", problem.name) }

    var garminEnabled: Boolean
        get() = preferences.getBoolean("garmin_enabled", false)
        set(value) = edit { putBoolean("garmin_enabled", value) }

    val garminKey: ByteArray?
        get() = preferences.getString("garmin_key", null)?.let(GarminProtocol::parseKey)

    /** False when [text] is not a key. Another key means another watch app, which holds nothing yet. */
    fun setGarminKey(text: String): Boolean {
        if (GarminProtocol.parseKey(text) == null) return false
        edit {
            putString("garmin_key", text.filterNot(Char::isWhitespace).lowercase())
            remove("garmin_delivered")
        }
        return true
    }

    fun removeGarminKey() = edit {
        remove("garmin_key")
        remove("garmin_delivered")
    }

    val garminLastSync: Long get() = preferences.getLong("garmin_last_sync", 0)

    val garminNotSent: Set<DataKind> get() = kinds("garmin_not_sent")

    fun garminSynced(time: Long, notSent: Set<DataKind>) = edit {
        putLong("garmin_last_sync", time)
        putStringSet("garmin_not_sent", notSent.mapTo(HashSet()) { it.name })
    }

    override fun isDelivered(name: String) = name in delivered()

    override fun markDelivered(name: String) {
        val kind = name.substringBefore('-')
        val kept = delivered().filterTo(HashSet()) { it.substringBefore('-') != kind }
        edit { putStringSet("garmin_delivered", kept + name) }
    }

    override fun forgetDelivered() = edit { remove("garmin_delivered") }

    private fun delivered() = preferences.getStringSet("garmin_delivered", null).orEmpty()

    fun sends(kind: DataKind) = preferences.getBoolean("send_${kind.wireName}", false)

    fun setSends(kind: DataKind, on: Boolean) = edit { putBoolean("send_${kind.wireName}", on) }

    var excludedApps: Set<String>
        get() = preferences.getStringSet("excluded_apps", null).orEmpty().toSet()
        set(value) = edit { putStringSet("excluded_apps", value) }

    var hideText: Boolean
        get() = preferences.getBoolean("hide_text", false)
        set(value) = edit { putBoolean("hide_text", value) }

    private fun kinds(key: String): Set<DataKind> {
        val names = preferences.getStringSet(key, null).orEmpty()
        return DataKind.values().filterTo(LinkedHashSet()) { it.name in names }
    }

    private inline fun edit(change: SharedPreferences.Editor.() -> Unit) =
        preferences.edit().apply(change).apply()
}
