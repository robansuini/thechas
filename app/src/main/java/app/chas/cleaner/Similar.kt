package app.chas.cleaner

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.text.NumberFormat
import java.util.BitSet
import kotlin.math.abs

/**
 * Visually similar / near-duplicate photo groups found with a 64-bit perceptual difference hash
 * (dHash). Catches identical photos whose header/EXIF bytes differ (e.g. WhatsApp migration),
 * recompressed copies, and resized duplicates that exact SHA-256 hashing cannot match.
 */
class SimilarResult(
    val groupOf: IntArray,   // group index for each file, -1 if not in any similar group
    val keep: BitSet,        // suggested copy to keep in each group
    val order: IntArray,     // members of all groups, grouped, with keeper first
    val groups: Int,
    val starts: IntArray,    // group g is order[starts[g] until starts[g + 1]]
) {
    fun keeper(g: Int) = order[starts[g]]
}

/** Pure, unit-testable 64-bit dHash and multi-index banding logic. */
object SimilarHash {
    const val MAX_DISTANCE = 4
    private const val RATIO_TOL = 0.08
    private const val MIN_CONTRAST = 12

    /** Box-averages an ARGB preview buffer into a `9 x 8` grayscale grid (72 values, 0..255). */
    fun downsampleGray9x8(px: IntArray, w: Int, h: Int): IntArray {
        val out = IntArray(9 * 8)
        if (w <= 0 || h <= 0) return out
        for (gy in 0 until 8) {
            val y0 = gy * h / 8
            val y1 = maxOf(y0 + 1, (gy + 1) * h / 8).coerceAtMost(h)
            for (gx in 0 until 9) {
                val x0 = gx * w / 9
                val x1 = maxOf(x0 + 1, (gx + 1) * w / 9).coerceAtMost(w)
                var sum = 0L
                var count = 0
                for (y in y0 until y1) {
                    val base = y * w
                    for (x in x0 until x1) {
                        val c = px[base + x]
                        val r = (c shr 16) and 255
                        val g = (c shr 8) and 255
                        val b = c and 255
                        sum += (r * 77 + g * 150 + b * 29) shr 8
                        count++
                    }
                }
                out[gy * 9 + gx] = if (count > 0) (sum / count).toInt() else 0
            }
        }
        return out
    }

    /** True if a `9 x 8` grayscale grid is nearly flat (all-black/white/solid images collide easily). */
    fun isFlat(gray9x8: IntArray): Boolean {
        var lo = 255
        var hi = 0
        for (v in gray9x8) {
            if (v < lo) lo = v
            if (v > hi) hi = v
        }
        return (hi - lo) < MIN_CONTRAST
    }

    /** Computes a 64-bit horizontal gradient hash (dHash) from 72 (`9 x 8`) grayscale values. */
    fun computeDHash(gray9x8: IntArray): Long {
        var hash = 0L
        var bit = 0
        for (y in 0 until 8) {
            val row = y * 9
            for (x in 0 until 8) {
                if (gray9x8[row + x] > gray9x8[row + x + 1]) {
                    hash = hash or (1L shl bit)
                }
                bit++
            }
        }
        return hash
    }

    /** Hamming distance (number of differing bits) between two 64-bit hashes. */
    fun distance(a: Long, b: Long): Int = (a xor b).countOneBits()

    /**
     * Extracts 5 non-overlapping bands covering all 64 bits (13, 13, 13, 13, 12 bits).
     * By the pigeonhole principle, any two hashes with Hamming distance <= 4 share at least one
     * identical band — giving 100% recall without O(N^2) comparisons.
     */
    private fun band(hash: Long, b: Int): Int = when (b) {
        0 -> (hash and 0x1FFF).toInt()
        1 -> ((hash ushr 13) and 0x1FFF).toInt()
        2 -> ((hash ushr 26) and 0x1FFF).toInt()
        3 -> ((hash ushr 39) and 0x1FFF).toInt()
        else -> ((hash ushr 52) and 0xFFF).toInt()
    }

    /**
     * Groups candidate indices (ordered with highest-priority keeper first!) whose hashes are
     * within [maxDist] bits of the group's anchor AND whose aspect ratios match within [RATIO_TOL].
     */
    fun groupCandidates(
        ids: IntArray,
        hashes: LongArray,
        ratios: DoubleArray,
        maxDist: Int = MAX_DISTANCE,
    ): List<IntArray> {
        val n = ids.size
        if (n < 2) return emptyList()

        // 5 inverted index tables: band value -> list of positions in ids/hashes/ratios
        val tables = Array(5) { HashMap<Int, MutableList<Int>>() }
        for (p in 0 until n) {
            val h = hashes[p]
            for (b in 0 until 5) {
                tables[b].getOrPut(band(h, b)) { ArrayList(2) }.add(p)
            }
        }

        val assigned = BooleanArray(n)
        val out = ArrayList<IntArray>()
        val seen = HashSet<Int>()

        for (p in 0 until n) {
            if (assigned[p]) continue
            val h = hashes[p]
            val r = ratios[p]
            seen.clear()
            var members: MutableList<Int>? = null
            for (b in 0 until 5) {
                val bucket = tables[b][band(h, b)] ?: continue
                for (q in bucket) {
                    if (q <= p || assigned[q] || !seen.add(q)) continue
                    if (r > 0.0 && ratios[q] > 0.0 && abs(r - ratios[q]) > RATIO_TOL) continue
                    if (distance(h, hashes[q]) <= maxDist) {
                        val list = members ?: ArrayList<Int>(2).also { it.add(ids[p]); members = it }
                        list.add(ids[q])
                        assigned[q] = true
                    }
                }
            }
            if (members != null) {
                assigned[p] = true
                out.add(members!!.toIntArray())
            }
        }
        return out
    }
}

/**
 * Background job that computes 64-bit dHash fingerprints for eligible images (skipping stickers
 * and extra copies already grouped by exact [DupFinder]) and groups visually similar photos.
 */
class SimilarFinder(
    private val idx: FileIndex,
    private val dups: DupResult?,
    private val prints: Prints = Prints(),
) : Job {
    @Volatile private var cancelled = false
    @Volatile private var done = 0
    @Volatile private var total = 0

    override fun cancel() { cancelled = true }
    override fun status(r: Resources): String {
        val nf = NumberFormat.getIntegerInstance()
        return r.getString(R.string.status_similar, nf.format(done), nf.format(total))
    }

    /** Priority for which copy to suggest keeping (higher wins). */
    private fun keeperScore(i: Int, area: Long): Long {
        val f = idx.flags[i]
        val temporary = f and F.WA_STATUS != 0 || (f and F.TELEGRAM != 0 && f and F.APPDIR != 0)
        var s = 0L
        if (!temporary) s += 16
        if (f and F.CAMERA != 0) s += 8
        if (f and F.WA == 0) s += 4
        if (f and F.DOWNLOAD == 0) s += 1
        // Prefer larger pixel area (up to ~16 MP buckets), then larger size, then older mtime
        val areaBucket = (area / 100_000L).coerceIn(0L, 4095L)
        val ageScore = ((1L shl 28) - (idx.mtimes[i] / 10_000L).coerceIn(0L, (1L shl 28) - 1L))
        return (s shl 42) + (areaBucket shl 29) + ageScore
    }

    fun run(): SimilarResult? {
        val candidates = ArrayList<Int>()
        for (i in 0 until idx.count) {
            if (!DupFinder.eligible(idx, i)) continue
            val f = idx.flags[i]
            if (F.kind(f) != F.K_IMAGE || f and F.WA_STICKERS != 0) continue
            // Skip non-keeper exact duplicates: Duplicates already handles those.
            val g = dups?.groupOf?.getOrNull(i) ?: -1
            if (g >= 0 && dups != null && !dups.keep.get(i)) continue
            candidates.add(i)
        }

        total = candidates.size
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val px = IntArray(128 * 128)

        val validIds = IntArray(candidates.size)
        val validHashes = LongArray(candidates.size)
        val validRatios = DoubleArray(candidates.size)
        val validAreas = LongArray(candidates.size)
        var count = 0

        for (i in candidates) {
            if (cancelled) return null
            done++
            val path = idx.path(i)
            val size = idx.sizes[i]
            val mtime = idx.mtimes[i]
            val key = prints.key(path, size, mtime)
            val shape = prints.shape(key) { header(path, opts) } ?: continue
            if (shape.tooBig || shape.w < 16 || shape.h < 16) continue
            val hash = prints.dhash(key) { computeHash(path, maxOf(shape.w, shape.h), px) } ?: continue
            if (hash == 0L || hash == -1L) continue
            validIds[count] = i
            validHashes[count] = hash
            validRatios[count] = maxOf(shape.w, shape.h).toDouble() / minOf(shape.w, shape.h).toDouble()
            validAreas[count] = shape.w.toLong() * shape.h.toLong()
            count++
        }
        if (cancelled) return null

        // Sort candidates by keeperScore descending so the best copy becomes each group's anchor.
        val posOrder = Array(count) { it }
        posOrder.sortByDescending { keeperScore(validIds[it], validAreas[it]) }
        val sortedIds = IntArray(count) { validIds[posOrder[it]] }
        val sortedHashes = LongArray(count) { validHashes[posOrder[it]] }
        val sortedRatios = DoubleArray(count) { validRatios[posOrder[it]] }

        val rawGroups = SimilarHash.groupCandidates(sortedIds, sortedHashes, sortedRatios)
        if (cancelled) return null

        val sortedGroups = rawGroups.sortedByDescending { g -> idx.sizes[g[0]] * (g.size - 1) }
        val groupOf = IntArray(idx.count) { -1 }
        val keep = BitSet(idx.count)
        val order = IntArray(sortedGroups.sumOf { it.size })
        val starts = IntArray(sortedGroups.size + 1)
        var o = 0
        sortedGroups.forEachIndexed { gi, g ->
            starts[gi] = o
            keep.set(g[0])
            for (id in g) {
                groupOf[id] = gi
                order[o++] = id
            }
        }
        starts[sortedGroups.size] = o
        return SimilarResult(groupOf, keep, order, sortedGroups.size, starts)
    }

    private fun header(path: String, opts: BitmapFactory.Options): Shape? {
        opts.outWidth = 0; opts.outHeight = 0; opts.outMimeType = null
        try { BitmapFactory.decodeFile(path, opts) } catch (_: Throwable) { return null }
        val w = opts.outWidth
        val h = opts.outHeight
        if (w <= 0 || h <= 0) return null
        val mime = opts.outMimeType
        return Shape(w, h, tooBigToDecode(mime, w, h), mime == "image/png" || mime == "image/webp")
    }

    private fun computeHash(path: String, maxD: Int, px: IntArray): Long? {
        var sample = 1
        while (maxD / (sample * 2) >= 48) sample *= 2
        val o = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val decoded = try { BitmapFactory.decodeFile(path, o) } catch (_: Throwable) { null } ?: return null
        var scaled: Bitmap? = null
        return try {
            val bmp = if (decoded.width > 128 || decoded.height > 128) {
                val s = 128.0 / maxOf(decoded.width, decoded.height)
                val nw = (decoded.width * s).toInt().coerceAtLeast(9)
                val nh = (decoded.height * s).toInt().coerceAtLeast(9)
                Bitmap.createScaledBitmap(decoded, nw, nh, true).also { if (it !== decoded) scaled = it }
            } else decoded
            val w = bmp.width
            val h = bmp.height
            if (w < 9 || h < 8) return null
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            val gray = SimilarHash.downsampleGray9x8(px, w, h)
            if (SimilarHash.isFlat(gray)) 0L else SimilarHash.computeDHash(gray)
        } catch (_: Throwable) {
            null
        } finally {
            scaled?.recycle()
            decoded.recycle()
        }
    }
}
