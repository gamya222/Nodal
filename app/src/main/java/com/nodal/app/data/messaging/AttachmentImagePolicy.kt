package com.nodal.app.data.messaging

import com.nodal.app.domain.messaging.AttachmentPolicy
import kotlin.math.roundToInt

internal enum class ImageEncoding(val mime: String, private val extension: String, val quality: Int) {
    JPEG("image/jpeg", ".jpg", 82),
    WEBP_LOSSY("image/webp", ".webp", 80),
    WEBP_LOSSLESS("image/webp", ".webp", 75);

    fun filename(original: String): String {
        val base = original.substringBeforeLast('.').takeIf { it.isNotBlank() } ?: "Image"
        val suffix = "-optimized$extension"
        return AttachmentPolicy.safeName(base.take(60 - suffix.length)).take(60 - suffix.length) + suffix
    }
}

internal object AttachmentImagePolicy {
    const val PREVIEW_EDGE = 320
    const val OPTIMIZED_EDGE = 1600
    private const val MAX_SOURCE_EDGE = 8192
    private const val MAX_SOURCE_PIXELS = 24_000_000L

    fun scaled(width: Int, height: Int, edge: Int): Pair<Int, Int> {
        require(width in 1..MAX_SOURCE_EDGE && height in 1..MAX_SOURCE_EDGE &&
            width.toLong() * height <= MAX_SOURCE_PIXELS) { "Image dimensions are too large to decode safely." }
        val longEdge = maxOf(width, height)
        val scale = minOf(1.0, edge.toDouble() / longEdge)
        return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
    }

    fun encoding(mime: String, alpha: Boolean) = when {
        alpha || mime == "image/png" -> ImageEncoding.WEBP_LOSSLESS
        mime == "image/jpeg" -> ImageEncoding.JPEG
        else -> ImageEncoding.WEBP_LOSSY
    }
}
