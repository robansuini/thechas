package app.chas.cleaner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path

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

    /** Moves like Android 11+ does: a new path with characters FAT forbids is refused. */
    private fun androidMove(src: Path, dst: Path) {
        if (dst.toString().any { it in "\"*:<>?\\|" || it.code < 0x20 || it.code == 0x7F }) throw AccessDeniedException(dst.toString())
        Files.move(src, dst)
    }

    @Test fun namesAndroidForbidsComeBackWithLegalOnes() {
        val f = file("Recordings/12:30/what?.m4a", "voice")
        val id = snap(f)
        val back = Dust.restore(listOf(vol()), batch(id), ::androidMove) { }
        assertEquals(listOf(f.path to File(tmp.root, "Recordings/12_30/what_.m4a").path), back)
        assertEquals("voice", File(back[0].second).readText())
    }

    @Test fun forbiddenNamesNeverOverwriteEither() {
        val f = file("Recordings/a?.m4a", "snapped")
        val id = snap(f)
        val other = file("Recordings/a_.m4a", "other")
        val back = Dust.restore(listOf(vol()), batch(id), ::androidMove) { }
        assertEquals("other", other.readText())
        assertEquals("restored_a_.m4a", File(back.single().second).name)
    }

    @Test fun filesThatCannotComeBackStayRestorable() {
        val a = file("A/a.txt", "a")
        val b = file("B/b.txt", "b")
        val id = snap(a, b)
        val dir = File(tmp.root, "B").apply { delete(); writeText("a file where the folder was") }
        assertEquals(1, Dust.restore(listOf(vol()), batch(id)) { }.size)
        assertEquals(1, batch(id).count)
        dir.delete()
        assertEquals(1, Dust.restore(listOf(vol()), batch(id)) { }.size)
        assertEquals("b", b.readText())
    }

    @Test fun nothingMovesAfterAManifestWriteFails() {
        val files = List(5) { file("DCIM/$it.jpg", "$it") }
        val id = Dust.newBatchId(listOf(vol()))
        var room = 200   // bytes that fit before the "disk" is full for a moment
        var failed = false
        val moved = Dust.Writer(listOf(vol()), id, "x", open = { f ->
            object : FileOutputStream(f, true) {
                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (failed || len <= room) { room -= len; super.write(b, off, len); return }
                    failed = true
                    super.write(b, off, room)   // half a line gets through
                    throw IOException("No space left on device")
                }
            }.writer()
        }).use { w -> files.filter { w.move(it, 1) } }
        assertTrue(failed)
        assertTrue(moved.size < files.size)
        // Whatever did move can come back under its own name.
        val back = if (moved.isEmpty()) emptyList() else Dust.restore(listOf(vol()), batch(id)) { }
        assertEquals(moved.map { it.path }, back.map { it.second })
        for ((k, f) in files.withIndex()) assertEquals("$k", f.readText())
    }

    private val day = 86_400_000L

    /** A snap made at [wall], [up] ms after boot number [boot]. */
    private fun oldSnap(wall: Long, up: Long, boot: Int): Long {
        val f = file("DCIM/$wall.jpg", "x")
        Dust.Writer(listOf(vol()), wall, "old", Now(wall, up, boot)).use { w -> assertTrue(w.move(f, 1)) }
        return wall
    }

    @Test fun oldDustIsSwept() {
        oldSnap(10 * day, 5 * day, 3)
        assertEquals(0 to 0L, Dust.sweepOld(listOf(vol()), Now(17 * day - 1, 12 * day - 1, 3)))
        assertEquals(1 to 1L, Dust.sweepOld(listOf(vol()), Now(17 * day + 1, 12 * day + 1, 3)))
        assertTrue(Dust.batches(listOf(vol())).isEmpty())
        // After a reboot only the date is left to go by.
        oldSnap(20 * day, 5 * day, 3)
        assertEquals(1, Dust.sweepOld(listOf(vol()), Now(28 * day, day, 4)).first)
    }

    @Test fun movingTheClockForwardDoesNotSweep() {
        val id = oldSnap(10 * day, 5 * day, 3)
        assertEquals(0, Dust.sweepOld(listOf(vol()), Now(40 * day, 5 * day + 60_000, 3)).first)
        assertEquals(1, batch(id).count)
    }

    @Test fun anInterruptedAutomaticSweepIsFinishedNextTime() {
        val dir = File(tmp.root, "${Dust.DIR}/5${Dust.SWEEPING}").apply { mkdirs() }
        File(dir, "0").writeText("x")
        assertTrue(Dust.batches(listOf(vol())).isEmpty())   // never offered for undo
        Dust.sweepOld(listOf(vol()), Now(6, 6, 1))
        assertFalse(dir.exists())
    }

    /** Undo and the automatic sweep at the same time: a batch comes back whole or not at all. */
    @Test fun undoDuringTheAutomaticSweepIsAllOrNothing() {
        val n = 400
        for (round in 0 until 20) {
            val wall = (round + 1) * day
            val files = List(n) { file("Download/$round/$it", "x") }
            Dust.Writer(listOf(vol()), wall, "old").use { w -> for (f in files) assertTrue(w.move(f, 1)) }
            val b = batch(wall)
            val sweep = Thread { Dust.sweepOld(listOf(vol()), Now(100 * day, day, 9)) }.apply { start() }
            Thread.sleep(0, 200_000 * (round % 5))
            val back = Dust.restore(listOf(vol()), b) { }
            sweep.join()
            assertTrue("round $round: ${back.size} of $n came back", back.isEmpty() || back.size == n)
        }
    }

    /** A snap of a duplicate, made on day 1 while [kept] stays. */
    private fun dupSnap(kept: File): Long {
        val copy = file("Download/copy.jpg", "same")
        Dust.Writer(listOf(vol()), day, "Duplicates", Now(day, day, 3)).use { w -> assertTrue(w.move(copy, 4, kept.path)) }
        return day
    }
    private fun sweepOnDay(n: Int) = Dust.sweepOld(listOf(vol()), Now(n * day, n * day, 3)).first

    @Test fun theLastGoodCopyIsNeverSweptAutomatically() {
        val kept = file("DCIM/a\tb.jpg", "same")
        val id = dupSnap(kept)
        kept.writeText("diff")   // same size, other content
        assertEquals(0, sweepOnDay(9))
        kept.delete()
        assertEquals(0, sweepOnDay(9))
        // It can still come back, and the user can still sweep it.
        assertEquals(1, Dust.restore(listOf(vol()), batch(id)) { }.size)
        assertEquals("same", File(tmp.root, "Download/copy.jpg").readText())
    }

    @Test fun duplicatesWhoseKeptCopyIsStillThereAreSwept() {
        dupSnap(file("DCIM/a\tb.jpg", "same"))
        assertEquals(1, sweepOnDay(9))
    }

    private fun sweepManual(wall: Long, up: Long, boot: Int) =
        Dust.sweepOld(listOf(vol()), Now(wall, up, boot, autoTime = false)).first

    @Test fun aClockSetByHandSweepsLateButNeverEarly() {
        val id = oldSnap(10 * day, 5 * day, 3)
        // Rebooted, and the clock says a month has gone by: only the time since this boot is sure.
        assertEquals(0, sweepManual(40 * day, day, 4))
        assertEquals(0, sweepManual(40 * day, 4 * day, 4))
        // Another boot: 4 sure days so far, plus these.
        assertEquals(0, sweepManual(50 * day, 2 * day, 5))
        assertEquals("old", batch(id).label.trim().take(3))
        assertEquals(0, sweepManual(50 * day, 3 * day - 1, 5))
        assertEquals(1, sweepManual(50 * day, 4 * day, 5))
    }

    @Test fun aSnapMadeUnderAClockSetByHandIsNotAgedByDate() {
        val f = file("DCIM/x.jpg", "x")
        Dust.Writer(listOf(vol()), day, "old", Now(day, day, 3, autoTime = false)).use { w -> assertTrue(w.move(f, 1)) }
        assertEquals(0, Dust.sweepOld(listOf(vol()), Now(400 * day, day, 4)).first)
    }

    @Test fun withoutABootNumberAClockSetByHandNeverSweeps() {
        val f = file("DCIM/x.jpg", "x")
        Dust.Writer(listOf(vol()), day, "old", Now(day, day, 0, autoTime = false)).use { w -> assertTrue(w.move(f, 1)) }
        assertEquals(0, sweepManual(400 * day, 400 * day, 0))
    }

    @Test fun aPartialUndoKeepsTheLabel() {
        val a = file("A/a.txt", "a")
        val b = file("B/b.txt", "b")
        val id = snap(a, b)
        File(tmp.root, "B").apply { delete(); writeText("a file where the folder was") }
        assertEquals(1, Dust.restore(listOf(vol()), batch(id)) { }.size)
        assertEquals("test label", batch(id).label)
        assertEquals(1, batch(id).count)
    }

    @Test fun snapsOfThePreviousFolderJoinTheNewOne() {
        val now = snap(file("DCIM/now.jpg", "now"))
        // The same snap number in both folders, and one more only in the old one.
        for (id in listOf(now, 77L)) {
            val d = File(tmp.root, ".TheSnapDust/$id").apply { mkdirs() }
            File(d, "0").writeText("old $id")
            File(d, "manifest.tsv").writeText("0\t${vol()}/Old/$id.jpg\n")
        }
        File(tmp.root, ".TheSnapDust/.nomedia").createNewFile()
        Dust.migrate(listOf(vol()))
        val all = Dust.batches(listOf(vol()))
        assertEquals(setOf(77L, now, now + 1), all.map { it.id }.toSet())
        for (b in all) assertEquals(1, Dust.restore(listOf(vol()), b) { }.size)
        assertEquals("old 77", File(tmp.root, "Old/77.jpg").readText())
        assertEquals("old $now", File(tmp.root, "Old/$now.jpg").readText())
        assertFalse(File(tmp.root, ".TheSnapDust").exists())
    }

    @Test fun aTamperedManifestCannotReachOutsideItsVolume() {
        val outside = File(tmp.root.parentFile, "chas-outside-${System.nanoTime()}")
        val secret = file("secret.txt", "s")
        val d = File(tmp.root, "${Dust.DIR}/5").apply { mkdirs() }
        for (n in 0..2) File(d, "$n").writeText("$n")
        File(d, "manifest.tsv").writeText("#chas-manifest 2\n0\t${outside.path}\n1\t${vol()}/../${outside.name}\n" +
            "../../secret.txt\t${vol()}/stolen.txt\n2\t${vol()}/ok.txt\n")
        val back = Dust.restore(listOf(vol()), SnapBatch(5, "", 3, 3)) { }
        assertEquals(listOf("${vol()}/ok.txt"), back.map { it.second })
        assertFalse(outside.exists())
        assertTrue(secret.exists())
        assertEquals(2, batch(5).count)   // the rest stays in the dust
    }

    @Test fun itemsListsFilesAndRestoreSelectedBringsBackOnlyChosen() {
        val a = file("DCIM/a.jpg", "alpha")
        val b = file("DCIM/b.jpg", "bravo!")
        val id = snap(a, b)
        val snapBatch = batch(id)

        val items = Dust.items(listOf(vol()), snapBatch)
        assertEquals(2, items.size)
        val itemA = items.first { it.name == "a.jpg" }
        val itemB = items.first { it.name == "b.jpg" }
        assertEquals(5L, itemA.size)
        assertEquals(6L, itemB.size)

        // Restore only a.jpg
        val back1 = Dust.restore(listOf(vol()), snapBatch, onlyStored = setOf(itemA.storedPath)) { }
        assertEquals(listOf(a.path), back1.map { it.second })
        assertTrue(a.exists())
        assertFalse(b.exists())
        assertEquals(1, batch(id).count)
        assertEquals(listOf("b.jpg"), Dust.items(listOf(vol()), batch(id)).map { it.name })

        // Restore the last file b.jpg -> batch disappears
        val back2 = Dust.restore(listOf(vol()), batch(id), onlyStored = setOf(itemB.storedPath)) { }
        assertEquals(listOf(b.path), back2.map { it.second })
        assertTrue(b.exists())
        assertTrue(Dust.batches(listOf(vol())).isEmpty())
    }
}
