package app.chas.cleaner

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.util.BitSet

class DuplicatesTest {
    @get:Rule val tmp = TemporaryFolder()

    @Before fun clearStore() { Store.job = null; Store.index = null }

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

    @Test fun aCopyAlwaysStaysOnDisk() {
        val same = "x".repeat(4096)
        val (idx, files) = index(same, same, same)
        val r = DupFinder(idx).run()!!
        val copies = intArrayOf(1, 2)

        assertEquals(0, r.survivors(idx, copies)(1))
        files[0].delete()   // the original vanished after the scan
        assertEquals(DupResult.MUST_STAY, r.survivors(idx, copies)(1))
        // Every copy chosen on purpose: respected.
        assertEquals(DupResult.ALL_CHOSEN, r.survivors(idx, intArrayOf(0, 1, 2))(1))
        // If one member was already snapped earlier and the user chooses every remaining copy: respected.
        idx.gone.set(0)
        assertEquals(DupResult.ALL_CHOSEN, r.survivors(idx, intArrayOf(1, 2))(1))
    }

    @Test fun copyIsNotSnappedIfTheOriginalChangedSinceTheScan() {
        val same = "x".repeat(4096)
        val (idx, files) = index(same, same)
        val r = DupFinder(idx).run()!!
        files[0].writeText("y".repeat(4096))   // same size, other content: the copy is now the only good one
        assertEquals(DupResult.MUST_STAY, r.survivors(idx, intArrayOf(1))(1))
    }

    @Test fun copyIsNotSnappedIfItWasEditedSinceTheScan() {
        val same = "x".repeat(4096)
        val (idx, files) = index(same, same, same)
        val r = DupFinder(idx).run()!!
        files[1].writeText("edited")
        val check = r.survivors(idx, intArrayOf(1, 2))
        assertEquals(DupResult.MUST_STAY, check(1))
        assertEquals(0, check(2))   // the untouched copy may still go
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

    @Test fun theOldestWinsBetweenSentAndReceived() {
        val same = "x".repeat(4096)
        val received = F.WA or F.WA_IMAGES
        val (idx, _) = index(same, same, flags = intArrayOf(received or F.WA_SENT, received))
        assertEquals(0, DupFinder(idx).run()!!.keeper(0))
    }

    @Test fun aCancelledSearchHasNoResult() {
        // Large (sparse) files, so that it is cancelled while it reads the last group.
        val idx = FileIndex()
        val d = idx.addDir(tmp.root.absolutePath, 0)
        for (n in listOf("a", "b")) {
            val f = File(tmp.root, n)
            RandomAccessFile(f, "rw").use { it.setLength(1L shl 30) }
            idx.add(d, n, f.length(), f.lastModified(), 0)
        }
        idx.seal()
        val finder = DupFinder(idx)
        Thread { Thread.sleep(100); finder.cancel() }.start()
        assertNull(finder.run())
    }

    @Test fun snappingDuplicatesNotesTheCopyThatStays() {
        val same = "x".repeat(4096)
        val (idx, files) = index(same, same)
        val r = DupFinder(idx).run()!!
        val vol = tmp.root.absolutePath
        val job = Snapper(idx, intArrayOf(1), listOf(vol), "Duplicates", null, r.survivors(idx, intArrayOf(1))).apply { run() }
        assertEquals(1, job.ok)
        val manifest = File(tmp.root, "${Dust.DIR}/${job.batchId}/manifest.tsv").readLines()
        assertEquals("0\t${files[1].path}\t${files[0].path}", manifest[1])
    }

    /** Other content of the same size, with the old date put back, as sync and restore tools do. */
    private fun rewrite(f: File) {
        val mtime = f.lastModified()
        f.writeText("z".repeat(f.length().toInt()))
        assertTrue(f.setLastModified(mtime))
    }

    private fun snap(idx: FileIndex, r: DupResult, vararg ids: Int) =
        Snapper(idx, ids, listOf(tmp.root.absolutePath), "Duplicates", null, r.survivors(idx, ids)).apply { run() }

    @Test fun aCopyRewrittenWithItsOldDateIsNotSnapped() {
        val same = "x".repeat(4096)
        val (idx, files) = index(same, same, same)
        val r = DupFinder(idx).run()!!
        rewrite(files[1])
        assertEquals(listOf(2), snap(idx, r, 1, 2).moved)
        assertTrue(files[1].exists())
    }

    @Test fun aCopyIsNotSnappedIfItsOriginalWasRewrittenWithItsOldDate() {
        val same = "x".repeat(100 * 1024)   // large enough for the full hash
        val (idx, files) = index(same, same)
        val r = DupFinder(idx).run()!!
        rewrite(files[0])
        val job = snap(idx, r, 1)
        assertEquals(0, job.ok); assertEquals(1, job.changed); assertEquals(0, job.failed)
        assertTrue(files[1].exists())
    }

    @Test fun withoutAChangeTimeSizeAndDateAreTheCheck() {
        val same = "x".repeat(4096)
        val (idx, files) = index(same, same, same)
        // As on a card: outside the folder whose change times can be trusted.
        val r = DupFinder(idx, Prints(within = "/elsewhere")).run()!!
        assertTrue(r.ctimes.all { it == NO_CTIME })
        rewrite(files[1])
        files[2].writeText("edited")
        assertEquals(listOf(1), snap(idx, r, 1, 2).moved)
    }

    /** Makes [r] the current scan, made at [scannedAt], going through the disk. */
    private fun reopen(idx: FileIndex, r: DupResult, scannedAt: Long = 1L) {
        assertTrue(ScanStore.save(tmp.root, SavedScan(idx, r, MemeResult(BitSet(), BitSet()), scannedAt), idx.gone))
        Store.index = null
        assertTrue(Store.restore(ScanStore.load(tmp.root)!!))
    }

    private fun undo(job: Snapper) {
        val rev = Reverser(listOf(tmp.root.absolutePath), SnapBatch(job.batchId, "", job.ok, job.bytes))
        val back = rev.run().map { it.second }.toSet()
        assertEquals(job.ok, back.size)
        assertTrue(Store.putBack(back, rev.ctimes, job.batchId))
    }

    @Test fun anUndoneDuplicateCanBeSnappedAgain() {
        val same = "x".repeat(4096)
        val (idx, files) = index(same, same, same)
        reopen(idx, DupFinder(idx).run()!!)
        repeat(3) {
            val job = snap(Store.index!!, Store.dups!!, 1, 2)
            assertEquals(listOf(1, 2), job.moved)
            for (i in job.moved) Store.index!!.gone.set(i)
            // Closing the app between the snap and the undo, or after it, makes no difference.
            if (it == 1) reopen(Store.index!!, Store.dups!!)
            undo(job)
            if (it == 0) reopen(Store.index!!, Store.dups!!)
        }
        // A change after the undo still counts.
        rewrite(files[1])
        assertEquals(listOf(2), snap(Store.index!!, Store.dups!!, 1, 2).moved)
    }

    @Test fun undoingASnapOlderThanTheScanVouchesForNothing() {
        val same = "x".repeat(4096)
        val (idx, _) = index(same, same)
        reopen(idx, DupFinder(idx).run()!!, scannedAt = Long.MAX_VALUE)
        val before = Store.dups!!.ctimes.clone()
        val job = snap(Store.index!!, Store.dups!!, 1)
        Store.index!!.gone.set(1)
        undo(job)
        // Stored ctimes must not be updated from an older snap.
        assertArrayEquals(before, Store.dups!!.ctimes)
    }

    @Test fun undoingASnapWithNoKeptCopyVouchesForNothing() {
        val same = "x".repeat(4096)
        val (idx, _) = index(same, same)
        reopen(idx, DupFinder(idx).run()!!)
        val before = Store.dups!!.ctimes.clone()
        // From another list: nothing was compared before it moved.
        val job = Snapper(Store.index!!, intArrayOf(1), listOf(tmp.root.absolutePath), "Downloads", null).apply { run() }
        Store.index!!.gone.set(1)
        undo(job)
        // Stored ctimes must not be blindly updated when no kept copy was checked.
        assertArrayEquals(before, Store.dups!!.ctimes)
    }

    @Test fun restoredIdenticalCopiesCanBeSnappedWithoutRescanning() {
        val same = "x".repeat(4096)
        val (idx, files) = index(same, same)
        reopen(idx, DupFinder(idx).run()!!)
        // Simulate snapping both copies (e.kept == null) and restoring them (ctime changes).
        val both = snap(Store.index!!, Store.dups!!, 0, 1)
        assertEquals(2, both.ok)
        for (i in both.moved) Store.index!!.gone.set(i)
        undo(both)
        // Now snapping just one copy succeeds because bytes are verified directly.
        val one = snap(Store.index!!, Store.dups!!, 1)
        assertEquals(1, one.ok)
        assertEquals(0, one.changed)
        assertTrue(files[0].exists())
        assertTrue(!files[1].exists())
    }

    @Test fun findsLargeIdenticalWhatsAppMediaDuplicates() {
        val bytes = ByteArray(3_200_000) { (it * 31 + 7).toByte() }
        val waDir = File(tmp.root, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images").apply { mkdirs() }
        val sentDir = File(waDir, "Sent").apply { mkdirs() }
        val f1 = File(waDir, "IMG-1.jpg").apply { writeBytes(bytes) }
        val f2 = File(sentDir, "IMG-2.jpg").apply { writeBytes(bytes) }

        val idx = FileIndex()
        val fAndroid = Classifier.dirFlags("${tmp.root}/Android", isAndroidRoot = true, parent = 0)
        val fWa = Classifier.dirFlags("${tmp.root}/Android/media/com.whatsapp/WhatsApp", isAndroidRoot = false, parent = fAndroid)
        val fImg = Classifier.dirFlags(waDir.path, isAndroidRoot = false, parent = fWa)
        val fSent = Classifier.dirFlags(sentDir.path, isAndroidRoot = false, parent = fImg)
        val d1 = idx.addDir(waDir.path, fImg)
        val d2 = idx.addDir(sentDir.path, fSent)
        idx.add(d1, f1.name, f1.length(), f1.lastModified(), fImg or Classifier.fileFlags(f1.name))
        idx.add(d2, f2.name, f2.length(), f2.lastModified(), fSent or Classifier.fileFlags(f2.name))
        idx.seal()

        assertTrue(DupFinder.eligible(idx, 0))
        assertTrue(DupFinder.eligible(idx, 1))
        val prints = Prints(tmp.root, tmp.root.absolutePath)
        val r = DupFinder(idx, prints).run()!!
        assertEquals(1, r.groups)
        assertTrue(prints.save())
        // Re-run with saved fingerprints.
        val prints2 = Prints(tmp.root, tmp.root.absolutePath).apply { load() }
        assertEquals(1, DupFinder(idx, prints2).run()!!.groups)
    }

    @Test fun newChangeTimesNeverLoosenTheCheck() {
        val r = DupResult(IntArray(3), BitSet(), intArrayOf(2, 0, 1), 1, intArrayOf(0, 3), longArrayOf(5, NO_CTIME, 7))
        val now = r.withCtimes(mapOf(2 to 6L, 0 to 9L, 1 to NO_CTIME))
        assertArrayEquals(longArrayOf(6, NO_CTIME, 7), now.ctimes)
        assertArrayEquals(longArrayOf(5, NO_CTIME, 7), r.ctimes)
    }
}
