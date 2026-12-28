package com.nodal.app.data.messaging

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.os.StatFs
import com.nodal.app.domain.messaging.AttachmentPolicy
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class ImagePreview(
    val selection: AttachmentSelection,
    val bitmap: Bitmap,
    val file: File,
    val canOptimize: Boolean,
)

/** One private workspace for picker previews. A reviewed file is valid only during [review]. */
internal class AttachmentImages(private val directory: File) {
    private val workspace = Mutex()

    suspend fun <T> review(
        selection: AttachmentSelection,
        source: () -> InputStream,
        show: suspend (ImagePreview) -> T,
    ): T = workspace.withLock {
        val original = File(directory, "original")
        val optimized = File(directory, "optimized")
        try {
            val preview = withContext(Dispatchers.IO) {
                check(directory.isDirectory || directory.mkdirs()) { "Could not open image preview storage." }
                // Reclaim a preview if the app process was killed before it could clean up.
                original.delete()
                optimized.delete()
                copySource(source, original)
                decode(original, selection.mime, AttachmentImagePolicy.PREVIEW_EDGE) { bitmap, animated ->
                    ImagePreview(selection.copy(size = original.length()), bitmap, original,
                        canOptimize = !animated && selection.mime != "image/gif")
                }
            }
            show(preview)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                original.delete()
                optimized.delete()
            }
        }
    }

    suspend fun optimize(original: ImagePreview): ImagePreview = withContext(Dispatchers.IO) {
        require(original.canOptimize && original.file == File(directory, "original")) { "Send this image in its original format." }
        val target = File(directory, "optimized")
        try {
            val format = decode(original.file, original.selection.mime, AttachmentImagePolicy.OPTIMIZED_EDGE) { bitmap, animated ->
                try {
                    require(!animated) { "Animated images can only be sent as originals." }
                    val encoding = AttachmentImagePolicy.encoding(original.selection.mime, bitmap.hasAlpha())
                    val codec = when (encoding) {
                        ImageEncoding.JPEG -> Bitmap.CompressFormat.JPEG
                        ImageEncoding.WEBP_LOSSY -> Bitmap.CompressFormat.WEBP_LOSSY
                        ImageEncoding.WEBP_LOSSLESS -> Bitmap.CompressFormat.WEBP_LOSSLESS
                    }
                    val job = currentCoroutineContext()
                    target.outputStream().buffered().use { sink ->
                        check(bitmap.compress(codec, encoding.quality, bounded(sink) { job.ensureActive() })) {
                            "Could not encode the optimized image."
                        }
                    }
                    encoding
                } finally {
                    bitmap.recycle()
                }
            }
            currentCoroutineContext().ensureActive()
            val selection = AttachmentSelection(format.filename(original.selection.name), format.mime, target.length())
            decode(target, selection.mime, AttachmentImagePolicy.PREVIEW_EDGE) { bitmap, _ ->
                ImagePreview(selection, bitmap, target, canOptimize = false)
            }
        } catch (e: Exception) {
            target.delete()
            throw e
        }
    }

    private suspend fun copySource(source: () -> InputStream, target: File) {
        val job = currentCoroutineContext()
        source().use { input ->
            target.outputStream().buffered().use { sink ->
                val output = bounded(sink) { job.ensureActive() }
                val buffer = ByteArray(8192)
                while (true) {
                    job.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) throw IOException("Could not read the selected image.")
                    output.write(buffer, 0, count)
                }
            }
        }
    }

    private fun bounded(sink: OutputStream, checkActive: () -> Unit): OutputStream =
        object : FilterOutputStream(sink) {
            private var written = 0
            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
            override fun write(buffer: ByteArray, offset: Int, count: Int) {
                checkActive()
                require(count <= AttachmentPolicy.MAX_BYTES - written) { "Images must be 25 MiB or smaller." }
                if (StatFs(directory.path).availableBytes < count.toLong() + 1024 * 1024) {
                    throw IOException("Not enough space to prepare the image.")
                }
                out.write(buffer, offset, count)
                written += count
            }
        }

    companion object {
        fun thumbnail(file: File, type: String): Bitmap =
            decode(file, type, AttachmentImagePolicy.PREVIEW_EDGE) { bitmap, _ -> bitmap }

        fun verify(file: File, type: String): Boolean = try {
            decode(file, type, AttachmentImagePolicy.PREVIEW_EDGE) { bitmap, _ -> bitmap.recycle() }
            true
        } catch (_: IOException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }

        private inline fun <T> decode(file: File, type: String, edge: Int, use: (Bitmap, Boolean) -> T): T {
            require(file.length() in 1L..AttachmentPolicy.MAX_BYTES.toLong()) { "Images must be 25 MiB or smaller." }
            var animated = false
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                require(info.mimeType == type) { "The image bytes do not match the selected file type." }
                val (width, height) = AttachmentImagePolicy.scaled(info.size.width, info.size.height, edge)
                animated = info.isAnimated
                // ImageDecoder applies encoded orientation before returning pixels.
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                decoder.setTargetSize(width, height)
                decoder.setOnPartialImageListener { false }
            }
            return use(bitmap, animated)
        }
    }
}
