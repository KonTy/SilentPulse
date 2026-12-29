package com.silentpulse.messenger.feature.addressbook

import android.content.ContentProviderOperation
import android.content.ContentProviderResult
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.OperationApplicationException
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.RemoteException
import android.provider.ContactsContract
import android.provider.ContactsContract.AggregationExceptions
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.RawContacts

import android.provider.ContactsContract.CommonDataKinds.Photo as PhotoRow

class StoredContact(
    val summary: ContactSummary,
    val rows: List<ContactRow>,
    val rawContactIds: List<Long>,
    val editableRawContactIds: List<Long>,
    /** The raw contact that receives the name, photo and new details, or null if every account is read-only. */
    val primaryRawContactId: Long?
) {
    val record: ContactRecord = ContactRows.toRecord(rows, summary.starred, summary.photoUri != null)
}

sealed class PhotoChange {
    object Keep : PhotoChange()
    object Remove : PhotoChange()
    class Replace(val jpeg: ByteArray) : PhotoChange()
}

/** Reads and writes the phone's shared contacts database, which every other app also uses. */
class AddressBookStore(private val context: Context) {
    private val resolver: ContentResolver = context.contentResolver

    fun list(query: String = ""): List<ContactSummary> {
        val order = "${Contacts.SORT_KEY_PRIMARY} COLLATE LOCALIZED ASC"
        if (query.isBlank()) return summaries(Contacts.CONTENT_URI, order)
        val matches = summaries(Uri.withAppendedPath(Contacts.CONTENT_FILTER_URI, Uri.encode(query.trim())), order)
        // The provider matches numbers only from their first digit, which misses "555" in "+1 555".
        val digits = query.filter { it.isDigit() }
        if (digits.length < 3 || query.any { it.isLetter() }) return matches
        val ids = matches.map { it.id }.toMutableSet()
        resolver.query(Phone.CONTENT_URI, arrayOf(Phone.CONTACT_ID, Phone.NUMBER), null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(1).orEmpty().filter { it.isDigit() }.contains(digits)) ids += cursor.getLong(0)
            }
        }
        return if (ids.size == matches.size) matches else summaries(Contacts.CONTENT_URI, order).filter { it.id in ids }
    }

    fun load(uri: Uri): StoredContact? {
        val contactUri = resolve(uri) ?: return null
        val summary = summaries(contactUri).firstOrNull() ?: return null
        val rows = mutableListOf<ContactRow>()
        dataCursor("${Data.CONTACT_ID}=?", arrayOf(summary.id.toString()))?.use { cursor ->
            while (cursor.moveToNext()) rows += cursor.row()
        }

        val readOnlyTypes = ContentResolver.getSyncAdapterTypes()
            .filter { it.authority == ContactsContract.AUTHORITY && !it.supportsUploading() }
            .map { it.accountType }
        val readOnlyIds = mutableSetOf<Long>()
        resolver.query(
            Data.CONTENT_URI, arrayOf(Data.RAW_CONTACT_ID), "${Data.CONTACT_ID}=? AND ${Data.IS_READ_ONLY}=1",
            arrayOf(summary.id.toString()), null
        )?.use { cursor -> while (cursor.moveToNext()) readOnlyIds += cursor.getLong(0) }
        val all = mutableListOf<Long>()
        val editable = mutableListOf<Long>()
        resolver.query(
            RawContacts.CONTENT_URI,
            arrayOf(RawContacts._ID, RawContacts.ACCOUNT_TYPE),
            "${RawContacts.CONTACT_ID}=? AND ${RawContacts.DELETED}=0", arrayOf(summary.id.toString()), RawContacts._ID
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                all += cursor.getLong(0)
                if (cursor.getString(1) !in readOnlyTypes && cursor.getLong(0) !in readOnlyIds) editable += cursor.getLong(0)
            }
        }
        val nameSource = resolver.query(contactUri, arrayOf(Contacts.NAME_RAW_CONTACT_ID), null, null, null)
            ?.use { if (it.moveToFirst()) it.getLong(0) else null }
        return StoredContact(summary, rows, all, editable, nameSource?.takeIf { it in editable } ?: editable.firstOrNull())
    }

    /** Accepts contact, lookup, raw contact and data URIs. */
    private fun resolve(uri: Uri): Uri? {
        if (uri.authority != ContactsContract.AUTHORITY) return null
        val path = uri.pathSegments
        return when (path.firstOrNull()) {
            "raw_contacts" -> RawContacts.getContactLookupUri(resolver, uri)?.let { Contacts.lookupContact(resolver, it) }
            "data" -> Data.getContactLookupUri(resolver, uri)?.let { Contacts.lookupContact(resolver, it) }
            "contacts" -> if (path.getOrNull(1) == "lookup") Contacts.lookupContact(resolver, uri) else uri
            else -> null
        }
    }

    fun findByAddress(address: String, email: Boolean): Uri? {
        val base = if (email) ContactsContract.CommonDataKinds.Email.CONTENT_LOOKUP_URI
        else ContactsContract.PhoneLookup.CONTENT_FILTER_URI
        val idColumn = if (email) Data.CONTACT_ID else ContactsContract.PhoneLookup._ID
        return resolver.query(
            Uri.withAppendedPath(base, Uri.encode(address)), arrayOf(idColumn), null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) ContentUris.withAppendedId(Contacts.CONTENT_URI, cursor.getLong(0)) else null
        }
    }

    fun count(): Int = resolver.query(Contacts.CONTENT_URI, arrayOf(Contacts._ID), null, null, null)
        ?.use { it.count } ?: throw RemoteException("Contacts unavailable")

    fun forEachRecord(block: (contactId: Long, record: ContactRecord) -> Unit) {
        val cursor = dataCursor(null, null) ?: throw RemoteException("Contacts unavailable")
        cursor.use {
            val contactId = cursor.getColumnIndexOrThrow(Data.CONTACT_ID)
            val starred = cursor.getColumnIndexOrThrow(Data.STARRED)
            val photo = cursor.getColumnIndexOrThrow(Data.PHOTO_ID)
            var rows = mutableListOf<ContactRow>()
            while (cursor.moveToNext()) {
                val id = cursor.getLong(contactId)
                val isStarred = cursor.getInt(starred) != 0
                val hasPhoto = cursor.getLong(photo) != 0L
                rows += cursor.row()
                val last = !cursor.moveToNext() || cursor.getLong(contactId) != id
                cursor.moveToPrevious()
                if (last) {
                    block(id, ContactRows.toRecord(rows, isStarred, hasPhoto))
                    rows = mutableListOf()
                }
            }
        }
    }

    fun photo(contactId: Long): ByteArray? {
        val uri = ContentUris.withAppendedId(Contacts.CONTENT_URI, contactId)
        return Contacts.openContactPhotoInputStream(resolver, uri, true)?.use { it.readBytes() }
    }

    /**
     * Stores new contacts on this device only, never in a synced account. Each call is one transaction.
     */
    fun insert(contacts: List<ImportedContact>): List<Uri> {
        val operations = ArrayList<ContentProviderOperation>()
        val rawIndexes = contacts.map { contact ->
            operations.size.also { addInsert(operations, contact.record, contact.photo) }
        }
        val results = apply(operations)
        return rawIndexes.map { requireNotNull(results[it].uri) }
    }

    fun lookupUri(rawContactUri: Uri): Uri? = RawContacts.getContactLookupUri(resolver, rawContactUri)

    fun save(stored: StoredContact, edited: ContactRecord, photo: PhotoChange) {
        val primary = stored.primaryRawContactId
        val operations = ArrayList<ContentProviderOperation>()
        if (primary == null) {
            // Every linked account is read-only, so keep the changes in a device contact joined to them.
            val original = stored.record.details.map { it.kind to it.value }.toSet()
            val additions = edited.copy(details = edited.details.filter { (it.kind to it.value) !in original })
            addInsert(operations, additions, (photo as? PhotoChange.Replace)?.jpeg)
            stored.rawContactIds.forEach { rawId ->
                operations += ContentProviderOperation.newUpdate(AggregationExceptions.CONTENT_URI)
                    .withValue(AggregationExceptions.TYPE, AggregationExceptions.TYPE_KEEP_TOGETHER)
                    .withValueBackReference(AggregationExceptions.RAW_CONTACT_ID1, 0)
                    .withValue(AggregationExceptions.RAW_CONTACT_ID2, rawId)
                    .build()
            }
            apply(operations)
            return
        }

        val original = editable(stored)
        val rows = stored.rows.filter { it.rawContactId == primary }
        fun single(mimeType: String, changed: Boolean, columns: Map<String, Any?>, keep: Boolean) {
            if (!changed) return
            val row = rows.firstOrNull { it.mimeType == mimeType }
            when {
                row == null && keep -> operations += insertRow(primary, columns + (Data.MIMETYPE to mimeType))
                row != null && keep -> operations += updateRow(row.id, columns)
                row != null -> operations += deleteRow(row.id)
            }
        }
        single(StructuredName.CONTENT_ITEM_TYPE, original.name != edited.name,
            ContactRows.nameColumns(edited.name), edited.name.full.isNotBlank())
        single(Nickname.CONTENT_ITEM_TYPE, original.nickname != edited.nickname,
            mapOf(Nickname.NAME to edited.nickname), edited.nickname.isNotBlank())
        single(Organization.CONTENT_ITEM_TYPE,
            original.company != edited.company || original.jobTitle != edited.jobTitle,
            mapOf(Organization.COMPANY to edited.company, Organization.TITLE to edited.jobTitle),
            edited.company.isNotBlank() || edited.jobTitle.isNotBlank() || original.department.isNotBlank())
        single(Note.CONTENT_ITEM_TYPE, original.note != edited.note,
            mapOf(Note.NOTE to edited.note), edited.note.isNotBlank())

        val changes = DetailChanges.between(original.details, edited.details)
        changes.removed.forEach { operations += deleteRow(it) }
        changes.updated.forEach { operations += updateRow(requireNotNull(it.dataId), ContactRows.detailColumns(it)) }
        changes.added.forEach {
            operations += insertRow(primary, ContactRows.detailColumns(it) + (Data.MIMETYPE to it.kind.mimeType))
        }

        if (photo !is PhotoChange.Keep) {
            stored.editableRawContactIds.forEach { rawId ->
                operations += ContentProviderOperation.newDelete(Data.CONTENT_URI)
                    .withSelection("${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?",
                        arrayOf(rawId.toString(), PhotoRow.CONTENT_ITEM_TYPE)).build()
            }
        }
        if (photo is PhotoChange.Replace) {
            operations += insertRow(primary, mapOf(
                Data.MIMETYPE to PhotoRow.CONTENT_ITEM_TYPE, PhotoRow.PHOTO to photo.jpeg, Data.IS_SUPER_PRIMARY to 1
            ))
        }
        if (operations.isNotEmpty()) apply(operations)
    }

    /** The parts of [stored] that the editor may change. Details keep their row IDs. */
    fun editable(stored: StoredContact): ContactRecord {
        val primary = stored.primaryRawContactId ?: return ContactRecord(name = stored.record.name)
        val single = ContactRows.toRecord(stored.rows.filter { it.rawContactId == primary })
        val noteRow = stored.rows.firstOrNull { it.rawContactId == primary && it.mimeType == Note.CONTENT_ITEM_TYPE }
        return single.copy(
            note = noteRow?.values?.get(Note.NOTE).orEmpty(),
            details = stored.rows.filter { it.rawContactId in stored.editableRawContactIds }
                .mapNotNull(ContactRows::toDetail)
        )
    }

    fun setStarred(contactId: Long, starred: Boolean) {
        val values = ContentValues().apply { put(Contacts.STARRED, if (starred) 1 else 0) }
        resolver.update(ContentUris.withAppendedId(Contacts.CONTENT_URI, contactId), values, null, null)
    }

    fun delete(contact: ContactSummary): Boolean =
        resolver.delete(Contacts.getLookupUri(contact.id, contact.lookupKey), null, null) > 0

    private fun addInsert(operations: ArrayList<ContentProviderOperation>, record: ContactRecord, photo: ByteArray?) {
        val rawIndex = operations.size
        val modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        operations += ContentProviderOperation.newInsert(RawContacts.CONTENT_URI)
            .withValue(RawContacts.ACCOUNT_TYPE, if (modern) RawContacts.getLocalAccountType(context) else null)
            .withValue(RawContacts.ACCOUNT_NAME, if (modern) RawContacts.getLocalAccountName(context) else null)
            .withValue(RawContacts.STARRED, if (record.starred) 1 else 0)
            .build()
        val rows = ContactRows.fromRecord(record) + listOfNotNull(photo?.let {
            mapOf(Data.MIMETYPE to PhotoRow.CONTENT_ITEM_TYPE, PhotoRow.PHOTO to it)
        })
        rows.forEach { columns ->
            operations += ContentProviderOperation.newInsert(Data.CONTENT_URI)
                .withValueBackReference(Data.RAW_CONTACT_ID, rawIndex)
                .withColumns(columns).build()
        }
    }

    private fun insertRow(rawContactId: Long, columns: Map<String, Any?>) =
        ContentProviderOperation.newInsert(Data.CONTENT_URI)
            .withValue(Data.RAW_CONTACT_ID, rawContactId).withColumns(columns).build()

    private fun updateRow(id: Long, columns: Map<String, Any?>) =
        ContentProviderOperation.newUpdate(ContentUris.withAppendedId(Data.CONTENT_URI, id))
            .withColumns(columns).withExpectedCount(1).build()

    private fun deleteRow(id: Long) =
        ContentProviderOperation.newDelete(ContentUris.withAppendedId(Data.CONTENT_URI, id)).build()

    private fun ContentProviderOperation.Builder.withColumns(columns: Map<String, Any?>) =
        apply { columns.forEach { (column, value) -> withValue(column, value) } }

    @Throws(RemoteException::class, OperationApplicationException::class)
    private fun apply(operations: ArrayList<ContentProviderOperation>): Array<ContentProviderResult> =
        resolver.applyBatch(ContactsContract.AUTHORITY, operations)

    private fun summaries(uri: Uri, order: String? = null): List<ContactSummary> = resolver.query(
        uri, arrayOf(Contacts._ID, Contacts.LOOKUP_KEY, Contacts.DISPLAY_NAME_PRIMARY, Contacts.PHOTO_URI, Contacts.STARRED,
            Contacts.SORT_KEY_PRIMARY),
        null, null, order
    )?.use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(ContactSummary(
                cursor.getLong(0), cursor.getString(1).orEmpty(), cursor.getString(2).orEmpty(),
                cursor.getString(3), cursor.getInt(4) != 0, cursor.getString(5).orEmpty()
            ))
        }
    }.orEmpty()

    private fun dataCursor(selection: String?, args: Array<String>?): Cursor? = resolver.query(
        Data.CONTENT_URI,
        arrayOf(Data._ID, Data.RAW_CONTACT_ID, Data.MIMETYPE, Data.CONTACT_ID, Data.STARRED, Data.PHOTO_ID) +
            ContactRows.COLUMNS,
        // Photo rows hold blobs in other columns and are read separately.
        listOfNotNull(selection, "${Data.MIMETYPE}!='${PhotoRow.CONTENT_ITEM_TYPE}'").joinToString(" AND "),
        args, "${Data.CONTACT_ID}, ${Data.RAW_CONTACT_ID}, ${Data._ID}"
    )

    private fun Cursor.row() = ContactRow(
        getLong(0), getLong(1), getString(2).orEmpty(),
        ContactRows.COLUMNS.withIndex().associate { (index, column) ->
            column to if (getType(6 + index) == Cursor.FIELD_TYPE_BLOB) null else getString(6 + index)
        }
    )
}

class DetailChanges(val added: List<ContactDetail>, val updated: List<ContactDetail>, val removed: List<Long>) {
    companion object {
        fun between(original: List<ContactDetail>, edited: List<ContactDetail>): DetailChanges {
            val before = original.associateBy { it.dataId }
            val kept = edited.filter { it.dataId != null && it.dataId in before }
            val keptIds = kept.mapNotNull { it.dataId }.toSet()
            return DetailChanges(
                added = edited.filter { it.dataId == null },
                updated = kept.filter { it != before[it.dataId] },
                removed = original.mapNotNull { it.dataId }.filter { it !in keptIds }
            )
        }
    }
}
