package app.chas.cleaner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class CheckedFileTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun save(text: String, format: Int = 1) = writeChecked(tmp.root, "f.bin", format) { it.writeUTF(text) }
    private fun load(format: Int = 1) = readChecked(tmp.root, "f.bin", format) { it.readUTF() }
    private val file get() = File(tmp.root, "f.bin")

    @Test fun readsWhatWasWritten() {
        assertNull(load())
        assertTrue(save("one"))
        assertTrue(save("two"))
        assertEquals("two", load())
        assertEquals(listOf("f.bin"), tmp.root.list()!!.toList())
    }

    @Test fun damagedFilesAreNotRead() {
        save("some text")
        val good = file.readBytes()
        for (i in good.indices) {
            file.writeBytes(good.copyOf().also { it[i] = (it[i] + 1).toByte() })
            assertNull("byte $i", load())
        }
        for (n in good.indices) {
            file.writeBytes(good.copyOf(n))
            assertNull("cut at $n", load())
        }
        file.writeBytes(good + 0)
        assertNull(load())
    }

    @Test fun anotherFormatIsNotRead() {
        save("text", format = 2)
        assertNull(load(format = 1))
    }

    @Test fun aFailedWriteKeepsThePreviousFile() {
        save("previous")
        assertFalse(writeChecked(tmp.root, "f.bin", 1) { it.writeUTF("half"); throw IOException("disk full") })
        assertEquals("previous", load())
        assertEquals(listOf("f.bin"), tmp.root.list()!!.toList())
    }

    @Test fun aReaderThatFailsGivesNothing() {
        save("text")
        assertNull(readChecked<String>(tmp.root, "f.bin", 1) { throw IllegalStateException() })
    }
}
