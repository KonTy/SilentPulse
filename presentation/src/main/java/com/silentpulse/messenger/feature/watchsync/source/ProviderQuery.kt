package com.silentpulse.messenger.feature.watchsync.source

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.CancellationSignal
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Goes through the rows until [row] returns false. False when the provider is missing, fails, or the
 * permission was just taken away. Cancelling stops the query and, after it, the rows.
 */
internal suspend fun readRows(
    context: Context, uri: Uri, columns: Array<String>, selection: String?, order: String, row: (Cursor) -> Boolean
): Boolean = suspendCancellableCoroutine { waiting ->
    val stop = CancellationSignal()
    waiting.invokeOnCancellation { stop.cancel() }
    waiting.resume(try {
        context.contentResolver.query(uri, columns, selection, null, order, stop)?.use { cursor ->
            while (waiting.isActive && cursor.moveToNext() && row(cursor)) Unit
            true
        } ?: false
    } catch (_: RuntimeException) {
        false
    })
}
