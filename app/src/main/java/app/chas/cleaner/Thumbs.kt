package app.chas.cleaner

import android.graphics.Bitmap
import android.media.ThumbnailUtils
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.util.Size
import android.widget.ImageView
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Thumbnails only for visible rows, with a bounded cache (8 MB) and a LIFO
 * queue: when scrolling fast, what you are looking at loads first and rows
 * that already left the screen are skipped without being read.
 */
class Thumbs(private val px: Int) {
    private val cache = object : LruCache<Int, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
    }
    private val main = Handler(Looper.getMainLooper())
    private val pool: ExecutorService = ThreadPoolExecutor(
        2, 2, 30, TimeUnit.SECONDS,
        object : LinkedBlockingDeque<Runnable>() {
            override fun offer(e: Runnable) = super.offerFirst(e)
        }
    )

    fun clear() = cache.evictAll()

    /** Stops the workers and drops pending results (the activity is going away). */
    fun shutdown() {
        pool.shutdownNow()
        main.removeCallbacksAndMessages(null)
        cache.evictAll()
    }

    fun load(iv: ImageView, i: Int, path: String, kind: Int) {
        iv.tag = i
        val hit = cache.get(i)
        if (hit != null) { iv.setImageBitmap(hit); return }
        iv.setImageDrawable(null)
        if (pool.isShutdown) return
        pool.execute {
            if (iv.tag != i) return@execute
            val bmp = try {
                val f = File(path)
                if (kind == F.K_VIDEO) ThumbnailUtils.createVideoThumbnail(f, Size(px, px), null)
                else ThumbnailUtils.createImageThumbnail(f, Size(px, px), null)
            } catch (e: Throwable) { null }
            if (bmp != null) {
                cache.put(i, bmp)
                main.post { if (iv.tag == i) iv.setImageBitmap(bmp) }
            }
        }
    }
}
