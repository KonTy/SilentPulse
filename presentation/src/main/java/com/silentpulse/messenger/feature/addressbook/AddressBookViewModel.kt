package com.silentpulse.messenger.feature.addressbook

import android.content.Context
import android.net.Uri
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.silentpulse.messenger.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

class PendingImport(val file: File, val count: Int)

data class AddressBookState(
    val contacts: List<ContactSummary>? = null,
    val busy: Boolean = false,
    val pendingImport: PendingImport? = null,
    val message: String? = null
)

class AddressBookViewModel(private val context: Context) : ViewModel() {
    val state = MutableLiveData(AddressBookState())
    private val store = AddressBookStore(context)
    private val transfer = ContactTransfer(context, store)
    private var query = ""
    private var search: Job? = null

    fun search(text: String = query) {
        query = text
        search?.cancel()
        search = viewModelScope.launch {
            val contacts = try {
                withContext(Dispatchers.IO) { store.list(text) }
            } catch (_: SecurityException) {
                return@launch
            }
            update { copy(contacts = contacts) }
        }
    }

    fun inspect(uri: Uri) = run(R.string.address_book_import_failed) {
        discardImport()
        val file = withContext(Dispatchers.IO) { transfer.snapshot(uri) }
        var kept = false
        try {
            val count = withContext(Dispatchers.IO) { transfer.count(file) }
            if (count == 0) update { copy(message = context.getString(R.string.address_book_import_empty)) }
            else {
                update { copy(pendingImport = PendingImport(file, count)) }
                kept = true
            }
        } finally {
            if (!kept) file.delete()
        }
    }

    fun cancelImport() = discardImport()

    private fun discardImport() {
        state.value?.pendingImport?.file?.delete()
        update { copy(pendingImport = null) }
    }

    override fun onCleared() {
        state.value?.pendingImport?.file?.delete()
    }

    fun confirmImport(onStored: () -> Unit) {
        val pending = state.value?.pendingImport ?: return
        update { copy(pendingImport = null) }
        run(R.string.address_book_import_failed) {
            val result = withContext(NonCancellable + Dispatchers.IO) {
                try {
                    transfer.import(pending.file)
                } finally {
                    pending.file.delete()
                }
            }
            if (result.added > 0) onStored()
            search()
            update {
                copy(message = context.getString(
                    if (result.failed > 0) R.string.address_book_imported_partly else R.string.address_book_imported,
                    result.added, result.skipped, result.failed
                ) + photosMissing(result.photosMissing))
            }
        }
    }

    fun export(uri: Uri) = run(R.string.address_book_export_failed) {
        val result = withContext(NonCancellable + Dispatchers.IO) { transfer.export(uri) }
        val count = result.written
        update {
            copy(message = if (count == 0) context.getString(R.string.address_book_export_empty)
            else context.resources.getQuantityString(R.plurals.address_book_exported, count, count) +
                photosMissing(result.photosMissing))
        }
    }

    private fun photosMissing(count: Int) =
        if (count == 0) "" else "\n" + context.getString(R.string.address_book_photos_missing, count)

    fun messageShown() = update { copy(message = null) }

    private fun run(failure: Int, block: suspend () -> Unit) {
        if (state.value?.busy == true) return
        update { copy(busy = true) }
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The message could contain contact details, so record only the kind of failure.
                Timber.w("Contacts file operation failed: ${e.javaClass.simpleName}")
                update { copy(message = context.getString(failure)) }
            } catch (_: OutOfMemoryError) {
                update { copy(message = context.getString(failure)) }
            } finally {
                update { copy(busy = false) }
            }
        }
    }

    private fun update(change: AddressBookState.() -> AddressBookState) {
        state.value = requireNotNull(state.value).change()
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            requireNotNull(modelClass.cast(AddressBookViewModel(context.applicationContext)))
    }
}
