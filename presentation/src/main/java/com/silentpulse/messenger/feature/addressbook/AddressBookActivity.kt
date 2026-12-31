package com.silentpulse.messenger.feature.addressbook

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.provider.ContactsContract
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.silentpulse.messenger.R
import com.silentpulse.messenger.common.base.QkThemedActivity
import com.silentpulse.messenger.common.util.extensions.setBackgroundTint
import com.silentpulse.messenger.common.util.extensions.setTint
import com.silentpulse.messenger.common.widget.AvatarView
import com.silentpulse.messenger.interactor.SyncContacts
import com.silentpulse.messenger.model.Contact
import com.silentpulse.messenger.model.Recipient
import com.uber.autodispose.android.lifecycle.scope
import com.uber.autodispose.autoDispose
import dagger.android.AndroidInjection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

/** Lists contacts, and lets other apps pick one or add details to one. */
class AddressBookActivity : QkThemedActivity() {
    @Inject lateinit var syncContacts: SyncContacts

    private enum class Mode { BROWSE, PICK_CONTACT, PICK_DETAIL, ADD_TO_CONTACT }

    private val store by lazy { AddressBookStore(applicationContext) }
    private val adapter = ContactAdapter { select(it) }
    private lateinit var model: AddressBookViewModel
    private var mode = Mode.BROWSE
    private var pickKind: DetailKind? = null
    private var dialog: AlertDialog? = null

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasPermission()) {
            syncContacts.execute(Unit)
            openSharedFile()
        } else if (!ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.WRITE_CONTACTS)) {
            permanentlyDenied = true
        }
        refresh()
    }
    private var permanentlyDenied = false

    private val exportFile = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.data?.takeIf { result.resultCode == RESULT_OK }?.let { model.export(it) }
    }
    private val importFile = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.data?.takeIf { result.resultCode == RESULT_OK }?.let { model.inspect(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AndroidInjection.inject(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.address_book_activity)
        model = ViewModelProvider(this, AddressBookViewModel.Factory(this))[AddressBookViewModel::class.java]
        readMode()
        showBackButton(mode != Mode.BROWSE || !isTaskRoot)

        findViewById<RecyclerView>(R.id.contacts).adapter = adapter
        findViewById<EditText>(R.id.search).doAfterTextChanged { if (hasPermission()) model.search(it.toString()) }
        findViewById<Button>(R.id.allow).setOnClickListener { requestPermission() }
        val add = findViewById<ImageView>(R.id.add)
        add.isVisible = mode == Mode.BROWSE || mode == Mode.ADD_TO_CONTACT
        add.setOnClickListener { create() }
        theme.autoDispose(scope()).subscribe { theme ->
            add.setBackgroundTint(theme.theme)
            add.setTint(theme.textPrimary)
            findViewById<android.widget.ProgressBar>(R.id.progress).indeterminateTintList =
                ColorStateList.valueOf(theme.theme)
        }
        model.state.observe(this, ::render)

        if (savedInstanceState == null) {
            if (!hasPermission()) requestPermission() else openSharedFile()
            if (mode == Mode.ADD_TO_CONTACT) offerCreate()
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        dialog?.setOnDismissListener(null)
        dialog?.dismiss()
        super.onDestroy()
    }

    private fun readMode() {
        when (intent.action) {
            Intent.ACTION_INSERT_OR_EDIT -> mode = Mode.ADD_TO_CONTACT
            Intent.ACTION_PICK, Intent.ACTION_GET_CONTENT -> {
                val type = intent.resolveType(this).orEmpty()
                pickKind = listOf(DetailKind.PHONE, DetailKind.EMAIL, DetailKind.ADDRESS)
                    .firstOrNull { it.mimeType.substringAfter('/') == type.substringAfter('/') }
                mode = if (pickKind == null) Mode.PICK_CONTACT else Mode.PICK_DETAIL
            }
        }
    }

    private fun openSharedFile() {
        val uri = intent.data ?: return
        if (intent.action != Intent.ACTION_VIEW) return
        // The contacts database can itself be asked for a vCard, but its other addresses just mean "show the list"
        if (uri.authority == ContactsContract.AUTHORITY &&
            uri.pathSegments.getOrNull(1) !in listOf("as_vcard", "as_multi_vcard")) return
        model.inspect(uri)
        intent.data = null
    }

    private fun hasPermission() = listOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS)
        .all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    private fun requestPermission() {
        if (permanentlyDenied) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        } else permissions.launch(arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS))
    }

    private fun refresh() {
        if (hasPermission()) model.search() else render(requireNotNull(model.state.value))
        invalidateOptionsMenu()
    }

    private fun render(state: AddressBookState) {
        val allowed = hasPermission()
        findViewById<View>(R.id.progress).isInvisible = !state.busy
        adapter.submit(if (allowed) state.contacts.orEmpty() else emptyList())
        findViewById<View>(R.id.empty).isVisible = !allowed || state.contacts?.isEmpty() == true
        findViewById<View>(R.id.allow).isVisible = !allowed
        findViewById<TextView>(R.id.emptyText).setText(when {
            !allowed -> R.string.address_book_permission
            findViewById<EditText>(R.id.search).text.isNotBlank() -> R.string.address_book_no_matches
            else -> R.string.address_book_empty
        })

        if (dialog != null) return
        if (state.message != null) {
            show(AlertDialog.Builder(this).setMessage(state.message).setPositiveButton(android.R.string.ok, null)) {
                model.messageShown()
            }
        } else if (state.pendingImport != null) {
            var confirmed = false
            show(AlertDialog.Builder(this)
                .setTitle(R.string.address_book_import)
                .setMessage(getString(R.string.address_book_import_confirm, state.pendingImport.count))
                .setNegativeButton(R.string.button_cancel, null)
                .setPositiveButton(R.string.address_book_import) { _, _ -> confirmed = true }) {
                if (confirmed) model.confirmImport { syncContacts.execute(Unit) } else model.cancelImport()
            }
        }
    }

    private fun show(builder: AlertDialog.Builder, onDismiss: () -> Unit = {}) {
        dialog = builder.create().apply {
            setOnDismissListener {
                dialog = null
                onDismiss()
            }
            show()
        }
    }

    private fun create() {
        if (!hasPermission()) return requestPermission()
        val editor = Intent(this, ContactEditActivity::class.java).setAction(Intent.ACTION_INSERT)
        if (mode == Mode.ADD_TO_CONTACT) forward(editor) else startActivity(editor)
    }

    private fun offerCreate() {
        AlertDialog.Builder(this)
            .setTitle(R.string.contact_create_or_edit)
            .setItems(arrayOf(getString(R.string.contact_new), getString(R.string.contact_choose_existing))) { _, item ->
                if (item == 0) create()
            }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun forward(editor: Intent) {
        intent.extras?.let { editor.putExtras(it) }
        startActivity(editor.addFlags(Intent.FLAG_ACTIVITY_FORWARD_RESULT))
        finish()
    }

    private fun select(contact: ContactSummary) {
        val uri = ContactsContract.Contacts.getLookupUri(contact.id, contact.lookupKey)
        when (mode) {
            Mode.BROWSE -> startActivity(Intent(this, ContactDetailActivity::class.java).setData(uri))
            Mode.PICK_CONTACT -> pick(uri)
            Mode.ADD_TO_CONTACT ->
                forward(Intent(this, ContactEditActivity::class.java).setAction(Intent.ACTION_EDIT).setData(uri))
            Mode.PICK_DETAIL -> lifecycleScope.launch {
                val stored = try {
                    withContext(Dispatchers.IO) { store.load(uri) }
                } catch (_: SecurityException) {
                    return@launch refresh()
                }
                val details = stored?.record?.shownDetails.orEmpty()
                    .filter { it.kind == pickKind && it.dataId != null }
                when (details.size) {
                    0 -> Toast.makeText(this@AddressBookActivity, R.string.address_book_no_matches, Toast.LENGTH_SHORT).show()
                    1 -> pickDetail(details.single())
                    else -> show(AlertDialog.Builder(this@AddressBookActivity)
                        .setTitle(contact.name)
                        .setItems(details.map { it.value }.toTypedArray()) { _, item -> pickDetail(details[item]) })
                }
            }
        }
    }

    private fun pickDetail(detail: ContactDetail) =
        pick(ContentUris.withAppendedId(ContactsContract.Data.CONTENT_URI, requireNotNull(detail.dataId)))

    private fun pick(uri: Uri) {
        setResult(RESULT_OK, Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        finish()
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        if (mode == Mode.BROWSE && hasPermission()) menuInflater.inflate(R.menu.address_book, menu)
        return super.onCreateOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.import_contacts -> launchPicker {
                // File managers label .vcf files inconsistently, so accept any file and validate its contents.
                importFile.launch(documentIntent(Intent.ACTION_OPEN_DOCUMENT, "*/*"))
            }
            R.id.export_contacts -> show(AlertDialog.Builder(this)
                .setTitle(R.string.address_book_export)
                .setMessage(R.string.address_book_export_confirm)
                .setNegativeButton(R.string.button_cancel, null)
                .setPositiveButton(R.string.address_book_export) { _, _ ->
                    launchPicker {
                        val date = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date())
                        exportFile.launch(documentIntent(Intent.ACTION_CREATE_DOCUMENT, "text/x-vcard")
                            .putExtra(Intent.EXTRA_TITLE, "contacts-$date.vcf"))
                    }
                })
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun documentIntent(action: String, mimeType: String) = Intent(action)
        .addCategory(Intent.CATEGORY_OPENABLE)
        .setType(mimeType)
        .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        // Contact files usually arrive there. File pickers that do not know the folder ignore this.
        .putExtra(DocumentsContract.EXTRA_INITIAL_URI,
            DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download"))

    private fun launchPicker(launch: () -> Unit) {
        try {
            launch()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.address_book_no_picker, Toast.LENGTH_LONG).show()
        }
    }
}

fun AvatarView.setContact(contact: ContactSummary) = setRecipient(Recipient(
    address = contact.lookupKey,
    contact = Contact(lookupKey = contact.lookupKey, name = contact.name, photoUri = contact.photoUri)
))

private class ContactAdapter(private val onClick: (ContactSummary) -> Unit) :
    RecyclerView.Adapter<ContactAdapter.Holder>() {
    private var contacts = emptyList<ContactSummary>()

    class Holder(view: View) : RecyclerView.ViewHolder(view)

    fun submit(contacts: List<ContactSummary>) {
        if (contacts == this.contacts) return
        this.contacts = contacts
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
        android.view.LayoutInflater.from(parent.context).inflate(R.layout.address_book_item, parent, false)
    ).apply { itemView.setOnClickListener { contacts.getOrNull(bindingAdapterPosition)?.let(onClick) } }

    override fun getItemCount() = contacts.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val contact = contacts[position]
        val section = section(contact)
        holder.itemView.findViewById<TextView>(R.id.index).text =
            section.takeIf { position == 0 || section(contacts[position - 1]) != section }
        holder.itemView.findViewById<TextView>(R.id.name).apply {
            text = contact.name.ifBlank { context.getString(R.string.contact_unnamed) }
        }
        holder.itemView.findViewById<View>(R.id.starred).isVisible = contact.starred
        holder.itemView.findViewById<AvatarView>(R.id.contactAvatar).setContact(contact)
    }

    private fun section(contact: ContactSummary): String =
        contact.sortKey.firstOrNull()?.takeIf { it.isLetter() }?.uppercase() ?: "#"
}
