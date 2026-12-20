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
    private fun index(vararg contents: String): Pair<FileIndex, List<File>> {
        val idx = FileIndex()
        val d = idx.addDir(tmp.root.absolutePath, 0)
        val files = contents.mapIndexed { k, c ->
            File(tmp.root, "f$k.bin").apply { writeText(c) }.also {
                idx.add(d, it.name, it.length(), 1_000_000L + k * 10_000L, F.K_OTHER)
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
}
