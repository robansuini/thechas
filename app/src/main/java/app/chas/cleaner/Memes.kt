package app.chas.cleaner

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.text.NumberFormat
import java.util.BitSet

/**
 * "Probable meme" score for images received through WhatsApp.
 *
 * WhatsApp strips EXIF and recompresses camera photos to about 1600 px in a 4:3 or 16:9 shape,
 * so the useful clues are cheap ones:
 *  - shape and size, read from the image header only;
 *  - bytes per pixel: flat colors and text compress far better than photos;
 *  - the same image received more than once (viral images get forwarded), taken from the
 *    duplicate pass that already ran;
 *  - the tall shape of a phone screen (screenshots and memes made from them).
 * Only images that are still unclear get one quick look at a tiny preview (about 64 px),
 * checking for large flat areas, few colors and caption bands at the top or bottom.
 * Stickers and GIFs always count.
 * Headers and looks already in [prints] are not read from storage again.
 * Saved scans keep the result: raise ScanStore.FORMAT when the scoring changes.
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

    private fun near(r: Double, target: Double, tol: Double = 0.03) = kotlin.math.abs(r - target) < tol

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

    fun run(): BitSet? {
        val out = BitSet(idx.count)
        val candidates = ArrayList<Int>()
        for (i in 0 until idx.count) {
            if (!idx.alive(i)) continue
            val f = idx.flags[i]
            if (f and F.DOTFILE != 0) continue
            when {
                f and (F.WA_STICKERS or F.WA_GIFS) != 0 -> out.set(i)
                received(i) && (F.kind(f) == F.K_IMAGE || F.kind(f) == F.K_GIF) -> candidates.add(i)
            }
        }
        val copies = receivedCopies()
        total = candidates.size
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val px = IntArray(128 * 128)
        for (i in candidates) {
            if (cancelled) return null
            done++
            val size = idx.sizes[i]
            if (F.kind(idx.flags[i]) == F.K_GIF || size < 60 * 1024) { out.set(i); continue }
            val key = prints.key(idx.path(i), size, idx.mtimes[i])
            val shape = prints.shape(key) { header(i, opts) } ?: continue
            val w = shape.w
            val h = shape.h

            val maxD = maxOf(w, h)
            val ratio = maxD.toDouble() / minOf(w, h)
            val cameraShape = near(ratio, 4.0 / 3) || near(ratio, 16.0 / 9)
            val bpp = size.toDouble() / (w.toLong() * h)

            var score = 0
            if (ratio < 1.12) score += 2                                    // square or nearly
            if (maxD <= 1280 && !cameraShape) score += 2                    // small, not a photo's shape
            val g = dups?.groupOf?.get(i) ?: -1
            if (g >= 0 && copies != null && copies[g] >= 2) score += 3      // received more than once
            if (!cameraShape && (near(ratio, screenRatio, 0.02) || ratio in 1.95..2.4)) score += 2  // phone-screen shape
            if (bpp < 0.05) score += 1                                      // flat colors, text
            if (bpp > 0.14) score -= 1                                      // photo-like detail
            if (cameraShape && maxD >= 1500) score -= 2                     // how WhatsApp sends camera photos

            if (score in 0..1 && !shape.tooBig) score += prints.look(key) { look(i, maxD, px) } ?: 0   // unclear: one quick look
            if (score >= 2) out.set(i)
        }
        return out
    }

    /** Size of the image from its header only, or null if it can't be read. */
    private fun header(i: Int, opts: BitmapFactory.Options): Shape? {
        opts.outWidth = 0; opts.outHeight = 0
        try { BitmapFactory.decodeFile(idx.path(i), opts) } catch (e: Throwable) { return null }
        val w = opts.outWidth
        val h = opts.outHeight
        return if (w <= 0 || h <= 0) null else Shape(w, h, tooBigToDecode(opts.outMimeType, w, h))
    }

    /**
     * Decodes a preview of 64 to 127 px and scores it: +2 for large flat areas or caption bands,
     * +1 for very few colors, -1 for a busy, photo-like picture. Null if it can't be decoded.
     */
    private fun look(i: Int, maxD: Int, px: IntArray): Int? {
        var sample = 1
        while (maxD / (sample * 2) >= 64) sample *= 2
        val o = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bmp = try { BitmapFactory.decodeFile(idx.path(i), o) } catch (e: Throwable) { null } ?: return null
        try {
            val w = minOf(bmp.width, 128)
            val h = minOf(bmp.height, 128)
            if (w < 8 || h < 8) return 0
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            val n = w * h

            // Colors quantized to 3 bits per channel (512 bins)
            val hist = IntArray(512)
            for (k in 0 until n) {
                val c = px[k]
                hist[((c shr 21) and 7 shl 6) or ((c shr 13) and 7 shl 3) or ((c shr 5) and 7)]++
            }
            var top = 0
            var distinct = 0
            for (v in hist) { if (v > top) top = v; if (v > 0) distinct++ }
            val topShare = top.toDouble() / n

            var s = 0
            if (topShare > 0.30 || band(px, w, h, 0) || band(px, w, h, h - maxOf(1, h / 8))) s += 2
            if (distinct <= 40) s += 1
            if (topShare < 0.08 && distinct > 150) s -= 1
            return s
        } finally {
            bmp.recycle()
        }
    }

    /** True when the rows from y0, one eighth of the height, are almost all plain white or black. */
    private fun band(px: IntArray, w: Int, h: Int, y0: Int): Boolean {
        val rows = maxOf(1, h / 8)
        var plain = 0
        for (y in y0 until minOf(h, y0 + rows)) for (x in 0 until w) {
            val c = px[y * w + x]
            val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            if ((r > 225 && g > 225 && b > 225) || (r < 30 && g < 30 && b < 30)) plain++
        }
        return plain >= rows * w * 0.85
    }
}
