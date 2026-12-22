package app.chas.cleaner

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** What the header of an image says, and whether it is [tooBigToDecode]. */
class Shape(val w: Int, val h: Int, val tooBig: Boolean)

/** Change time that is not known, or can't be trusted. */
const val NO_CTIME = Long.MIN_VALUE

/** The change time (ctime) of a file, in nanoseconds since 1970, or [NO_CTIME] if it can't be read. */
fun changeTime(path: String): Long = try {
    (Files.getAttribute(Paths.get(path), "unix:ctime", LinkOption.NOFOLLOW_LINKS) as FileTime).to(TimeUnit.NANOSECONDS)
} catch (e: Exception) { NO_CTIME }

/**
 * What was read from each file, by path, size, date and change time. [dir] null: memory only.
 * One thread at a time.
 *
 * The date alone is not enough: sync and restore tools rewrite a file and put its old date back,
 * and a stale fingerprint would call it a duplicate of what it no longer holds. Apps can't set
 * the change time (ctime).
 *
 * Nothing is remembered outside the folder [within] ("": anywhere), meant to be the phone's own
 * storage: FAT and exFAT, on most cards and USB drives, derive the change time from the date,
 * which an app can set.
 */
class Prints(private val dir: File? = null, private val within: String = "") {
    /** Two longs, not the path: tens of thousands of them must fit easily in memory. */
    data class Key(val a: Long, val b: Long)

    private class Entry {
        var partial: ByteArray? = null
        var full: ByteArray? = null
        var shape: Shape? = null
        var look: Int? = null
        var asked = false   // since load(): the others are not saved
    }

    private var map = HashMap<Key, Entry>()
    private val md = MessageDigest.getInstance("SHA-256")

    /** The change time of a file, or [NO_CTIME] outside [within]. */
    fun ctime(path: String): Long =
        if (within.isNotEmpty() && !path.startsWith("$within/")) NO_CTIME else changeTime(path)

    /** Null with no change time. Ask before reading the content, so a later change reads anew. */
    fun key(path: String, size: Long, mtime: Long, ctime: Long = ctime(path)): Key? {
        if (ctime == NO_CTIME) return null
        // The numbers first, with a fixed length: they can't run into the path.
        md.update(ByteBuffer.allocate(24).putLong(size).putLong(mtime).putLong(ctime).array())
        val d = ByteBuffer.wrap(md.digest(path.toByteArray(Charsets.UTF_8)))
        return Key(d.long, d.long)
    }

    fun partial(k: Key?, read: () -> ByteArray?): ByteArray? = known(k, { it.partial }, { e, v -> e.partial = v }, read)
    fun full(k: Key?, read: () -> ByteArray?): ByteArray? = known(k, { it.full }, { e, v -> e.full = v }, read)
    fun shape(k: Key?, read: () -> Shape?): Shape? = known(k, { it.shape }, { e, v -> e.shape = v }, read)
    fun look(k: Key?, read: () -> Int?): Int? = known(k, { it.look }, { e, v -> e.look = v }, read)

    /** The known value, or else what [read] gives, remembered unless it is null or there is no key. */
    private fun <T : Any> known(k: Key?, get: (Entry) -> T?, set: (Entry, T) -> Unit, read: () -> T?): T? {
        if (k == null) return read()
        val e = map[k]
        e?.asked = true
        if (e != null) get(e)?.let { return it }
        val v = read() ?: return null
        set(e ?: Entry().also { it.asked = true; map[k] = it }, v)
        return v
    }

    /** From [FILE]; leaves it empty if absent or damaged. */
    fun load() {
        val d = dir ?: return
        map = readChecked(d, FILE, FORMAT) { inp ->
            HashMap<Key, Entry>().apply {
                repeat(inp.readInt()) { put(Key(inp.readLong(), inp.readLong()), readEntry(inp)) }
            }
        } ?: HashMap()
    }

    /** Only what was asked for since load(), so deleted files drop out. False if nothing was written. */
    fun save(): Boolean {
        val d = dir ?: return false
        return writeChecked(d, FILE, FORMAT) { out ->
            out.writeInt(map.values.count { it.asked })
            for ((k, e) in map) if (e.asked) {
                out.writeLong(k.a)
                out.writeLong(k.b)
                writeEntry(out, e)
            }
        }
    }

    /** A byte saying which values follow, then those. */
    private fun writeEntry(out: DataOutputStream, e: Entry) {
        val partial = e.partial
        val full = e.full
        val shape = e.shape
        val look = e.look
        out.writeByte(
            (if (partial != null) PARTIAL else 0) or (if (full != null) FULL else 0) or
                (if (shape != null) SHAPE else 0) or (if (look != null) LOOK else 0)
        )
        if (partial != null) writeBytes(out, partial)
        if (full != null) writeBytes(out, full)
        if (shape != null) { out.writeInt(shape.w); out.writeInt(shape.h); out.writeBoolean(shape.tooBig) }
        if (look != null) out.writeInt(look)
    }

    private fun readEntry(inp: DataInputStream) = Entry().apply {
        val has = inp.readByte().toInt()
        if (has and PARTIAL != 0) partial = readBytes(inp)
        if (has and FULL != 0) full = readBytes(inp)
        if (has and SHAPE != 0) shape = Shape(inp.readInt(), inp.readInt(), inp.readBoolean())
        if (has and LOOK != 0) look = inp.readInt()
    }

    private fun writeBytes(out: DataOutputStream, b: ByteArray) { out.writeInt(b.size); out.write(b) }
    private fun readBytes(inp: DataInputStream) = ByteArray(inp.readInt()).also { inp.readFully(it) }

    companion object {
        const val FILE = "prints.bin"
        /** Bump it when the layout changes, or how a fingerprint, shape or look is worked out. */
        const val FORMAT = 1

        private const val PARTIAL = 1
        private const val FULL = 2
        private const val SHAPE = 4
        private const val LOOK = 8
    }
}
