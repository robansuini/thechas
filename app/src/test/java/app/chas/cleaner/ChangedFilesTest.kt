package app.chas.cleaner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Files may change between the scan and the moment they are acted on. */
class ChangedFilesTest {
    @get:Rule val tmp = TemporaryFolder()

    /** An index of two real files; returns it with the files. */
    private fun index(flags: Int = 0): Pair<FileIndex, List<File>> {
        val idx = FileIndex()
        val d = idx.addDir(tmp.root.absolutePath, 0)
        val files = List(2) { k ->
            val mtime = 1_000_000L + k * 10_000L
            File(tmp.root, "f$k.bin").apply { writeText("file $k"); assertTrue(setLastModified(mtime)) }.also {
                idx.add(d, it.name, it.length(), mtime, flags)
            }
        }
        idx.seal()
        return idx to files
    }

    private fun snapper(idx: FileIndex, survivor: ((Int) -> Int)? = null) =
        Snapper(idx, intArrayOf(0, 1), listOf(tmp.root.absolutePath), "test", null, survivor)

    private fun emptier(idx: FileIndex) = SysTrashEmptier(idx, Long.MAX_VALUE)

    @Test fun aFileEditedSinceTheScanIsNotSnapped() {
        val (idx, files) = index()
        files[0].writeText("edited")
        val asked = ArrayList<Int>()
        val job = snapper(idx) { asked.add(it); DupResult.ALL_CHOSEN }.apply { run() }
        assertEquals(1, job.ok); assertEquals(1, job.changed); assertEquals(0, job.failed)
        assertTrue(files[0].exists()); assertFalse(files[1].exists())
        assertEquals(listOf(1), asked)
    }

    @Test fun aMissingFileCountsAsNotMovedNotAsChanged() {
        val (idx, files) = index()
        files[0].delete()
        val job = snapper(idx).apply { run() }
        assertEquals(0, job.changed); assertEquals(1, job.failed)
    }

    @Test fun trashReplacedSinceTheScanIsNotDeleted() {
        val (idx, files) = index(F.SYS_TRASH)
        files[0].writeText("another file")
        val job = emptier(idx).apply { run() }
        assertTrue(files[0].exists()); assertFalse(files[1].exists())
        assertEquals(1, job.changed); assertEquals(listOf(1), job.removed)
    }

    @Test fun trashAlreadyGoneLeavesTheList() {
        val (idx, files) = index(F.SYS_TRASH)
        files[0].delete()
        val job = emptier(idx).apply { run() }
        assertEquals(listOf(0, 1), job.removed); assertEquals(1, job.count); assertEquals(0, job.changed)
    }
}
