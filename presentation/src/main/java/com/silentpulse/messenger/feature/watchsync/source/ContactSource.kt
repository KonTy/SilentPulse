package com.silentpulse.messenger.feature.watchsync.source

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.core.content.ContextCompat
import javax.inject.Inject

/** Reads the contacts that have a phone number. */
class ContactSource @Inject constructor(private val context: Context) {

    private companion object {
        val COLUMNS = arrayOf(Phone.CONTACT_ID, Phone.DISPLAY_NAME_PRIMARY, Phone.NUMBER)
        const val ORDER = "${Phone.STARRED} DESC, ${Phone.DISPLAY_NAME_PRIMARY} COLLATE LOCALIZED, " +
            "${Phone.CONTACT_ID}, ${Phone.IS_SUPER_PRIMARY} DESC, ${Phone._ID}"
    }

    val allowed: Boolean
        get() = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    /** Stops once [more] returns false for a name and number. */
    suspend fun read(more: (String, String) -> Boolean): List<PhoneContact>? {
        if (!allowed) return null
        val contacts = ContactCollector(more)
        val ok = readRows(context, Phone.CONTENT_URI, COLUMNS, null, ORDER) {
            contacts.add(it.getLong(0), it.getString(1), it.getString(2))
        }
        return if (ok) contacts.toList() else null
    }
}

/** Joins rows of one number each into contacts. */
internal class ContactCollector(private val more: (String, String) -> Boolean) {
    companion object {
        const val MAX = 2_000
        const val MAX_NUMBERS = 10
        private const val MAX_NAME = 200
        private const val MAX_NUMBER = 40
    }

    private class Entry(val name: String, val numbers: LinkedHashMap<String, String> = LinkedHashMap())

    private val entries = LinkedHashMap<Long, Entry>()

    /** False once there are enough contacts. */
    fun add(id: Long, name: String?, number: String?): Boolean {
        val shown = number?.trim().orEmpty()
        val dialled = shown.filter { it.isLetterOrDigit() || it in "+*#" }
        if (dialled.isEmpty()) return true
        if (id !in entries && entries.size == MAX) return false
        val entry = entries.getOrPut(id) { Entry(name?.trim().orEmpty().ifEmpty { shown }.limit(MAX_NAME)) }
        // The same number is often saved twice, by different apps and with other spacing
        if (entry.numbers.size < MAX_NUMBERS && dialled !in entry.numbers) {
            val kept = shown.limit(MAX_NUMBER)
            entry.numbers[dialled] = kept
            return more(entry.name, kept)
        }
        return true
    }

    fun toList() = entries.values.map { PhoneContact(it.name, it.numbers.values.toList()) }
}
