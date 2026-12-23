package app.chas.cleaner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.BitSet

class SimilarTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    @Test fun dHashMatchesIdenticalAndSlightBrightnessShift() {
        val w = 36
        val h = 32
        val base = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            val v = ((x * 5 + y * 3 + (x xor y) * 2) % 200)
            rgb(v, v, v)
        }
        val shifted = IntArray(w * h) { i ->
            val c = base[i]
            val v = ((c and 255) + 12).coerceAtMost(255)
            rgb(v, v, v)
        }
        val h1 = SimilarHash.computeDHash(SimilarHash.downsampleGray9x8(base, w, h))
        val h2 = SimilarHash.computeDHash(SimilarHash.downsampleGray9x8(shifted, w, h))
        assertTrue("expected near-zero distance, got ${SimilarHash.distance(h1, h2)}", SimilarHash.distance(h1, h2) <= 2)
        assertFalse(SimilarHash.isFlat(SimilarHash.downsampleGray9x8(base, w, h)))
    }

    @Test fun flatSolidImageIsSkipped() {
        val gray = IntArray(9 * 8) { 240 }
        assertTrue(SimilarHash.isFlat(gray))
        gray[0] = 248
        assertTrue(SimilarHash.isFlat(gray))
        gray[1] = 100
        assertFalse(SimilarHash.isFlat(gray))
    }

    @Test fun groupCandidatesGroupsWithinDistanceAndAspectRatio() {
        val base = 0b10101010_11001100_11110000_01010101_00110011_10011001_01100110_11100011UL.toLong()
        val close = base xor 0b1011L               // distance 3
        val tooFar = base xor 0b1111111L           // distance 7
        val diffRatio = base xor 1L                // distance 1, but wrong aspect ratio

        val ids = intArrayOf(10, 20, 30, 40)
        val hashes = longArrayOf(base, close, tooFar, diffRatio)
        val ratios = doubleArrayOf(1.33, 1.35, 1.33, 1.78)

        val groups = SimilarHash.groupCandidates(ids, hashes, ratios)
        assertEquals(1, groups.size)
        assertEquals(listOf(10, 20), groups[0].toList())
    }

    @Test fun scanStorePersistsAndMigratesSimilarResult() {
        val idx = FileIndex()
        val d = idx.addDir(tmp.root.path, 0)
        idx.add(d, "a.jpg", 1000L, 1000L, F.K_IMAGE)
        idx.add(d, "b.jpg", 1000L, 2000L, F.K_IMAGE)
        idx.seal()
        val dups = DupResult(IntArray(2) { -1 }, BitSet(), IntArray(0), 0, IntArray(1), LongArray(0))
        val sim = SimilarResult(intArrayOf(0, 0), BitSet().apply { set(0) }, intArrayOf(0, 1), 1, intArrayOf(0, 2))
        val scan = SavedScan(idx, dups, MemeResult(BitSet(), BitSet()), 123L, sim)

        assertTrue(ScanStore.save(tmp.root, scan, BitSet()))
        val loaded = ScanStore.load(tmp.root)
        assertNotNull(loaded?.similar)
        assertEquals(1, loaded!!.similar!!.groups)
        assertEquals(0, loaded.similar!!.keeper(0))
        assertEquals(listOf(0, 1), loaded.similar!!.order.toList())
    }

    @Test fun printsCachesDHashAndMigratesV2ToV3() {
        val f = tmp.newFile("p.jpg").apply { writeText("hello") }
        val prints = Prints(tmp.root, tmp.root.absolutePath)
        val k = prints.key(f.path, f.length(), f.lastModified())!!
        prints.shape(k) { Shape(1000, 1000, false, graphic = true) }
        prints.dhash(k) { 0x123456789ABCDEF0L }
        assertTrue(prints.save())

        val reloaded = Prints(tmp.root, tmp.root.absolutePath).apply { load() }
        assertEquals(0x123456789ABCDEF0L, reloaded.dhash(k) { throw AssertionError("should hit cache") })

        // Verify v2 file migrates cleanly (keeps shape & look, dhash starts empty)
        assertTrue(writeChecked(tmp.root, Prints.FILE, 2) { out ->
            out.writeInt(1)
            out.writeLong(k.a); out.writeLong(k.b)
            out.writeByte(4 or 8)
            out.writeInt(800); out.writeInt(600); out.writeBoolean(false); out.writeBoolean(true)
            out.writeInt(5)
        })
        val fromV2 = Prints(tmp.root, tmp.root.absolutePath).apply { load() }
        assertEquals(800, fromV2.shape(k) { throw AssertionError("shape lost") }!!.w)
        assertEquals(5, fromV2.look(k) { throw AssertionError("look lost") })
        assertEquals(42L, fromV2.dhash(k) { 42L })
    }
}
