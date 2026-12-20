package app.chas.cleaner

import android.content.res.Resources
import android.graphics.BitmapFactory
import java.text.NumberFormat
import java.util.BitSet

/**
 * "Probable meme" heuristic for images received through WhatsApp.
 * Only reads each image's header (width and height), never decodes the whole image.
 *
 * WhatsApp compresses camera photos to ~1600 px with a 4:3 or 16:9 ratio.
 * Memes tend to be smaller, square or oddly shaped, and stickers and GIFs
 * always count.
 */
class MemeFinder(private val idx: FileIndex) : Job {
    @Volatile private var cancelled = false
    @Volatile private var done = 0
    @Volatile private var total = 0

    override fun cancel() { cancelled = true }
    override fun status(r: Resources): String {
        val nf = NumberFormat.getIntegerInstance()
        return r.getString(R.string.status_memes, nf.format(done), nf.format(total))
    }

    private fun near(r: Double, target: Double) = kotlin.math.abs(r - target) < 0.03

    fun run(): BitSet? {
        val out = BitSet(idx.count)
        val candidates = ArrayList<Int>()
        for (i in 0 until idx.count) {
            if (!idx.alive(i)) continue
            val f = idx.flags[i]
            if (f and F.DOTFILE != 0) continue
            when {
                f and (F.WA_STICKERS or F.WA_GIFS) != 0 -> out.set(i)
                f and F.WA_IMAGES != 0 && f and F.WA_SENT == 0 &&
                    (F.kind(f) == F.K_IMAGE || F.kind(f) == F.K_GIF) -> candidates.add(i)
            }
        }
        total = candidates.size
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        for (i in candidates) {
            if (cancelled) return null
            done++
            val size = idx.sizes[i]
            if (F.kind(idx.flags[i]) == F.K_GIF || size < 60 * 1024) { out.set(i); continue }
            opts.outWidth = 0; opts.outHeight = 0
            try { BitmapFactory.decodeFile(idx.path(i), opts) } catch (e: Throwable) { continue }
            val w = opts.outWidth
            val h = opts.outHeight
            if (w <= 0 || h <= 0) continue
            val maxD = maxOf(w, h)
            val ratio = maxD.toDouble() / minOf(w, h)
            val cameraShape = near(ratio, 4.0 / 3) || near(ratio, 16.0 / 9)
            val squarish = ratio < 1.12
            if (squarish || (maxD <= 1280 && !cameraShape)) out.set(i)
        }
        return out
    }
}
