package app.chas.cleaner

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.BitSet

/** A finished scan, as it is kept between sessions. */
class SavedScan(val index: FileIndex, val dups: DupResult, val memes: BitSet, val scannedAt: Long)

/** Keeps the last scan in one file. */
object ScanStore {
    const val FILE = "scan.bin"
    /**
     * Raise it when the layout or the meaning of the flags changes, or what decides the saved
     * result: DupFinder's eligible and score, and the meme scoring. Older scans are then dropped.
     */
    const val FORMAT = 1

    /** [gone] is a copy of the index's own set, taken by the caller. False if it failed; it never throws. */
    fun save(dir: File, scan: SavedScan, gone: BitSet): Boolean = writeChecked(dir, FILE, FORMAT) { out ->
        out.writeLong(scan.scannedAt)
        scan.index.write(out, gone)
        // The rest of the duplicates follows from these three.
        out.writeInts(scan.dups.order)
        out.writeInts(scan.dups.starts)
        out.writeLongs(scan.dups.ctimes)
        out.writeBits(scan.memes)
    }

    /** Null if there is none, it is damaged or it is in another format. */
    fun load(dir: File): SavedScan? = readChecked(dir, FILE, FORMAT) { inp ->
        val scannedAt = inp.readLong()
        val index = FileIndex.read(inp)
        val dups = dups(index.count, inp.readInts(), inp.readInts(), inp.readLongs())
        SavedScan(index, dups, inp.readBits(), scannedAt)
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
