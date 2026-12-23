package app.chas.cleaner

import android.content.res.Resources
import java.io.BufferedWriter
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.FileWriter
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.text.NumberFormat

/** A snap kept in the dust: everything that vanished in one go. */
class SnapBatch(val id: Long, val label: String, val count: Int, val bytes: Long)

/** One file still kept inside a dust snap folder. */
class DustItem(
    val storedPath: String,
    val origPath: String,
    val size: Long,
    val mtime: Long,
    val kept: String?,
) {
    val name: String get() = origPath.substringAfterLast('/')
    val dir: String get() = origPath.substringBeforeLast('/')
    val flags: Int get() = Classifier.fileFlags(name)
}

/**
 * The time by the phone's clock ([wall]), and by a counter nobody can change ([up], ms since
 * boot number [boot]) that only makes sense within the same boot. [autoTime]: the phone sets
 * its clock from the network, so the date can be trusted.
 */
class Now(val wall: Long, val up: Long, val boot: Int, val autoTime: Boolean = true)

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
    private const val META_TMP = "snap.meta.tmp"
    private const val NOMEDIA = ".nomedia"
    /** Our own files in a snap folder; anything else there is the user's. */
    private val OURS = setOf(MANIFEST, META, META_TMP, NOMEDIA)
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

    /** Moves the snaps from the folder of the app's previous name, so they stay reversible. */
    @Synchronized
    fun migrate(volumes: List<String>) {
        for (v in volumes) {
            val old = File(v, PREVIOUS_DIR)
            val new = root(v)
            if (!old.isDirectory || !new.exists() && old.renameTo(new)) continue
            for (d in old.listFiles() ?: continue) {
                var id = d.name.toLongOrNull()
                if (id == null) { if (d.name == NOMEDIA) d.delete(); continue }
                while (File(new, id.toString()).exists()) id++
                d.renameTo(File(new, id.toString()))
            }
            old.delete()   // only if nothing is left in it
        }
    }

    private fun root(vol: String) = File(vol, DIR)

    private fun meta(f: File): Map<String, String> = try {
        if (f.length() > 64 * 1024) emptyMap()   // not one of ours
        else f.readLines().mapNotNull { l -> l.indexOf('=').takeIf { it > 0 }?.let { l.substring(0, it) to l.substring(it + 1) } }.toMap()
    } catch (e: Exception) { emptyMap() }

    /** Replaces the meta file of a snap in one step. */
    private fun writeMeta(d: File, m: Map<String, Any>): Boolean = try {
        val tmp = File(d, META_TMP)
        tmp.writeText(m.entries.joinToString("") { "${it.key}=${it.value}\n" })
        tmp.renameTo(File(d, META))
    } catch (e: Exception) { false }

    /** Counts a directory as a stream, without listing it all in memory. */
    private fun countDir(d: File): Pair<Int, Long> {
        var n = 0
        var b = 0L
        try {
            Files.newDirectoryStream(d.toPath()).use { ds ->
                for (p in ds) {
                    if (p.fileName.toString() in OURS) continue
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

        /** [kept]: the copy that stays, when [f] goes for being a duplicate. See [keptCopiesAreIntact]. */
        fun move(f: File, size: Long, kept: String? = null): Boolean {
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
                w.write(stored); w.write("\t"); w.write(escape(f.path))
                if (kept != null) { w.write("\t"); w.write(escape(kept)) }
                w.write("\n")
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
                            if (now != null) "boot=${now.boot}\nup=${now.up}\nauto=${if (now.autoTime) 1 else 0}\n" else "")
                } catch (e: Exception) { }
            }
        }
    }

    /** True if the snap folder still holds files of the user (not just our bookkeeping). */
    private fun hasUserFiles(d: File): Boolean = try {
        Files.newDirectoryStream(d.toPath()).use { ds ->
            ds.any { it.fileName.toString() !in OURS }
        }
    } catch (e: Exception) { true }

    /** A line of a manifest: the stored file, its original path and, for a duplicate, the copy that was kept. */
    private class Entry(val stored: File, val orig: String, val kept: String?)

    /** Reads the manifest of the snap in [d], skipping lines that are cut or point outside its volume. */
    private fun entries(d: File, each: (Entry) -> Unit) {
        val vol = "${d.parentFile!!.parent}/"
        var escaped = false
        var first = true
        File(d, MANIFEST).forEachLine { line ->
            if (first) {
                first = false
                if (line == HEADER) { escaped = true; return@forEachLine }
            }
            val tab = line.indexOf('\t')
            if (tab <= 0) return@forEachLine
            // Older manifests store "<seq>_<name>" and plain paths; both still restore.
            val stored = line.substring(0, tab)
            val rest = line.substring(tab + 1)
            val paths = if (escaped) rest.split('\t').map(::unescape) else listOf(rest)
            if ('/' in stored || !paths[0].startsWith(vol) || ".." in paths[0].split('/')) return@forEachLine
            each(Entry(File(d, stored), paths[0], paths.getOrNull(1)))
        }
    }

    /** Lists the files still present inside snap batch [b]. Reads the manifest on disk. */
    fun items(volumes: List<String>, b: SnapBatch): List<DustItem> {
        val out = ArrayList<DustItem>()
        for (d in dirsOf(volumes, b)) {
            if (!File(d, MANIFEST).exists()) continue
            try {
                entries(d) { e ->
                    if (!e.stored.isFile) return@entries
                    out.add(DustItem(e.stored.path, e.orig, e.stored.length(), e.stored.lastModified(), e.kept))
                }
            } catch (_: Exception) { }
        }
        return out
    }

    /**
     * Reverse snap: moves each file back to its original path (or only those in [onlyStored], if given).
     * Returns pairs (original path, path where it ended up). [onDuplicate] gets each file that
     * went as a duplicate with a kept copy, once it is back at its original path.
     * Synchronized, like [claim]: the automatic sweep can't take a batch that is coming back.
     */
    @Synchronized
    fun restore(
        volumes: List<String>,
        b: SnapBatch,
        move: (Path, Path) -> Unit = { src, dst -> Files.move(src, dst) },   // no REPLACE_EXISTING: fails if dst exists
        onDuplicate: (String) -> Unit = {},
        onlyStored: Set<String>? = null,
        progress: (Int) -> Unit,
    ): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        for (d in dirsOf(volumes, b)) {
            if (!File(d, MANIFEST).exists()) continue
            entries(d) { e ->
                if (onlyStored != null && e.stored.path !in onlyStored) return@entries
                if (!e.stored.exists()) return@entries
                val dst = moveBack(e.stored, File(e.orig), move)
                if (dst != null) {
                    if (e.kept != null && dst.path == e.orig) onDuplicate(e.orig)
                    out.add(e.orig to dst.path)
                    progress(out.size)
                }
            }
            // Counted again if anything is left
            if (!writeMeta(d, meta(File(d, META)) - "count" - "bytes")) File(d, META).delete()
            // Only drop the folder and its manifest once nothing of the user's is left in it: the
            // lines of files that are back are skipped next time.
            if (!hasUserFiles(d)) {
                for (n in OURS) File(d, n).delete()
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
                    val len = f.length()
                    if (f.delete() && f.name !in OURS) onFile(len)
                }
            }
        } catch (e: Exception) { }
        d.delete()
    }

    /**
     * How long ago the snap in [d] was made. Within the same boot it is measured with the
     * counter, so changing the phone's clock doesn't age it. After a reboot, by date if the
     * phone kept its own clock then and now. If it is set by hand, only the time the phone has
     * surely been on since then counts, and it is noted down here: that sweeps late, never early.
     */
    @Synchronized
    private fun age(d: File, id: Long, now: Now): Long {
        val m = meta(File(d, META))
        val up = m["up"]?.toLongOrNull()
        val proven = m["proven"]?.toLongOrNull() ?: 0L
        val sameBoot = up != null && now.boot > 0 && m["boot"]?.toIntOrNull() == now.boot
        val sure = when {
            up == null -> 0L
            sameBoot -> proven + now.up - up
            else -> proven + now.up   // all of this boot came after the snap
        }
        if (now.autoTime && m["auto"] != "0") return if (sameBoot) sure else now.wall - id
        if (now.boot <= 0 || !d.isDirectory) return 0
        writeMeta(d, m + mapOf("boot" to now.boot, "up" to now.up, "proven" to sure))
        return sure
    }

    internal fun sameFileContent(a: File, b: File): Boolean = try {
        var left = a.length()
        left == b.length() && DataInputStream(a.inputStream()).use { x ->
            DataInputStream(b.inputStream()).use { y ->
                val p = ByteArray(64 * 1024)
                val q = ByteArray(64 * 1024)
                while (left > 0) {
                    val n = minOf(left, p.size.toLong()).toInt()
                    x.readFully(p, 0, n); y.readFully(q, 0, n)
                    for (k in 0 until n) if (p[k] != q[k]) return false
                    left -= n
                }
                true
            }
        }
    } catch (e: Exception) { false }

    /**
     * True if every duplicate in the snap still has its kept copy, byte for byte. If one was
     * deleted or changed since, the dust may hold the last good copy: only the user may sweep it.
     */
    private fun keptCopiesAreIntact(d: File): Boolean {
        var ok = true
        try {
            entries(d) { e -> if (ok && e.kept != null && e.stored.exists()) ok = sameFileContent(e.stored, File(e.kept)) }
        } catch (e: java.io.FileNotFoundException) {   // no manifest: nothing to compare
        } catch (e: Exception) { ok = false }
        return ok
    }

    /** Takes a snap out of the history in one step, so that undo never finds it half swept. */
    @Synchronized
    private fun claim(d: File): File? = File(d.parentFile, d.name + SWEEPING).takeIf { d.renameTo(it) }

    /**
     * Automatically sweeps snaps older than KEEP_DAYS days, and finishes any automatic sweep that
     * was interrupted.
     */
    fun sweepOld(volumes: List<String>, now: Now): Pair<Int, Long> {
        var n = 0
        var b = 0L
        for (v in volumes) for (d in root(v).listFiles() ?: continue) {
            val claimed = if (d.name.endsWith(SWEEPING)) d else {
                val id = d.name.toLongOrNull() ?: continue
                if (!d.isDirectory || age(d, id, now) <= KEEP_DAYS * 86_400_000L || !keptCopiesAreIntact(d)) continue
                claim(d) ?: continue
            }
            sweepDir(claimed, { false }) { n++; b += it }
        }
        return n to b
    }
}

// ------------------------------------------------------------------ jobs

/**
 * Snap: moves the selection into the dust. [survivor], given for duplicates, is asked right
 * before each file moves (on this background thread): see [DupResult.survivors].
 * The index is not touched here: [moved] is applied on the main thread once the job is done.
 */
class Snapper(
    private val idx: FileIndex,
    private val ids: IntArray,
    private val volumes: List<String>,
    private val label: String,
    private val now: Now?,
    private val survivor: ((Int) -> Int)? = null,
) : Job {
    var batchId = 0L
        private set
    @Volatile private var cancelled = false
    @Volatile private var done = 0
    var ok = 0
        private set
    var failed = 0
        private set
    /** Files left alone because they, or the copies that were to stay, are not as the scan saw them. */
    var changed = 0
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
                val path = idx.path(i)
                // What the user chose is what the scan saw. A missing file just fails to move.
                if (!idx.unchanged(i) && File(path).exists()) { changed++; continue }
                val kept = survivor?.invoke(i) ?: DupResult.ALL_CHOSEN
                if (kept == DupResult.MUST_STAY) { changed++; continue }
                if (w.move(File(path), idx.sizes[i], if (kept >= 0) idx.path(kept) else null)) {
                    ok++; bytes += idx.sizes[i]; moved.add(i); removedPaths.add(path)
                } else failed++
            }
        }
    }
}

/** Reverse snap (whole [batch], or only [onlyStored] when restoring individual files). */
class Reverser(
    private val volumes: List<String>,
    private val batch: SnapBatch,
    private val onlyStored: Set<String>? = null,
) : Job {
    @Volatile private var done = 0
    override fun cancel() {}
    override fun status(r: Resources): String =
        r.getString(R.string.status_reverse, NumberFormat.getIntegerInstance().format(done))

    /**
     * New change times of the duplicates that are back, by path: moving a file changes it. Only
     * those that had a kept copy, because they were checked right before they went; for any other,
     * the new time could hide a real change.
     */
    val ctimes = HashMap<String, Long>()

    fun run(): List<Pair<String, String>> =
        Dust.restore(volumes, batch, onlyStored = onlyStored, onDuplicate = { ctimes[it] = changeTime(it) }) { done = it }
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

/** Empties the system trash (.trashed-…) found during the scan and older than [cutoff], without listing it. */
class SysTrashEmptier(private val idx: FileIndex, private val cutoff: Long) : Job {
    @Volatile private var cancelled = false
    @Volatile var count = 0
        private set
    @Volatile var bytes = 0L
        private set
    /** Files left alone because their size or date is not the scan's any more. */
    var changed = 0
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
            if (!matches(idx, i, cutoff)) continue
            val path = idx.path(i)
            val f = File(path)
            // Deleting is for good: never a file other than the one the scan saw.
            if (!idx.unchanged(i) && f.exists()) { changed++; continue }
            if (f.delete()) {
                count++; bytes += idx.sizes[i]
            } else if (f.exists()) continue
            // deleted now, or already gone (only what was really deleted counts as freed)
            removed.add(i); removedPaths.add(path)
        }
    }

    companion object {
        private fun matches(idx: FileIndex, i: Int, cutoff: Long) =
            idx.flags[i] and F.SYS_TRASH != 0 && idx.alive(i) && idx.mtimes[i] < cutoff

        fun stats(idx: FileIndex, cutoff: Long): Pair<Int, Long> {
            var n = 0
            var b = 0L
            for (i in 0 until idx.count) if (matches(idx, i, cutoff)) { n++; b += idx.sizes[i] }
            return n to b
        }
    }
}
