package app.chas.cleaner

import java.lang.ref.WeakReference
import java.text.DateFormat
import java.text.DecimalFormat
import java.util.BitSet
import java.util.Date

object Fmt {
    private val dec = DecimalFormat("0.#")
    private val date = DateFormat.getDateInstance(DateFormat.SHORT)

    fun size(b: Long): String = when {
        b >= 1L shl 30 -> num(b / 1073741824.0) + " GB"
        b >= 1L shl 20 -> num(b / 1048576.0) + " MB"
        b >= 1L shl 10 -> num(b / 1024.0) + " KB"
        else -> "$b B"
    }

    /** DecimalFormat isn't thread-safe, and job status lines are built off the main thread too. */
    private fun num(v: Double): String = synchronized(dec) { dec.format(v) }

    fun date(ms: Long): String = synchronized(date) { date.format(Date(ms)) }

    /** "…/WhatsApp Images/Sent" instead of the full path. */
    fun shortDir(p: String): String {
        val parts = p.split('/').filter { it.isNotEmpty() }
        return if (parts.size <= 2) p else "…/" + parts.takeLast(2).joinToString("/")
    }
}

class Category(val id: String, val group: Int, val emoji: String, val title: Int, val match: (f: Int, size: Long) -> Boolean)

object Categories {
    const val G_WA = 0
    const val G_GEN = 1

    private fun has(f: Int, bit: Int) = f and bit != 0
    /** Excludes .nomedia and similar files, and system trash files. */
    private fun plain(f: Int) = !has(f, F.DOTFILE)
    /**
     * Shared storage only: never other apps' data under /Android, and never WhatsApp's databases
     * or backups. The exceptions are WhatsApp's media folders and Telegram's media folder
     * (Classifier only marks Telegram inside /Android for org.telegram.messenger's own media).
     */
    private fun safeGeneral(f: Int) = plain(f) &&
        ((!has(f, F.APPDIR) && !has(f, F.WA)) || has(f, F.WA_MEDIA) || has(f, F.TELEGRAM))

    val all = listOf(
        Category("wa_img_in", G_WA, "🖼️", R.string.cat_wa_img_in) { f, _ -> plain(f) && has(f, F.WA_IMAGES) && !has(f, F.WA_SENT) },
        Category("wa_img_out", G_WA, "📤", R.string.cat_wa_img_out) { f, _ -> plain(f) && has(f, F.WA_IMAGES) && has(f, F.WA_SENT) },
        Category("wa_vid_in", G_WA, "🎬", R.string.cat_wa_vid_in) { f, _ -> plain(f) && has(f, F.WA_VIDEO) && !has(f, F.WA_SENT) },
        Category("wa_vid_out", G_WA, "📤", R.string.cat_wa_vid_out) { f, _ -> plain(f) && has(f, F.WA_VIDEO) && has(f, F.WA_SENT) },
        Category("wa_gifs", G_WA, "🌀", R.string.cat_wa_gifs) { f, _ -> plain(f) && has(f, F.WA_GIFS) },
        Category("wa_stickers", G_WA, "🏷️", R.string.cat_wa_stickers) { f, _ -> plain(f) && has(f, F.WA_STICKERS) },
        Category("wa_voice", G_WA, "🎙️", R.string.cat_wa_voice) { f, _ -> plain(f) && has(f, F.WA_VOICE) },
        Category("wa_audio", G_WA, "🎵", R.string.cat_wa_audio) { f, _ -> plain(f) && has(f, F.WA_AUDIO) },
        Category("wa_docs", G_WA, "📄", R.string.cat_wa_docs) { f, _ -> plain(f) && has(f, F.WA_DOCS) },
        Category("wa_vnotes", G_WA, "⭕", R.string.cat_wa_vnotes) { f, _ -> plain(f) && has(f, F.WA_VNOTES) },
        Category("wa_status", G_WA, "👀", R.string.cat_wa_status) { f, _ -> plain(f) && has(f, F.WA_STATUS) },

        Category("screens", G_GEN, "📱", R.string.cat_screens) { f, _ -> safeGeneral(f) && has(f, F.SCREENSHOT) },
        Category("downloads", G_GEN, "⬇️", R.string.cat_downloads) { f, _ -> safeGeneral(f) && has(f, F.DOWNLOAD) },
        Category("apk", G_GEN, "📦", R.string.cat_apk) { f, _ -> safeGeneral(f) && F.kind(f) == F.K_APK },
        Category("big", G_GEN, "🐘", R.string.cat_big) { f, s -> safeGeneral(f) && s > 100L * 1048576 },
        Category("telegram", G_GEN, "✈️", R.string.cat_telegram) { f, _ -> safeGeneral(f) && has(f, F.TELEGRAM) },
        Category("thumbs", G_GEN, "🧩", R.string.cat_thumbs) { f, _ -> safeGeneral(f) && has(f, F.THUMB_CACHE) },
    )

    fun cutoff(days: Int): Long =
        if (days <= 0) Long.MAX_VALUE else System.currentTimeMillis() - days * 86_400_000L

    /** A single pass over the index counts every category. */
    fun stats(idx: FileIndex, cutoff: Long): Array<LongArray> {
        val counts = LongArray(all.size)
        val bytes = LongArray(all.size)
        for (i in 0 until idx.count) {
            if (!idx.alive(i) || idx.mtimes[i] >= cutoff) continue
            val f = idx.flags[i]
            val s = idx.sizes[i]
            for (c in all.indices) if (all[c].match(f, s)) { counts[c]++; bytes[c] += s }
        }
        return arrayOf(counts, bytes)
    }

    fun ids(idx: FileIndex, cat: Category, cutoff: Long): IntArray {
        var out = IntArray(256)
        var n = 0
        for (i in 0 until idx.count) {
            if (!idx.alive(i) || idx.mtimes[i] >= cutoff) continue
            if (!cat.match(idx.flags[i], idx.sizes[i])) continue
            if (n == out.size) out = out.copyOf(n * 2)
            out[n++] = i
        }
        return out.copyOf(n)
    }

    fun ids(idx: FileIndex, set: BitSet, cutoff: Long): IntArray {
        var out = IntArray(256)
        var n = 0
        var i = set.nextSetBit(0)
        while (i >= 0) {
            if (idx.alive(i) && idx.mtimes[i] < cutoff) {
                if (n == out.size) out = out.copyOf(n * 2)
                out[n++] = i
            }
            i = set.nextSetBit(i + 1)
        }
        return out.copyOf(n)
    }
}

/** Shared app state (survives screen changes). */
object Store {
    var index: FileIndex? = null
    var batches: List<SnapBatch>? = null
    /** Snaps made in this session: batch → file indices, so they can be restored in the index. */
    val sessionSnaps = HashMap<Long, IntArray>()
    var scanMillis = 0L
    var dups: DupResult? = null
    var memes: BitSet? = null
    var job: Job? = null
    var restoredNeedsRescan = false
    /** The activity on screen: finished jobs report to it, not to the one that started them. */
    var ui: WeakReference<MainActivity>? = null
    /** A job that finished while no activity was alive; the next one runs it. */
    var pendingDone: (MainActivity.() -> Unit)? = null

    fun reset(idx: FileIndex, millis: Long) {
        index = idx
        scanMillis = millis
        dups = null
        memes = null
        restoredNeedsRescan = false
    }
}
