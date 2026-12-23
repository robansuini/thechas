package app.chas.cleaner

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.FaceDetector
import java.text.NumberFormat
import java.util.BitSet
import kotlin.math.abs

/**
 * Result of meme detection split into two confidence tiers so users can safely clear the
 * obvious memes first and review the doubtful ones separately.
 */
class MemeResult(
    val sure: BitSet,
    val maybe: BitSet,
) {
    fun all(): BitSet = (sure.clone() as BitSet).apply { or(maybe) }
}

/** Measurements extracted from a tiny downscaled preview of an image. */
data class PixelAnalysis(
    val topShare: Double,
    val top3Share: Double,
    val distinctColors: Int,
    val hasSolidBorder: Boolean,
    val hasTextBand: Boolean,
    val hasBlankBar: Boolean,
    val flatBlocks: Int,
    val busyBlocks: Int,
    val alignedEdgeShare: Double,
    val gridMeasured: Boolean,
) {
    /** Positive pushes toward meme; negative pushes toward natural photograph. */
    fun score(): Int {
        var s = 0
        when {
            topShare > 0.40 || top3Share > 0.65 -> s += 2
            topShare > 0.28 -> s += 1
        }
        if (distinctColors <= 45) s += 1
        if (!hasSyntheticCues && topShare < 0.08 && distinctColors > 150) s -= 1

        if (hasSolidBorder) s += 2
        if (hasTextBand) s += 3
        else if (hasBlankBar) s += 1

        if (gridMeasured) {
            when {
                flatBlocks >= 36 && busyBlocks >= 24 -> s += 2
                flatBlocks >= 56 -> s += 1
                !hasSyntheticCues && flatBlocks <= 4 -> s -= 1
            }
        }
        when {
            alignedEdgeShare > 0.72 -> s += 2
            alignedEdgeShare > 0.62 -> s += 1
            !hasSyntheticCues && alignedEdgeShare in 0.0..0.42 -> s -= 1
        }
        return s
    }

    /** True when the image already has strong synthetic cues (so faces don't excuse reaction memes). */
    val hasSyntheticCues: Boolean get() = hasTextBand || hasSolidBorder
}

/** Pure, unit-testable pixel and header heuristics for meme vs photo classification. */
object MemeScoring {
    const val SURE_SCORE = 5
    const val MAYBE_SCORE = 2

    private const val BURST_GAP_MS = 5 * 60_000L
    private const val BURST_MIN_COUNT = 4
    private val WA_NAME_RE = Regex("^IMG-(\\d{8})-WA(\\d+)", RegexOption.IGNORE_CASE)

    fun near(r: Double, target: Double, tol: Double = 0.03): Boolean = abs(r - target) < tol

    fun isCameraShape(ratio: Double): Boolean =
        near(ratio, 4.0 / 3.0) || near(ratio, 16.0 / 9.0) ||
            near(ratio, 3.0 / 2.0) || near(ratio, 5.0 / 4.0)

    /** Header/metadata score. Positive favors meme, negative favors camera/family photo. */
    fun headerScore(
        w: Int,
        h: Int,
        size: Long,
        graphicFormat: Boolean,
        screenRatio: Double,
        copies: Int,
        burstSize: Int,
    ): Int {
        val maxD = maxOf(w, h)
        val minD = minOf(w, h).coerceAtLeast(1)
        val ratio = maxD.toDouble() / minD
        val cameraShape = isCameraShape(ratio)
        val bpp = size.toDouble() / (w.toLong() * h).coerceAtLeast(1L)

        var score = 0
        if (size < 60 * 1024) score += 1
        if (ratio < 1.12) score += 1
        if (maxD <= 1280 && !cameraShape) score += 1
        when {
            copies >= 3 -> score += 2
            copies == 2 -> score += 1
        }
        if (!cameraShape && (near(ratio, screenRatio, 0.02) || ratio in 1.95..2.4)) score += 1
        if (graphicFormat) score += 1
        if (bpp < 0.05) score += 1
        if (bpp > 0.14) score -= 1
        if (cameraShape && maxD >= 1500) score -= 2
        if (burstSize >= BURST_MIN_COUNT) score -= 2
        return score
    }

    /** Parses `(YYYYMMDD, seq)` from a WhatsApp image filename such as `IMG-20260715-WA0012.jpg`. */
    internal fun parseWaSeq(name: String): Pair<String, Int>? {
        val m = WA_NAME_RE.find(name) ?: return null
        val seq = m.groupValues[2].toIntOrNull() ?: return null
        return m.groupValues[1] to seq
    }

    /**
     * Detects temporal bursts (e.g. a family event or vacation album sent together in WhatsApp).
     * Returns the size of the similar-aspect-ratio burst each item belongs to (0 if not in a burst).
     */
    fun detectBursts(names: Array<String>, mtimes: LongArray, ratios: DoubleArray): IntArray {
        val n = names.size
        val result = IntArray(n)
        if (n < BURST_MIN_COUNT) return result

        val order = Array(n) { it }
        order.sortBy { mtimes[it] }

        var start = 0
        while (start < n) {
            var end = start + 1
            while (end < n) {
                val prev = order[end - 1]
                val curr = order[end]
                val closeTime = abs(mtimes[curr] - mtimes[prev]) <= BURST_GAP_MS
                val pWa = parseWaSeq(names[prev])
                val cWa = parseWaSeq(names[curr])
                val closeSeq = pWa != null && cWa != null && pWa.first == cWa.first && abs(cWa.second - pWa.second) <= 3
                if (closeTime || closeSeq) end++ else break
            }
            val len = end - start
            if (len >= BURST_MIN_COUNT) {
                // Only count items whose aspect ratio matches at least 3 others in the same burst.
                for (a in start until end) {
                    val ia = order[a]
                    val ra = ratios[ia]
                    if (ra <= 0.0) continue
                    var similar = 0
                    for (b in start until end) {
                        val rb = ratios[order[b]]
                        if (rb > 0.0 && abs(ra - rb) <= 0.06) similar++
                    }
                    if (similar >= BURST_MIN_COUNT) result[ia] = similar
                }
            }
            start = end
        }
        return result
    }

    /** Analyzes an ARGB pixel buffer of a small preview image (recommended max side 96–160 px). */
    fun analyzePixels(px: IntArray, w: Int, h: Int): PixelAnalysis {
        val n = w * h
        val lum = IntArray(n)
        val hist = IntArray(512)
        for (k in 0 until n) {
            val c = px[k]
            val r = (c shr 16) and 255
            val g = (c shr 8) and 255
            val b = c and 255
            lum[k] = (r * 77 + g * 150 + b * 29) shr 8
            hist[((r shr 5) shl 6) or ((g shr 5) shl 3) or (b shr 5)]++
        }

        var top1 = 0; var top2 = 0; var top3 = 0; var distinct = 0
        for (v in hist) {
            if (v > 0) distinct++
            when {
                v >= top1 -> { top3 = top2; top2 = top1; top1 = v }
                v >= top2 -> { top3 = top2; top2 = v }
                v > top3 -> top3 = v
            }
        }

        // Solid synthetic borders on outermost rows/columns
        val bRows = maxOf(2, h / 40)
        val bCols = maxOf(2, w / 40)
        val topSolid = isSolidStrip(lum, w, 0, 0, w, bRows)
        val bottomSolid = isSolidStrip(lum, w, 0, h - bRows, w, h)
        val leftSolid = isSolidStrip(lum, w, 0, 0, bCols, h)
        val rightSolid = isSolidStrip(lum, w, w - bCols, 0, w, h)
        val solidSides = (if (topSolid) 1 else 0) + (if (bottomSolid) 1 else 0) +
            (if (leftSolid) 1 else 0) + (if (rightSolid) 1 else 0)
        val hasSolidBorder = (topSolid && bottomSolid) || (leftSolid && rightSolid) || solidSides >= 3

        // Caption / text bands (flat background + sharp horizontal text-like transitions)
        val zoneH = maxOf(4, h / 4)
        val barH = maxOf(4, h / 8)
        val (topText, _) = analyzeBand(lum, w, 0, zoneH)
        val (botText, _) = analyzeBand(lum, w, h - zoneH, h)
        val (_, topBlank) = analyzeBand(lum, w, 0, barH)
        val (_, botBlank) = analyzeBand(lum, w, h - barH, h)
        val hasTextBand = topText || botText
        val hasBlankBar = !hasTextBand && (topBlank || botBlank)

        // 16x16 block variance polarization (catches thin borders and padding around captions)
        var flatBlocks = 0
        var busyBlocks = 0
        val grid = 16
        val gridMeasured = w >= 64 && h >= 64
        if (gridMeasured) {
            for (by in 0 until grid) {
                val y0 = by * h / grid
                val y1 = (by + 1) * h / grid
                for (bx in 0 until grid) {
                    val x0 = bx * w / grid
                    val x1 = (bx + 1) * w / grid
                    val v = regionVariance(lum, w, x0, y0, x1, y1)
                    if (v < 12.0) flatBlocks++
                    else if (v > 900.0) busyBlocks++
                }
            }
        }

        // Fast Sobel 3x3 edge orientation
        var strong = 0
        var aligned = 0
        for (y in 1 until h - 1) {
            val rowPrev = (y - 1) * w
            val rowCurr = y * w
            val rowNext = (y + 1) * w
            for (x in 1 until w - 1) {
                val p00 = lum[rowPrev + x - 1]; val p01 = lum[rowPrev + x]; val p02 = lum[rowPrev + x + 1]
                val p10 = lum[rowCurr + x - 1]; val p12 = lum[rowCurr + x + 1]
                val p20 = lum[rowNext + x - 1]; val p21 = lum[rowNext + x]; val p22 = lum[rowNext + x + 1]
                val gx = abs(-p00 + p02 - 2 * p10 + 2 * p12 - p20 + p22)
                val gy = abs(-p00 - 2 * p01 - p02 + p20 + 2 * p21 + p22)
                if (gx + gy > 80) {
                    strong++
                    if (gx >= 3 * gy || gy >= 3 * gx) aligned++
                }
            }
        }
        val alignedEdgeShare = if (strong >= n / 25 && strong > 0) aligned.toDouble() / strong else -1.0

        return PixelAnalysis(
            topShare = top1.toDouble() / n,
            top3Share = (top1 + top2 + top3).toDouble() / n,
            distinctColors = distinct,
            hasSolidBorder = hasSolidBorder,
            hasTextBand = hasTextBand,
            hasBlankBar = hasBlankBar,
            flatBlocks = flatBlocks,
            busyBlocks = busyBlocks,
            alignedEdgeShare = alignedEdgeShare,
            gridMeasured = gridMeasured,
        )
    }

    /** Gentle face-based protection bonus when no synthetic meme cues (text bar / solid border) exist. */
    fun faceBonus(faceCount: Int, hasSyntheticCues: Boolean): Int {
        if (hasSyntheticCues) return 0
        return when {
            faceCount >= 2 -> -2
            faceCount == 1 -> -1
            else -> 0
        }
    }

    private fun regionVariance(lum: IntArray, w: Int, x0: Int, y0: Int, x1: Int, y1: Int): Double {
        var count = 0
        var sum = 0.0
        var sumSq = 0.0
        for (y in y0 until y1) {
            val base = y * w
            for (x in x0 until x1) {
                val v = lum[base + x].toDouble()
                sum += v
                sumSq += v * v
                count++
            }
        }
        if (count == 0) return 0.0
        val mean = sum / count
        return (sumSq / count - mean * mean).coerceAtLeast(0.0)
    }

    private fun isSolidStrip(lum: IntArray, w: Int, x0: Int, y0: Int, x1: Int, y1: Int): Boolean {
        var count = 0
        var sum = 0.0
        var sumSq = 0.0
        for (y in y0 until y1) {
            val base = y * w
            for (x in x0 until x1) {
                val v = lum[base + x].toDouble()
                sum += v
                sumSq += v * v
                count++
            }
        }
        if (count == 0) return false
        val mean = sum / count
        val variance = (sumSq / count - mean * mean).coerceAtLeast(0.0)
        if (variance >= 35.0) return false
        var close = 0
        for (y in y0 until y1) {
            val base = y * w
            for (x in x0 until x1) {
                if (abs(lum[base + x] - mean) <= 14.0) close++
            }
        }
        return close >= count * 0.90
    }

    /** Returns `(isTextBand, isBlankBar)` for rows `[yStart, yEnd)`. */
    private fun analyzeBand(lum: IntArray, w: Int, yStart: Int, yEnd: Int): Pair<Boolean, Boolean> {
        val totalRows = yEnd - yStart
        if (totalRows < 4 || w < 16) return false to false

        // Find dominant background gray level using 16 coarse bins (16 levels each)
        val bins = IntArray(16)
        for (y in yStart until yEnd) {
            val base = y * w
            for (x in 0 until w) bins[lum[base + x] shr 4]++
        }
        var bestBin = 0
        for (b in 1 until 16) if (bins[b] > bins[bestBin]) bestBin = b
        var bgSum = 0L
        var bgCount = 0
        for (y in yStart until yEnd) {
            val base = y * w
            for (x in 0 until w) {
                val v = lum[base + x]
                if (abs((v shr 4) - bestBin) <= 1) {
                    bgSum += v
                    bgCount++
                }
            }
        }
        val bgLum = if (bgCount > 0) bgSum.toDouble() / bgCount else (bestBin * 16 + 8).toDouble()

        var flatRows = 0
        var textRows = 0
        var flatVarSum = 0.0
        val minTransitions = maxOf(6, w / 10)
        for (y in yStart until yEnd) {
            val base = y * w
            var bg = 0
            var transitions = 0
            var sum = 0.0
            var sumSq = 0.0
            var prev = lum[base]
            for (x in 0 until w) {
                val v = lum[base + x]
                if (abs(v - bgLum) <= 24.0) bg++
                if (x > 0 && abs(v - prev) > 45) transitions++
                prev = v
                sum += v
                sumSq += v.toDouble() * v
            }
            val mean = sum / w
            val rowVar = (sumSq / w - mean * mean).coerceAtLeast(0.0)
            val bgFrac = bg.toDouble() / w
            if (bgFrac >= 0.85 && rowVar < 320.0) { flatRows++; flatVarSum += rowVar }
            if (transitions >= minTransitions && bgFrac >= 0.35) textRows++
        }
        val flatShare = flatRows.toDouble() / totalRows
        val isTextBand = flatShare >= 0.40 && textRows >= 2
        val avgFlatVar = if (flatRows > 0) flatVarSum / flatRows else Double.MAX_VALUE
        val isBlankBar = !isTextBand && flatShare >= 0.75 && avgFlatVar < 12.0
        return isTextBand to isBlankBar
    }
}

/**
 * "Probable meme" classifier for images received through WhatsApp, split into high-confidence
 * (`sure`) and uncertain (`maybe`) buckets so users can clean obvious memes first without risking
 * family or group photos.
 *
 * Uses zero third-party libraries and works completely offline:
 *  - Header clues: dimensions, camera ratios (4:3, 16:9, 3:2, 5:4), PNG/WebP format, bpp, repeats;
 *  - Context clue: WhatsApp temporal burst/album detection (protects batches of family photos);
 *  - Pixel analysis on a tiny preview (~160 px max): palette simplicity, solid outer borders,
 *    text caption bands (flat bar + sharp horizontal stroke transitions), 16x16 block variance
 *    polarization, and Sobel edge orientation;
 *  - Built-in Android FaceDetector as a gentle photo-protection clue when no synthetic cues exist.
 *
 * GIFs always go to `sure`. Stickers are excluded because they have their own section.
 * Headers and pixel scores cached in [prints] are not read from storage again.
 * Saved scans keep the result: raise ScanStore.FORMAT and Prints.FORMAT when the scoring changes.
 */
class MemeFinder(
    private val idx: FileIndex,
    private val dups: DupResult?,
    private val screenRatio: Double,
    private val prints: Prints = Prints(),
) : Job {
    @Volatile private var cancelled = false
    @Volatile private var done = 0
    @Volatile private var total = 0

    override fun cancel() { cancelled = true }
    override fun status(r: Resources): String {
        val nf = NumberFormat.getIntegerInstance()
        return r.getString(R.string.status_memes, nf.format(done), nf.format(total))
    }

    private fun received(i: Int): Boolean {
        val f = idx.flags[i]
        return f and F.WA_IMAGES != 0 && f and F.WA_SENT == 0
    }

    /** How many received copies of each duplicate group exist. */
    private fun receivedCopies(): IntArray? {
        val d = dups ?: return null
        val counts = IntArray(d.groups)
        for (i in 0 until idx.count) {
            val g = d.groupOf[i]
            if (g >= 0 && idx.alive(i) && received(i)) counts[g]++
        }
        return counts
    }

    fun run(): MemeResult? {
        val sure = BitSet(idx.count)
        val maybe = BitSet(idx.count)
        val candidates = ArrayList<Int>()
        for (i in 0 until idx.count) {
            if (!idx.alive(i)) continue
            val f = idx.flags[i]
            if (f and F.DOTFILE != 0) continue
            when {
                f and F.WA_STICKERS != 0 -> Unit
                f and F.WA_GIFS != 0 -> sure.set(i)
                received(i) && F.kind(f) == F.K_GIF -> sure.set(i)
                received(i) && F.kind(f) == F.K_IMAGE -> candidates.add(i)
            }
        }
        val copies = receivedCopies()
        total = candidates.size
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }

        // Pass 1: headers (cached in prints) so burst clustering can compare aspect ratios.
        val n = candidates.size
        val keys = arrayOfNulls<Prints.Key>(n)
        val shapes = arrayOfNulls<Shape>(n)
        val names = Array(n) { "" }
        val mtimes = LongArray(n)
        val ratios = DoubleArray(n)
        for (k in 0 until n) {
            if (cancelled) return null
            val i = candidates[k]
            val size = idx.sizes[i]
            val mtime = idx.mtimes[i]
            val key = prints.key(idx.path(i), size, mtime)
            keys[k] = key
            val shape = prints.shape(key) { header(i, opts) }
            shapes[k] = shape
            names[k] = idx.name(i)
            mtimes[k] = mtime
            if (shape != null && shape.w > 0 && shape.h > 0) {
                ratios[k] = maxOf(shape.w, shape.h).toDouble() / minOf(shape.w, shape.h)
            }
        }

        val bursts = MemeScoring.detectBursts(names, mtimes, ratios)

        // Pass 2: combine header + burst + pixel/face score.
        val px = IntArray(160 * 160)
        for (k in 0 until n) {
            if (cancelled) return null
            done++
            val i = candidates[k]
            val shape = shapes[k] ?: continue
            val size = idx.sizes[i]
            val maxD = maxOf(shape.w, shape.h)
            val ratio = ratios[k]
            val g = dups?.groupOf?.get(i) ?: -1
            val copyCount = if (g >= 0 && copies != null) copies[g] else 1
            val burstSize = bursts[k]
            val graphicFmt = shape.graphic ||
                names[k].lowercase().let { it.endsWith(".png") || it.endsWith(".webp") }
            val cameraShape = MemeScoring.isCameraShape(ratio)
            val bpp = size.toDouble() / (shape.w.toLong() * shape.h).coerceAtLeast(1L)

            var score = MemeScoring.headerScore(
                w = shape.w,
                h = shape.h,
                size = size,
                graphicFormat = graphicFmt,
                screenRatio = screenRatio,
                copies = copyCount,
                burstSize = burstSize,
            )

            // Skip pixel decode only for overwhelmingly obvious camera album photos.
            val obviousAlbumPhoto = burstSize >= 6 && cameraShape && maxD >= 1500 && bpp > 0.14 && copyCount < 2
            if (!obviousAlbumPhoto && !shape.tooBig) {
                score += prints.look(keys[k]) { look(i, maxD, px) } ?: 0
            }

            when {
                score >= MemeScoring.SURE_SCORE -> sure.set(i)
                score >= MemeScoring.MAYBE_SCORE -> maybe.set(i)
            }
        }
        return MemeResult(sure, maybe)
    }

    /** Size and format of the image from its header only, or null if it can't be read. */
    private fun header(i: Int, opts: BitmapFactory.Options): Shape? {
        opts.outWidth = 0; opts.outHeight = 0; opts.outMimeType = null
        try { BitmapFactory.decodeFile(idx.path(i), opts) } catch (e: Throwable) { return null }
        val w = opts.outWidth
        val h = opts.outHeight
        if (w <= 0 || h <= 0) return null
        val mime = opts.outMimeType
        val graphic = mime == "image/png" || mime == "image/webp"
        return Shape(w, h, tooBigToDecode(mime, w, h), graphic)
    }

    /**
     * Decodes a preview up to 160 px on the longest side, runs [MemeScoring.analyzePixels], and
     * checks [FaceDetector] when no synthetic meme cues (text bar / border) were found.
     */
    private fun look(i: Int, maxD: Int, px: IntArray): Int? {
        var sample = 1
        while (maxD / (sample * 2) >= 80) sample *= 2
        val o = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val decoded = try { BitmapFactory.decodeFile(idx.path(i), o) } catch (e: Throwable) { null } ?: return null
        var scaled: Bitmap? = null
        try {
            val bmp = if (decoded.width > 160 || decoded.height > 160) {
                val s = 160.0 / maxOf(decoded.width, decoded.height)
                val nw = (decoded.width * s).toInt().coerceAtLeast(16)
                val nh = (decoded.height * s).toInt().coerceAtLeast(16)
                Bitmap.createScaledBitmap(decoded, nw, nh, true).also { if (it !== decoded) scaled = it }
            } else decoded
            val w = bmp.width
            val h = bmp.height
            if (w < 16 || h < 16) return 0
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            val analysis = MemeScoring.analyzePixels(px, w, h)
            var score = analysis.score()
            if (!analysis.hasSyntheticCues) {
                val faces = countFaces(bmp)
                score += MemeScoring.faceBonus(faces, hasSyntheticCues = false)
            }
            return score
        } finally {
            scaled?.recycle()
            decoded.recycle()
        }
    }

    /** Lightweight built-in Android face detector (RGB_565, even width required). */
    private fun countFaces(bmp: Bitmap): Int {
        var evenBmp: Bitmap? = null
        return try {
            val w = bmp.width
            val h = bmp.height
            if (w < 32 || h < 32) return 0
            val src = if (w % 2 != 0) {
                Bitmap.createBitmap(bmp, 0, 0, w - 1, h).also { evenBmp = it }
            } else bmp
            val detector = FaceDetector(src.width, src.height, 5)
            val faces = arrayOfNulls<FaceDetector.Face>(5)
            val found = detector.findFaces(src, faces)
            var good = 0
            for (k in 0 until found) {
                if ((faces[k]?.confidence() ?: 0f) >= 0.45f) good++
            }
            good
        } catch (_: Throwable) {
            0
        } finally {
            evenBmp?.recycle()
        }
    }
}
