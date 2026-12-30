package com.silentpulse.messenger.feature.addressbook

import android.content.ContentProviderOperation
import android.content.ContentProviderResult
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.OperationApplicationException
import android.database.Cursor
import android.database.sqlite.SQLiteException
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
    val primaryRawContactId: Long?,
    /** The synced account behind [primaryRawContactId], or null when it is stored only on this device. */
    val primaryAccount: String?,
    /** Each raw contact's version, which changes whenever any app changes that contact. */
    val versions: Map<Long, Long>,
    /** The row and raw contact of the photo being shown, when it can be changed. */
    val photoRow: Pair<Long, Long>?
) {
    val record: ContactRecord = ContactRows.toRecord(rows, summary.starred, summary.photoUri != null)
}

/** The contact was changed elsewhere after it was loaded, so nothing was saved. */
class ContactChangedException : Exception()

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
        val summary = summaries(contactUri).singleOrNull() ?: return null
        // Another app may ask to edit one account's part of a contact. Leave the other accounts alone then.
        val requestedRawId = uri.lastPathSegment?.toLongOrNull()?.takeIf { uri.pathSegments.first() == "raw_contacts" }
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
        try {
            resolver.query(
                RawContacts.CONTENT_URI, arrayOf(RawContacts._ID),
                "${RawContacts.CONTACT_ID}=? AND raw_contact_is_read_only=1", arrayOf(summary.id.toString()), null
            )?.use { cursor -> while (cursor.moveToNext()) readOnlyIds += cursor.getLong(0) }
        } catch (_: SQLiteException) {
            // Not every provider has this column
        } catch (_: IllegalArgumentException) {
            // Not every provider allows this column
        }
        val accounts = mutableMapOf<Long, String?>()
        val versions = mutableMapOf<Long, Long>()
        val localType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) RawContacts.getLocalAccountType(context) else null
        val all = mutableListOf<Long>()
        val editable = mutableListOf<Long>()
        resolver.query(
            RawContacts.CONTENT_URI,
            arrayOf(RawContacts._ID, RawContacts.ACCOUNT_TYPE, RawContacts.ACCOUNT_NAME, RawContacts.VERSION),
            "${RawContacts.CONTACT_ID}=? AND ${RawContacts.DELETED}=0", arrayOf(summary.id.toString()), RawContacts._ID
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                all += id
                versions[id] = cursor.getLong(3)
                accounts[id] = cursor.getString(2).takeIf { cursor.getString(1) != null && cursor.getString(1) != localType }
                if (cursor.getString(1) !in readOnlyTypes && id !in readOnlyIds &&
                    (requestedRawId == null || requestedRawId == id)) editable += id
            }
        }
        val nameSource = resolver.query(contactUri, arrayOf(Contacts.NAME_RAW_CONTACT_ID), null, null, null)
            ?.use { if (it.moveToFirst()) it.getLong(0) else null }
        val photoId = resolver.query(contactUri, arrayOf(Contacts.PHOTO_ID), null, null, null)
            ?.use { if (it.moveToFirst()) it.getLong(0) else 0 } ?: 0
        val photoRow = if (photoId == 0L) null else resolver.query(
            Data.CONTENT_URI, arrayOf(Data._ID, Data.RAW_CONTACT_ID), "${Data._ID}=?", arrayOf(photoId.toString()), null
        )?.use { if (it.moveToFirst()) it.getLong(0) to it.getLong(1) else null }?.takeIf { it.second in editable }
        val primary = nameSource?.takeIf { it in editable } ?: editable.firstOrNull()
        return StoredContact(summary, rows, all, editable, primary, accounts[primary], versions, photoRow)
    }

    /** Accepts contact, lookup, raw contact and data URIs. */
    private fun resolve(uri: Uri): Uri? {
        if (uri.authority != ContactsContract.AUTHORITY) return null
        val path = uri.pathSegments
        val hasId = path.size == 2 && path[1].toLongOrNull() != null
        return when (path.firstOrNull()) {
            "raw_contacts" -> if (!hasId) null
                else RawContacts.getContactLookupUri(resolver, uri)?.let { Contacts.lookupContact(resolver, it) }
            "data" -> if (!hasId) null
                else Data.getContactLookupUri(resolver, uri)?.let { Contacts.lookupContact(resolver, it) }
            "contacts" -> when {
                path.getOrNull(1) == "lookup" && path.size in 3..4 -> Contacts.lookupContact(resolver, uri)
                hasId -> uri
                else -> null
            }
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

    /** Visits every contact, including those whose only data is a photo or something this app cannot read. */
    fun forEachRecord(block: (contactId: Long, record: ContactRecord) -> Unit) {
        val cursor = dataCursor(null, null) ?: throw RemoteException("Contacts unavailable")
        val visited = HashSet<Long>()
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
                    visited += id
                    val record = ContactRows.toRecord(rows, isStarred, hasPhoto)
                    block(id, if (record.isEmpty) record.copy(name = ContactName(given = displayName(id))) else record)
                    rows = mutableListOf()
                }
            }
        }
        summaries(Contacts.CONTENT_URI).filter { it.id !in visited }.forEach {
            block(it.id, ContactRecord(ContactName(given = it.name), starred = it.starred, hasPhoto = it.photoUri != null))
        }
    }

    private fun displayName(contactId: Long): String =
        summaries(ContentUris.withAppendedId(Contacts.CONTENT_URI, contactId)).firstOrNull()?.name.orEmpty()

    fun photo(contactId: Long): ByteArray? {
        val uri = ContentUris.withAppendedId(Contacts.CONTENT_URI, contactId)
        return Contacts.openContactPhotoInputStream(resolver, uri, true)?.use { it.readBytes() }
    }

    /** Stores a new contact on this device only, never in a synced account, and returns its address. */
    fun insert(contact: ImportedContact): Uri? {
        val operations = ArrayList<ContentProviderOperation>()
        addInsert(operations, contact.record, contact.photo)
        return apply(operations).first().uri?.let(::lookupUri)
    }

    /** Stores all [contacts] on this device in one transaction, or none of them. Returns whether they were stored. */
    fun insertAll(contacts: List<ImportedContact>): Boolean {
        val operations = ArrayList<ContentProviderOperation>()
        contacts.forEach { addInsert(operations, it.record, it.photo) }
        val newest = newestRawContact()
        return try {
            apply(operations)
            true
        } catch (_: OperationApplicationException) {
            false
        } catch (e: SecurityException) {
            throw e
        } catch (_: Exception) {
            // The reply can be lost after the contacts were stored. Trying again would then store them twice.
            newestRawContact() > newest
        }
    }

    private fun newestRawContact(): Long = resolver.query(
        RawContacts.CONTENT_URI, arrayOf(RawContacts._ID), null, null, "${RawContacts._ID} DESC"
    )?.use { if (it.moveToFirst()) it.getLong(0) else 0L } ?: throw RemoteException("Contacts unavailable")

    fun lookupUri(rawContactUri: Uri): Uri? = RawContacts.getContactLookupUri(resolver, rawContactUri)

    /** Returns the saved contact's address. Throws [ContactChangedException] rather than overwrite newer changes. */
    fun save(stored: StoredContact, edited: ContactRecord, photo: PhotoChange): Uri? {
        val address = Contacts.getLookupUri(stored.summary.id, stored.summary.lookupKey)
        if (edited == editable(stored) && photo is PhotoChange.Keep) return address
        val primary = stored.primaryRawContactId
        val operations = ArrayList<ContentProviderOperation>()
        // The provider checks these inside the same transaction, before it changes anything
        stored.versions.filterKeys { primary == null || it in stored.editableRawContactIds }.forEach { (rawId, version) ->
            operations += ContentProviderOperation.newAssertQuery(RawContacts.CONTENT_URI)
                .withSelection("${RawContacts._ID}=? AND ${RawContacts.CONTACT_ID}=? AND ${RawContacts.VERSION}=? AND " +
                    "${RawContacts.DELETED}=0", arrayOf(rawId, stored.summary.id, version).map { it.toString() }.toTypedArray())
                .withExpectedCount(1).build()
        }
        if (primary == null) {
            // Every linked account is read-only, so keep the changes in a device contact joined to them.
            val original = stored.record.details.map { it.kind to it.value }.toSet()
            val additions = edited.copy(details = edited.details.filter { (it.kind to it.value) !in original })
            val index = operations.size
            addInsert(operations, additions, (photo as? PhotoChange.Replace)?.jpeg)
            stored.rawContactIds.forEach { rawId ->
                operations += ContentProviderOperation.newUpdate(AggregationExceptions.CONTENT_URI)
                    .withValue(AggregationExceptions.TYPE, AggregationExceptions.TYPE_KEEP_TOGETHER)
                    .withValueBackReference(AggregationExceptions.RAW_CONTACT_ID1, index)
                    .withValue(AggregationExceptions.RAW_CONTACT_ID2, rawId)
                    .build()
            }
            applyIfUnchanged(stored, operations)
            return address
        }

        val original = editable(stored)
        val rows = stored.rows.filter { it.rawContactId == primary }
        fun single(mimeType: String, changed: Boolean, columns: Map<String, Any?>, keep: Boolean) {
            if (!changed) return
            val row = ContactRows.source(rows, mimeType)
            when {
                row == null && keep -> operations += insertRow(primary, columns + (Data.MIMETYPE to mimeType))
                row != null && (keep || ContactRows.hasHiddenValues(row)) -> operations += updateRow(row.id, columns)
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
            edited.company.isNotBlank() || edited.jobTitle.isNotBlank())
        single(Note.CONTENT_ITEM_TYPE, original.note != edited.note,
            mapOf(Note.NOTE to edited.note), edited.note.isNotBlank())

        val changes = DetailChanges.between(original.details, edited.details)
        changes.removed.forEach { operations += deleteRow(it) }
        changes.updated.forEach { operations += updateRow(requireNotNull(it.dataId), ContactRows.detailColumns(it)) }
        changes.added.forEach {
            operations += insertRow(primary, ContactRows.detailColumns(it) + (Data.MIMETYPE to it.kind.mimeType))
        }

        // Other linked accounts keep their own photos
        if (photo is PhotoChange.Remove) stored.photoRow?.let { operations += deleteRow(it.first) }
        if (photo is PhotoChange.Replace) {
            val ownPhoto = "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?"
            val arguments = arrayOf(primary.toString(), PhotoRow.CONTENT_ITEM_TYPE)
            operations += ContentProviderOperation.newDelete(Data.CONTENT_URI).withSelection(ownPhoto, arguments).build()
            operations += insertRow(primary, mapOf(
                Data.MIMETYPE to PhotoRow.CONTENT_ITEM_TYPE, PhotoRow.PHOTO to photo.jpeg, Data.IS_SUPER_PRIMARY to 1
            ))
            // The provider can drop a photo without reporting it, which would lose the old one too
            operations += ContentProviderOperation.newAssertQuery(Data.CONTENT_URI)
                .withSelection(ownPhoto, arguments).withExpectedCount(1).build()
        }
        applyIfUnchanged(stored, operations)
        return lookupUri(ContentUris.withAppendedId(RawContacts.CONTENT_URI, primary)) ?: address
    }

    private fun applyIfUnchanged(stored: StoredContact, operations: ArrayList<ContentProviderOperation>) {
        try {
            apply(operations)
        } catch (e: OperationApplicationException) {
            val current = load(ContentUris.withAppendedId(Contacts.CONTENT_URI, stored.summary.id))
            if (current?.versions != stored.versions) throw ContactChangedException()
            throw e
        }
    }

    /** The parts of [stored] that the editor may change. Details keep their row IDs. */
    fun editable(stored: StoredContact): ContactRecord {
        val primary = stored.primaryRawContactId ?: return ContactRecord(name = stored.record.name)
        val single = ContactRows.toRecord(stored.rows.filter { it.rawContactId == primary })
        val noteRow = stored.rows.firstOrNull { it.rawContactId == primary && it.mimeType == Note.CONTENT_ITEM_TYPE }
        return single.copy(
            note = noteRow?.values?.get(Note.NOTE).orEmpty(),
            details = stored.rows.filter { it.rawContactId in stored.editableRawContactIds }
                .mapNotNull(ContactRows::toDetail),
            otherNicknames = emptyList(),
            otherJobs = emptyList()
        )
    }

    fun setStarred(contactId: Long, starred: Boolean): Boolean {
        val values = ContentValues().apply { put(Contacts.STARRED, if (starred) 1 else 0) }
        return resolver.update(ContentUris.withAppendedId(Contacts.CONTENT_URI, contactId), values, null, null) > 0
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
                added = edited.filter { it.dataId == null || it.dataId !in before },
                updated = kept.filter { it != before[it.dataId] },
                removed = original.mapNotNull { it.dataId }.filter { it !in keptIds }
            )
        }
    }
}
