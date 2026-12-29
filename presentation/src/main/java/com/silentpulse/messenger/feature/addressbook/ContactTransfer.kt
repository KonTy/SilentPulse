package com.silentpulse.messenger.feature.addressbook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.IOException

data class ImportResult(val added: Int, val skipped: Int, val failed: Int)

/** Copies contacts between the phone and a local vCard file. */
class ContactTransfer(private val context: Context, private val store: AddressBookStore) {

    fun export(uri: Uri): Int {
        val expected = store.count()
        if (expected == 0) return 0
        var written = 0
        ContactVCardWriter(requireNotNull(context.contentResolver.openOutputStream(uri, "wt"))).use { writer ->
            store.forEachRecord { id, record ->
                if (record.isEmpty && !record.hasPhoto) return@forEachRecord
                writer.write(record, if (record.hasPhoto) store.photo(id)?.let { ContactPhotos.toJpeg(it) } else null)
                written++
            }
        }
        // Do not report success for a provider that failed to persist the selected document.
        if (count(uri) != written) throw IOException("Exported file is incomplete")
        return written
    }

    fun count(uri: Uri): Int = open(uri).use { reader -> generateSequence { reader.next() }.count() }

    fun import(uri: Uri): ImportResult {
        val duplicates = ContactDuplicates()
        store.forEachRecord { _, record -> duplicates.add(record) }
        var added = 0
        var skipped = 0
        var failed = 0
        val batch = mutableListOf<ImportedContact>()
        var photoBytes = 0

        fun flush() {
            if (batch.isEmpty()) return
            try {
                added += store.insert(batch).size
            } catch (_: Exception) {
                // The batch rolled back as a whole. Retry singly so that one bad contact does not lose the others.
                batch.forEach { contact ->
                    try {
                        added += store.insert(listOf(contact)).size
                    } catch (_: Exception) {
                        failed++
                    }
                }
            }
            batch.clear()
            photoBytes = 0
        }

        open(uri).use { reader ->
            while (true) {
                val contact = reader.next() ?: break
                if (duplicates.contains(contact.record)) {
                    skipped++
                    continue
                }
                duplicates.add(contact.record)
                val photo = contact.photo?.let { ContactPhotos.toJpeg(it) }
                // A batch crosses processes in one transaction, which Android limits to about 1 MB.
                if (batch.size >= MAX_BATCH || photoBytes + (photo?.size ?: 0) > MAX_BATCH_PHOTO_BYTES) flush()
                batch += ImportedContact(contact.record, photo)
                photoBytes += photo?.size ?: 0
            }
        }
        flush()
        return ImportResult(added, skipped, failed)
    }

    private fun open(uri: Uri): ContactVCardReader {
        require(uri.scheme == "content")
        return ContactVCardReader(requireNotNull(context.contentResolver.openInputStream(uri)))
    }

    private companion object {
        const val MAX_BATCH = 20
        const val MAX_BATCH_PHOTO_BYTES = 300_000
    }
}

object ContactPhotos {
    private const val MAX_SIZE = 720
    private const val MAX_BYTES = 250_000

    /** Returns a JPEG small enough for the contacts provider, or null when [data] is not an image. */
    fun toJpeg(data: ByteArray): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        val largest = maxOf(bounds.outWidth, bounds.outHeight)
        if (largest <= 0) return null
        if (bounds.outMimeType == "image/jpeg" && largest <= MAX_SIZE && data.size <= MAX_BYTES) return data

        var sample = 1
        while (largest / (sample * 2) >= MAX_SIZE) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply {
            inSampleSize = sample
        }) ?: return null
        val scale = minOf(1f, MAX_SIZE.toFloat() / maxOf(decoded.width, decoded.height))
        val rotation = try {
            ExifInterface(data.inputStream()).rotationDegrees
        } catch (_: IOException) {
            0
        }
        val matrix = Matrix().apply {
            postScale(scale, scale)
            postRotate(rotation.toFloat())
        }
        val bitmap = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        for (quality in listOf(90, 75, 50)) {
            val output = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output)
            if (output.size() <= MAX_BYTES || quality == 50) return output.toByteArray()
        }
        return null
    }
}
