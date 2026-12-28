package com.nodal.app.data.messaging

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AttachmentImagesTest {
    @Test fun jpegReencodesTheExifOrientedPixelsAndKeepsOriginalBytes() = runBlocking {
        withWorkspace { root, images ->
            val jpeg = jpegExample()
            val exif = byteArrayOf(
                0xff.toByte(), 0xe1.toByte(), 0, 34, 69, 120, 105, 102, 0, 0,
                77, 77, 0, 42, 0, 0, 0, 8, 0, 1, 1, 18, 0, 3, 0, 0, 0, 1, 0, 6, 0, 0, 0, 0, 0, 0,
            )
            val original = File(root, "photos.jpg").apply {
                writeBytes(jpeg.copyOfRange(0, 2) + exif + jpeg.copyOfRange(2, jpeg.size))
            }
            val before = original.readBytes()
            images.review(AttachmentSelection("photo.jpg", "image/jpeg", null), original::inputStream) { source ->
                assertEquals(240, source.bitmap.width)
                assertEquals(320, source.bitmap.height)
                assertEquals(original.length(), source.selection.size)
                assertArrayEquals(before, source.file.readBytes())
                val optimized = images.optimize(source)
                assertEquals("image/jpeg", optimized.selection.mime)
                assertEquals(optimized.file.length(), optimized.selection.size)
                assertEquals(240, optimized.bitmap.width)
                assertEquals(320, optimized.bitmap.height)
                assertArrayEquals(before, original.readBytes())
                assertTrue(optimized.file.length() < original.length())
                println("IMAGE_MEASUREMENT JPEG ${original.length()} -> ${optimized.file.length()}")
            }
            assertArrayEquals(before, original.readBytes())
        }
    }

    @Test fun opaqueWebpUsesLossyEncodingAndTransparencyUsesLosslessWebp() = runBlocking {
        withWorkspace { _, images ->
            val opaqueWebp = encoded(800, 600, Bitmap.CompressFormat.WEBP_LOSSLESS, false) { x, y ->
                Color.rgb((x / 4 + y % 7) % 255, (y / 3 + x % 8) % 255, (x / 6 + y / 7) % 255)
            }
            images.review(AttachmentSelection("opaque.webp", "image/webp", null), opaqueWebp::inputStream) { source ->
                val optimized = images.optimize(source)
                assertEquals("image/webp", optimized.selection.mime)
                assertEquals(optimized.file.length(), optimized.selection.size)
                assertTrue("VP8 " in webpChunks(optimized.file.readBytes()))
                assertTrue(optimized.file.length() < opaqueWebp.size)
                println("IMAGE_MEASUREMENT WebP lossy ${opaqueWebp.size} -> ${optimized.file.length()}")
            }
            val transparentPng = encoded(80, 40, Bitmap.CompressFormat.PNG, true) { x, _ ->
                if (x < 40) Color.TRANSPARENT else Color.argb(128, 0, 90, 200)
            }
            images.review(AttachmentSelection("alpha.png", "image/png", null), transparentPng::inputStream) { source ->
                val optimized = images.optimize(source)
                assertEquals("image/webp", optimized.selection.mime)
                assertTrue("VP8L" in webpChunks(optimized.file.readBytes()))
                assertEquals(0, Color.alpha(optimized.bitmap.getPixel(0, 0)))
                assertEquals(128, Color.alpha(optimized.bitmap.getPixel(79, 0)))
                assertEquals(80, optimized.bitmap.width)
                assertEquals(40, optimized.bitmap.height)
                println("IMAGE_MEASUREMENT transparent PNG ${transparentPng.size} -> ${optimized.file.length()}")
            }
        }
    }

    @Test fun corruptMismatchedAndOversizedContentLeavesNoPreviewFiles() = runBlocking {
        withWorkspace { root, images ->
            val jpeg = jpegExample()
            val oversizedJpeg = jpeg.copyOf()
            // Change the SOF dimensions without allocating the declared raster.
            val sof = (2 until oversizedJpeg.size - 9).first {
                oversizedJpeg[it] == 0xff.toByte() && oversizedJpeg[it + 1] == 0xc0.toByte()
            }
            for (offset in listOf(sof + 5, sof + 7)) {
                oversizedJpeg[offset] = 0x13
                oversizedJpeg[offset + 1] = 0x88.toByte()
            }
            val failures = listOf(jpeg.copyOf(20) to "image/jpeg", jpeg to "image/png", oversizedJpeg to "image/jpeg")
            for ((bytes, mime) in failures) {
                var showedPreview = false
                assertTrue(runCatching {
                    images.review(AttachmentSelection("invalid", mime, null), bytes::inputStream) {
                        showedPreview = true
                    }
                }.isFailure)
                assertFalse(showedPreview)
                assertTrue(File(root, "preview").listFiles().orEmpty().isEmpty())
            }
        }
    }

    @Test fun cancelDisposesOptimizedWorkspaceWithoutChangingInput() = runBlocking {
        withWorkspace { root, images ->
            val bytes = jpegExample()
            val original = File(root, "photo.jpg").apply { writeBytes(bytes) }
            try {
                images.review(AttachmentSelection("photo.jpg", "image/jpeg", null), original::inputStream) {
                    assertTrue(images.optimize(it).file.isFile)
                    throw CancellationException("Simulate leaving the preview")
                }
                fail("Expected cancellation")
            } catch (_: CancellationException) {
                assertArrayEquals(bytes, original.readBytes())
            }
        }
    }

    private suspend fun withWorkspace(block: suspend (File, AttachmentImages) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "image-test-").toFile()
        val preview = File(directory, "preview")
        try {
            block(directory, AttachmentImages(preview))
            assertTrue(preview.listFiles().orEmpty().isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun webpChunks(bytes: ByteArray): List<String> {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val chunks = mutableListOf<String>()
        buffer.position(12)
        while (buffer.remaining() >= 8) {
            val start = buffer.position()
            chunks += bytes.decodeToString(start, start + 4)
            buffer.position(start + 4)
            val payloadSize = buffer.int
            buffer.position(buffer.position() + payloadSize + (payloadSize and 1))
        }
        return chunks
    }

    companion object {
        internal fun jpegExample(width: Int = 1024, height: Int = 768): ByteArray = encoded(width, height, Bitmap.CompressFormat.JPEG, false) { x, y ->
            val dither = ((x * 19 + y * 23) % 9) - 4
            Color.rgb((20 + x / 5 + dither).coerceIn(0, 255), (30 + y / 4 + dither).coerceIn(0, 255), 115 + dither)
        }

        private fun encoded(width: Int, height: Int, format: Bitmap.CompressFormat, alpha: Boolean,
            pixel: (Int, Int) -> Int): ByteArray {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            return try {
                bitmap.setHasAlpha(alpha)
                val row = IntArray(width)
                for (y in 0 until height) {
                    for (x in 0 until width) row[x] = pixel(x, y)
                    bitmap.setPixels(row, 0, width, 0, y, width, 1)
                }
                ByteArrayOutputStream().use { output ->
                    check(bitmap.compress(format, 100, output))
                    output.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
        }
    }
}
