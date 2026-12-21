package app.chas.cleaner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DuplicatesTest {
    @get:Rule val tmp = TemporaryFolder()

    /** An index of real files in one folder; returns it with the files. */
    private fun index(vararg contents: String, flags: IntArray = IntArray(contents.size)): Pair<FileIndex, List<File>> {
        val idx = FileIndex()
        val d = idx.addDir(tmp.root.absolutePath, 0)
        val files = contents.mapIndexed { k, c ->
            val mtime = 1_000_000L + k * 10_000L
            File(tmp.root, "f$k.bin").apply { writeText(c); assertTrue(setLastModified(mtime)) }.also {
                idx.add(d, it.name, it.length(), mtime, flags[k])
            }
        }
        idx.seal()
        return idx to files
    }

    @Test fun findsDuplicatesAndKeepsOne() {
        val same = "x".repeat(4096)
        val (idx, _) = index(same, same, same, "y".repeat(4096))
        val r = DupFinder(idx).run()!!
        assertEquals(1, r.groups)
        assertEquals(3, r.starts[1] - r.starts[0])
        assertEquals(0, r.keeper(0))   // oldest wins on equal score
    }

    @Test fun fileChangedSinceScanIsNotADuplicate() {
        val same = "x".repeat(4096)
        val (idx, files) = index(same, same)
        files[1].appendText("grown")
        assertEquals(0, DupFinder(idx).run()!!.groups)
    }

    @Test fun survivorCheckKeepsACopyOnDisk() {
        val same = "x".repeat(4096)
        val (idx, files) = index(same, same, same)
        val r = DupFinder(idx).run()!!
        val copies = intArrayOf(1, 2)

        assertTrue(r.survivorCheck(idx, copies)(1))
        files[0].delete()   // the original vanished after the scan
        assertFalse(r.survivorCheck(idx, copies)(1))
        // Every copy chosen on purpose: respected.
        assertTrue(r.survivorCheck(idx, intArrayOf(0, 1, 2))(1))
        // If one member was already snapped earlier and the user chooses every remaining copy: respected.
        idx.gone.set(0)
        assertTrue(r.survivorCheck(idx, intArrayOf(1, 2))(1))
    }

    @Test fun copyIsNotSnappedIfTheOriginalChangedSinceTheScan() {
        val same = "x".repeat(4096)
        val (idx, files) = index(same, same)
        val r = DupFinder(idx).run()!!
        files[0].writeText("y".repeat(4096))   // same size, other content: the copy is now the only good one
        assertFalse(r.survivorCheck(idx, intArrayOf(1))(1))
    }

    @Test fun copyIsNotSnappedIfItWasEditedSinceTheScan() {
        val same = "x".repeat(4096)
        val (idx, files) = index(same, same, same)
        val r = DupFinder(idx).run()!!
        files[1].writeText("edited")
        val check = r.survivorCheck(idx, intArrayOf(1, 2))
        assertFalse(check(1))
        assertTrue(check(2))   // the untouched copy may still go
    }

    @Test fun copiesInFoldersThatAppsPurgeAreNeverTheKeptOne() {
        val same = "x".repeat(4096)
        val status = F.WA or F.WA_STATUS
        val received = F.WA or F.WA_IMAGES
        val sent = received or F.WA_SENT
        val telegramApp = F.APPDIR or F.TELEGRAM
        // The temporary copy is always the oldest one here.
        for ((temporary, lasting) in listOf(status to received, status to sent, telegramApp to F.DOWNLOAD, telegramApp to 0)) {
            val (idx, _) = index(same, same, flags = intArrayOf(temporary, lasting))
            assertEquals(1, DupFinder(idx).run()!!.keeper(0))
        }
    }
}
