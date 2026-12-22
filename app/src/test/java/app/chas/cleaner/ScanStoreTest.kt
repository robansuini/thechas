package app.chas.cleaner

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.BitSet

class ScanStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val file get() = File(tmp.root, ScanStore.FILE)

    private fun bits(vararg set: Int) = BitSet().apply { for (i in set) set(i) }

    /** A sealed index of these names, spread over two folders. */
    private fun index(vararg names: String): FileIndex {
        val idx = FileIndex()
        val dirs = intArrayOf(idx.addDir("/s/DCIM", F.CAMERA), idx.addDir("/s/Download", F.DOWNLOAD))
        names.forEachIndexed { k, n -> idx.add(dirs[k % 2], n, 5_000_000_000L + k, 1_700_000_000_000L + k, F.K_IMAGE or (k shl 4)) }
        idx.seal()
        return idx
    }

    private fun noDups(count: Int) = DupResult(IntArray(count) { -1 }, BitSet(), IntArray(0), 0, IntArray(1), LongArray(0))

    private fun scan(idx: FileIndex) = SavedScan(idx, noDups(idx.count), BitSet(), 42L)

    private fun saveAndLoad(scan: SavedScan, gone: BitSet = BitSet()): SavedScan {
        assertTrue(ScanStore.save(tmp.root, scan, gone))
        return ScanStore.load(tmp.root)!!
    }

    private fun assertSameFiles(a: FileIndex, b: FileIndex) {
        assertEquals(a.count, b.count)
        for (i in 0 until a.count) {
            assertEquals(a.path(i), b.path(i))
            assertEquals(a.sizes[i], b.sizes[i])
            assertEquals(a.mtimes[i], b.mtimes[i])
            assertEquals(a.flags[i], b.flags[i])
            assertEquals(a.dirFlags(a.dirOf[i]), b.dirFlags(b.dirOf[i]))
        }
    }

    @Test fun aScanLoadsAsItWasSaved() {
        val idx = index("a.jpg", "b.jpg", "c.jpg", "d.jpg", "e.jpg")
        // One group, files 0, 2 and 4; the kept one is not the lowest.
        val dups = DupResult(intArrayOf(0, -1, 0, -1, 0), bits(2), intArrayOf(2, 0, 4), 1, intArrayOf(0, 3), longArrayOf(1_700_000_000_123_456_789L, NO_CTIME, -1L))
        val loaded = saveAndLoad(SavedScan(idx, dups, bits(4), 1_234_567_890_123L))

        assertSameFiles(idx, loaded.index)
        assertEquals(1_234_567_890_123L, loaded.scannedAt)
        assertEquals(bits(4), loaded.memes)
        assertEquals(1, loaded.dups.groups)
        assertArrayEquals(dups.order, loaded.dups.order)
        assertArrayEquals(dups.starts, loaded.dups.starts)
        assertArrayEquals(dups.ctimes, loaded.dups.ctimes)
        assertEquals(dups.keep, loaded.dups.keep)
        assertArrayEquals(dups.groupOf, loaded.dups.groupOf)
    }

    @Test fun oddNamesSurvive() {
        val idx = index("😀.jpg", "a\tb.txt", "line\nbreak.pdf", "x".repeat(250))
        assertSameFiles(idx, saveAndLoad(scan(idx)).index)
    }

    @Test fun anEmptyScanLoads() {
        val idx = FileIndex().apply { seal() }
        val loaded = saveAndLoad(scan(idx))
        assertEquals(0, loaded.index.count)
        assertEquals(0, loaded.dups.groups)
        assertTrue(loaded.memes.isEmpty)
    }

    @Test fun snappedFilesStayGone() {
        // The copy passed to save counts, not the index's own set.
        val loaded = saveAndLoad(scan(index("a", "b")), bits(1))
        assertFalse(loaded.index.alive(1))
        assertTrue(loaded.index.alive(0))
    }

    @Test fun aDamagedFileIsDropped() {
        ScanStore.save(tmp.root, scan(index("a", "b")), BitSet())
        val good = file.readBytes()
        file.writeBytes(good.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() })
        assertNull(ScanStore.load(tmp.root))
        file.writeBytes(good.copyOf(good.size / 2))
        assertNull(ScanStore.load(tmp.root))
    }

    @Test fun anotherFormatIsDropped() {
        assertTrue(writeChecked(tmp.root, ScanStore.FILE, ScanStore.FORMAT + 1) { it.writeInt(0) })
        assertNull(ScanStore.load(tmp.root))
    }

    @Test fun aFailedSaveKeepsThePreviousScan() {
        val idx = index("a", "b")
        saveAndLoad(scan(idx))

        assertFalse(writeChecked(tmp.root, ScanStore.FILE, ScanStore.FORMAT) { it.writeInt(7); throw IOException("disk full") })
        // Nor is an index whose scan never finished.
        val unsealed = FileIndex().apply { add(addDir("/s", 0), "half", 1, 1, 0) }
        assertFalse(ScanStore.save(tmp.root, scan(unsealed), BitSet()))

        assertSameFiles(idx, ScanStore.load(tmp.root)!!.index)
        assertEquals(listOf(ScanStore.FILE), tmp.root.list()!!.toList())
    }

    @Test fun missingFollowsTheDisk() {
        val idx = FileIndex()
        val d = idx.addDir(tmp.root.absolutePath, 0)
        for (n in listOf("a", "b")) { File(tmp.root, n).writeText(n); idx.add(d, n, 1, 0, 0) }
        idx.seal()
        assertTrue(idx.missing().isEmpty)

        File(tmp.root, "b").delete()
        assertEquals(bits(1), idx.missing())
        idx.setGone(idx.missing())
        assertFalse(idx.alive(1))

        File(tmp.root, "b").writeText("b")
        assertTrue(idx.missing().isEmpty)
        idx.setGone(idx.missing())
        assertTrue(idx.alive(1))
    }
}
