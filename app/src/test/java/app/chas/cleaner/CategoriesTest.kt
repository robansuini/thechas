package app.chas.cleaner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CategoriesTest {
    /** Flags of a file at [path] (relative to the volume root), as the scanner computes them. */
    private fun flags(path: String): Int {
        val parts = path.split('/')
        var dir = "/storage/emulated/0"
        var f = 0
        for (p in parts.dropLast(1)) {
            dir += "/$p"
            f = Classifier.dirFlags(dir, dir == "/storage/emulated/0/Android", f)
        }
        return f or Classifier.fileFlags(parts.last())
    }

    private fun cats(path: String, size: Long = 1000) =
        Categories.all.filter { it.match(flags(path), size) }.map { it.id }

    private val huge = 200L * 1048576

    @Test fun whatsAppDatabasesAndBackupsNeverListed() {
        val base = "Android/media/com.whatsapp/WhatsApp"
        assertEquals(emptyList<String>(), cats("$base/Databases/msgstore.db.crypt14", huge))
        assertEquals(emptyList<String>(), cats("$base/Backups/backup.crypt14", huge))
        assertEquals(emptyList<String>(), cats("WhatsApp/Databases/msgstore.db.crypt14", huge))
    }

    @Test fun whatsAppMediaStillListed() {
        val img = "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/IMG-1.jpg"
        assertEquals(listOf("wa_img_in", "big"), cats(img, huge))
    }

    @Test fun otherAppsDataNeverListed() {
        assertEquals(emptyList<String>(), cats("Android/media/com.example/Download/big.apk", huge))
        assertEquals(emptyList<String>(), cats("Android/media/com.example/.thumbnails/1.jpg"))
        assertEquals(emptyList<String>(), cats("Android/media/com.example/Telegram/x.jpg"))
    }

    @Test fun telegramMediaFolders() {
        assertEquals(listOf("telegram"), cats("Telegram/Telegram Images/a.jpg"))
        assertEquals(listOf("telegram"), cats("Android/media/org.telegram.messenger/Telegram/Telegram Images/a.jpg"))
    }

    @Test fun generalCategories() {
        assertEquals(listOf("screens"), cats("Pictures/Screenshots/s.png"))
        assertEquals(listOf("downloads", "apk", "big"), cats("Download/app.apk", huge))
        assertEquals(listOf("thumbs"), cats("DCIM/.thumbnails/1.jpg"))
        assertTrue(cats("Download/.nomedia").isEmpty())
    }

    @Test fun telegramOnlyInsideItsOwnAppFolder() {
        assertTrue(flags("Android/media/org.telegram.messenger/Telegram/a.jpg") and F.TELEGRAM != 0)
        assertFalse(flags("Android/media/com.example/Telegram/a.jpg") and F.TELEGRAM != 0)
    }
}
