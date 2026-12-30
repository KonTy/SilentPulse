package com.silentpulse.messenger.feature.addressbook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import kotlin.math.abs

data class ImportResult(val added: Int, val skipped: Int, val failed: Int, val photosMissing: Int)
data class ExportResult(val written: Int, val photosMissing: Int)

/** Copies contacts between the phone and a local vCard file. */
class ContactTransfer(private val context: Context, private val store: AddressBookStore) {

    fun export(uri: Uri): ExportResult {
        var written = 0
        var photosMissing = 0
        val digest = MessageDigest.getInstance("SHA-256")
        val output = requireNotNull(context.contentResolver.openOutputStream(uri, "wt"))
        ContactVCardWriter(DigestOutputStream(output, digest)).use { writer ->
            store.forEachRecord { id, record ->
                val photo = if (record.hasPhoto) store.photo(id)?.let { ContactPhotos.toJpeg(it) } else null
                if (record.hasPhoto && photo == null) photosMissing++
                if (record.isEmpty && photo == null) return@forEachRecord
                writer.write(record, photo)
                written++
            }
        }
        // Do not report success for a provider that failed to persist the selected document.
        if (!digest.digest().contentEquals(digestOf(uri))) throw IOException("Exported file is incomplete")
        return ExportResult(written, photosMissing)
    }

    private fun digestOf(uri: Uri): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(requireNotNull(context.contentResolver.openInputStream(uri)), digest).use { input ->
            val buffer = ByteArray(8192)
            while (input.read(buffer) >= 0) Unit
        }
        return digest.digest()
    }

    /** Copies the file, so that what is imported is exactly what was counted and confirmed. */
    fun snapshot(uri: Uri): File {
        require(uri.scheme == "content")
        val file = File.createTempFile("contacts", ".vcf", context.cacheDir)
        try {
            requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > MAX_FILE_BYTES) throw IOException("File too large")
                        output.write(buffer, 0, count)
                    }
                }
            }
            return file
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    fun count(file: File): Int = open(file).use { reader -> generateSequence { reader.next() }.count() }

    fun import(file: File): ImportResult {
        val duplicates = ContactDuplicates()
        store.forEachRecord { id, record ->
            duplicates.add(record) { store.photo(id)?.let { ContactPhotos.toJpeg(it) }?.let(ContactPhotos::signature) }
        }
        var added = 0
        var skipped = 0
        var failed = 0
        var photosMissing = 0
        val batch = mutableListOf<ImportedContact>()
        var waiting = ContactDuplicates()
        var operations = 0
        var bytes = 0

        fun stored(contact: ImportedContact) {
            added++
            val signature = contact.photo?.let(ContactPhotos::signature)
            duplicates.add(contact.record) { signature }
        }

        fun flush() {
            if (batch.isEmpty()) return
            if (store.insertAll(batch)) batch.forEach(::stored)
            // The batch rolled back as a whole. Retry singly so that one bad contact does not lose the others.
            else batch.forEach { if (store.insertAll(listOf(it))) stored(it) else failed++ }
            batch.clear()
            waiting = ContactDuplicates()
            operations = 0
            bytes = 0
        }

        open(file).use { reader ->
            while (true) {
                val next = reader.next() ?: break
                val photo = next.photo?.let { ContactPhotos.toJpeg(it) }
                if (next.photo != null && photo == null) photosMissing++
                val contact = ImportedContact(next.record.copy(hasPhoto = photo != null), photo)
                val signature = photo?.let(ContactPhotos::signature)
                // Only a contact that really was stored may cause another to be skipped
                if (waiting.contains(contact.record, signature)) flush()
                if (duplicates.contains(contact.record, signature)) {
                    skipped++
                    continue
                }
                val rows = ContactRows.fromRecord(contact.record)
                val size = rows.sumOf { row -> 200 + row.values.sumOf { it.toString().length * 2 } } + (photo?.size ?: 0)
                if (rows.size + 2 > MAX_OPERATIONS || size > MAX_BYTES) {
                    failed++
                    continue
                }
                // Android limits one transaction to 500 operations and about 1 MB
                if (operations + rows.size + 2 > MAX_OPERATIONS || bytes + size > MAX_BYTES) flush()
                batch += contact
                waiting.add(contact.record) { signature }
                operations += rows.size + 2
                bytes += size
            }
        }
        flush()
        return ImportResult(added, skipped, failed, photosMissing)
    }

    private fun open(file: File): ContactVCardReader {
        val charset = ContactVCardReader.detectCharset { file.inputStream() }
        val input = file.inputStream()
        return try {
            ContactVCardReader(input, charset)
        } catch (e: Exception) {
            input.close()
            throw e
        }
    }

    private companion object {
        const val MAX_OPERATIONS = 400
        const val MAX_BYTES = 450_000
        const val MAX_FILE_BYTES = 1_000_000_000L
    }
}

object ContactPhotos {
    private const val MAX_SIZE = 720
    private const val MAX_BYTES = 250_000
    private const val MAX_SOURCE_BYTES = 40_000_000
    private const val SIGNATURE_SIZE = 12

    /** Reads a chosen image, or returns null when it is unreasonably large. */
    fun read(input: InputStream): ByteArray? {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return output.toByteArray()
            if (output.size() + count > MAX_SOURCE_BYTES) return null
            output.write(buffer, 0, count)
        }
    }

    /** A tiny version of the image. The contacts provider recompresses photos, so their bytes cannot be compared. */
    fun signature(jpeg: ByteArray): IntArray? {
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null
        val small = Bitmap.createScaledBitmap(bitmap, SIGNATURE_SIZE, SIGNATURE_SIZE, true)
        return IntArray(SIGNATURE_SIZE * SIGNATURE_SIZE).also {
            small.getPixels(it, 0, SIGNATURE_SIZE, 0, 0, SIGNATURE_SIZE, SIGNATURE_SIZE)
        }
    }

    fun similar(first: IntArray?, second: IntArray?): Boolean {
        if (first == null || second == null || first.size != second.size) return false
        val difference = first.indices.sumOf { i ->
            listOf(16, 8, 0).sumOf { shift -> abs((first[i] shr shift and 0xFF) - (second[i] shr shift and 0xFF)) }
        }
        return difference <= first.size * 3 * 6
    }

    /** Returns a JPEG small enough for the contacts provider, or null when [data] is not an image. */
    fun toJpeg(data: ByteArray): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        val largest = maxOf(bounds.outWidth, bounds.outHeight)
        if (largest <= 0) return null
        var sample = 1
        while (largest / (sample * 2) >= MAX_SIZE) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply {
            inSampleSize = sample
        }) ?: return null
        // Decoded first, because a damaged image can still have a readable size
        if (bounds.outMimeType == "image/jpeg" && largest <= MAX_SIZE && data.size <= MAX_BYTES) return data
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
