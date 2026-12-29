package com.silentpulse.messenger.feature.addressbook

import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import android.provider.ContactsContract.CommonDataKinds.Website
import ezvcard.VCard
import ezvcard.VCardVersion
import ezvcard.io.text.VCardReader
import ezvcard.io.text.VCardWriter
import ezvcard.parameter.AddressType
import ezvcard.parameter.EmailType
import ezvcard.parameter.ImageType
import ezvcard.parameter.TelephoneType
import ezvcard.property.Address
import ezvcard.property.Birthday
import ezvcard.property.Categories
import ezvcard.property.DateOrTimeProperty
import ezvcard.property.Impp
import ezvcard.property.Nickname
import ezvcard.property.Organization
import ezvcard.property.Photo
import ezvcard.property.StructuredName
import ezvcard.property.Telephone
import ezvcard.property.Title
import ezvcard.property.Url
import ezvcard.property.VCardProperty
import ezvcard.util.PartialDate
import java.io.Closeable
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.PushbackInputStream
import java.util.Calendar
import java.util.Locale

class ImportedContact(val record: ContactRecord, val photo: ByteArray?)

/** Streams contacts out of a vCard 2.1, 3.0 or 4.0 file one at a time, so photos never accumulate in memory. */
class ContactVCardReader(input: InputStream) : Closeable {
    private val reader = VCardReader(decode(input))

    fun next(): ImportedContact? {
        while (true) {
            val card = reader.readNext() ?: return null
            val photo = card.photos.firstNotNullOfOrNull { it.data?.takeIf { data -> data.isNotEmpty() } }
            val record = ContactVCards.toRecord(card, photo != null)
            if (!record.isEmpty) return ImportedContact(record, photo)
        }
    }

    override fun close() = reader.close()

    private fun decode(input: InputStream): InputStreamReader {
        val stream = PushbackInputStream(input.buffered(), 3)
        val head = ByteArray(3)
        var count = 0
        while (count < head.size) {
            val read = stream.read(head, count, head.size - count)
            if (read < 0) break
            count += read
        }
        fun startsWith(vararg bytes: Int) =
            count >= bytes.size && bytes.indices.all { head[it] == bytes[it].toByte() }
        val (charset, skip) = when {
            startsWith(0xEF, 0xBB, 0xBF) -> Charsets.UTF_8 to 3
            startsWith(0xFF, 0xFE) -> Charsets.UTF_16LE to 2
            startsWith(0xFE, 0xFF) -> Charsets.UTF_16BE to 2
            else -> Charsets.UTF_8 to 0
        }
        if (count > skip) stream.unread(head, skip, count - skip)
        return InputStreamReader(stream, charset)
    }
}

/** Writes vCard 3.0, the version other contacts apps read most reliably. */
class ContactVCardWriter(output: OutputStream) : Closeable {
    private val writer = VCardWriter(OutputStreamWriter(output, Charsets.UTF_8), VCardVersion.V3_0).apply {
        isAddProdId = false
    }

    fun write(record: ContactRecord, photo: ByteArray?) = writer.write(ContactVCards.fromRecord(record, photo))

    override fun close() = writer.close()
}

object ContactVCards {
    private const val LABEL = "X-ABLabel"
    private const val DATE = "X-ABDATE"
    private const val RELATED = "X-ABRELATEDNAMES"
    private const val OMIT_YEAR = "X-APPLE-OMIT-YEAR"
    private const val YEARLESS = 1604
    private const val STARRED = "starred"
    private const val CUSTOM = 0

    /** Types with no portable vCard equivalent, written as labels in the form Apple and Google both use. */
    private val labels: Map<DetailKind, Map<Int, String>> = mapOf(
        DetailKind.PHONE to mapOf(
            Phone.TYPE_MAIN to "Main", Phone.TYPE_CALLBACK to "Callback", Phone.TYPE_CAR to "Car",
            Phone.TYPE_COMPANY_MAIN to "Company Main", Phone.TYPE_ISDN to "ISDN", Phone.TYPE_RADIO to "Radio",
            Phone.TYPE_TELEX to "Telex", Phone.TYPE_TTY_TDD to "TTY TDD", Phone.TYPE_WORK_PAGER to "Work Pager",
            Phone.TYPE_ASSISTANT to "Assistant", Phone.TYPE_MMS to "MMS"
        ),
        DetailKind.EMAIL to mapOf(Email.TYPE_MOBILE to "Mobile"),
        DetailKind.WEBSITE to mapOf(
            Website.TYPE_HOMEPAGE to "HomePage", Website.TYPE_BLOG to "Blog", Website.TYPE_PROFILE to "Profile",
            Website.TYPE_HOME to "Home", Website.TYPE_WORK to "Work", Website.TYPE_FTP to "FTP"
        ),
        DetailKind.EVENT to mapOf(Event.TYPE_ANNIVERSARY to "Anniversary", Event.TYPE_OTHER to "Other"),
        DetailKind.RELATION to mapOf(
            Relation.TYPE_ASSISTANT to "Assistant", Relation.TYPE_BROTHER to "Brother",
            Relation.TYPE_CHILD to "Child", Relation.TYPE_DOMESTIC_PARTNER to "Partner",
            Relation.TYPE_FATHER to "Father", Relation.TYPE_FRIEND to "Friend", Relation.TYPE_MANAGER to "Manager",
            Relation.TYPE_MOTHER to "Mother", Relation.TYPE_PARENT to "Parent",
            Relation.TYPE_REFERRED_BY to "Referred By", Relation.TYPE_RELATIVE to "Relative",
            Relation.TYPE_SISTER to "Sister", Relation.TYPE_SPOUSE to "Spouse"
        )
    )

    private val otherTypes = mapOf(
        DetailKind.PHONE to Phone.TYPE_OTHER, DetailKind.EMAIL to Email.TYPE_OTHER,
        DetailKind.ADDRESS to StructuredPostal.TYPE_OTHER, DetailKind.WEBSITE to Website.TYPE_OTHER,
        DetailKind.EVENT to Event.TYPE_OTHER, DetailKind.RELATION to Relation.TYPE_FRIEND
    )

    fun fromRecord(record: ContactRecord, photo: ByteArray?): VCard = VCard(VCardVersion.V3_0).apply {
        setProperty(StructuredName().apply {
            family = record.name.family.orNull()
            given = record.name.given.orNull()
            record.name.middle.orNull()?.let { additionalNames.add(it) }
            record.name.prefix.orNull()?.let { prefixes.add(it) }
            record.name.suffix.orNull()?.let { suffixes.add(it) }
        })
        setFormattedName(record.displayName)
        record.nickname.orNull()?.let { setNickname(it) }
        if (record.company.isNotBlank() || record.department.isNotBlank()) {
            setProperty(Organization().apply {
                values.add(record.company)
                record.department.orNull()?.let { values.add(it) }
            })
        }
        record.jobTitle.orNull()?.let { addTitle(it) }
        record.note.orNull()?.let { addNote(it) }
        if (record.starred) setProperty(Categories().apply { values.add(STARRED) })
        photo?.let { addPhoto(Photo(it, ImageType.JPEG)) }

        var group = 0
        fun VCardProperty.label(detail: ContactDetail) {
            val label = if (detail.type == CUSTOM) detail.label
            else labels[detail.kind]?.get(detail.type)?.let { "_\$!<$it>!\$_" }
            if (label.isNullOrBlank()) return
            this.group = "item${++group}"
            addExtendedProperty(LABEL, label).group = this.group
        }

        record.details.forEach { detail ->
            when (detail.kind) {
                DetailKind.PHONE -> addTelephoneNumber(Telephone(detail.value).apply {
                    types.addAll(phoneTypes(detail.type))
                    label(detail)
                })
                DetailKind.EMAIL -> addEmail(ezvcard.property.Email(detail.value).apply {
                    types.add(EmailType.INTERNET)
                    if (detail.type == Email.TYPE_HOME) types.add(EmailType.HOME)
                    if (detail.type == Email.TYPE_WORK) types.add(EmailType.WORK)
                    label(detail)
                })
                DetailKind.ADDRESS -> addAddress(Address().apply {
                    val postal = detail.postal ?: PostalParts(street = detail.value)
                    streetAddress = postal.street.orNull()
                    poBox = postal.poBox.orNull()
                    extendedAddress = postal.neighborhood.orNull()
                    locality = postal.city.orNull()
                    region = postal.region.orNull()
                    postalCode = postal.postcode.orNull()
                    country = postal.country.orNull()
                    if (detail.type == StructuredPostal.TYPE_HOME) types.add(AddressType.HOME)
                    if (detail.type == StructuredPostal.TYPE_WORK) types.add(AddressType.WORK)
                    label(detail)
                })
                DetailKind.WEBSITE -> addUrl(Url(detail.value).apply { label(detail) })
                DetailKind.EVENT -> {
                    val date = parseDate(detail.value)
                    if (detail.type == Event.TYPE_BIRTHDAY && date != null && birthday == null) {
                        val (year, month, day) = date
                        val calendar = Calendar.getInstance().apply {
                            clear()
                            set(year ?: YEARLESS, month - 1, day, 12, 0)
                        }
                        birthday = Birthday(calendar).apply {
                            if (year == null) setParameter(OMIT_YEAR, YEARLESS.toString())
                        }
                    } else addExtendedProperty(DATE, detail.value).label(
                        if (detail.type == Event.TYPE_BIRTHDAY) detail.copy(type = CUSTOM, label = "Birthday") else detail
                    )
                }
                DetailKind.RELATION -> addExtendedProperty(RELATED, detail.value).label(detail)
            }
        }
        record.ims.forEach { im ->
            try {
                addImpp(Impp(im.protocol, im.handle))
            } catch (_: IllegalArgumentException) {
                addExtendedProperty("X-${im.protocol.filter { it.isLetterOrDigit() }.uppercase(Locale.ROOT)}", im.handle)
            }
        }
    }

    fun toRecord(card: VCard, hasPhoto: Boolean): ContactRecord {
        val groupLabels = card.extendedProperties
            .filter { it.propertyName.equals(LABEL, ignoreCase = true) && it.group != null }
            .associate { it.group.lowercase(Locale.ROOT) to it.value.orEmpty() }

        fun detail(kind: DetailKind, property: VCardProperty, value: String?, type: Int?, postal: PostalParts? = null):
            ContactDetail? {
            val text = value?.trim()?.orNull() ?: return null
            val raw = property.group?.let { groupLabels[it.lowercase(Locale.ROOT)] }.orEmpty()
            val label = raw.removePrefix("_\$!<").removeSuffix(">!\$_").trim()
            val known = labels[kind]?.entries?.firstOrNull { it.value.equals(label, ignoreCase = true) }?.key
            return when {
                known != null -> ContactDetail(kind, text, known, null, postal)
                kind == DetailKind.EVENT && label.equals("Birthday", ignoreCase = true) ->
                    ContactDetail(kind, text, Event.TYPE_BIRTHDAY)
                type != null && (label.isEmpty() || raw != label) -> ContactDetail(kind, text, type, null, postal)
                label.isNotEmpty() -> ContactDetail(kind, text, CUSTOM, label, postal)
                else -> ContactDetail(kind, text, otherTypes.getValue(kind), null, postal)
            }
        }

        val details = buildList {
            card.telephoneNumbers.forEach { phone ->
                val types = typesOf(phone)
                val number = phone.text ?: phone.uri?.let { uri ->
                    uri.number + uri.extension?.let { ";$it" }.orEmpty()
                }
                add(detail(DetailKind.PHONE, phone, number, phoneType(types)))
            }
            card.emails.forEach { email ->
                val types = typesOf(email)
                add(detail(DetailKind.EMAIL, email, email.value, when {
                    "home" in types -> Email.TYPE_HOME
                    "work" in types -> Email.TYPE_WORK
                    else -> null
                }))
            }
            card.addresses.forEach { address ->
                val types = typesOf(address)
                val postal = PostalParts(
                    address.streetAddressFull.orEmpty(), address.poBoxes.joinToString(","),
                    address.extendedAddressFull.orEmpty(), address.localities.joinToString(","),
                    address.regions.joinToString(","), address.postalCodes.joinToString(","),
                    address.countries.joinToString(",")
                ).let { if (it.formatted.isBlank()) PostalParts(street = address.label.orEmpty()) else it }
                add(detail(DetailKind.ADDRESS, address, postal.formatted, when {
                    "home" in types -> StructuredPostal.TYPE_HOME
                    "work" in types -> StructuredPostal.TYPE_WORK
                    else -> null
                }, postal))
            }
            card.urls.forEach { url ->
                val types = typesOf(url)
                add(detail(DetailKind.WEBSITE, url, url.value, when {
                    "home" in types -> Website.TYPE_HOME
                    "work" in types -> Website.TYPE_WORK
                    else -> null
                }))
            }
            card.birthdays.forEach { add(detail(DetailKind.EVENT, it, dateText(it), Event.TYPE_BIRTHDAY)) }
            card.anniversaries.forEach { add(detail(DetailKind.EVENT, it, dateText(it), Event.TYPE_ANNIVERSARY)) }
            // The parser keeps dates it cannot represent, such as a yearless vCard 3.0 birthday, as raw text.
            card.getExtendedProperties("BDAY").forEach {
                add(detail(DetailKind.EVENT, it, dateText(it.value), Event.TYPE_BIRTHDAY))
            }
            (card.getExtendedProperties("ANNIVERSARY") + card.getExtendedProperties("X-ANNIVERSARY")).forEach {
                add(detail(DetailKind.EVENT, it, dateText(it.value), Event.TYPE_ANNIVERSARY))
            }
            card.getExtendedProperties(DATE).forEach { add(detail(DetailKind.EVENT, it, dateText(it.value), null)) }
            card.getExtendedProperties(RELATED).forEach { add(detail(DetailKind.RELATION, it, it.value, null)) }
        }.filterNotNull().distinctBy { it.kind to ContactRows.normalize(it) }

        val structured = card.structuredName
        val name = ContactName(
            structured?.prefixes.orEmpty().joinToString(" ").trim(), structured?.given.orEmpty().trim(),
            structured?.additionalNames.orEmpty().joinToString(" ").trim(), structured?.family.orEmpty().trim(),
            structured?.suffixes.orEmpty().joinToString(" ").trim()
        )
        val organization = card.getProperty(Organization::class.java)?.values.orEmpty()
        val nickname = card.getProperties(Nickname::class.java).flatMap { it.values }.joinToString(", ")
        val formatted = card.formattedName?.value.orEmpty().trim()
        val derived = listOf(organization.firstOrNull().orEmpty(), nickname) + details.map { it.value }
        return ContactRecord(
            name = if (name.full.isBlank() && derived.none { it.trim() == formatted }) ContactName(given = formatted)
            else name,
            nickname = nickname,
            company = organization.firstOrNull().orEmpty().trim(),
            department = organization.drop(1).filter { it.isNotBlank() }.joinToString(", "),
            jobTitle = card.getProperties(Title::class.java).mapNotNull { it.value?.orNull() }.joinToString(", "),
            note = card.notes.mapNotNull { it.value?.orNull() }.joinToString("\n\n"),
            details = details,
            ims = card.impps.mapNotNull { im ->
                val handle = im.handle?.orNull() ?: return@mapNotNull null
                ImHandle(im.protocol ?: "im", handle)
            }.distinct(),
            starred = card.getProperties(Categories::class.java).flatMap { it.values }
                .any { it.trim().equals(STARRED, ignoreCase = true) },
            hasPhoto = hasPhoto
        )
    }

    private fun phoneTypes(type: Int): List<TelephoneType> = when (type) {
        Phone.TYPE_MOBILE -> listOf(TelephoneType.CELL)
        Phone.TYPE_HOME -> listOf(TelephoneType.HOME, TelephoneType.VOICE)
        Phone.TYPE_WORK -> listOf(TelephoneType.WORK, TelephoneType.VOICE)
        Phone.TYPE_WORK_MOBILE -> listOf(TelephoneType.WORK, TelephoneType.CELL)
        Phone.TYPE_FAX_HOME -> listOf(TelephoneType.HOME, TelephoneType.FAX)
        Phone.TYPE_FAX_WORK -> listOf(TelephoneType.WORK, TelephoneType.FAX)
        Phone.TYPE_OTHER_FAX -> listOf(TelephoneType.FAX)
        Phone.TYPE_PAGER -> listOf(TelephoneType.PAGER)
        else -> listOf(TelephoneType.VOICE)
    }

    private fun phoneType(types: Set<String>): Int? = when {
        "fax" in types && "home" in types -> Phone.TYPE_FAX_HOME
        "fax" in types && "work" in types -> Phone.TYPE_FAX_WORK
        "fax" in types -> Phone.TYPE_OTHER_FAX
        "pager" in types -> Phone.TYPE_PAGER
        "cell" in types && "work" in types -> Phone.TYPE_WORK_MOBILE
        "cell" in types || "iphone" in types -> Phone.TYPE_MOBILE
        "home" in types -> Phone.TYPE_HOME
        "work" in types -> Phone.TYPE_WORK
        "main" in types -> Phone.TYPE_MAIN
        else -> null
    }

    private fun typesOf(property: VCardProperty): Set<String> = property.getParameters("TYPE")
        .flatMap { it.split(',') }.map { it.trim().lowercase(Locale.ROOT) }.toSet()

    private fun dateText(property: DateOrTimeProperty): String? {
        property.calendar?.let { calendar ->
            val year = calendar.get(Calendar.YEAR)
            return formatDate(
                year.takeUnless { property.getParameter(OMIT_YEAR) == year.toString() },
                calendar.get(Calendar.MONTH) + 1, calendar.get(Calendar.DAY_OF_MONTH)
            )
        }
        property.partialDate?.let { return dateText(it) ?: it.toISO8601(true) }
        return dateText(property.text)
    }

    private fun dateText(date: PartialDate): String? {
        return formatDate(date.year, date.month ?: return null, date.date ?: return null)
    }

    private fun dateText(text: String?): String? {
        val (year, month, day) = parseDate(text.orEmpty()) ?: return text
        return formatDate(year, month, day)
    }

    private fun formatDate(year: Int?, month: Int, day: Int): String =
        if (year == null) String.format(Locale.ROOT, "--%02d-%02d", month, day)
        else String.format(Locale.ROOT, "%04d-%02d-%02d", year, month, day)

    /** Year (null when omitted), month and day. */
    fun parseDate(text: String): Triple<Int?, Int, Int>? {
        val match = Regex("""^(?:(\d{4})-?|--)(\d{2})-?(\d{2})(?:T.*)?$""").find(text.trim()) ?: return null
        val (year, month, day) = match.destructured
        if (month.toInt() !in 1..12 || day.toInt() !in 1..31) return null
        return Triple(year.toIntOrNull(), month.toInt(), day.toInt())
    }

    private fun String.orNull(): String? = takeIf { it.isNotBlank() }
}
