package app.chas.cleaner

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

class FileMetaTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test fun videoFrameTimesSpreadAcrossDuration() {
        assertArrayEquals(longArrayOf(0L), videoFrameTimesUs(0L))
        assertArrayEquals(longArrayOf(0L), videoFrameTimesUs(-500L))
        assertArrayEquals(longArrayOf(500_000L), videoFrameTimesUs(1_000L))

        val short = videoFrameTimesUs(3_000L, 5)
        assertEquals(3, short.size)
        assertArrayEquals(longArrayOf(500_000L, 1_500_000L, 2_500_000L), short)

        val normal = videoFrameTimesUs(10_000L, 5)
        assertArrayEquals(longArrayOf(1_000_000L, 3_000_000L, 5_000_000L, 7_000_000L, 9_000_000L), normal)
        for (k in 1 until normal.size) assertTrue(normal[k] > normal[k - 1])
        assertTrue(normal.last() < 10_000_000L)
    }

    @Test fun videoTargetSizePreservesAspectRatio() {
        assertEquals(720 to 405, videoTargetSize(1920, 1080, 720))
        assertEquals(405 to 720, videoTargetSize(1080, 1920, 720))
        assertEquals(720 to 720, videoTargetSize(0, 0, 720))
        assertEquals(720 to 720, videoTargetSize(1000, 1000, 720))
    }

    @Test fun shouldRotateFrameAvoidsDoubleRotation() {
        // Landscape raw with 90° rotation, still returned as landscape -> needs rotation
        assertTrue(shouldRotateFrame(1920, 1080, 90, 720, 405))
        assertTrue(shouldRotateFrame(1920, 1080, 270, 720, 405))
        // Already rotated to portrait by the decoder -> do NOT rotate again
        assertFalse(shouldRotateFrame(1920, 1080, 90, 405, 720))
        // No rotation or square video
        assertFalse(shouldRotateFrame(1920, 1080, 0, 720, 405))
        assertFalse(shouldRotateFrame(1920, 1080, 180, 720, 405))
        assertFalse(shouldRotateFrame(1080, 1080, 90, 720, 720))
    }

    @Test fun formatDurationHandlesSecondsMinutesHours() {
        assertEquals("0:00", formatDuration(0L))
        assertEquals("0:00", formatDuration(-100L))
        assertEquals("0:05", formatDuration(5_400L))
        assertEquals("1:23", formatDuration(83_000L))
        assertEquals("1:02:03", formatDuration((3600 + 120 + 3) * 1000L))
    }

    @Test fun parseExifDateHandlesOffsetsAndInvalidValues() {
        assertEquals(
            MetaDate.DateTime(LocalDateTime.of(2024, 5, 12, 18, 30, 45), "+02:00"),
            parseExifDate("2024:05:12 18:30:45", "+02:00")
        )
        assertEquals(
            MetaDate.DateTime(LocalDateTime.of(2024, 5, 12, 18, 30, 45), "Z"),
            parseExifDate("2024:05:12 18:30:45", "Z")
        )
        assertEquals(
            MetaDate.DateTime(LocalDateTime.of(2024, 5, 12, 18, 30, 45), "+05:30"),
            parseExifDate("2024:05:12 18:30:45", "+0530")
        )
        assertEquals(
            MetaDate.DateTime(LocalDateTime.of(2024, 5, 12, 18, 30, 45), null),
            parseExifDate("2024:05:12 18:30:45", "bad-offset")
        )
        assertEquals(
            MetaDate.DateTime(LocalDateTime.of(2024, 5, 12, 18, 30, 45), null),
            parseExifDate("2024-05-12 18:30:45", null)
        )
        assertNull(parseExifDate("0000:00:00 00:00:00"))
        assertNull(parseExifDate("1904:01:01 00:00:00"))
        assertNull(parseExifDate(""))
        assertNull(parseExifDate(null))
        assertNull(parseExifDate("not a date"))
    }

    @Test fun parseMediaDateHandlesCommonFormats() {
        assertEquals(
            MetaDate.DateTime(LocalDateTime.of(2024, 5, 12, 18, 30, 45)),
            parseMediaDate("20240512T183045.000Z", ZoneOffset.UTC)
        )
        assertEquals(
            MetaDate.DateTime(LocalDateTime.of(2024, 5, 12, 20, 30, 45)),
            parseMediaDate("20240512T183045Z", ZoneOffset.ofHours(2))
        )
        assertEquals(
            MetaDate.DateTime(LocalDateTime.of(2024, 5, 12, 18, 30, 45)),
            parseMediaDate("2024-05-12T18:30:45.000Z", ZoneOffset.UTC)
        )
        assertEquals(
            MetaDate.DateTime(LocalDateTime.of(2024, 5, 12, 18, 30, 45)),
            parseMediaDate("2024-05-12 18:30:45", ZoneOffset.UTC)
        )
        assertEquals(MetaDate.DateOnly(LocalDate.of(2024, 5, 12)), parseMediaDate("2024-05-12"))
        assertEquals(MetaDate.YearOnly(2024), parseMediaDate("2024"))
        // Sentinel QuickTime epoch 0 should be ignored
        assertNull(parseMediaDate("19040101T000000.000Z", ZoneOffset.UTC))
        assertNull(parseMediaDate("   "))
        assertNull(parseMediaDate(null))
    }

    @Test fun formatCameraDeduplicatesMake() {
        assertEquals("Google Pixel 9", formatCamera("Google", "Pixel 9"))
        assertEquals("Samsung SM-S928B", formatCamera("Samsung", "Samsung SM-S928B"))
        assertEquals("Pixel 9", formatCamera(null, "Pixel 9"))
        assertEquals("Canon", formatCamera("Canon", " "))
        assertNull(formatCamera("", null))
    }

    @Test fun fileShareProviderBlocksTraversalAndAppPrivateDirs() {
        val vol = tmp.newFolder("vol")
        val ok = File(vol, "DCIM/photo.jpg").apply { parentFile!!.mkdirs(); writeText("x") }
        val waMedia = File(vol, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/Sent/a.jpg")
            .apply { parentFile!!.mkdirs(); writeText("x") }
        val appData = File(vol, "Android/data/com.example/files/secret.txt")
            .apply { parentFile!!.mkdirs(); writeText("x") }
        val appObb = File(vol, "Android/obb/com.example/main.obb")
            .apply { parentFile!!.mkdirs(); writeText("x") }
        val volumes = listOf(vol.canonicalPath)

        // Valid paths
        val splitOk = FileShareProvider.splitVolumePath(volumes, ok.canonicalPath)
        assertNotNull(splitOk)
        assertEquals(0, splitOk!!.first)
        assertEquals(listOf("DCIM", "photo.jpg"), splitOk.second)
        assertEquals(ok.canonicalFile, FileShareProvider.resolveAllowedFile(volumes, 0, splitOk.second))

        // WhatsApp media inside Android/media is allowed
        val splitWa = FileShareProvider.splitVolumePath(volumes, waMedia.canonicalPath)
        assertNotNull(splitWa)
        assertEquals(waMedia.canonicalFile, FileShareProvider.resolveAllowedFile(volumes, 0, splitWa!!.second))

        // Android/data and Android/obb are blocked both ways
        assertNull(FileShareProvider.splitVolumePath(volumes, appData.canonicalPath))
        assertNull(FileShareProvider.splitVolumePath(volumes, appObb.canonicalPath))
        assertNull(FileShareProvider.resolveAllowedFile(volumes, 0, listOf("Android", "data", "com.example", "files", "secret.txt")))
        assertNull(FileShareProvider.resolveAllowedFile(volumes, 0, listOf("Android", "obb", "com.example", "main.obb")))

        // Traversal and invalid indices are blocked
        assertNull(FileShareProvider.resolveAllowedFile(volumes, 0, listOf("..", "etc", "passwd")))
        assertNull(FileShareProvider.resolveAllowedFile(volumes, 0, listOf("DCIM", ".", "photo.jpg")))
        assertNull(FileShareProvider.resolveAllowedFile(volumes, 0, listOf("DCIM/photo.jpg")))
        assertNull(FileShareProvider.resolveAllowedFile(volumes, 1, listOf("DCIM", "photo.jpg")))
        assertNull(FileShareProvider.resolveAllowedFile(volumes, -1, listOf("DCIM", "photo.jpg")))
    }

    @Test fun readFileDetailsReadsFilesystemDatesAndSize() {
        val f = tmp.newFile("notes.txt").apply { writeText("hello world") }
        val d = readFileDetails(f.absolutePath, f.name, F.K_DOC, 0L, 0L)
        assertEquals(11L, d.sizeBytes)
        assertNotNull(d.fileModifiedMs)
        assertNotNull(d.fileCreatedMs)
        assertFalse(d.exifChecked)
    }
}
