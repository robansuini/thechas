package app.chas.cleaner

import android.content.res.Resources
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.FileWriter
import java.nio.file.Files
import java.text.NumberFormat

/** A snap kept in the dust: everything that vanished in one go. */
class SnapBatch(val id: Long, val label: String, val count: Int, val bytes: Long)

/**
 * The "dust": a trash organized in batches. Each snap is a folder named after its time,
 * with a manifest (stored name → original path). Moving is a rename on the same volume,
 * so snapping thousands of files is instant and always reversible.
 */
object Dust {
    const val DIR = ".ChasDust"
    /** Folder used before the app was renamed; moved to DIR on first launch. */
    private const val PREVIOUS_DIR = ".TheSnapDust"
    const val KEEP_DAYS = 7
    private const val MANIFEST = "manifest.tsv"
    private const val META = "snap.meta"
    private const val NOMEDIA = ".nomedia"

    fun skipDirs(root: String): Set<String> = setOf("$root/$DIR", "$root/$PREVIOUS_DIR")

    /** Renames the dust folder from the app's previous name, so earlier snaps stay reversible. */
    fun migrate(volumes: List<String>) {
        for (v in volumes) {
            val old = File(v, PREVIOUS_DIR)
            val new = File(v, DIR)
            if (old.isDirectory && !new.exists()) old.renameTo(new)
        }
    }

    private fun root(vol: String) = File(vol, DIR)

    private fun meta(f: File): Map<String, String> = try {
        f.readLines().mapNotNull { l -> l.indexOf('=').takeIf { it > 0 }?.let { l.substring(0, it) to l.substring(it + 1) } }.toMap()
    } catch (e: Exception) { emptyMap() }

    /** Counts a directory as a stream, without listing it all in memory. */
    private fun countDir(d: File): Pair<Int, Long> {
        var n = 0
        var b = 0L
        try {
            Files.newDirectoryStream(d.toPath()).use { ds ->
                for (p in ds) {
                    val name = p.fileName.toString()
                    if (name == MANIFEST || name == META || name == NOMEDIA) continue
                    val f = p.toFile()
                    if (f.isFile) { n++; b += f.length() }
                }
            }
        } catch (e: Exception) { }
        return n to b
    }

    /** Lists the snaps in the dust, newest first. Only reads the meta files. */
    fun batches(volumes: List<String>): List<SnapBatch> {
        val acc = HashMap<Long, LongArray>()
        val labels = HashMap<Long, String>()
        for (v in volumes) {
            val subs = root(v).listFiles() ?: continue
            for (d in subs) {
                if (!d.isDirectory) continue
                val id = d.name.toLongOrNull() ?: continue
                val m = meta(File(d, META))
                val c = m["count"]?.toLongOrNull()
                val b = m["bytes"]?.toLongOrNull()
                val a = acc.getOrPut(id) { LongArray(2) }
                if (c != null && b != null) { a[0] += c; a[1] += b }
                else { val (cn, bn) = countDir(d); a[0] += cn.toLong(); a[1] += bn }
                m["label"]?.let { labels[id] = it }
            }
        }
        val out = acc.filter { it.value[0] > 0 }
            .map { (id, a) -> SnapBatch(id, labels[id] ?: "", a[0].toInt(), a[1]) }
            .sortedByDescending { it.id }
            .toMutableList()
        return out
    }

    private fun dirsOf(volumes: List<String>, b: SnapBatch): List<File> =
        volumes.map { File(root(it), b.id.toString()) }.filter { it.isDirectory }

    /** Writes a snap into the dust. */
    class Writer(private val volumes: List<String>, val id: Long, private val label: String) : Closeable {
        private val writers = HashMap<String, BufferedWriter>()
        private val counts = HashMap<String, LongArray>()
        private var seq = 0

        fun move(f: File, size: Long): Boolean {
            val vol = volumes.firstOrNull { f.path.startsWith("$it/") } ?: return false
            val dir = File(root(vol), id.toString())
            if (!dir.isDirectory) {
                if (!dir.mkdirs()) return false
                try { File(root(vol), NOMEDIA).createNewFile() } catch (e: Exception) { }
            }
            val stored = "${seq++}_${f.name}"
            if (!f.renameTo(File(dir, stored))) return false
            val w = writers.getOrPut(vol) { BufferedWriter(FileWriter(File(dir, MANIFEST), true)) }
            w.write(stored); w.write("\t"); w.write(f.path); w.write("\n")
            val c = counts.getOrPut(vol) { LongArray(2) }
            c[0]++; c[1] += size
            return true
        }

        override fun close() {
            writers.values.forEach { try { it.close() } catch (e: Exception) { } }
            for ((vol, c) in counts) {
                try {
                    File(File(root(vol), id.toString()), META)
                        .writeText("label=${label.replace('\n', ' ')}\ncount=${c[0]}\nbytes=${c[1]}\n")
                } catch (e: Exception) { }
            }
        }
    }

    /**
     * Reverse snap: moves each file back to its original path.
     * Returns pairs (original path, path where it ended up).
     */
    fun restore(volumes: List<String>, b: SnapBatch, progress: (Int) -> Unit): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        for (d in dirsOf(volumes, b)) {
            val manifest = File(d, MANIFEST)
            if (!manifest.exists()) continue
            val pending = StringBuilder()
            manifest.forEachLine { line ->
                val tab = line.indexOf('\t')
                if (tab <= 0) return@forEachLine
                val src = File(d, line.substring(0, tab))
                val orig = line.substring(tab + 1)
                if (!src.exists()) return@forEachLine
                var dst = File(orig)
                if (dst.exists()) dst = File(dst.parentFile, "restored_" + dst.name)
                dst.parentFile?.mkdirs()
                if (src.renameTo(dst)) { out.add(orig to dst.path); progress(out.size) }
                else pending.append(line).append('\n')
            }
            if (pending.isEmpty()) {
                manifest.delete()
                File(d, META).delete()
                d.delete()
            } else {
                manifest.writeText(pending.toString())
                File(d, META).delete()   // recomputed by counting
            }
        }
        return out
    }

    /** Sweeps (really deletes) the given snaps, as a stream. */
    fun sweep(volumes: List<String>, list: List<SnapBatch>, cancelled: () -> Boolean, onFile: (Long) -> Unit) {
        for (b in list) {
            for (d in dirsOf(volumes, b)) {
                try {
                    Files.newDirectoryStream(d.toPath()).use { ds ->
                        for (p in ds) {
                            if (cancelled()) return
                            val f = p.toFile()
                            if (!f.isFile) continue
                            val name = f.name
                            val len = f.length()
                            if (f.delete() && name != MANIFEST && name != META && name != NOMEDIA) onFile(len)
                        }
                    }
                } catch (e: Exception) { }
                d.delete()
            }
        }
    }

    /** Automatically sweeps snaps older than KEEP_DAYS days. */
    fun sweepOld(volumes: List<String>): Pair<Int, Long> {
        val limit = System.currentTimeMillis() - KEEP_DAYS * 86_400_000L
        val old = batches(volumes).filter { it.id < limit }
        var n = 0
        var b = 0L
        sweep(volumes, old, { false }) { n++; b += it }
        return n to b
    }
}

// ------------------------------------------------------------------ jobs

/** Snap: moves the selection into the dust. */
class Snapper(
    private val idx: FileIndex,
    private val ids: IntArray,
    private val volumes: List<String>,
    label: String,
) : Job {
    val batchId = System.currentTimeMillis()
    private val writer = Dust.Writer(volumes, batchId, label)
    @Volatile private var cancelled = false
    @Volatile private var done = 0
    var ok = 0
        private set
    var failed = 0
        private set
    var bytes = 0L
        private set
    val moved = ArrayList<Int>()
    val removedPaths = ArrayList<String>()

    override fun cancel() { cancelled = true }
    override fun status(r: Resources): String {
        val nf = NumberFormat.getIntegerInstance()
        return r.getString(R.string.status_snap, nf.format(done), nf.format(ids.size))
    }

    fun run() {
        writer.use { w ->
            for (i in ids) {
                if (cancelled) break
                done++
                if (!idx.alive(i)) continue
                val path = idx.path(i)
                if (w.move(File(path), idx.sizes[i])) {
                    idx.gone.set(i); ok++; bytes += idx.sizes[i]; moved.add(i); removedPaths.add(path)
                } else failed++
            }
        }
    }
}

/** Reverse snap. */
class Reverser(private val volumes: List<String>, private val batch: SnapBatch) : Job {
    @Volatile private var done = 0
    override fun cancel() {}
    override fun status(r: Resources): String =
        r.getString(R.string.status_reverse, NumberFormat.getIntegerInstance().format(done))

    fun run(): List<Pair<String, String>> = Dust.restore(volumes, batch) { done = it }
}

/** Sweeping the dust: this is where space is actually freed. */
class Sweeper(private val volumes: List<String>, private val list: List<SnapBatch>) : Job {
    @Volatile private var cancelled = false
    @Volatile var count = 0
        private set
    @Volatile var bytes = 0L
        private set

    override fun cancel() { cancelled = true }
    override fun status(r: Resources): String =
        r.getString(R.string.status_sweep, NumberFormat.getIntegerInstance().format(count), Fmt.size(bytes))

    fun run() = Dust.sweep(volumes, list, { cancelled }) { count++; bytes += it }
}

/** Empties the system trash (.trashed-…) found during the scan, without listing it. */
class SysTrashEmptier(private val idx: FileIndex) : Job {
    @Volatile private var cancelled = false
    @Volatile var count = 0
        private set
    @Volatile var bytes = 0L
        private set
    val removedPaths = ArrayList<String>()

    override fun cancel() { cancelled = true }
    override fun status(r: Resources): String =
        r.getString(R.string.status_systrash, NumberFormat.getIntegerInstance().format(count), Fmt.size(bytes))

    fun run() {
        for (i in 0 until idx.count) {
            if (cancelled) return
            if (idx.flags[i] and F.SYS_TRASH == 0 || !idx.alive(i)) continue
            val path = idx.path(i)
            val f = File(path)
            if (f.delete() || !f.exists()) {
                idx.gone.set(i); count++; bytes += idx.sizes[i]; removedPaths.add(path)
            }
        }
    }

    companion object {
        fun stats(idx: FileIndex?): Pair<Int, Long> {
            if (idx == null) return 0 to 0L
            var n = 0
            var b = 0L
            for (i in 0 until idx.count) if (idx.flags[i] and F.SYS_TRASH != 0 && idx.alive(i)) { n++; b += idx.sizes[i] }
            return n to b
        }
    }
}
