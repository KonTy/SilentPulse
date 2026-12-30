package com.silentpulse.messenger.feature.addressbook

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import android.provider.ContactsContract.CommonDataKinds.Website
import android.content.res.Resources
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.silentpulse.messenger.R
import com.silentpulse.messenger.common.Navigator
import com.silentpulse.messenger.common.base.QkThemedActivity
import com.silentpulse.messenger.common.widget.AvatarView
import com.silentpulse.messenger.feature.compose.ComposeActivity
import com.silentpulse.messenger.interactor.SyncContacts
import dagger.android.AndroidInjection
import kotlinx.coroutines.Dispatchers
import timber.log.Timber
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import javax.inject.Inject

class ContactDetailActivity : QkThemedActivity() {
    @Inject lateinit var navigator: Navigator
    @Inject lateinit var syncContacts: SyncContacts

    private val store by lazy { AddressBookStore(applicationContext) }
    private var contact: StoredContact? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        AndroidInjection.inject(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.contact_detail_activity)
        title = ""
        showBackButton(true)
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    private fun load() = lifecycleScope.launch {
        val uri = intent.data
        val address = uri?.takeIf { it.scheme == "tel" || it.scheme == "mailto" }?.schemeSpecificPart
        val email = uri?.scheme == "mailto"
        val loaded = try {
            withContext(Dispatchers.IO) {
                (if (address != null) store.findByAddress(address, email) else uri)?.let { store.load(it) }
            }
        } catch (_: SecurityException) {
            // The contact list explains and requests the permission.
            startActivity(Intent(this@ContactDetailActivity, AddressBookActivity::class.java))
            finish()
            return@launch
        }
        if (loaded == null) {
            if (address != null) {
                val extra = if (email) ContactsContract.Intents.Insert.EMAIL else ContactsContract.Intents.Insert.PHONE
                startActivity(Intent(this@ContactDetailActivity, AddressBookActivity::class.java)
                    .setAction(Intent.ACTION_INSERT_OR_EDIT).putExtra(extra, address))
            } else toast(R.string.contact_missing)
            finish()
            return@launch
        }
        contact = loaded
        render(loaded)
        invalidateOptionsMenu()
    }

    private fun render(contact: StoredContact) {
        val record = contact.record
        findViewById<View>(R.id.content).visibility = View.VISIBLE
        findViewById<AvatarView>(R.id.contactAvatar).setContact(contact.summary)
        findViewById<TextView>(R.id.name).text =
            contact.summary.name.ifBlank { getString(R.string.contact_unnamed) }
        findViewById<TextView>(R.id.organization).apply {
            text = listOf(record.jobTitle, record.department, record.company)
                .filter { it.isNotBlank() && it != contact.summary.name }.joinToString(" · ")
            isVisible = text.isNotBlank()
        }
        action(R.id.call, DetailKind.PHONE) { navigator.makePhoneCall(it) }
        action(R.id.message, DetailKind.PHONE, ::message)
        action(R.id.email, DetailKind.EMAIL, ::email)

        val list = findViewById<LinearLayout>(R.id.details)
        list.removeAllViews()
        record.shownDetails.forEach { detail ->
            addRow(list, detail.value, ContactLabels.of(resources, detail)) { open(detail) }
        }
        record.ims.forEach { addRow(list, it.handle, it.protocol) }
        (listOf(record.nickname) + record.otherNicknames).filter { it.isNotBlank() }
            .forEach { addRow(list, it, getString(R.string.contact_nickname)) }
        record.otherJobs.forEach { job ->
            addRow(list, listOf(job.title, job.department, job.company).filter { it.isNotBlank() }.joinToString(" · "),
                getString(R.string.contact_company))
        }
        if (record.note.isNotBlank()) addRow(list, record.note, getString(R.string.contact_note))
    }

    private fun addRow(list: LinearLayout, value: String, label: String, onClick: (() -> Unit)? = null) {
        val row = layoutInflater.inflate(R.layout.contact_detail_item, list, false)
        row.findViewById<TextView>(R.id.value).text = value
        row.findViewById<TextView>(R.id.label).text = label
        if (onClick != null) row.setOnClickListener { onClick() }
        row.setOnLongClickListener {
            ContextCompat.getSystemService(this, ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, value))
            toast(R.string.contact_copied)
            true
        }
        list.addView(row)
    }

    private fun action(view: Int, kind: DetailKind, run: (String) -> Unit) {
        val options = contact?.record?.shownDetails.orEmpty().filter { it.kind == kind }
        findViewById<View>(view).apply {
            isEnabled = options.isNotEmpty()
            alpha = if (isEnabled) 1f else 0.38f
            setOnClickListener {
                if (options.size == 1) run(options.single().value)
                else AlertDialog.Builder(this@ContactDetailActivity)
                    .setItems(options.map { "${it.value}\n${ContactLabels.of(resources, it)}" }.toTypedArray()) { _, item ->
                        run(options[item].value)
                    }.show()
            }
        }
    }

    private fun open(detail: ContactDetail) {
        when (detail.kind) {
            DetailKind.PHONE -> navigator.makePhoneCall(detail.value)
            DetailKind.EMAIL -> email(detail.value)
            DetailKind.ADDRESS -> external(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(detail.value))))
            DetailKind.WEBSITE -> {
                val url = if (detail.value.contains("://")) detail.value else "https://${detail.value}"
                val scheme = Uri.parse(url).scheme?.lowercase(Locale.ROOT)
                if (scheme == "http" || scheme == "https") external(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                else toast(R.string.contact_no_app)
            }
            DetailKind.EVENT, DetailKind.RELATION -> Unit
        }
    }

    private fun message(number: String) = startActivity(
        Intent(this, ComposeActivity::class.java).setAction(Intent.ACTION_SENDTO)
            .setData(Uri.fromParts("smsto", number, null))
    )

    private fun email(address: String) = external(Intent(Intent.ACTION_SENDTO, Uri.fromParts("mailto", address, null)))

    private fun external(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            toast(R.string.contact_no_app)
        }
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        val contact = contact
        if (contact != null) {
            menuInflater.inflate(R.menu.contact_detail, menu)
            if (contact.summary.starred) menu?.findItem(R.id.star)
                ?.setIcon(R.drawable.ic_star_black_24dp)?.setTitle(R.string.contact_unstar)
        }
        return super.onCreateOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        val summary = contact?.summary ?: return super.onOptionsItemSelected(item)
        when (item.itemId) {
            R.id.star -> lifecycleScope.launch {
                if (!attempt { store.setStarred(summary.id, !summary.starred) }) toast(R.string.contact_save_failed)
                load()
            }
            R.id.edit -> startActivity(Intent(this, ContactEditActivity::class.java).setAction(Intent.ACTION_EDIT)
                .setData(ContactsContract.Contacts.getLookupUri(summary.id, summary.lookupKey)))
            R.id.share -> external(Intent.createChooser(Intent(Intent.ACTION_SEND)
                .setType(ContactsContract.Contacts.CONTENT_VCARD_TYPE)
                .putExtra(Intent.EXTRA_STREAM,
                    Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_VCARD_URI, Uri.encode(summary.lookupKey)))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
            R.id.delete -> AlertDialog.Builder(this)
                .setTitle(summary.name)
                .setMessage(R.string.contact_delete_confirm)
                .setNegativeButton(R.string.button_cancel, null)
                .setPositiveButton(R.string.button_delete) { _, _ -> delete(summary) }
                .show()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun delete(summary: ContactSummary) = lifecycleScope.launch {
        if (!attempt { store.delete(summary) }) {
            toast(R.string.contact_delete_failed)
            load()
            return@launch
        }
        syncContacts.execute(Unit)
        finish()
    }

    private suspend fun attempt(change: () -> Boolean): Boolean = withContext(Dispatchers.IO) {
        try {
            change()
        } catch (e: Exception) {
            Timber.w("Changing a contact failed: ${e.javaClass.simpleName}")
            false
        }
    }

    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}

object ContactLabels {
    fun of(resources: Resources, detail: ContactDetail): String = of(resources, detail.kind, detail.type, detail.label)

    fun of(resources: Resources, kind: DetailKind, type: Int, label: String?): String = when (kind) {
        DetailKind.PHONE -> Phone.getTypeLabel(resources, type, label).toString()
        DetailKind.EMAIL -> Email.getTypeLabel(resources, type, label).toString()
        DetailKind.ADDRESS -> StructuredPostal.getTypeLabel(resources, type, label).toString()
        DetailKind.EVENT -> if (type == Event.TYPE_CUSTOM && !label.isNullOrBlank()) label
            else resources.getString(Event.getTypeResource(type))
        DetailKind.RELATION -> Relation.getTypeLabel(resources, type, label).toString()
        DetailKind.WEBSITE -> if (type == Website.TYPE_CUSTOM && !label.isNullOrBlank()) label
            else resources.getString(R.string.contact_website)
    }
}
