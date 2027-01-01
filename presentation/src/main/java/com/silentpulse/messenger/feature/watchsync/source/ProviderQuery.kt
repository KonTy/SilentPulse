package com.silentpulse.messenger.feature.watchsync.source

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.CancellationSignal
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** Null when the provider is missing, fails, or the permission was just taken away. Cancelling stops the query. */
internal suspend fun <T> readAll(
    context: Context, uri: Uri, columns: Array<String>, selection: String?, order: String, read: (Cursor) -> T
): T? = suspendCancellableCoroutine { waiting ->
    val stop = CancellationSignal()
    waiting.invokeOnCancellation { stop.cancel() }
    waiting.resume(try {
        context.contentResolver.query(uri, columns, selection, null, order, stop)?.use(read)
    } catch (_: RuntimeException) {
        null
    })
}
