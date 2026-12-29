@file:Suppress("DEPRECATION") // Im is deprecated, but existing contacts still contain it

package com.silentpulse.messenger.feature.addressbook

import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Im
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import android.provider.ContactsContract.CommonDataKinds.Website

data class ContactSummary(
    val id: Long,
    val lookupKey: String,
    val name: String,
    val photoUri: String?,
    val starred: Boolean,
    /** Orders the contact, and unlike [name] leaves out titles such as "Dr." */
    val sortKey: String = name
)

data class ContactName(
    val prefix: String = "",
    val given: String = "",
    val middle: String = "",
    val family: String = "",
    val suffix: String = ""
) {
    val full: String
        get() = listOf(prefix, given, middle, family, suffix).filter { it.isNotBlank() }.joinToString(" ")
}

data class PostalParts(
    val street: String = "",
    val poBox: String = "",
    val neighborhood: String = "",
    val city: String = "",
    val region: String = "",
    val postcode: String = "",
    val country: String = ""
) {
    val formatted: String
        get() = listOf(
            street, poBox, neighborhood,
            listOf(city, listOf(region, postcode).filter { it.isNotBlank() }.joinToString(" "))
                .filter { it.isNotBlank() }.joinToString(", "),
            country
        ).filter { it.isNotBlank() }.joinToString("\n")
}

/** Kinds that store their value in DATA1, their type in DATA2 and any custom label in DATA3. */
enum class DetailKind(val mimeType: String, val defaultType: Int) {
    PHONE(Phone.CONTENT_ITEM_TYPE, Phone.TYPE_MOBILE),
    EMAIL(Email.CONTENT_ITEM_TYPE, Email.TYPE_HOME),
    ADDRESS(StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.TYPE_HOME),
    WEBSITE(Website.CONTENT_ITEM_TYPE, Website.TYPE_HOMEPAGE),
    EVENT(Event.CONTENT_ITEM_TYPE, Event.TYPE_BIRTHDAY),
    RELATION(Relation.CONTENT_ITEM_TYPE, Relation.TYPE_FRIEND)
}

data class ContactDetail(
    val kind: DetailKind,
    val value: String,
    val type: Int = kind.defaultType,
    val label: String? = null,
    val postal: PostalParts? = null,
    val dataId: Long? = null
)

data class ImHandle(val protocol: String, val handle: String)

data class ContactRecord(
    val name: ContactName = ContactName(),
    val nickname: String = "",
    val company: String = "",
    val department: String = "",
    val jobTitle: String = "",
    val note: String = "",
    val details: List<ContactDetail> = emptyList(),
    val ims: List<ImHandle> = emptyList(),
    val starred: Boolean = false,
    val hasPhoto: Boolean = false
) {
    val displayName: String
        get() = name.full.ifBlank {
            company.ifBlank { nickname.ifBlank { details.firstOrNull()?.value.orEmpty() } }
        }

    val isEmpty: Boolean
        get() = displayName.isBlank() && note.isBlank() && ims.isEmpty() && jobTitle.isBlank()
}

/** One row of the contacts provider's data table. [values] is keyed by column name. */
data class ContactRow(
    val id: Long,
    val rawContactId: Long,
    val mimeType: String,
    val values: Map<String, String?>
)

object ContactRows {
    val COLUMNS = (1..10).map { "data$it" }

    private const val VALUE = "data1"
    private const val TYPE = "data2"
    private const val LABEL = "data3"
    private const val TYPE_CUSTOM = 0

    @Suppress("DEPRECATION")
    private val protocols = mapOf(
        Im.PROTOCOL_AIM to "aim",
        Im.PROTOCOL_MSN to "msnim",
        Im.PROTOCOL_YAHOO to "ymsgr",
        Im.PROTOCOL_SKYPE to "skype",
        Im.PROTOCOL_QQ to "qq",
        Im.PROTOCOL_GOOGLE_TALK to "gtalk",
        Im.PROTOCOL_ICQ to "icq",
        Im.PROTOCOL_JABBER to "xmpp"
    )

    fun toDetail(row: ContactRow): ContactDetail? {
        val kind = DetailKind.entries.firstOrNull { it.mimeType == row.mimeType } ?: return null
        val value = row.values[VALUE]?.takeIf { it.isNotBlank() } ?: return null
        val postal = if (kind != DetailKind.ADDRESS) null else PostalParts(
            street = row[StructuredPostal.STREET],
            poBox = row[StructuredPostal.POBOX],
            neighborhood = row[StructuredPostal.NEIGHBORHOOD],
            city = row[StructuredPostal.CITY],
            region = row[StructuredPostal.REGION],
            postcode = row[StructuredPostal.POSTCODE],
            country = row[StructuredPostal.COUNTRY]
        )
        return ContactDetail(
            kind, value, row.values[TYPE]?.toIntOrNull() ?: kind.defaultType,
            row.values[LABEL]?.takeIf { it.isNotBlank() }, postal, row.id
        )
    }

    /** Merges a contact's rows. The same value stored by several accounts is reported once. */
    fun toRecord(rows: List<ContactRow>, starred: Boolean = false, hasPhoto: Boolean = false): ContactRecord {
        fun first(mimeType: String) = rows.firstOrNull { row ->
            row.mimeType == mimeType && row.values.any { !it.value.isNullOrBlank() }
        }

        val organization = first(Organization.CONTENT_ITEM_TYPE)
        return ContactRecord(
            name = first(StructuredName.CONTENT_ITEM_TYPE)?.let(::toName) ?: ContactName(),
            nickname = first(Nickname.CONTENT_ITEM_TYPE)?.get(Nickname.NAME).orEmpty(),
            company = organization?.get(Organization.COMPANY).orEmpty(),
            department = organization?.get(Organization.DEPARTMENT).orEmpty(),
            jobTitle = organization?.get(Organization.TITLE).orEmpty(),
            note = rows.filter { it.mimeType == Note.CONTENT_ITEM_TYPE }
                .map { it[Note.NOTE] }.filter { it.isNotBlank() }.distinct().joinToString("\n\n"),
            details = rows.mapNotNull(::toDetail).distinctBy { it.kind to normalize(it) },
            ims = rows.filter { it.mimeType == Im.CONTENT_ITEM_TYPE && it[Im.DATA].isNotBlank() }.map { row ->
                val protocol = protocols[row.values[Im.PROTOCOL]?.toIntOrNull()]
                    ?: row[Im.CUSTOM_PROTOCOL].ifBlank { "im" }
                ImHandle(protocol, row[Im.DATA])
            }.distinct(),
            starred = starred,
            hasPhoto = hasPhoto
        )
    }

    fun toName(row: ContactRow): ContactName {
        val name = ContactName(
            row[StructuredName.PREFIX], row[StructuredName.GIVEN_NAME], row[StructuredName.MIDDLE_NAME],
            row[StructuredName.FAMILY_NAME], row[StructuredName.SUFFIX]
        )
        return if (name.full.isBlank()) ContactName(given = row[StructuredName.DISPLAY_NAME]) else name
    }

    /** Column values, including the MIME type, for each data row needed to store [record]. */
    fun fromRecord(record: ContactRecord): List<Map<String, Any?>> = listOfNotNull(
        nameColumns(record.name).takeIf { record.name.full.isNotBlank() }
            ?.withType(StructuredName.CONTENT_ITEM_TYPE),
        mapOf(Nickname.NAME to record.nickname).takeIf { record.nickname.isNotBlank() }
            ?.withType(Nickname.CONTENT_ITEM_TYPE),
        mapOf(
            Organization.COMPANY to record.company.orNull(),
            Organization.DEPARTMENT to record.department.orNull(),
            Organization.TITLE to record.jobTitle.orNull()
        ).takeIf { columns -> columns.values.any { it != null } }?.withType(Organization.CONTENT_ITEM_TYPE),
        mapOf(Note.NOTE to record.note).takeIf { record.note.isNotBlank() }?.withType(Note.CONTENT_ITEM_TYPE)
    ) + record.details.map { detailColumns(it).withType(it.kind.mimeType) } + record.ims.map { im ->
        val known = protocols.entries.firstOrNull { it.value.equals(im.protocol, ignoreCase = true) }
        @Suppress("DEPRECATION")
        mapOf(
            Im.DATA to im.handle,
            Im.PROTOCOL to (known?.key ?: Im.PROTOCOL_CUSTOM),
            Im.CUSTOM_PROTOCOL to if (known == null) im.protocol else null
        ).withType(Im.CONTENT_ITEM_TYPE)
    }

    fun nameColumns(name: ContactName): Map<String, Any?> = mapOf(
        StructuredName.PREFIX to name.prefix.orNull(),
        StructuredName.GIVEN_NAME to name.given.orNull(),
        StructuredName.MIDDLE_NAME to name.middle.orNull(),
        StructuredName.FAMILY_NAME to name.family.orNull(),
        StructuredName.SUFFIX to name.suffix.orNull()
    )

    fun detailColumns(detail: ContactDetail): Map<String, Any?> {
        val postal = detail.postal
        val value: Map<String, Any?> = if (detail.kind == DetailKind.ADDRESS && postal != null) mapOf(
            StructuredPostal.STREET to postal.street.orNull(),
            StructuredPostal.POBOX to postal.poBox.orNull(),
            StructuredPostal.NEIGHBORHOOD to postal.neighborhood.orNull(),
            StructuredPostal.CITY to postal.city.orNull(),
            StructuredPostal.REGION to postal.region.orNull(),
            StructuredPostal.POSTCODE to postal.postcode.orNull(),
            StructuredPostal.COUNTRY to postal.country.orNull()
        ) else mapOf(VALUE to detail.value)
        return value + mapOf(TYPE to detail.type, LABEL to detail.label.takeIf { detail.type == TYPE_CUSTOM })
    }

    fun normalize(detail: ContactDetail): String = when (detail.kind) {
        DetailKind.PHONE -> detail.value.filter { it.isLetterOrDigit() || it in "+*#,;" }.lowercase()
            .ifEmpty { detail.value }
        DetailKind.ADDRESS -> detail.value.filter { it.isLetterOrDigit() }.lowercase()
        else -> detail.value.trim().lowercase()
    }

    private operator fun ContactRow.get(column: String): String = values[column].orEmpty()
    private fun String.orNull(): String? = takeIf { it.isNotBlank() }
    private fun Map<String, Any?>.withType(mimeType: String) = this + ("mimetype" to mimeType)
}

/**
 * Recognizes imported contacts that are already stored. A contact is a duplicate only when one stored contact
 * with the same name has every imported detail, so skipping it cannot lose information.
 */
class ContactDuplicates {
    private val known = HashMap<String, MutableList<Set<String>>>()

    fun contains(record: ContactRecord): Boolean {
        val details = fingerprint(record)
        return known[nameKey(record)].orEmpty().any { it.containsAll(details) }
    }

    fun add(record: ContactRecord) {
        known.getOrPut(nameKey(record)) { mutableListOf() }.add(fingerprint(record))
    }

    private fun nameKey(record: ContactRecord) =
        record.name.full.filter { it.isLetterOrDigit() }.lowercase().ifEmpty { record.name.full.trim() }

    private fun fingerprint(record: ContactRecord): Set<String> = buildSet {
        record.details.forEach { add("${it.kind}:${ContactRows.normalize(it)}") }
        record.ims.forEach { add("im:${it.protocol.lowercase()}:${it.handle.lowercase()}") }
        mapOf(
            "nickname" to record.nickname, "company" to record.company, "department" to record.department,
            "title" to record.jobTitle, "note" to record.note
        ).forEach { (field, value) -> if (value.isNotBlank()) add("$field:${value.trim().lowercase()}") }
        if (record.hasPhoto) add("photo")
    }
}
