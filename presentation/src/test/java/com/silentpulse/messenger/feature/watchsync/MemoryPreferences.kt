package com.silentpulse.messenger.feature.watchsync

import android.content.SharedPreferences
import java.util.concurrent.CopyOnWriteArraySet

internal class MemoryPreferences : SharedPreferences {
    val values = HashMap<String, Any?>()
    val listeners = CopyOnWriteArraySet<SharedPreferences.OnSharedPreferenceChangeListener>()

    override fun getAll(): MutableMap<String, *> = values
    override fun contains(key: String) = key in values
    override fun getString(key: String, fallback: String?) = values[key] as String? ?: fallback
    override fun getInt(key: String, fallback: Int) = values[key] as Int? ?: fallback
    override fun getLong(key: String, fallback: Long) = values[key] as Long? ?: fallback
    override fun getFloat(key: String, fallback: Float) = values[key] as Float? ?: fallback
    override fun getBoolean(key: String, fallback: Boolean) = values[key] as Boolean? ?: fallback
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, fallback: MutableSet<String>?) =
        values[key] as MutableSet<String>? ?: fallback
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) { listeners += l }
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) { listeners -= l }

    override fun edit() = object : SharedPreferences.Editor {
        private val changes = ArrayList<() -> Unit>()
        private fun put(key: String, value: Any?) = apply {
            changes += {
                val before = if (value == null) values.remove(key) else values.put(key, value)
                if (before != value) listeners.forEach { it.onSharedPreferenceChanged(this@MemoryPreferences, key) }
            }
        }
        override fun putString(key: String, value: String?) = put(key, value)
        override fun putStringSet(key: String, value: MutableSet<String>?) = put(key, value?.toMutableSet())
        override fun putInt(key: String, value: Int) = put(key, value)
        override fun putLong(key: String, value: Long) = put(key, value)
        override fun putFloat(key: String, value: Float) = put(key, value)
        override fun putBoolean(key: String, value: Boolean) = put(key, value)
        override fun remove(key: String) = put(key, null)
        override fun clear() = apply { changes += { values.clear() } }
        override fun commit() = true.also { changes.forEach { it() } }
        override fun apply() { commit() }
    }
}
