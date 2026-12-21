package app.chas.cleaner

import android.content.res.Resources
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.FileWriter
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.text.NumberFormat

/** A snap kept in the dust: everything that vanished in one go. */
class SnapBatch(val id: Long, val label: String, val count: Int, val bytes: Long)

/**
 * The time by the phone's clock ([wall]), and by a counter nobody can change ([up], ms since
 * boot number [boot]) that only makes sense within the same boot.
 */
class Now(val wall: Long, val up: Long, val boot: Int)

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
    /** Added to the name of a snap folder once its automatic sweep starts: from then on it can't be undone. */
    const val SWEEPING = ".sweeping"
    /** First line of manifests whose paths are escaped (older manifests have plain paths). */
    private const val HEADER = "#chas-manifest 2"
    /** Longest file name the file systems Android uses accept, in UTF-8 bytes. */
    private const val NAME_MAX = 255
    private var lastId = 0L

    /**
     * A new batch id: its time, made unique so two snaps in the same millisecond (or after the
     * clock went back) never share a folder.
     */
    @Synchronized
    fun newBatchId(volumes: List<String>): Long {
        var id = maxOf(System.currentTimeMillis(), lastId + 1)
        while (volumes.any { File(root(it), id.toString()).exists() }) id++
        lastId = id
        return id
    }

    /** Escapes the characters that would break a manifest line. */
    fun escape(s: String): String {
        if (s.none { it == '\\' || it == '\t' || it == '\n' || it == '\r' }) return s
        val b = StringBuilder(s.length + 8)
        for (c in s) when (c) {
            '\\' -> b.append("\\\\")
            '\t' -> b.append("\\t")
            '\n' -> b.append("\\n")
            '\r' -> b.append("\\r")
            else -> b.append(c)
        }
        return b.toString()
    }

    fun unescape(s: String): String {
        if ('\\' !in s) return s
        val b = StringBuilder(s.length)
        var k = 0
        while (k < s.length) {
            val c = s[k++]
            if (c != '\\' || k == s.length) { b.append(c); continue }
            when (val e = s[k++]) {
                't' -> b.append('\t')
                'n' -> b.append('\n')
                'r' -> b.append('\r')
                else -> b.append(e)
            }
        }
        return b.toString()
    }

    /** [prefix] + [name], dropping characters from the start of the name if it would be too long. */
    fun fitName(prefix: String, name: String): String {
        var n = name
        while (n.isNotEmpty() && (prefix + n).toByteArray(Charsets.UTF_8).size > NAME_MAX) n = n.substring(n.offsetByCodePoints(0, 1))
        return prefix + n
    }

    /**
     * [path] with the characters Android 11+ refuses in new names replaced by "_". Files from
     * older versions may still have them, and can be moved away but not back.
     */
    private fun legalPath(path: String) =
        String(CharArray(path.length) { val c = path[it]; if (c in "\"*:<>?\\|" || c.code < 0x20 || c.code == 0x7F) '_' else c })

    /** Moves [src] back to [orig], or to the closest name Android accepts. Returns where it ended up, or null. */
    private fun moveBack(src: File, orig: File, move: (Path, Path) -> Unit): File? {
        moveTo(src, orig, move)?.let { return it }
        val legal = legalPath(orig.path)
        return if (legal == orig.path) null else moveTo(src, File(legal), move)
    }

    /**
     * Moves [src] to [orig] without ever replacing a file: if the name is taken it tries
     * restored_<name>, restored_2_<name>, … Returns where it ended up, or null.
     */
    private fun moveTo(src: File, orig: File, move: (Path, Path) -> Unit): File? {
        val parent = orig.parentFile ?: return null
        parent.mkdirs()
        for (n in 0 until 100) {
            val dst = when (n) {
                0 -> orig
                1 -> File(parent, fitName("restored_", orig.name))
                else -> File(parent, fitName("restored_${n}_", orig.name))
            }
            try {
                move(src.toPath(), dst.toPath())
                return dst
            } catch (e: FileAlreadyExistsException) {
                continue
            } catch (e: Exception) {
                return null
            }
        }
        return null
    }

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

    /**
     * Writes a snap into the dust. Each file is stored under its sequence number (so long names
     * never overflow), and its manifest line is on disk before the file moves: if the app is
     * killed mid-snap, every file already in the dust can still be brought back.
     */
    class Writer(
        private val volumes: List<String>,
        val id: Long,
        private val label: String,
        private val now: Now? = null,
        private val open: (File) -> java.io.Writer = { FileWriter(it, true) },
    ) : Closeable {
        private val writers = HashMap<String, BufferedWriter>()
        /** Volumes whose manifest failed (disk full): its last line may be cut, so nothing else goes there. */
        private val broken = HashSet<String>()
        private val counts = HashMap<String, LongArray>()
        private var seq = 0

        fun move(f: File, size: Long): Boolean {
            val vol = volumes.firstOrNull { f.path.startsWith("$it/") } ?: return false
            if (vol in broken) return false
            val dir = File(root(vol), id.toString())
            return try {
                if (!dir.isDirectory) {
                    if (!dir.mkdirs()) return false
                    try { File(root(vol), NOMEDIA).createNewFile() } catch (e: Exception) { }
                }
                val stored = (seq++).toString()
                val w = writers.getOrPut(vol) {
                    BufferedWriter(open(File(dir, MANIFEST))).apply { write(HEADER); write("\n") }
                }
                w.write(stored); w.write("\t"); w.write(escape(f.path)); w.write("\n")
                w.flush()
                // A line whose file never moved is skipped when restoring.
                if (!f.renameTo(File(dir, stored))) return false
                val c = counts.getOrPut(vol) { LongArray(2) }
                c[0]++; c[1] += size
                true
            } catch (e: Exception) { broken.add(vol); false }
        }

        override fun close() {
            writers.values.forEach { try { it.close() } catch (e: Exception) { } }
            for ((vol, c) in counts) {
                try {
                    File(File(root(vol), id.toString()), META)
                        .writeText("label=${label.replace('\n', ' ').replace('\r', ' ')}\ncount=${c[0]}\nbytes=${c[1]}\n" +
                            if (now != null) "boot=${now.boot}\nup=${now.up}\n" else "")
                } catch (e: Exception) { }
            }
        }
    }

    /** True if the snap folder still holds files of the user (not just our bookkeeping). */
    private fun hasUserFiles(d: File): Boolean = try {
        Files.newDirectoryStream(d.toPath()).use { ds ->
            ds.any { val n = it.fileName.toString(); n != MANIFEST && n != META && n != NOMEDIA }
        }
    } catch (e: Exception) { true }

    /**
     * Reverse snap: moves each file back to its original path.
     * Returns pairs (original path, path where it ended up).
     * Synchronized, like [claimOld]: the automatic sweep can't take a batch that is coming back.
     */
    @Synchronized
    fun restore(
        volumes: List<String>,
        b: SnapBatch,
        move: (Path, Path) -> Unit = { src, dst -> Files.move(src, dst) },   // no REPLACE_EXISTING: fails if dst exists
        progress: (Int) -> Unit,
    ): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        for (d in dirsOf(volumes, b)) {
            val manifest = File(d, MANIFEST)
            if (!manifest.exists()) continue
            var pending = false
            var escaped = false
            var first = true
            manifest.forEachLine { line ->
                if (first) {
                    first = false
                    if (line == HEADER) { escaped = true; return@forEachLine }
                }
                val tab = line.indexOf('\t')
                if (tab <= 0) return@forEachLine
                // Older manifests store "<seq>_<name>" and plain paths; both still restore.
                val src = File(d, line.substring(0, tab))
                val orig = line.substring(tab + 1).let { if (escaped) unescape(it) else it }
                if (!src.exists()) return@forEachLine
                val dst = moveBack(src, File(orig), move)
                if (dst != null) { out.add(orig to dst.path); progress(out.size) }
                else pending = true
            }
            // Kept as it is if anything is left: lines of files that are back are skipped next time.
            if (!pending) manifest.delete()
            File(d, META).delete()   // recomputed by counting if anything is left
            // Only drop the folder once nothing of the user's is left in it.
            if (!hasUserFiles(d)) {
                File(d, NOMEDIA).delete()
                d.delete()
            }
        }
        return out
    }

    /** Sweeps (really deletes) the given snaps, as a stream. */
    fun sweep(volumes: List<String>, list: List<SnapBatch>, cancelled: () -> Boolean, onFile: (Long) -> Unit) {
        for (b in list) {
            for (d in dirsOf(volumes, b)) {
                if (cancelled()) return
                sweepDir(d, cancelled, onFile)
            }
        }
    }

    private fun sweepDir(d: File, cancelled: () -> Boolean, onFile: (Long) -> Unit) {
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

    /**
     * How long ago the snap in [d] was made. Within the same boot it is measured with the
     * counter, so changing the phone's clock doesn't age it; after a reboot, by date.
     */
    private fun age(d: File, id: Long, now: Now): Long {
        val m = meta(File(d, META))
        val up = m["up"]?.toLongOrNull()
        return if (up != null && now.boot > 0 && m["boot"]?.toIntOrNull() == now.boot) now.up - up else now.wall - id
    }

    /**
     * Takes the snaps older than KEEP_DAYS days out of the history, in one step each, so that
     * undo never finds one half swept. Includes those of an automatic sweep that was interrupted.
     */
    @Synchronized
    private fun claimOld(volumes: List<String>, now: Now): List<File> {
        val out = ArrayList<File>()
        for (v in volumes) for (d in root(v).listFiles() ?: continue) {
            if (d.name.endsWith(SWEEPING)) { out.add(d); continue }
            val id = d.name.toLongOrNull() ?: continue
            if (!d.isDirectory || age(d, id, now) <= KEEP_DAYS * 86_400_000L) continue
            val claimed = File(d.parentFile, d.name + SWEEPING)
            if (d.renameTo(claimed)) out.add(claimed)
        }
        return out
    }

    /** Automatically sweeps snaps older than KEEP_DAYS days. */
    fun sweepOld(volumes: List<String>, now: Now): Pair<Int, Long> {
        var n = 0
        var b = 0L
        for (d in claimOld(volumes, now)) sweepDir(d, { false }) { n++; b += it }
        return n to b
    }
}

// ------------------------------------------------------------------ jobs

/**
 * Snap: moves the selection into the dust. [mayMove], when given, is asked right before each
 * file moves (on this background thread), e.g. to check that a duplicate's original is still there.
 * The index is not touched here: [moved] is applied on the main thread once the job is done.
 */
class Snapper(
    private val idx: FileIndex,
    private val ids: IntArray,
    private val volumes: List<String>,
    private val label: String,
    private val now: Now?,
    private val mayMove: ((Int) -> Boolean)? = null,
) : Job {
    var batchId = 0L
        private set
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
        batchId = Dust.newBatchId(volumes)
        Dust.Writer(volumes, batchId, label, now).use { w ->
            for (i in ids) {
                if (cancelled) break
                done++
                if (!idx.alive(i)) continue
                if (mayMove != null && !mayMove.invoke(i)) { failed++; continue }
                val path = idx.path(i)
                if (w.move(File(path), idx.sizes[i])) {
                    ok++; bytes += idx.sizes[i]; moved.add(i); removedPaths.add(path)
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
    /** Files no longer on disk; applied to the index on the main thread once the job is done. */
    val removed = ArrayList<Int>()

    override fun cancel() { cancelled = true }
    override fun status(r: Resources): String =
        r.getString(R.string.status_systrash, NumberFormat.getIntegerInstance().format(count), Fmt.size(bytes))

    fun run() {
        for (i in 0 until idx.count) {
            if (cancelled) return
            if (idx.flags[i] and F.SYS_TRASH == 0 || !idx.alive(i)) continue
            val path = idx.path(i)
            val f = File(path)
            if (f.delete()) {
                count++; bytes += idx.sizes[i]
            } else if (f.exists()) continue
            // deleted now, or already gone (only what was really deleted counts as freed)
            removed.add(i); removedPaths.add(path)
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
