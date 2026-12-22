package app.chas.cleaner

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest

/** What the header of an image says, and whether it is [tooBigToDecode]. */
class Shape(val w: Int, val h: Int, val tooBig: Boolean)

/** What was read from each file, by path, size and date. [dir] null: memory only. One thread at a time. */
class Prints(private val dir: File? = null) {
    /** Two longs, not the path: tens of thousands of them must fit easily in memory. */
    data class Key(val a: Long, val b: Long)

    private class Entry {
        var partial: ByteArray? = null
        var full: ByteArray? = null
        var shape: Shape? = null
        var look: Int? = null
        var asked = false   // since load(): the others are not saved
    }

    private val map = HashMap<Key, Entry>()
    private val md = MessageDigest.getInstance("SHA-256")

    fun key(path: String, size: Long, mtime: Long): Key {
        // Size and date first, with a fixed length: they can't run into the path.
        md.update(ByteBuffer.allocate(16).putLong(size).putLong(mtime).array())
        val d = ByteBuffer.wrap(md.digest(path.toByteArray(Charsets.UTF_8)))
        return Key(d.long, d.long)
    }

    fun partial(k: Key, read: () -> ByteArray?): ByteArray? = known(k, { it.partial }, { e, v -> e.partial = v }, read)
    fun full(k: Key, read: () -> ByteArray?): ByteArray? = known(k, { it.full }, { e, v -> e.full = v }, read)
    fun shape(k: Key, read: () -> Shape?): Shape? = known(k, { it.shape }, { e, v -> e.shape = v }, read)
    fun look(k: Key, read: () -> Int?): Int? = known(k, { it.look }, { e, v -> e.look = v }, read)

    /** The known value, or else what [read] gives, remembered unless it is null. */
    private fun <T : Any> known(k: Key, get: (Entry) -> T?, set: (Entry, T) -> Unit, read: () -> T?): T? {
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
        map.clear()
        val read = readChecked(d, FILE, FORMAT) { inp ->
            HashMap<Key, Entry>().apply {
                repeat(inp.readInt()) { put(Key(inp.readLong(), inp.readLong()), readEntry(inp)) }
            }
        }
        if (read != null) map.putAll(read)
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
