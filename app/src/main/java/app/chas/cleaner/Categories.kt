package app.chas.cleaner

import java.io.File
import java.lang.ref.WeakReference
import java.text.DateFormat
import java.text.DecimalFormat
import java.util.BitSet
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

object Fmt {
    private val dec = DecimalFormat("0.#")
    private var dateLocale: Locale? = null
    private var dateFmt: DateFormat? = null
    private var dateTimeFmt: DateFormat? = null

    fun size(b: Long): String = when {
        b >= 1L shl 30 -> num(b / 1073741824.0) + " GB"
        b >= 1L shl 20 -> num(b / 1048576.0) + " MB"
        b >= 1L shl 10 -> num(b / 1024.0) + " KB"
        else -> "$b B"
    }

    /** DecimalFormat isn't thread-safe, and job status lines are built off the main thread too. */
    private fun num(v: Double): String = synchronized(dec) { dec.format(v) }

    private fun ensureDateFormats() {
        val loc = Locale.getDefault()
        if (dateLocale != loc || dateFmt == null || dateTimeFmt == null) {
            dateLocale = loc
            dateFmt = DateFormat.getDateInstance(DateFormat.SHORT, loc)
            dateTimeFmt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM, loc)
        }
    }

    fun date(ms: Long): String = synchronized(this) {
        ensureDateFormats()
        dateFmt!!.format(Date(ms))
    }

    fun dateTime(ms: Long): String = synchronized(this) {
        ensureDateFormats()
        dateTimeFmt!!.format(Date(ms))
    }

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

/** Shared app state (survives screen changes). Main thread only. */
object Store {
    var index: FileIndex? = null
    var batches: List<SnapBatch>? = null
    var scanMillis = 0L
    /** When the scan was made, by the phone's clock. */
    var scannedAt = 0L
    /** The scan was loaded, not made in this process. */
    var fromDisk = false
    /** The saved scan was already asked for: once per process. */
    var loadAsked = false
    var dups: DupResult? = null
    var memes: MemeResult? = null
    var similar: SimilarResult? = null
    var job: Job? = null
    /** Jobs started so far: tells whether any ran in between. */
    var jobsStarted = 0
    var restoredNeedsRescan = false
    /** The activity on screen: finished jobs report to it, not to the one that started them. */
    var ui: WeakReference<MainActivity>? = null
    /** True while MainActivity is resumed (visible to the user). */
    var uiVisible = false
    /** A job that finished while no activity was alive; the next one runs it. */
    var pendingDone: (MainActivity.() -> Unit)? = null

    private class Save(val dir: File, val scan: SavedScan, val gone: BitSet)
    private val nextSave = AtomicReference<Save?>()
    /** Not private so that tests can wait for it. */
    internal val saver = Executors.newSingleThreadExecutor()

    fun reset(idx: FileIndex, millis: Long) {
        index = idx
        scanMillis = millis
        scannedAt = System.currentTimeMillis()
        fromDisk = false
        dups = null
        memes = null
        similar = null
        restoredNeedsRescan = false
    }

    /** Shows a loaded scan. False, changing nothing, if there is already an index or a job. */
    fun restore(s: SavedScan): Boolean {
        if (index != null || job != null) return false
        index = s.index
        dups = s.dups
        memes = s.memes
        similar = s.similar
        scannedAt = s.scannedAt
        fromDisk = true
        return true
    }

    /**
     * Writes the scan in the background; if several wait, only the last one is written. Does
     * nothing until the analysis is whole: a cancelled one never replaces the last on disk.
     */
    fun save(dir: File) {
        val scan = SavedScan(index ?: return, dups ?: return, memes ?: return, scannedAt, similar)
        val save = Save(dir, scan, scan.index.gone.clone() as BitSet)
        // If one was still waiting, its turn writes this one instead.
        if (nextSave.getAndSet(save) == null) saver.execute {
            nextSave.getAndSet(null)?.let { ScanStore.save(it.dir, it.scan, it.gone) }
        }
    }

    /**
     * Returns the files at [paths] to the lists. False if some isn't in the index.
     * [ctimes]: the new change times of duplicates, which count only if they were snapped
     * ([snappedAt]) after this scan: before, they were compared with another one.
     */
    fun putBack(paths: Set<String>, ctimes: Map<String, Long> = emptyMap(), snappedAt: Long = 0L): Boolean {
        val idx = index ?: return false
        val left = HashSet(paths)
        val now = HashMap<Int, Long>()
        fun look(i: Int) {
            val path = idx.path(i)
            if (!left.remove(path)) return
            idx.gone.clear(i)
            ctimes[path]?.let { now[i] = it }
        }
        var i = idx.gone.nextSetBit(0)
        while (i >= 0 && left.isNotEmpty()) { look(i); i = idx.gone.nextSetBit(i + 1) }
        // The rest may be listed already. By folder first: this is the main thread, and the index is long.
        if (left.isNotEmpty()) {
            val dirs = left.mapTo(HashSet()) { it.substringBeforeLast('/') }
            for (k in 0 until idx.count) {
                if (left.isEmpty()) break
                if (idx.alive(k) && idx.dir(k) in dirs) look(k)
            }
        }
        // A new object: the one before may be on its way to the disk.
        if (now.isNotEmpty() && snappedAt > scannedAt) dups = dups?.withCtimes(now)
        return left.isEmpty()
    }

    /**
     * Takes the files a check found [missing] off the lists, and returns the rest to them.
     * [before]: a copy of the files gone when the check began. False, changing nothing, if [idx]
     * isn't the current scan, a job is running or the files gone changed meanwhile.
     */
    fun applyMissing(idx: FileIndex, before: BitSet, missing: BitSet): Boolean {
        if (idx !== index || job != null || idx.gone != before) return false
        // A set of its own, sized as seal() does.
        idx.setGone(BitSet(maxOf(idx.count, 1)).apply { or(missing) })
        return true
    }
}
