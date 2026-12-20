package app.chas.cleaner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DustTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun vol(): String = tmp.root.absolutePath

    private fun file(rel: String, text: String): File =
        File(tmp.root, rel).apply { parentFile!!.mkdirs(); writeText(text) }

    private fun snap(vararg files: File): Long {
        val id = Dust.newBatchId(listOf(vol()))
        Dust.Writer(listOf(vol()), id, "test\nlabel").use { w -> for (f in files) assertTrue(w.move(f, f.length())) }
        return id
    }

    private fun batch(id: Long) = Dust.batches(listOf(vol())).first { it.id == id }

    @Test fun escapeRoundTrip() {
        for (s in listOf("plain/path.jpg", "a\tb", "line\nbreak\r", "back\\slash\\t", "\\", "")) {
            val e = Dust.escape(s)
            assertFalse(e.contains('\t') || e.contains('\n') || e.contains('\r'))
            assertEquals(s, Dust.unescape(e))
        }
        assertEquals("plain/path.jpg", Dust.escape("plain/path.jpg"))
    }

    @Test fun fitNameStaysWithinNameMax() {
        val long = "é".repeat(126) + ".jpg"   // 256 bytes
        val fitted = Dust.fitName("restored_2_", long)
        assertTrue(fitted.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(fitted.startsWith("restored_2_") && fitted.endsWith(".jpg"))
        assertEquals("restored_a.jpg", Dust.fitName("restored_", "a.jpg"))
    }

    @Test fun batchIdsAreUnique() {
        val a = Dust.newBatchId(listOf(vol()))
        File(tmp.root, "${Dust.DIR}/${a + 1}").mkdirs()
        val b = Dust.newBatchId(listOf(vol()))
        assertNotEquals(a, b)
        assertNotEquals(a + 1, b)
    }

    @Test fun snapAndRestoreOddNames() {
        val odd = file("DCIM/tab\there\nnewline.jpg", "odd")
        val long = file("Download/" + "x".repeat(250) + ".pdf", "long")
        val id = snap(odd, long)
        assertFalse(odd.exists() || long.exists())
        assertEquals(2, batch(id).count)

        val back = Dust.restore(listOf(vol()), batch(id)) { }
        assertEquals(2, back.size)
        assertEquals("odd", odd.readText())
        assertEquals("long", long.readText())
        assertFalse(File(tmp.root, "${Dust.DIR}/$id").exists())
    }

    @Test fun restoreNeverOverwrites() {
        val f = file("Pictures/a.jpg", "snapped")
        val id = snap(f)
        file("Pictures/a.jpg", "new a")
        file("Pictures/restored_a.jpg", "older restore")

        val back = Dust.restore(listOf(vol()), batch(id)) { }
        assertEquals(1, back.size)
        assertEquals("new a", File(tmp.root, "Pictures/a.jpg").readText())
        assertEquals("older restore", File(tmp.root, "Pictures/restored_a.jpg").readText())
        assertEquals("snapped", File(back[0].second).readText())
        assertEquals("restored_2_a.jpg", File(back[0].second).name)
    }

    @Test fun oldManifestFormatStillRestores() {
        val dir = File(tmp.root, "${Dust.DIR}/1000").apply { mkdirs() }
        File(dir, "0_photo.jpg").writeText("old")
        val orig = File(tmp.root, "DCIM/photo.jpg")
        File(dir, "manifest.tsv").writeText("0_photo.jpg\t${orig.path}\n")

        val back = Dust.restore(listOf(vol()), SnapBatch(1000, "", 1, 3)) { }
        assertEquals(1, back.size)
        assertEquals("old", orig.readText())
    }

    @Test fun unlistedFilesKeepTheBatch() {
        val f = file("DCIM/b.jpg", "b")
        val id = snap(f)
        val dir = File(tmp.root, "${Dust.DIR}/$id")
        File(dir, "orphan").writeText("left from an old crash")

        Dust.restore(listOf(vol()), batch(id)) { }
        assertTrue(f.exists())
        assertTrue(File(dir, "orphan").exists())
        assertEquals(1, Dust.batches(listOf(vol())).first { it.id == id }.count)
    }
}
