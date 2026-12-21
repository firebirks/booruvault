package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.util.Problem
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

/** An export writes in clear, where the user chose: what it could not finish must not stay there. */
class ExportCopyTest {
    /** A document that takes [room] bytes, then says the storage is full: at a write, or only as it is closed. */
    private class Document(private val room: Int, private val atClose: Boolean = false) : OutputStream() {
        val written = ByteArrayOutputStream()
        var deleted = false

        override fun write(b: Int) {
            if (!atClose && written.size() >= room) throw IOException("No space left on device")
            written.write(b)
        }

        override fun close() {
            if (atClose) throw IOException("No space left on device")
        }
    }

    private val data = ByteArray(1_000) { it.toByte() }

    private fun export(document: Document) =
        writeCopy({ document }, { document.deleted = true }) { copyWiping(ByteArrayInputStream(data), it) }

    private fun expectStorageFailure(document: Document) {
        try {
            export(document)
            fail("the export must say it failed")
        } catch (e: IOException) {
            assertEquals(Problem(Problem.Code.STORAGE_WRITE, "No space left on device"), e.writeProblem("photo.jpg"))
        }
        assertTrue(document.deleted)
    }

    @Test
    fun aCopyCutShortIsTakenAwayAndTheStorageBlamed() {
        val document = Document(room = 300)
        expectStorageFailure(document)
        assertEquals("some of it had been written, in clear", 300, document.written.size())
    }

    @Test
    fun aCopyThatFailsOnlyAsItIsClosedIsTakenAwayToo() = expectStorageFailure(Document(room = 0, atClose = true))

    @Test
    fun aWholeCopyStays() {
        val document = Document(room = data.size)
        export(document)
        assertFalse(document.deleted)
        assertArrayEquals(data, document.written.toByteArray())
    }

    @Test
    fun aDocumentThatDoesNotOpenIsLeftAlone() {
        var discarded = false
        try {
            writeCopy({ throw IOException("denied") }, { discarded = true }) { fail("nothing to write to") }
            fail("the export must say it failed")
        } catch (e: IOException) {
            assertEquals("denied", e.message)
        }
        assertFalse(discarded)
    }
}
