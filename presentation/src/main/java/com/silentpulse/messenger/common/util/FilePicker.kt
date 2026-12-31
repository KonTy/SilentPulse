package com.silentpulse.messenger.common.util

import android.content.Intent
import android.provider.DocumentsContract

/** Requests to let the user choose a file on this device, starting in the Download folder. */
object FilePicker {
    fun open(mimeType: String = "*/*"): Intent = intent(Intent.ACTION_OPEN_DOCUMENT, mimeType)

    fun create(mimeType: String, name: String): Intent =
        intent(Intent.ACTION_CREATE_DOCUMENT, mimeType).putExtra(Intent.EXTRA_TITLE, name)

    private fun intent(action: String, mimeType: String) = Intent(action)
        .addCategory(Intent.CATEGORY_OPENABLE)
        .setType(mimeType)
        .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        // File pickers that do not know the folder ignore this
        .putExtra(DocumentsContract.EXTRA_INITIAL_URI,
            DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download"))
}
