package app.chas.cleaner

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThumbsTest {
    @Test fun hugeImagesThatDecodeInOneGoAreSkipped() {
        for (mime in listOf("image/png", "image/gif", "image/webp")) {
            assertTrue(mime, tooBigToDecode(mime, 60_000, 60_000))   // more than an Int of pixels
            assertTrue(mime, tooBigToDecode(mime, 10_000, 8_000))
            assertFalse(mime, tooBigToDecode(mime, 1440, 20_000))   // a long screenshot
        }
        assertFalse(tooBigToDecode("image/jpeg", 16_320, 12_240))   // 200 MP photos
        assertFalse(tooBigToDecode(null, -1, -1))
    }
}
