package app.chas.cleaner

import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.CheckedOutputStream

private const val MAGIC = 0x43484153   // "CHAS"
private const val CRC_BYTES = 8

/**
 * Writes [name] in [dir] whole or not at all, with a [format] number and a checksum: a full disk
 * or a sudden close leaves the previous file as it was. False if it failed; it never throws.
 */
fun writeChecked(dir: File, name: String, format: Int, body: (DataOutputStream) -> Unit): Boolean {
    val tmp = File(dir, "$name.tmp")
    return try {
        FileOutputStream(tmp).use { file ->
            // The buffer goes first: adding to the checksum byte by byte is slow on Android.
            val sum = CheckedOutputStream(file, CRC32())
            val out = DataOutputStream(BufferedOutputStream(sum, 64 * 1024))
            out.writeInt(MAGIC)
            out.writeInt(format)
            body(out)
            out.flush()
            out.writeLong(sum.checksum.value)
            out.flush()
            file.fd.sync()
        }
        Files.move(tmp.toPath(), File(dir, name).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        true
    } catch (e: Throwable) {
        tmp.delete()
        false
    }
}

/** What [body] reads from a file of [writeChecked], or null if it is absent, damaged or in another format. */
fun <T> readChecked(dir: File, name: String, format: Int, body: (DataInputStream) -> T): T? =
    readCheckedVersioned(dir, name) { f, inp -> if (f == format) body(inp) else null }

/**
 * Like [readChecked], but passes the saved format number to [body] so minor updates can migrate
 * older files instead of throwing away previous scans or fingerprints.
 */
fun <T> readCheckedVersioned(dir: File, name: String, body: (Int, DataInputStream) -> T?): T? = try {
    val f = File(dir, name)
    // Checked whole before reading any of it: a damaged length could ask for gigabytes.
    if (!f.isFile || !intact(f)) null
    else DataInputStream(f.inputStream().buffered(64 * 1024)).use { inp ->
        if (inp.readInt() != MAGIC) null else body(inp.readInt(), inp)
    }
} catch (e: Throwable) { null }

private fun intact(f: File): Boolean {
    var left = f.length() - CRC_BYTES
    if (left < 0) return false
    val sum = CheckedInputStream(f.inputStream(), CRC32())
    DataInputStream(sum).use { inp ->
        val buf = ByteArray(64 * 1024)
        while (left > 0) {
            val n = inp.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
            if (n < 0) return false
            left -= n
        }
        val expected = sum.checksum.value
        return inp.readLong() == expected
    }
}
