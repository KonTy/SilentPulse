package com.silentpulse.messenger.feature.addressbook

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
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
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import com.silentpulse.messenger.R
import com.silentpulse.messenger.common.base.QkThemedActivity
import com.silentpulse.messenger.interactor.SyncContacts
import dagger.android.AndroidInjection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import javax.inject.Inject

/** Keeps unsaved edits while the activity is recreated, for example by rotation. */
class ContactDraft : ViewModel() {
    var stored: StoredContact? = null
    var original: ContactRecord? = null
    var edited: ContactRecord? = null
    var photo: PhotoChange = PhotoChange.Keep
    var storedPhoto: ByteArray? = null
    var saving = false
    /** Set once saving ends. It lives here because the screen may be recreated while saving. */
    val outcome = MutableLiveData<SaveOutcome?>()

    fun save(store: AddressBookStore, edited: ContactRecord) {
        saving = true
        this.edited = edited
        viewModelScope.launch {
            val result = withContext(NonCancellable + Dispatchers.IO) {
                try {
                    val stored = stored
                    SaveOutcome.Saved(
                        if (stored != null) store.save(stored, edited, photo)
                        else store.insert(ImportedContact(edited, (photo as? PhotoChange.Replace)?.jpeg))
                    )
                } catch (_: ContactChangedException) {
                    SaveOutcome.Changed
                } catch (e: Exception) {
                    Timber.w("Saving a contact failed: ${e.javaClass.simpleName}")
                    SaveOutcome.Failed
                }
            }
            saving = false
            outcome.value = result
        }
    }
}

sealed class SaveOutcome {
    class Saved(val uri: Uri?) : SaveOutcome()
    object Changed : SaveOutcome()
    object Failed : SaveOutcome()
}

class ContactEditActivity : QkThemedActivity() {
    @Inject lateinit var syncContacts: SyncContacts

    private class DetailField(var detail: ContactDetail, val input: EditText)

    private val store by lazy { AddressBookStore(applicationContext) }
    private val draft by lazy { ViewModelProvider(this)[ContactDraft::class.java] }
    private val fields = mutableListOf<DetailField>()
    private val sections = mutableMapOf<DetailKind, LinearLayout>()

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.all { it }) load(intent.action == Intent.ACTION_EDIT) else {
            toast(R.string.address_book_permission)
            finish()
        }
    }

    private val pickPhoto = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val jpeg = withContext(Dispatchers.IO) {
                try {
                    contentResolver.openInputStream(uri)?.use(ContactPhotos::read)?.let(ContactPhotos::toJpeg)
                } catch (_: Exception) {
                    null
                } catch (_: OutOfMemoryError) {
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

        draft.outcome.observe(this, ::finishSaving)
        val edited = draft.edited
        val needed = arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS)
        if (edited != null) show(edited)
        else if (needed.any { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }) {
            if (savedInstanceState == null) permissions.launch(needed)
        } else load(editing, savedInstanceState?.getBundle(DRAFT))
    }

    private fun load(editing: Boolean, saved: Bundle? = null) = lifecycleScope.launch {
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
        val edited = saved?.let { restore(it) } ?: try {
            withExtras(original)
        } catch (e: RuntimeException) {
            // Another app can send malformed details
            Timber.w("Ignoring unreadable contact details: ${e.javaClass.simpleName}")
            original
        }
        draft.edited = edited
        show(edited)
    }

    /** Recovers edits after Android closed the app in the background, unless the contact has changed since. */
    private suspend fun restore(saved: Bundle): ContactRecord? {
        @Suppress("DEPRECATION")
        val edited = saved.getSerializable(DRAFT_RECORD) as? ContactRecord ?: return null
        if (saved.getString(DRAFT_VERSIONS) != draft.stored?.versions.toString()) {
            toast(R.string.contact_changed_reloaded)
            return null
        }
        draft.photo = when (saved.getString(DRAFT_PHOTO)) {
            "remove" -> PhotoChange.Remove
            "replace" -> withContext(Dispatchers.IO) { runCatching { photoFile.readBytes() }.getOrNull() }
                ?.let { PhotoChange.Replace(it) } ?: PhotoChange.Keep
            else -> PhotoChange.Keep
        }
        return edited
    }

    private val photoFile by lazy { File(cacheDir, "contact-draft-photo.jpg") }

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
        (intent.extras?.get(Insert.DATA) as? List<*>)?.filterIsInstance<ContentValues>()?.forEach { values ->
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
        findViewById<TextView>(R.id.readOnly).apply {
            val stored = draft.stored
            text = when {
                stored == null -> null
                stored.primaryRawContactId == null -> getString(R.string.contact_read_only)
                stored.primaryAccount != null -> getString(R.string.contact_synced, stored.primaryAccount)
                else -> null
            }
            isVisible = !text.isNullOrEmpty()
        }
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
                setOnClickListener {
                    addField(ContactDetail(kind, "")).apply { if (kind == DetailKind.ADDRESS) performClick() else requestFocus() }
                }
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
        if (detail.kind == DetailKind.ADDRESS) {
            // Edited in separate parts, because one line of text would lose which part is the city or postcode
            input.isFocusable = false
            input.setOnClickListener { editAddress(field) }
        }
        input.setText(detail.value)
        input.tag = input.text.toString()
        val remove = row.findViewById<View>(R.id.remove)
        fun describeRemove() {
            remove.contentDescription = getString(R.string.contact_remove_field,
                "${ContactLabels.of(resources, field.detail)} ${input.text}".trim())
        }
        describeRemove()
        input.doAfterTextChanged { describeRemove() }
        row.findViewById<Button>(R.id.type).apply {
            text = ContactLabels.of(resources, detail)
            isEnabled = detail.kind != DetailKind.WEBSITE
            setOnClickListener { chooseType(field, this) }
        }
        remove.setOnClickListener {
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

    private fun editAddress(field: DetailField) {
        val parts = field.detail.postal ?: PostalParts(street = field.detail.value)
        val inputs = listOf(
            R.string.contact_street to parts.street, R.string.contact_po_box to parts.poBox,
            R.string.contact_neighborhood to parts.neighborhood, R.string.contact_city to parts.city,
            R.string.contact_region to parts.region, R.string.contact_postcode to parts.postcode,
            R.string.contact_country to parts.country
        ).map { (hint, value) ->
            EditText(this).apply {
                setHint(hint)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS or
                    InputType.TYPE_TEXT_FLAG_CAP_WORDS or
                    if (hint == R.string.contact_street) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0
                setText(value)
            }
        }
        val padding = resources.getDimensionPixelSize(androidx.appcompat.R.dimen.abc_dialog_padding_material)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, 0, padding, 0)
            inputs.forEach(::addView)
        }
        AlertDialog.Builder(this).setTitle(R.string.contact_address).setView(ScrollView(this).apply { addView(form) })
            .setNegativeButton(R.string.button_cancel, null)
            .setPositiveButton(R.string.button_set) { _, _ ->
                val (street, poBox, neighborhood, city, region) = inputs.map { it.text.toString().trim() }
                val edited = PostalParts(street, poBox, neighborhood, city, region,
                    inputs[5].text.toString().trim(), inputs[6].text.toString().trim())
                if (edited != parts) {
                    field.detail = field.detail.copy(value = edited.formatted, postal = edited)
                    field.input.setText(edited.formatted)
                    field.input.tag = field.input.text.toString()
                }
            }.show()
    }

    private fun changePhoto() {
        val hasPhoto = draft.photo is PhotoChange.Replace || draft.photo is PhotoChange.Keep && draft.storedPhoto != null
        val options = listOfNotNull(R.string.contact_photo_choose, R.string.contact_photo_remove.takeIf {
            hasPhoto && (draft.photo is PhotoChange.Replace || draft.stored?.photoRow != null)
        })
        AlertDialog.Builder(this).setItems(options.map(::getString).toTypedArray()) { _, item ->
            if (item == 0) {
                try {
                    pickPhoto.launch("image/*")
                } catch (_: ActivityNotFoundException) {
                    toast(R.string.address_book_no_picker)
                }
            } else {
                // Removing a photo that was only just chosen brings back the stored one
                draft.photo = if (draft.photo is PhotoChange.Replace) PhotoChange.Keep else PhotoChange.Remove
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
            setImageBitmap(photo?.let {
                BitmapFactory.decodeByteArray(it, 0, it.size, BitmapFactory.Options().apply { inSampleSize = 2 })
            })
        }
    }

    private fun collect(): ContactRecord? {
        val previous = draft.edited ?: return null
        if (fields.isEmpty() && sections.isEmpty()) return previous
        return previous.copy(
            name = previous.name.copy(given = text(R.id.given, previous.name.given),
                middle = text(R.id.middle, previous.name.middle), family = text(R.id.family, previous.name.family)),
            nickname = text(R.id.nickname, previous.nickname),
            company = text(R.id.company, previous.company),
            jobTitle = text(R.id.jobTitle, previous.jobTitle),
            note = text(R.id.note, previous.note),
            details = fields.map { field -> field.detail.copy(value = text(field.input, field.detail.value)) }
                .filter { it.value.isNotEmpty() }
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

        draft.save(store, edited)
    }

    private fun finishSaving(outcome: SaveOutcome?) {
        if (outcome == null) return
        draft.outcome.value = null
        when (outcome) {
            is SaveOutcome.Saved -> {
                syncContacts.execute(Unit)
                setResult(RESULT_OK, Intent().setData(outcome.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                finish()
            }
            SaveOutcome.Failed -> toast(R.string.contact_save_failed)
            SaveOutcome.Changed -> AlertDialog.Builder(this)
                .setMessage(R.string.contact_changed)
                .setNegativeButton(R.string.contact_keep_editing, null)
                .setPositiveButton(R.string.contact_reload) { _, _ ->
                    draft.photo = PhotoChange.Keep
                    load(editing = true)
                }
                .show()
        }
    }

    private fun confirmDiscard() {
        if (draft.saving) return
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
        val edited = draft.edited ?: return
        // Android limits the size of saved state, so an exceptionally long draft survives rotation only
        if (edited.note.length + edited.details.sumOf { it.value.length } > MAX_SAVED_DRAFT_CHARS) return
        val photo = when (val change = draft.photo) {
            is PhotoChange.Replace -> "replace".takeIf { runCatching { photoFile.writeBytes(change.jpeg) }.isSuccess }
            PhotoChange.Remove -> "remove"
            PhotoChange.Keep -> null
        }
        outState.putBundle(DRAFT, Bundle().apply {
            putSerializable(DRAFT_RECORD, edited)
            putString(DRAFT_VERSIONS, draft.stored?.versions.toString())
            putString(DRAFT_PHOTO, photo)
        })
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

    private fun setText(id: Int, value: String) = findViewById<EditText>(id).run {
        setText(value)
        tag = text.toString()
    }

    private fun text(id: Int, previous: String) = text(findViewById(id), previous)

    /** Keeps [previous] exactly when the user did not touch it, even if the field cannot show all of it. */
    private fun text(input: EditText, previous: String) =
        input.text.toString().let { if (it == input.tag) previous else it.trim() }

    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private companion object {
        const val CUSTOM = 0
        const val DRAFT = "draft"
        const val DRAFT_RECORD = "record"
        const val DRAFT_VERSIONS = "versions"
        const val DRAFT_PHOTO = "photo"
        const val MAX_SAVED_DRAFT_CHARS = 50_000
    }
}
