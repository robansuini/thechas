package app.chas.cleaner

import android.content.res.Resources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.BitSet

class StoreTest {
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
        SavedScan(idx, DupResult(IntArray(idx.count) { -1 }, BitSet(), IntArray(0), 0, IntArray(1)), bits(2), 42L)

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
}
