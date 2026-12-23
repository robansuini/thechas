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
import java.io.RandomAccessFile

class PrintsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun loaded() = Prints(tmp.root).apply { load() }

    private fun notRead(): Nothing = throw AssertionError("read again")

    private fun file(name: String, fill: Char, mtime: Long = 1_000_000L) =
        File(tmp.root, name).apply { writeText(fill.toString().repeat(100 * 1024)); assertTrue(setLastModified(mtime)) }

    private fun Prints.keyOf(f: File) = key(f.path, f.length(), f.lastModified())

    private fun index(vararg files: File, flags: Int = 0): FileIndex {
        val idx = FileIndex()
        val d = idx.addDir(tmp.root.absolutePath, 0)
        for (f in files) idx.add(d, f.name, f.length(), f.lastModified(), flags)
        idx.seal()
        return idx
    }

    @Test fun whatWasReadIsNotReadAgain() {
        val f = file("a", 'x')
        val prints = Prints(tmp.root)
        val k = prints.keyOf(f)
        prints.partial(k) { byteArrayOf(1, 2) }
        prints.full(k) { byteArrayOf(3) }
        prints.shape(k) { Shape(640, 480, true, graphic = true) }
        prints.look(k) { -1 }
        assertTrue(prints.save())

        val again = loaded()
        val same = again.keyOf(f)
        assertArrayEquals(byteArrayOf(1, 2), again.partial(same) { notRead() })
        assertArrayEquals(byteArrayOf(3), again.full(same) { notRead() })
        val s = again.shape(same) { notRead() }!!
        assertEquals(Triple(640, 480, true), Triple(s.w, s.h, s.tooBig))
        assertTrue(s.graphic)
        assertEquals(-1, again.look(same) { notRead() })
    }

    @Test fun aFailedReadIsTriedAgain() {
        val prints = Prints()
        val k = prints.keyOf(file("a", 'x'))
        assertNull(prints.full(k) { null })
        assertArrayEquals(byteArrayOf(7), prints.full(k) { byteArrayOf(7) })
    }

    @Test fun aFileThatIsNotThereHasNoKey() {
        val prints = Prints()
        val k = prints.key(File(tmp.root, "gone").path, 1, 2)
        assertNull(k)
        assertEquals(1, prints.look(k) { 1 })
        assertEquals(2, prints.look(k) { 2 })
    }

    @Test fun onlyFilesInsideTheGivenFolderHaveAKey() {
        val inside = File(tmp.newFolder("0"), "a").apply { writeText("x") }
        val sibling = File(tmp.newFolder("01"), "a").apply { writeText("x") }
        val prints = Prints(within = inside.parent!!)
        assertNotNull(prints.keyOf(inside))
        assertNull(prints.keyOf(sibling))
    }

    @Test fun filesNoLongerThereAreForgotten() {
        val a = file("a", 'x')
        val b = file("b", 'x')
        val prints = Prints(tmp.root)
        prints.look(prints.keyOf(a)) { 1 }
        prints.look(prints.keyOf(b)) { 2 }
        prints.save()

        val second = loaded()
        assertEquals(1, second.look(second.keyOf(a)) { notRead() })
        second.save()

        val third = loaded()
        assertEquals(1, third.look(third.keyOf(a)) { notRead() })
        assertEquals(3, third.look(third.keyOf(b)) { 3 })
    }

    @Test fun aRescanFindsTheSameDuplicatesWithoutReading() {
        // Different bytes, but the same fingerprints already known: only reading would tell them apart.
        val idx = index(file("a", 'x'), file("b", 'y'))
        val prints = Prints()
        for (i in 0 until idx.count) {
            val k = prints.key(idx.path(i), idx.sizes[i], idx.mtimes[i])
            prints.partial(k) { byteArrayOf(1) }
            prints.full(k) { byteArrayOf(2) }
        }
        assertEquals(1, DupFinder(idx, prints).run()!!.groups)
        assertEquals(0, DupFinder(idx).run()!!.groups)
    }

    @Test fun aFileRewrittenWithItsOldDateIsReadAgain() {
        val a = file("a", 'x')
        val b = file("b", 'x')
        val idx = index(a, b)
        val prints = Prints(tmp.root)
        assertEquals(1, DupFinder(idx, prints).run()!!.groups)
        prints.save()

        file("b", 'y')   // same size, and the date is put back
        assertEquals(0, DupFinder(idx, loaded()).run()!!.groups)
    }

    @Test fun aCancelledReadIsNotRemembered() {
        // Large (sparse) files, so that it is cancelled during the first full read.
        val files = listOf("a", "b").map { n ->
            File(tmp.root, n).also { f -> RandomAccessFile(f, "rw").use { it.setLength(1L shl 30) } }
        }
        val prints = Prints()
        val finder = DupFinder(index(*files.toTypedArray()), prints)
        Thread { Thread.sleep(100); finder.cancel() }.start()
        assertNull(finder.run())

        val k = prints.keyOf(files[0])
        assertTrue(prints.partial(k) { null } != null)   // it had got past the partial fingerprints
        assertArrayEquals(byteArrayOf(9), prints.full(k) { byteArrayOf(9) })
    }

    @Test fun aReplacedFileIsReadAgain() {
        val a = file("a", 'x')
        val b = file("b", 'x')
        val prints = Prints(tmp.root)
        assertEquals(1, DupFinder(index(a, b), prints).run()!!.groups)
        prints.save()

        file("b", 'y', mtime = 2_000_000L)
        assertEquals(0, DupFinder(index(a, b), loaded()).run()!!.groups)
    }

    @Test fun knownImagesAreNotDecodedAgain() {
        val f = file("IMG.jpg", 'x')
        val idx = index(f, flags = F.K_IMAGE or F.WA or F.WA_IMAGES)
        // BitmapFactory is a stub here: only an image whose shape is already known can be scored.
        assertFalse(MemeFinder(idx, null, 2.0).run()!!.all().get(0))
        val prints = Prints()
        val k = prints.keyOf(f)
        prints.shape(k) { Shape(1000, 1000, false) }   // square + small (+2 header, bpp ~0.10) -> maybe without look
        assertTrue(MemeFinder(idx, null, 2.0, prints).run()!!.maybe.get(0))
        assertFalse(MemeFinder(idx, null, 2.0, prints).run()!!.sure.get(0))
    }

    @Test fun aKnownLookIsUsedAndAFailedOneIsNotRemembered() {
        val f = file("IMG.jpg", 'x')
        val idx = index(f, flags = F.K_IMAGE or F.WA or F.WA_IMAGES)
        val prints = Prints()
        val k = prints.keyOf(f)
        prints.shape(k) { Shape(1400, 1000, false) }   // unclear by its shape and size: needs a look
        assertFalse(MemeFinder(idx, null, 2.0, prints).run()!!.all().get(0))   // the stub can't decode it
        assertEquals(2, prints.look(k) { 2 })
        assertTrue(MemeFinder(idx, null, 2.0, prints).run()!!.maybe.get(0))
        prints.look(k) { 5 }
        val res = MemeFinder(idx, null, 2.0, prints).run()!!
        // Cached look is still 2 (was already remembered)
        assertTrue(res.maybe.get(0))
        assertFalse(res.sure.get(0))
    }

    @Test fun aFormat1PrintsFileKeepsHashesAndShapesAndDropsOldLook() {
        val f = file("IMG.jpg", 'x')
        val prints = Prints(tmp.root)
        val k = prints.keyOf(f)!!
        // Write a v1 prints.bin manually: partial (1) | full (2) | shape (4, no graphic bool) | look (8)
        assertTrue(writeChecked(tmp.root, Prints.FILE, 1) { out ->
            out.writeInt(1)
            out.writeLong(k.a)
            out.writeLong(k.b)
            out.writeByte(1 or 2 or 4 or 8)
            out.writeInt(2); out.write(byteArrayOf(11, 22))
            out.writeInt(1); out.write(byteArrayOf(33))
            out.writeInt(1600); out.writeInt(1200); out.writeBoolean(false)
            out.writeInt(99)   // stale v1 look score
        })
        val migrated = loaded()
        assertArrayEquals(byteArrayOf(11, 22), migrated.partial(k) { notRead() })
        assertArrayEquals(byteArrayOf(33), migrated.full(k) { notRead() })
        val s = migrated.shape(k) { notRead() }!!
        assertEquals(1600, s.w)
        assertEquals(1200, s.h)
        assertFalse(s.tooBig)
        assertFalse(s.graphic)
        // Old look score was dropped so meme scoring re-evaluates cleanly.
        assertEquals(7, migrated.look(k) { 7 })
    }
}
