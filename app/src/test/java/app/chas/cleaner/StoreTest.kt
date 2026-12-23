package app.chas.cleaner

import android.content.res.Resources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.BitSet

class StoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val someJob = object : Job {
        override fun status(r: Resources) = ""
        override fun cancel() {}
    }

    private fun bits(vararg set: Int) = BitSet().apply { for (i in set) set(i) }

    /** A sealed index of three files: /s/a, /s/b and /s/c. */
    private fun index() = FileIndex().apply {
        val d = addDir("/s", 0)
        for (n in listOf("a", "b", "c")) add(d, n, 1, 1, 0)
        seal()
    }

    private fun saved(idx: FileIndex = index()) =
        SavedScan(idx, DupResult(IntArray(idx.count) { -1 }, BitSet(), IntArray(0), 0, IntArray(1), LongArray(0)), MemeResult(bits(2), bits(0)), 42L)

    @Before fun clearStore() {
        Store.job = null
        Store.index = null
        Store.dups = null
        Store.memes = null
        Store.scannedAt = 0L
        Store.fromDisk = false
    }

    @Test fun aLoadedScanNeverReplacesANewerOne() {
        val newer = index()
        Store.reset(newer, 1)
        assertFalse(Store.restore(saved()))
        assertSame(newer, Store.index)
        assertFalse(Store.fromDisk)

        Store.index = null
        Store.job = someJob
        assertFalse(Store.restore(saved()))
        assertEquals(null, Store.index)
    }

    @Test fun restoreBringsEverythingBack() {
        val s = saved()
        assertTrue(Store.restore(s))
        assertSame(s.index, Store.index)
        assertSame(s.dups, Store.dups)
        assertSame(s.memes, Store.memes)
        assertEquals(42L, Store.scannedAt)
        assertTrue(Store.fromDisk)

        val before = System.currentTimeMillis()
        Store.reset(index(), 1)
        assertFalse(Store.fromDisk)
        assertTrue(Store.scannedAt >= before)
    }

    @Test fun aCheckThatOverlapsASnapIsDiscarded() {
        val idx = index()
        Store.reset(idx, 1)
        val before = idx.gone.clone() as BitSet
        idx.gone.set(1)
        assertFalse(Store.applyMissing(idx, before, bits(0)))
        assertEquals(bits(1), idx.gone)

        // Nor does it count while a job runs, or for a scan that isn't the current one.
        Store.job = someJob
        assertFalse(Store.applyMissing(idx, bits(1), bits(0)))
        Store.job = null
        val other = index()
        assertFalse(Store.applyMissing(other, bits(), bits(0)))
        assertEquals(bits(1), idx.gone)
        assertTrue(other.gone.isEmpty)
    }

    @Test fun aCheckUpdatesTheLists() {
        val idx = index()
        Store.reset(idx, 1)
        idx.gone.set(0)
        val missing = bits(1)
        assertTrue(Store.applyMissing(idx, bits(0), missing))
        assertEquals(bits(1), idx.gone)
        // The index has a set of its own.
        missing.set(2)
        assertEquals(bits(1), idx.gone)
    }

    @Test fun anUndoneSnapReturnsAfterReopening() {
        val s = saved()
        s.index.setGone(bits(0, 1))
        assertTrue(Store.restore(s))
        assertTrue(Store.putBack(setOf("/s/a")))
        assertTrue(s.index.alive(0))
        assertFalse(s.index.alive(1))
        assertFalse(Store.putBack(setOf("/s/unknown")))
        assertFalse(s.index.alive(1))
    }

    /** A loaded scan with two groups: files 0, 1 and 2 (0 is the original), and files 3 and 4. */
    private fun loadedDups(): DupResult {
        val idx = FileIndex().apply {
            val d = addDir("/s", 0)
            for (n in listOf("K", "A", "B", "K2", "A2")) add(d, n, 1, 1, 0)
            seal()
        }
        val dups = DupResult(intArrayOf(0, 0, 0, 1, 1), bits(0, 3), intArrayOf(0, 1, 2, 3, 4), 2, intArrayOf(0, 3, 5), LongArray(5) { NO_CTIME })
        assertTrue(ScanStore.save(tmp.root, SavedScan(idx, dups, MemeResult(BitSet(), BitSet()), 42L), BitSet()))
        assertTrue(Store.restore(ScanStore.load(tmp.root)!!))
        return Store.dups!!
    }

    @Test fun aGroupIsUnselectedWhenItsOriginalVanishes() {
        val dups = loadedDups()
        val idx = Store.index!!
        val selected = bits(1, 2, 4)   // as the list opens
        assertTrue(Store.applyMissing(idx, bits(), bits(0)))
        dups.unselectBroken(idx, intArrayOf(0, 1, 2, 3, 4), selected)
        assertEquals(bits(4), selected)
    }

    @Test fun aGroupIsUnselectedWhenTheCopyTheUserKeptVanishes() {
        val dups = loadedDups()
        val idx = Store.index!!
        val selected = bits(0, 2, 4)   // the user keeps 1 instead of the original
        assertTrue(Store.applyMissing(idx, bits(), bits(1)))
        dups.unselectBroken(idx, intArrayOf(0, 1, 2, 3, 4), selected)
        assertEquals(bits(4), selected)
    }

    @Test fun aFileAlreadyListedIsNotReportedAsUnknown() {
        val s = saved()
        s.index.setGone(bits(0))
        assertTrue(Store.restore(s))
        // A check, or a snap that was never saved, may have left it in the lists.
        assertTrue(Store.putBack(setOf("/s/a", "/s/b")))
        assertTrue(s.index.gone.isEmpty)
        assertFalse(Store.putBack(setOf("/s/b", "/s/unknown")))
    }

    /** Waits for the saves asked for so far. */
    private fun saved(dir: File): SavedScan? {
        Store.saver.submit {}.get()
        return ScanStore.load(dir)
    }

    @Test fun anUnfinishedAnalysisKeepsTheSavedScan() {
        assertTrue(Store.restore(saved()))
        Store.save(tmp.root)
        assertEquals(42L, saved(tmp.root)!!.scannedAt)

        Store.reset(index(), 1)
        Store.save(tmp.root)
        Store.dups = saved().dups   // cancelled while it looked for memes
        Store.save(tmp.root)
        assertEquals(42L, saved(tmp.root)!!.scannedAt)
    }

    @Test fun aSavedScanKeepsWhatWasGoneAtThatMoment() {
        assertTrue(Store.restore(saved()))
        val idx = Store.index!!
        idx.gone.set(1)
        Store.save(tmp.root)
        idx.gone.set(2)
        val loaded = saved(tmp.root)!!
        assertEquals(bits(1), loaded.index.gone)
        assertEquals(bits(2), loaded.memes.sure)
        assertEquals(bits(0), loaded.memes.maybe)
        assertEquals("/s/c", loaded.index.path(2))
    }
}
