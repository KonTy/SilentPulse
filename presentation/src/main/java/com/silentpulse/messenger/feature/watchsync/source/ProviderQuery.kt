package com.silentpulse.messenger.feature.watchsync.source

import android.content.Context
import android.database.Cursor
import android.net.Uri

/** Null when the provider is missing, fails, or the permission was just taken away. */
internal fun <T> readAll(
    context: Context, uri: Uri, columns: Array<String>, selection: String?, order: String, read: (Cursor) -> T
): T? = try {
    context.contentResolver.query(uri, columns, selection, null, order)?.use(read)
} catch (_: RuntimeException) {
    null
}
