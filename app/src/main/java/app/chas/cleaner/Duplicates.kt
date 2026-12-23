package app.chas.cleaner

import android.content.res.Resources
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.text.NumberFormat
import java.util.BitSet

class DupResult(
    val groupOf: IntArray,   // group of each file, -1 if it has no duplicates
    val keep: BitSet,        // the copy kept in each group
    val order: IntArray,     // members of all groups, grouped, with the kept copy first
    val groups: Int,
    val starts: IntArray,    // group g is order[starts[g] until starts[g + 1]]
    val ctimes: LongArray,   // change time of each file of order when it was read, or NO_CTIME
) {
    fun keeper(g: Int) = order[starts[g]]

    /**
     * Guard for a snap of [ids], asked on the snapping thread right before each move:
     * a duplicate may only go if some copy of its group that is not being snapped is still on
     * disk, and neither of them changed since they were compared (else they may no longer be
     * copies). Returns that surviving copy, or [MUST_STAY]. If the user chose every copy of a
     * group (they were warned), that is respected: [ALL_CHOSEN].
     */
    fun survivors(idx: FileIndex, ids: IntArray): (Int) -> Int {
        val sel = BitSet(idx.count)
        for (i in ids) sel.set(i)
        val byGroup = HashMap<Int, List<Int>>()
        return check@{ i ->
            val g = if (i < groupOf.size) groupOf[i] else -1
            if (g < 0) return@check ALL_CHOSEN
            val staying = byGroup.getOrPut(g) {
                (starts[g] until starts[g + 1]).map { order[it] }.filter { !sel.get(it) && idx.alive(it) }
            }
            if (staying.isEmpty()) return@check ALL_CHOSEN
            if (!idx.unchanged(i)) return@check MUST_STAY

            if (asCompared(idx, g, i)) {
                staying.firstOrNull { asCompared(idx, g, it) }?.let { return@check it }
            }
            // Only ctime changed (e.g. file restored from Dust or inode metadata touched):
            // verify bytes directly instead of forcing a full rescan.
            val iFile = File(idx.path(i))
            staying.firstOrNull { s ->
                idx.unchanged(s) && Dust.sameFileContent(File(idx.path(s)), iFile)
            } ?: MUST_STAY
        }
    }

    /**
     * True if file [i] of group [g] is still the one that was read. The change time also tells of
     * a file rewritten with its old date; where it isn't known, size and date have to do.
     */
    private fun asCompared(idx: FileIndex, g: Int, i: Int): Boolean {
        if (!idx.unchanged(i)) return false
        val known = ctimes[(starts[g] until starts[g + 1]).first { order[it] == i }]
        return known == NO_CTIME || changeTime(idx.path(i)) == known
    }

    /**
     * The same groups with the change times [now], by file. Those that weren't known stay so, and
     * one that can't be read now leaves the old one: not knowing would ask for less.
     */
    fun withCtimes(now: Map<Int, Long>): DupResult {
        val new = ctimes.copyOf()
        for (k in new.indices) if (new[k] != NO_CTIME) now[order[k]]?.let { if (it != NO_CTIME) new[k] = it }
        return DupResult(groupOf, keep, order, groups, starts, new)
    }

    /**
     * Unselects every member of the groups that lost one of the files [listed] so far, whichever
     * it was: with the copy that was to stay gone, what is still selected could be every copy left,
     * and nobody chose that.
     */
    fun unselectBroken(idx: FileIndex, listed: IntArray, selected: BitSet) {
        for (i in listed) {
            val g = groupOf[i]
            if (g < 0 || idx.alive(i)) continue
            for (k in starts[g] until starts[g + 1]) selected.clear(order[k])
        }
    }

    companion object {
        const val ALL_CHOSEN = -1
        const val MUST_STAY = -2
    }
}

/**
 * Duplicates in three steps, to read as little as possible from storage:
 * 1) same size (free, it is already in the index),
 * 2) partial fingerprint: first and last 32 KB,
 * 3) full SHA-256 hash, only for files still tied.
 * Fingerprints already in [prints] are not read from storage again.
 */
class DupFinder(private val idx: FileIndex, private val prints: Prints = Prints()) : Job {
    @Volatile private var cancelled = false
    @Volatile private var phase = R.string.phase_prepare
    @Volatile private var done = 0
    @Volatile private var total = 0

    override fun cancel() { cancelled = true }
    override fun status(r: Resources): String {
        val nf = NumberFormat.getIntegerInstance()
        return r.getString(R.string.status_dups, r.getString(phase), nf.format(done), nf.format(total))
    }

    private val buf = ByteArray(64 * 1024)
    private val md: MessageDigest = MessageDigest.getInstance("SHA-256")
    /** Taken right before each read. The last one of a file belongs to the read that covers it whole. */
    private val ctimes = LongArray(idx.count) { NO_CTIME }

    /** Saved scans keep what this decides: raise ScanStore.FORMAT when it changes. */
    companion object {
        fun eligible(idx: FileIndex, i: Int): Boolean {
            val f = idx.flags[i]
            if (!idx.alive(i) || idx.sizes[i] < 1024) return false
            if (f and F.DOTFILE != 0 || f and F.THUMB_CACHE != 0) return false
            // Hidden folders are skipped, WhatsApp's .Statuses excepted on purpose (viewed statuses).
            if (f and F.HIDDEN_DIR != 0 && f and F.WA_STATUS == 0) return false
            if (f and F.WA != 0) return f and F.WA_MEDIA != 0     // never WhatsApp databases or backups
            if (f and F.APPDIR != 0) return f and F.TELEGRAM != 0  // other apps' data: only Telegram's media
            return true
        }
    }

    private fun eligible(i: Int): Boolean = Companion.eligible(idx, i)

    private fun readPartial(path: String, size: Long): ByteArray? = try {
        md.reset()
        RandomAccessFile(path, "r").use { raf ->
            if (raf.length() != size) return null   // changed since the scan
            if (size <= 64 * 1024) {
                raf.readFully(buf, 0, size.toInt()); md.update(buf, 0, size.toInt())
            } else {
                raf.readFully(buf, 0, 32 * 1024); md.update(buf, 0, 32 * 1024)
                raf.seek(size - 32 * 1024)
                raf.readFully(buf, 0, 32 * 1024); md.update(buf, 0, 32 * 1024)
            }
        }
        md.digest()
    } catch (e: Exception) { null }

    private fun readFull(path: String, size: Long): ByteArray? = try {
        md.reset()
        var total = 0L
        FileInputStream(path).use { s ->
            while (true) {
                if (cancelled) return null
                val r = s.read(buf)
                if (r < 0) break
                md.update(buf, 0, r)
                total += r
            }
        }
        if (total != size) null else md.digest()   // changed since the scan
    } catch (e: Exception) { null }

    private fun partial(i: Int): ByteArray? {
        val path = idx.path(i)
        val size = idx.sizes[i]
        ctimes[i] = prints.ctime(path)
        return prints.partial(prints.key(path, size, idx.mtimes[i], ctimes[i])) { readPartial(path, size) }
    }

    private fun full(i: Int): ByteArray? {
        val path = idx.path(i)
        val size = idx.sizes[i]
        ctimes[i] = prints.ctime(path)
        return prints.full(prints.key(path, size, idx.mtimes[i], ctimes[i])) { readFull(path, size) }
    }

    private fun key(d: ByteArray): String = d.joinToString("") { "%02x".format(it) }

    /** Groups ids by a fingerprint; returns only groups with 2 or more. */
    private fun groupBy(ids: IntArray, hash: (Int) -> ByteArray?): List<IntArray> {
        val map = HashMap<String, MutableList<Int>>()
        for (i in ids) {
            if (cancelled) return emptyList()
            val h = hash(i)
            done++
            if (h != null) map.getOrPut(key(h)) { ArrayList(2) }.add(i)
        }
        return map.values.filter { it.size >= 2 }.map { it.toIntArray() }
    }

    /**
     * Which copy to keep: the camera one, then the one not from WhatsApp or Downloads, then the oldest.
     * Never one that its app deletes by itself (viewed statuses, Telegram's own folder), unless all are.
     * Saved scans keep what this decides: raise ScanStore.FORMAT when it changes.
     */
    private fun score(i: Int): Long {
        val f = idx.flags[i]
        val temporary = f and F.WA_STATUS != 0 || (f and F.TELEGRAM != 0 && f and F.APPDIR != 0)
        var s = 0L
        if (!temporary) s += 16
        if (f and F.CAMERA != 0) s += 8
        if (f and F.WA == 0) s += 4
        if (f and F.DOWNLOAD == 0) s += 1
        // on equal score, the oldest wins
        return (s shl 44) + ((1L shl 43) - (idx.mtimes[i] / 1000).coerceIn(0, (1L shl 43) - 1))
    }

    fun run(): DupResult? {
        // 1) by size
        val packed = LongArray(idx.count)
        var m = 0
        for (i in 0 until idx.count) if (eligible(i)) packed[m++] = (idx.sizes[i] shl 24) or i.toLong()
        val sorted = packed.copyOf(m)
        sorted.sort()

        val sameSize = ArrayList<IntArray>()
        var a = 0
        while (a < m) {
            val s = sorted[a] ushr 24
            var b = a + 1
            while (b < m && (sorted[b] ushr 24) == s) b++
            if (b - a >= 2) sameSize.add(IntArray(b - a) { (sorted[a + it] and 0xFFFFFF).toInt() })
            a = b
        }

        // 2) partial fingerprint
        phase = R.string.phase_compare
        done = 0
        total = sameSize.sumOf { it.size }
        val partialGroups = ArrayList<IntArray>()
        for (g in sameSize) {
            if (cancelled) return null
            partialGroups.addAll(groupBy(g) { partial(it) })
        }

        // 3) full hash only where the partial fingerprint doesn't cover the whole file
        phase = R.string.phase_verify
        done = 0
        total = partialGroups.sumOf { if (idx.sizes[it[0]] > 64 * 1024) it.size else 0 }
        val finalGroups = ArrayList<IntArray>()
        for (g in partialGroups) {
            if (cancelled) return null
            if (idx.sizes[g[0]] <= 64 * 1024) finalGroups.add(g)
            else finalGroups.addAll(groupBy(g) { full(it) })
        }

        // Cancelled during the last group: the result would lack it, and look complete.
        if (cancelled) return null

        // Result: sorted by wasted space
        finalGroups.sortByDescending { idx.sizes[it[0]] * (it.size - 1) }
        val groupOf = IntArray(idx.count) { -1 }
        val keep = BitSet(idx.count)
        val order = IntArray(finalGroups.sumOf { it.size })
        val starts = IntArray(finalGroups.size + 1)
        var o = 0
        finalGroups.forEachIndexed { gi, g ->
            starts[gi] = o
            val keeper = g.maxByOrNull { score(it) }!!
            keep.set(keeper)
            order[o++] = keeper
            for (i in g) {
                groupOf[i] = gi
                if (i != keeper) order[o++] = i
            }
        }
        starts[finalGroups.size] = o
        return DupResult(groupOf, keep, order, finalGroups.size, starts, LongArray(order.size) { ctimes[order[it]] })
    }
}
