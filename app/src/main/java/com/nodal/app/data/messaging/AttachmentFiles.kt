package com.nodal.app.data.messaging

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import com.nodal.app.domain.messaging.AttachmentInfo
import com.nodal.app.domain.messaging.AttachmentPolicy
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class AttachmentSelection(val name: String, val mime: String, val size: Long?)

/** Only canonical UUIDs can be used as paths. Call disk operations on the IO dispatcher. */
internal class AttachmentDisk(private val directory: File, private val free: () -> Long = { directory.usableSpace },
    private val syncDirectory: (File) -> Unit = {}) {
    private val reserve = 1024 * 1024L
    init { check(directory.isDirectory || directory.mkdirs()) }
    private fun key(sender: String, id: String): String {
        require(UUID.fromString(sender).toString() == sender && UUID.fromString(id).toString() == id)
        return "$sender-$id"
    }
    fun file(sender: String, id: String) = File(directory, "${key(sender, id)}.blob")
    private fun partial(sender: String, id: String) = File(directory, "${key(sender, id)}.part")
    fun hasSpace(size: Int) = free() >= size.toLong() + reserve

    suspend fun stage(sender: String, id: String, name: String, mime: String, source: () -> InputStream): AttachmentInfo {
        val temp = partial(sender, id)
        val output = file(sender, id)
        check(!output.exists())
        try {
            var count = 0
            val digest = MessageDigest.getInstance("SHA-256")
            source().use { input -> FileOutputStream(temp).use { sink ->
                val buffer = ByteArray(8192)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    require(read > 0 && read <= AttachmentPolicy.MAX_BYTES - count) { "Files must be 25 MiB or smaller." }
                    if (!hasSpace(read)) throw IOException("Not enough space for this attachment.")
                    digest.update(buffer, 0, read)
                    sink.write(buffer, 0, read)
                    count += read
                }
                sink.fd.sync()
            } }
            val info = AttachmentInfo(name, mime, count, digest.digest().hex())
            require(info.valid() && matchesType(temp, mime)) { "This attachment is empty or its file type is unsupported." }
            check(temp.renameTo(output)) { "Could not save staged attachment." }
            syncDirectory(directory)
            return info
        } finally { temp.delete() }
    }

    fun begin(sender: String, id: String, size: Int) {
        if (!hasSpace(size)) throw IOException("Not enough space for this attachment.")
        RandomAccessFile(partial(sender, id), "rw").use { it.setLength(0) }
    }

    fun append(sender: String, id: String, size: Int, offset: Int, bytes: ByteArray): Int {
        require(offset in 0 until size && bytes.isNotEmpty() && bytes.size <= size - offset)
        val temp = partial(sender, id)
        check(temp.isFile)
        RandomAccessFile(temp, "rw").use { target ->
            val current = target.length().toInt()
            require(offset <= current)
            target.seek(offset.toLong())
            if (offset < current) {
                require(bytes.size <= current - offset)
                require(ByteArray(bytes.size).also(target::readFully).contentEquals(bytes))
                return current
            }
            if (!hasSpace(bytes.size)) throw IOException("Not enough space for this attachment.")
            target.write(bytes)
            return current + bytes.size
        }
    }

    suspend fun finish(sender: String, id: String, info: AttachmentInfo): Boolean {
        val temp = partial(sender, id)
        val output = file(sender, id)
        if (!temp.isFile || temp.length() != info.size.toLong() || !matchesType(temp, info.mime)) return false
        val digest = MessageDigest.getInstance("SHA-256")
        temp.inputStream().use { stream ->
            val buffer = ByteArray(8192)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = stream.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        if (digest.digest().hex() != info.sha256) return false
        RandomAccessFile(temp, "rw").use { it.fd.sync() }
        // A previous process can leave an uncommitted blob. The caller never replaces an available record.
        if (!temp.renameTo(output)) return false
        syncDirectory(directory)
        return true
    }

    fun abandon(sender: String, id: String) { partial(sender, id).delete() }
    fun remove(sender: String, id: String) { abandon(sender, id); file(sender, id).delete() }
    fun removePartials() { directory.listFiles().orEmpty().filter { it.extension == "part" }.forEach { it.delete() } }
    fun removeOrphans(available: List<AttachmentRecord>) {
        val keep = available.map { file(it.sender, it.id).name }.toHashSet()
        directory.listFiles().orEmpty().filter { it.extension == "blob" && it.name !in keep }.forEach { it.delete() }
    }

    private fun matchesType(file: File, mime: String): Boolean {
        val head = ByteArray(minOf(12, file.length().toInt()))
        java.io.DataInputStream(file.inputStream()).use { it.readFully(head) }
        fun ascii(start: Int, value: String) = head.size >= start + value.length &&
            head.copyOfRange(start, start + value.length).contentEquals(value.encodeToByteArray())
        return when (mime) {
            "image/jpeg" -> head.size >= 3 && head[0] == 0xff.toByte() && head[1] == 0xd8.toByte() && head[2] == 0xff.toByte()
            "image/png" -> head.size >= 8 && head[0] == 0x89.toByte() && ascii(1, "PNG\r\n\u001a\n")
            "image/webp" -> ascii(0, "RIFF") && ascii(8, "WEBP")
            "image/gif" -> ascii(0, "GIF87a") || ascii(0, "GIF89a")
            "application/pdf" -> ascii(0, "%PDF-")
            "text/plain" -> head.isNotEmpty() && head.none { it == 0.toByte() }
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" ->
                runCatching { java.util.zip.ZipFile(file).use { it.getEntry("word/document.xml") != null } }.getOrDefault(false)
            else -> false
        }
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
}

@Singleton
internal class AttachmentFiles @Inject constructor(@ApplicationContext context: Context) {
    private val resolver = context.contentResolver
    val disk = AttachmentDisk(File(context.noBackupFilesDir, "attachments"), syncDirectory = { directory ->
        val descriptor = android.system.Os.open(directory.path, android.system.OsConstants.O_RDONLY, 0)
        try { android.system.Os.fsync(descriptor) } finally { android.system.Os.close(descriptor) }
    })

    suspend fun inspect(uri: Uri): AttachmentSelection = withContext(Dispatchers.IO) {
        require(uri.scheme == "content") { "Choose a file from Android's picker." }
        val mime = resolver.getType(uri)?.lowercase() ?: error("This file type is unavailable.")
        require(mime in AttachmentPolicy.types) { "This file type is unsupported." }
        val selection = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
            if (!it.moveToFirst()) null else {
                val name = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val size = it.getColumnIndex(OpenableColumns.SIZE)
                AttachmentSelection(AttachmentPolicy.safeName(if (name < 0) "Attachment" else it.getString(name).orEmpty()), mime,
                    if (size < 0 || it.isNull(size)) null else it.getLong(size).takeIf { length -> length >= 0 })
            }
        } ?: AttachmentSelection("Attachment", mime, null)
        require(selection.size == null || selection.size in 1L..AttachmentPolicy.MAX_BYTES.toLong()) { "Choose a nonempty file of at most 25 MiB." }
        selection
    }

    fun source(uri: Uri): InputStream = resolver.openInputStream(uri) ?: throw IOException("Selected file is no longer available.")

    suspend fun thumbnail(open: () -> InputStream): Bitmap? = withContext(Dispatchers.IO) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth !in 1..32768 || bounds.outHeight !in 1..32768) return@withContext null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 320) sample *= 2
        open().use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
    }

    suspend fun export(record: AttachmentRecord, destination: Uri) = withContext(Dispatchers.IO) {
        require(destination.scheme == "content" && record.available)
        val output = resolver.openOutputStream(destination, "wt") ?: throw IOException("Could not open the destination.")
        output.use { sink -> disk.file(record.sender, record.id).inputStream().use { it.copyTo(sink) } }
    }
}
