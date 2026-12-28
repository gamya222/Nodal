package com.nodal.app.data.messaging

import com.nodal.app.domain.messaging.AttachmentPolicy
import org.junit.Assert.*
import org.junit.Test

class AttachmentImagePolicyTest {
    @Test fun scalingPreservesOrientationAndAspectRatioWithoutUpscaling() {
        assertEquals(1600 to 900, AttachmentImagePolicy.scaled(4000, 2250, 1600))
        assertEquals(900 to 1600, AttachmentImagePolicy.scaled(2250, 4000, 1600))
        assertEquals(120 to 80, AttachmentImagePolicy.scaled(120, 80, 1600))
        assertEquals(1 to 320, AttachmentImagePolicy.scaled(1, 8192, 320))
    }

    @Test fun rejectsExcessiveImageAreaAndInvalidDimensions() {
        for ((width, height) in listOf(0 to 100, Int.MAX_VALUE to Int.MAX_VALUE, 5000 to 5000, 9000 to 1)) {
            assertThrows(IllegalArgumentException::class.java) { AttachmentImagePolicy.scaled(width, height, 320) }
        }
    }

    @Test fun alphaAndGraphicsUseLosslessEncoding() {
        assertEquals(ImageEncoding.JPEG, AttachmentImagePolicy.encoding("image/jpeg", false))
        assertEquals(ImageEncoding.WEBP_LOSSY, AttachmentImagePolicy.encoding("image/webp", false))
        assertEquals(ImageEncoding.WEBP_LOSSLESS, AttachmentImagePolicy.encoding("image/webp", true))
        assertEquals(ImageEncoding.WEBP_LOSSLESS, AttachmentImagePolicy.encoding("image/png", false))
    }

    @Test fun optimizedNameIsSafeAndMatchesTheOutputCodec() {
        val filename = ImageEncoding.WEBP_LOSSLESS.filename("menu/${"🌱".repeat(40)}.png")
        assertTrue(AttachmentPolicy.validName(filename))
        assertTrue(filename.endsWith("-optimized.webp"))
        assertEquals("photo-optimized.jpg", ImageEncoding.JPEG.filename("photo.jpg"))
    }
}
