package app.chas.cleaner

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PrintsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun loaded() = Prints(tmp.root).apply { load() }

    private fun notRead(): Nothing = throw AssertionError("read again")

    private fun file(name: String, fill: Char, mtime: Long = 1_000_000L) =
        File(tmp.root, name).apply { writeText(fill.toString().repeat(100 * 1024)); assertTrue(setLastModified(mtime)) }

    private fun index(vararg files: File, flags: Int = 0): FileIndex {
        val idx = FileIndex()
        val d = idx.addDir(tmp.root.absolutePath, 0)
        for (f in files) idx.add(d, f.name, f.length(), f.lastModified(), flags)
        idx.seal()
        return idx
    }

    @Test fun whatWasReadIsNotReadAgain() {
        val prints = Prints(tmp.root)
        val k = prints.key("/a", 1, 2)
        prints.partial(k) { byteArrayOf(1, 2) }
        prints.full(k) { byteArrayOf(3) }
        prints.shape(k) { Shape(640, 480, true) }
        prints.look(k) { -1 }
        assertTrue(prints.save())

        val again = loaded()
        val same = again.key("/a", 1, 2)
        assertArrayEquals(byteArrayOf(1, 2), again.partial(same) { notRead() })
        assertArrayEquals(byteArrayOf(3), again.full(same) { notRead() })
        val s = again.shape(same) { notRead() }!!
        assertEquals(Triple(640, 480, true), Triple(s.w, s.h, s.tooBig))
        assertEquals(-1, again.look(same) { notRead() })
    }

    @Test fun aFailedReadIsTriedAgain() {
        val prints = Prints()
        val k = prints.key("/a", 1, 2)
        assertEquals(null, prints.full(k) { null })
        assertArrayEquals(byteArrayOf(7), prints.full(k) { byteArrayOf(7) })
    }

    @Test fun filesNoLongerThereAreForgotten() {
        val prints = Prints(tmp.root)
        prints.look(prints.key("/a", 1, 2)) { 1 }
        prints.look(prints.key("/b", 1, 2)) { 2 }
        prints.save()

        val second = loaded()
        assertEquals(1, second.look(second.key("/a", 1, 2)) { notRead() })
        second.save()

        val third = loaded()
        assertEquals(1, third.look(third.key("/a", 1, 2)) { notRead() })
        assertEquals(3, third.look(third.key("/b", 1, 2)) { 3 })
    }

    @Test fun aRescanFindsTheSameDuplicatesWithoutReading() {
        val a = file("a", 'x')
        val b = file("b", 'x')
        val idx = index(a, b)
        val prints = Prints(tmp.root)
        assertEquals(1, DupFinder(idx, prints).run()!!.groups)
        prints.save()

        file("a", 'y')
        file("b", 'z')
        assertEquals(1, DupFinder(idx, loaded()).run()!!.groups)
        assertEquals(0, DupFinder(idx).run()!!.groups)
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
        assertFalse(MemeFinder(idx, null, 2.0).run()!!.get(0))
        val prints = Prints()
        prints.shape(prints.key(idx.path(0), idx.sizes[0], idx.mtimes[0])) { Shape(500, 500, false) }
        assertTrue(MemeFinder(idx, null, 2.0, prints).run()!!.get(0))
    }
}
