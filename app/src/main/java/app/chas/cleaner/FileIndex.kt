package app.chas.cleaner

import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes
import java.util.BitSet

/**
 * Bits describing each file. The low 4 bits are the type; the rest, where it comes from.
 * Saved scans keep these flags: raise ScanStore.FORMAT when they change.
 */
object F {
    const val KIND_MASK = 0xF
    const val K_OTHER = 0
    const val K_IMAGE = 1
    const val K_VIDEO = 2
    const val K_AUDIO = 3
    const val K_DOC = 4
    const val K_APK = 5
    const val K_ARCHIVE = 6
    const val K_GIF = 7

    const val WA = 1 shl 4
    const val WA_SENT = 1 shl 5
    const val WA_IMAGES = 1 shl 6
    const val WA_VIDEO = 1 shl 7
    const val WA_VOICE = 1 shl 8
    const val WA_AUDIO = 1 shl 9
    const val WA_DOCS = 1 shl 10
    const val WA_STICKERS = 1 shl 11
    const val WA_GIFS = 1 shl 12
    const val WA_STATUS = 1 shl 13
    const val WA_VNOTES = 1 shl 14
    const val SCREENSHOT = 1 shl 15
    const val DOWNLOAD = 1 shl 16
    const val TELEGRAM = 1 shl 17
    const val CAMERA = 1 shl 18
    const val HIDDEN_DIR = 1 shl 19
    const val THUMB_CACHE = 1 shl 20
    const val APPDIR = 1 shl 21      // inside /Android (app data)
    const val DOTFILE = 1 shl 22     // the file itself starts with "." (.nomedia, etc.)
    const val SYS_TRASH = 1 shl 23   // Android system trash (.trashed-…), e.g. Files by Google

    const val WA_MEDIA = WA_IMAGES or WA_VIDEO or WA_VOICE or WA_AUDIO or WA_DOCS or
        WA_STICKERS or WA_GIFS or WA_STATUS or WA_VNOTES

    fun kind(f: Int) = f and KIND_MASK
    fun isVisual(f: Int) = kind(f).let { it == K_IMAGE || it == K_VIDEO || it == K_GIF }
}

/**
 * Compact file index. Instead of one object per file, it keeps primitive
 * arrays and stores names as UTF-8 bytes in a single block.
 * 100,000 files take about 5-8 MB.
 */
class FileIndex {
    var count = 0
        private set
    val dirs = ArrayList<String>()
    private var dirFlagArr = IntArray(256)

    var dirOf = IntArray(4096)
        private set
    var flags = IntArray(4096)
        private set
    var sizes = LongArray(4096)
        private set
    var mtimes = LongArray(4096)
        private set
    private var nameOff = IntArray(4096)
    private var nameLen = IntArray(4096)
    private var pool = ByteArray(256 * 1024)
    private var poolLen = 0
    private var sealed = false

    /** Files already deleted or snapped. Sized when the scan finishes. */
    var gone = BitSet()
        private set

    fun addDir(path: String, f: Int): Int {
        if (dirs.size == dirFlagArr.size) dirFlagArr = dirFlagArr.copyOf(dirFlagArr.size * 2)
        dirFlagArr[dirs.size] = f
        dirs.add(path)
        return dirs.size - 1
    }

    fun dirFlags(d: Int) = dirFlagArr[d]

    fun add(dir: Int, name: String, size: Long, mtime: Long, f: Int) {
        if (count == sizes.size) grow()
        val bytes = name.toByteArray(Charsets.UTF_8)
        if (poolLen + bytes.size > pool.size) {
            pool = pool.copyOf(maxOf(pool.size * 2, poolLen + bytes.size))
        }
        System.arraycopy(bytes, 0, pool, poolLen, bytes.size)
        nameOff[count] = poolLen
        nameLen[count] = bytes.size
        poolLen += bytes.size
        dirOf[count] = dir
        flags[count] = f
        sizes[count] = size
        mtimes[count] = mtime
        count++
    }

    private fun grow() {
        val n = sizes.size * 2
        dirOf = dirOf.copyOf(n)
        flags = flags.copyOf(n)
        sizes = sizes.copyOf(n)
        mtimes = mtimes.copyOf(n)
        nameOff = nameOff.copyOf(n)
        nameLen = nameLen.copyOf(n)
    }

    /** Trims the arrays to their real size and prepares the deleted-files BitSet. */
    fun seal() {
        dirOf = dirOf.copyOf(count)
        flags = flags.copyOf(count)
        sizes = sizes.copyOf(count)
        mtimes = mtimes.copyOf(count)
        nameOff = nameOff.copyOf(count)
        nameLen = nameLen.copyOf(count)
        pool = pool.copyOf(poolLen)
        dirFlagArr = dirFlagArr.copyOf(dirs.size)
        gone = BitSet(maxOf(count, 1))
        sealed = true
    }

    fun name(i: Int) = String(pool, nameOff[i], nameLen[i], Charsets.UTF_8)
    fun dir(i: Int): String = dirs[dirOf[i]]
    fun path(i: Int) = dir(i) + "/" + name(i)
    fun alive(i: Int) = !gone.get(i)

    /** True if the file is still on disk just as the scan saw it (same size and date). */
    fun unchanged(i: Int): Boolean = try {
        val a = Files.readAttributes(Paths.get(path(i)), BasicFileAttributes::class.java)
        a.size() == sizes[i] && a.lastModifiedTime().toMillis() == mtimes[i]
    } catch (e: Exception) { false }

    /**
     * Files that are certainly not on disk now (one that can't be checked counts as present).
     * Slow: not for the main thread.
     */
    fun missing(): BitSet {
        val out = BitSet(count)
        for (i in 0 until count) {
            val absent = try { Files.notExists(Paths.get(path(i))) } catch (e: Exception) { false }
            if (absent) out.set(i)
        }
        return out
    }

    /** Replaces the set of files that are gone. */
    fun setGone(now: BitSet) { gone = now }

    /** [gone] comes apart, as a copy: the main thread may be changing this one's while it is written. */
    fun write(out: DataOutputStream, gone: BitSet) {
        check(sealed)
        out.writeInt(count)
        out.writeInt(dirs.size)
        for (d in dirs) out.writeUTF(d)
        out.writeInts(dirFlagArr)
        // The names as raw bytes, so that they come back exactly.
        out.writeInt(poolLen)
        out.write(pool)
        out.writeInts(nameOff)
        out.writeInts(nameLen)
        out.writeInts(dirOf)
        out.writeInts(flags)
        out.writeLongs(sizes)
        out.writeLongs(mtimes)
        out.writeBits(gone)
    }

    companion object {
        /** What [write] wrote, as a sealed index. */
        fun read(inp: DataInputStream): FileIndex {
            val idx = FileIndex()
            idx.count = inp.readInt()
            repeat(inp.readInt()) { idx.dirs.add(inp.readUTF()) }
            idx.dirFlagArr = inp.readInts()
            idx.poolLen = inp.readInt()
            idx.pool = ByteArray(idx.poolLen).also { inp.readFully(it) }
            idx.nameOff = inp.readInts()
            idx.nameLen = inp.readInts()
            idx.dirOf = inp.readInts()
            idx.flags = inp.readInts()
            idx.sizes = inp.readLongs()
            idx.mtimes = inp.readLongs()
            // Sized as seal() does, so that marking a file never moves it under a background reader.
            idx.gone = BitSet(maxOf(idx.count, 1)).apply { or(inp.readBits()) }
            idx.sealed = true
            return idx
        }
    }
}

/** Sorts indices by a numeric key without allocating objects (packs key and index into a Long). */
fun sortIds(ids: IntArray, desc: Boolean, key: (Int) -> Long): IntArray {
    val packed = LongArray(ids.size)
    for (k in ids.indices) {
        val v = key(ids[k]).coerceIn(0L, (1L shl 39) - 1)
        packed[k] = (v shl 24) or ids[k].toLong()
    }
    packed.sort()
    val out = IntArray(ids.size)
    for (k in packed.indices) {
        val p = if (desc) packed[packed.size - 1 - k] else packed[k]
        out[k] = (p and 0xFFFFFF).toInt()
    }
    return out
}

