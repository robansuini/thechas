package app.chas.cleaner

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.BitSet

/** A finished scan, as it is kept between sessions. */
class SavedScan(
    val index: FileIndex,
    val dups: DupResult,
    val memes: MemeResult,
    val scannedAt: Long,
    val similar: SimilarResult? = null,
)

/** Keeps the last scan in one file. */
object ScanStore {
    const val FILE = "scan.bin"
    /**
     * Raise it when the layout or meaning changes, and migrate previous formats in [load] whenever
     * possible so minor updates don't discard the user's scan.
     */
    const val FORMAT = 3

    /** [gone] is a copy of the index's own set, taken by the caller. False if it failed; it never throws. */
    fun save(dir: File, scan: SavedScan, gone: BitSet): Boolean = writeChecked(dir, FILE, FORMAT) { out ->
        out.writeLong(scan.scannedAt)
        scan.index.write(out, gone)
        // The rest of the duplicates follows from these three.
        out.writeInts(scan.dups.order)
        out.writeInts(scan.dups.starts)
        out.writeLongs(scan.dups.ctimes)
        out.writeBits(scan.memes.sure)
        out.writeBits(scan.memes.maybe)
        val sim = scan.similar
        out.writeBoolean(sim != null)
        if (sim != null) {
            out.writeInts(sim.order)
            out.writeInts(sim.starts)
        }
    }

    /** Null if there is none, it is damaged or it is in an unsupported format. Migrates v1/v2 → v3. */
    fun load(dir: File): SavedScan? = readCheckedVersioned(dir, FILE) { format, inp ->
        if (format !in 1..FORMAT) return@readCheckedVersioned null
        val scannedAt = inp.readLong()
        val index = FileIndex.read(inp)
        val dups = dups(index.count, inp.readInts(), inp.readInts(), inp.readLongs())
        val memes = when (format) {
            1 -> MemeResult(inp.readBits(), BitSet())
            else -> MemeResult(inp.readBits(), inp.readBits())
        }
        val similar = if (format >= 3 && inp.readBoolean()) {
            similar(index.count, inp.readInts(), inp.readInts())
        } else null
        // Stickers have their own section; strip them from older saved scans without forcing a rescan.
        for (i in 0 until index.count) {
            if (index.flags[i] and F.WA_STICKERS != 0) {
                memes.sure.clear(i)
                memes.maybe.clear(i)
            }
        }
        SavedScan(index, dups, memes, scannedAt, similar)
    }

    private fun similar(count: Int, order: IntArray, starts: IntArray): SimilarResult {
        val groups = starts.size - 1
        val groupOf = IntArray(count) { -1 }
        val keep = BitSet(count)
        for (g in 0 until groups) {
            keep.set(order[starts[g]])
            for (k in starts[g] until starts[g + 1]) groupOf[order[k]] = g
        }
        return SimilarResult(groupOf, keep, order, groups, starts)
    }

    private fun dups(count: Int, order: IntArray, starts: IntArray, ctimes: LongArray): DupResult {
        val groups = starts.size - 1
        val groupOf = IntArray(count) { -1 }
        val keep = BitSet(count)
        for (g in 0 until groups) {
            keep.set(order[starts[g]])   // the kept copy is the first of each group
            for (k in starts[g] until starts[g + 1]) groupOf[order[k]] = g
        }
        return DupResult(groupOf, keep, order, groups, starts, ctimes)
    }
}

// Arrays go with their length first, one value at a time: no object per file.

internal fun DataOutputStream.writeInts(a: IntArray) {
    writeInt(a.size)
    for (v in a) writeInt(v)
}

internal fun DataInputStream.readInts() = IntArray(readInt()) { readInt() }

internal fun DataOutputStream.writeLongs(a: LongArray) {
    writeInt(a.size)
    for (v in a) writeLong(v)
}

internal fun DataInputStream.readLongs() = LongArray(readInt()) { readLong() }

internal fun DataOutputStream.writeBits(b: BitSet) = writeLongs(b.toLongArray())

internal fun DataInputStream.readBits(): BitSet = BitSet.valueOf(readLongs())
