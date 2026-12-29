package com.silentpulse.messenger.feature.addressbook

import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.Intents.Insert
import android.text.InputType
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.silentpulse.messenger.R
import com.silentpulse.messenger.common.base.QkThemedActivity
import com.silentpulse.messenger.interactor.SyncContacts
import dagger.android.AndroidInjection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/** Keeps unsaved edits while the activity is recreated, for example by rotation. */
class ContactDraft : ViewModel() {
    var stored: StoredContact? = null
    var original: ContactRecord? = null
    var edited: ContactRecord? = null
    var photo: PhotoChange = PhotoChange.Keep
    var storedPhoto: ByteArray? = null
    var saving = false
}

class ContactEditActivity : QkThemedActivity() {
    @Inject lateinit var syncContacts: SyncContacts

    private class DetailField(var detail: ContactDetail, val input: EditText)

    private val store by lazy { AddressBookStore(applicationContext) }
    private val draft by lazy { ViewModelProvider(this)[ContactDraft::class.java] }
    private val fields = mutableListOf<DetailField>()
    private val sections = mutableMapOf<DetailKind, LinearLayout>()

    private val pickPhoto = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val jpeg = withContext(Dispatchers.IO) {
                try {
                    contentResolver.openInputStream(uri)?.use { it.readBytes() }?.let(ContactPhotos::toJpeg)
                } catch (_: Exception) {
                    null
                }
            }
            if (jpeg == null) toast(R.string.contact_photo_failed) else {
                draft.photo = PhotoChange.Replace(jpeg)
                showPhoto()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AndroidInjection.inject(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.contact_edit_activity)
        val editing = intent.action == Intent.ACTION_EDIT
        title = getString(if (editing) R.string.contact_edit else R.string.contact_new)
        showBackButton(true)
        onBackPressedDispatcher.addCallback(this) { confirmDiscard() }
        findViewById<Button>(R.id.changePhoto).setOnClickListener { changePhoto() }

        val edited = draft.edited
        if (edited != null) show(edited) else load(editing)
    }

    private fun load(editing: Boolean) = lifecycleScope.launch {
        try {
            if (editing) {
                val (stored, photo) = withContext(Dispatchers.IO) {
                    val stored = intent.data?.let { store.load(it) }
                    stored to stored?.takeIf { it.record.hasPhoto }?.let { store.photo(it.summary.id) }
                }
                if (stored == null) {
                    toast(R.string.contact_missing)
                    finish()
                    return@launch
                }
                draft.stored = stored
                draft.storedPhoto = photo
            }
        } catch (_: SecurityException) {
            startActivity(Intent(this@ContactEditActivity, AddressBookActivity::class.java))
            finish()
            return@launch
        }
        val original = draft.stored?.let { store.editable(it) } ?: ContactRecord()
        draft.original = original
        val edited = withExtras(original)
        draft.edited = edited
        show(edited)
    }

    /** Applies the details another app asked to add. Nothing is stored until the user saves. */
    private fun withExtras(record: ContactRecord): ContactRecord {
        fun text(key: String) = intent.extras?.getCharSequence(key)?.toString()?.trim().orEmpty()
        fun type(key: String, default: Int) = (intent.extras?.let {
            @Suppress("DEPRECATION")
            it.get(key)
        } as? Int)?.takeIf { it > 0 } ?: default

        val added = mutableListOf<ContactDetail>()
        listOf(
            Insert.PHONE to Insert.PHONE_TYPE, Insert.SECONDARY_PHONE to Insert.SECONDARY_PHONE_TYPE,
            Insert.TERTIARY_PHONE to Insert.TERTIARY_PHONE_TYPE
        ).forEach { (key, typeKey) ->
            added += ContactDetail(DetailKind.PHONE, text(key), type(typeKey, Phone.TYPE_MOBILE))
        }
        listOf(
            Insert.EMAIL to Insert.EMAIL_TYPE, Insert.SECONDARY_EMAIL to Insert.SECONDARY_EMAIL_TYPE,
            Insert.TERTIARY_EMAIL to Insert.TERTIARY_EMAIL_TYPE
        ).forEach { (key, typeKey) ->
            added += ContactDetail(DetailKind.EMAIL, text(key), type(typeKey, Email.TYPE_HOME))
        }
        added += ContactDetail(DetailKind.ADDRESS, text(Insert.POSTAL),
            type(Insert.POSTAL_TYPE, StructuredPostal.TYPE_HOME))
        @Suppress("DEPRECATION")
        intent.getParcelableArrayListExtra<ContentValues>(Insert.DATA)?.forEach { values ->
            val row = ContactRow(0, 0, values.getAsString(Data.MIMETYPE).orEmpty(),
                ContactRows.COLUMNS.associateWith { values.getAsString(it) })
            ContactRows.toDetail(row)?.let { added += it.copy(dataId = null) }
        }

        val present = record.details.map { it.kind to ContactRows.normalize(it) }.toSet()
        val note = text(Insert.NOTES)
        return record.copy(
            name = if (record.name.full.isBlank()) splitName(text(Insert.NAME)) else record.name,
            company = record.company.ifBlank { text(Insert.COMPANY) },
            jobTitle = record.jobTitle.ifBlank { text(Insert.JOB_TITLE) },
            note = listOf(record.note, note).filter { it.isNotBlank() }.distinct().joinToString("\n"),
            details = record.details + added.filter {
                it.value.isNotBlank() && (it.kind to ContactRows.normalize(it)) !in present
            }
        )
    }

    private fun splitName(name: String): ContactName {
        val given = name.substringBeforeLast(' ')
        return ContactName(given = given, family = name.removePrefix(given).trim())
    }

    private fun show(record: ContactRecord) {
        findViewById<View>(R.id.content).visibility = View.VISIBLE
        findViewById<View>(R.id.readOnly).isVisible =
            draft.stored.let { it != null && it.primaryRawContactId == null }
        setText(R.id.given, record.name.given)
        setText(R.id.middle, record.name.middle)
        setText(R.id.family, record.name.family)
        setText(R.id.nickname, record.nickname)
        setText(R.id.company, record.company)
        setText(R.id.jobTitle, record.jobTitle)
        setText(R.id.note, record.note)
        showPhoto()

        val container = findViewById<LinearLayout>(R.id.details)
        container.removeAllViews()
        fields.clear()
        DetailKind.entries.forEach { kind ->
            val section = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            sections[kind] = section
            container.addView(section)
            container.addView(Button(this, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
                setText(when (kind) {
                    DetailKind.PHONE -> R.string.contact_add_phone
                    DetailKind.EMAIL -> R.string.contact_add_email
                    DetailKind.ADDRESS -> R.string.contact_add_address
                    DetailKind.WEBSITE -> R.string.contact_add_website
                    DetailKind.EVENT -> R.string.contact_add_date
                    DetailKind.RELATION -> R.string.contact_add_relation
                })
                setOnClickListener { addField(ContactDetail(kind, "")).requestFocus() }
            }, LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        record.details.forEach(::addField)
        if (draft.stored == null && fields.none { it.detail.kind == DetailKind.PHONE }) {
            addField(ContactDetail(DetailKind.PHONE, ""))
        }
        invalidateOptionsMenu()
    }

    private fun addField(detail: ContactDetail): EditText {
        val section = sections.getValue(detail.kind)
        val row = layoutInflater.inflate(R.layout.contact_edit_item, section, false)
        val input = row.findViewById<EditText>(R.id.value)
        val field = DetailField(detail, input)
        input.setHint(when (detail.kind) {
            DetailKind.PHONE -> R.string.contact_phone
            DetailKind.EMAIL -> R.string.contact_email
            DetailKind.ADDRESS -> R.string.contact_address
            DetailKind.WEBSITE -> R.string.contact_website
            DetailKind.EVENT -> R.string.contact_date
            DetailKind.RELATION -> R.string.contact_relation
        })
        input.inputType = when (detail.kind) {
            DetailKind.PHONE -> InputType.TYPE_CLASS_PHONE
            DetailKind.EMAIL -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            DetailKind.ADDRESS -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE
            DetailKind.WEBSITE -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            DetailKind.EVENT -> InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_DATE
            DetailKind.RELATION -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PERSON_NAME
        }
        input.setText(detail.value)
        row.findViewById<Button>(R.id.type).apply {
            text = ContactLabels.of(resources, detail)
            isEnabled = detail.kind != DetailKind.WEBSITE
            setOnClickListener { chooseType(field, this) }
        }
        row.findViewById<View>(R.id.remove).setOnClickListener {
            fields -= field
            section.removeView(row)
        }
        fields += field
        section.addView(row)
        return input
    }

    private fun chooseType(field: DetailField, button: TextView) {
        val kind = field.detail.kind
        val types = when (kind) {
            DetailKind.PHONE -> listOf(Phone.TYPE_MOBILE, Phone.TYPE_HOME, Phone.TYPE_WORK, Phone.TYPE_WORK_MOBILE,
                Phone.TYPE_MAIN, Phone.TYPE_FAX_WORK, Phone.TYPE_FAX_HOME, Phone.TYPE_PAGER, Phone.TYPE_OTHER)
            DetailKind.EMAIL -> listOf(Email.TYPE_HOME, Email.TYPE_WORK, Email.TYPE_MOBILE, Email.TYPE_OTHER)
            DetailKind.ADDRESS -> listOf(StructuredPostal.TYPE_HOME, StructuredPostal.TYPE_WORK, StructuredPostal.TYPE_OTHER)
            DetailKind.EVENT -> listOf(Event.TYPE_BIRTHDAY, Event.TYPE_ANNIVERSARY, Event.TYPE_OTHER)
            DetailKind.RELATION -> listOf(Relation.TYPE_SPOUSE, Relation.TYPE_DOMESTIC_PARTNER, Relation.TYPE_CHILD,
                Relation.TYPE_PARENT, Relation.TYPE_MOTHER, Relation.TYPE_FATHER, Relation.TYPE_BROTHER,
                Relation.TYPE_SISTER, Relation.TYPE_RELATIVE, Relation.TYPE_FRIEND, Relation.TYPE_MANAGER,
                Relation.TYPE_ASSISTANT)
            DetailKind.WEBSITE -> return
        }
        fun apply(type: Int, label: String?) {
            field.detail = field.detail.copy(type = type, label = label)
            button.text = ContactLabels.of(resources, field.detail)
        }
        val names = types.map { ContactLabels.of(resources, kind, it, null) } + getString(R.string.contact_custom_label)
        AlertDialog.Builder(this).setItems(names.toTypedArray()) { _, item ->
            if (item < types.size) apply(types[item], null) else {
                val input = EditText(this).apply { setText(field.detail.label) }
                AlertDialog.Builder(this).setTitle(R.string.contact_custom_label).setView(input)
                    .setNegativeButton(R.string.button_cancel, null)
                    .setPositiveButton(R.string.button_set) { _, _ ->
                        input.text.toString().trim().takeIf { it.isNotEmpty() }?.let { apply(CUSTOM, it) }
                    }.show()
            }
        }.show()
    }

    private fun changePhoto() {
        val hasPhoto = draft.photo is PhotoChange.Replace || draft.photo is PhotoChange.Keep && draft.storedPhoto != null
        val options = listOfNotNull(R.string.contact_photo_choose, R.string.contact_photo_remove.takeIf { hasPhoto })
        AlertDialog.Builder(this).setItems(options.map(::getString).toTypedArray()) { _, item ->
            if (item == 0) {
                try {
                    pickPhoto.launch("image/*")
                } catch (_: ActivityNotFoundException) {
                    toast(R.string.address_book_no_picker)
                }
            } else {
                draft.photo = PhotoChange.Remove
                showPhoto()
            }
        }.show()
    }

    private fun showPhoto() {
        val photo = when (val change = draft.photo) {
            is PhotoChange.Replace -> change.jpeg
            PhotoChange.Remove -> null
            PhotoChange.Keep -> draft.storedPhoto
        }
        findViewById<ImageView>(R.id.photo).apply {
            clipToOutline = true
            setImageBitmap(photo?.let { BitmapFactory.decodeByteArray(it, 0, it.size) })
        }
    }

    private fun collect(): ContactRecord? {
        val previous = draft.edited ?: return null
        if (fields.isEmpty() && sections.isEmpty()) return previous
        return previous.copy(
            name = previous.name.copy(given = text(R.id.given), middle = text(R.id.middle), family = text(R.id.family)),
            nickname = text(R.id.nickname),
            company = text(R.id.company),
            jobTitle = text(R.id.jobTitle),
            note = text(R.id.note),
            details = fields.map { field ->
                val value = field.input.text.toString().trim()
                // Edited addresses are stored as entered; untouched ones keep their separate parts.
                if (value == field.detail.value.trim()) field.detail else field.detail.copy(value = value, postal = null)
            }.filter { it.value.isNotEmpty() }
        )
    }

    private fun save() {
        val original = draft.original ?: return
        val edited = collect() ?: return
        if (draft.saving) return
        if (edited.isEmpty && draft.stored == null) return toast(R.string.contact_empty)
        val invalidDate = edited.details.any {
            it.kind == DetailKind.EVENT && it !in original.details && ContactVCards.parseDate(it.value) == null
        }
        if (invalidDate) return toast(R.string.contact_date_invalid)

        draft.edited = edited
        draft.saving = true
        lifecycleScope.launch {
            val uri = withContext(NonCancellable + Dispatchers.IO) {
                try {
                    val stored = draft.stored
                    if (stored != null) {
                        store.save(stored, edited, draft.photo)
                        intent.data
                    } else {
                        val photo = (draft.photo as? PhotoChange.Replace)?.jpeg
                        store.lookupUri(store.insert(listOf(ImportedContact(edited, photo))).single())
                    }
                } catch (e: Exception) {
                    Timber.w("Saving a contact failed: ${e.javaClass.simpleName}")
                    null
                }
            }
            draft.saving = false
            if (uri == null) toast(R.string.contact_save_failed) else {
                syncContacts.execute(Unit)
                setResult(RESULT_OK, Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                finish()
            }
        }
    }

    private fun confirmDiscard() {
        val changed = draft.original != null && (collect() != draft.original || draft.photo !is PhotoChange.Keep)
        if (!changed) return finish()
        AlertDialog.Builder(this)
            .setMessage(R.string.contact_discard)
            .setNegativeButton(R.string.button_cancel, null)
            .setPositiveButton(R.string.contact_discard_confirm) { _, _ -> finish() }
            .show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        collect()?.let { draft.edited = it }
        super.onSaveInstanceState(outState)
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        menuInflater.inflate(R.menu.contact_edit, menu)
        return super.onCreateOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId != R.id.save) return super.onOptionsItemSelected(item)
        save()
        return true
    }

    private fun setText(id: Int, value: String) = findViewById<EditText>(id).setText(value)
    private fun text(id: Int) = findViewById<EditText>(id).text.toString().trim()
    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private companion object {
        const val CUSTOM = 0
    }
}
