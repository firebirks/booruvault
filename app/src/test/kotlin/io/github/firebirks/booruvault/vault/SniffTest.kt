package io.github.firebirks.booruvault.vault

import org.junit.Assert.assertEquals
import org.junit.Test

/** A meta file written anew from its media takes the media's kind from its first bytes. */
class SniffTest {
    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    /** The first bytes of an ISO-BMFF file: an `ftyp` box of [major], minor version 0, then [compatible]. */
    private fun ftyp(major: String, vararg compatible: String): ByteArray {
        val length = 16 + 4 * compatible.size
        val box = bytes(0, 0, 0, length) + "ftyp".toByteArray() + major.toByteArray() + ByteArray(4) +
            compatible.joinToString("").toByteArray()
        return box.copyOf(minOf(box.size, VaultStore.SNIFF_BYTES))
    }

    private fun kind(head: ByteArray) = VaultStore.sniff(head)

    @Test
    fun imagesAndVideosWithAMagicOfTheirOwn() {
        assertEquals("image/jpeg" to "jpg", kind(bytes(0xff, 0xd8, 0xff, 0xe0)))
        assertEquals("image/png" to "png", kind(bytes(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a)))
        assertEquals("image/gif" to "gif", kind("GIF89a".toByteArray()))
        assertEquals("image/webp" to "webp", kind("RIFF".toByteArray() + ByteArray(4) + "WEBPVP8 ".toByteArray()))
        assertEquals("video/webm" to "webm", kind(bytes(0x1a, 0x45, 0xdf, 0xa3, 0x01)))
        assertEquals("image/bmp" to "bmp", kind("BM".toByteArray() + ByteArray(12)))
        assertEquals("application/zip" to "zip", kind(bytes(0x50, 0x4b, 0x03, 0x04, 0x14)))
    }

    @Test
    fun anIsoBmffFileIsToldByItsBrands() {
        assertEquals("video/mp4" to "mp4", kind(ftyp("isom", "isom", "mp41")))
        assertEquals("video/mp4" to "mp4", kind(ftyp("M4V ", "M4V ")))
        assertEquals("video/quicktime" to "mov", kind(ftyp("qt  ", "qt  ")))
        assertEquals("image/avif" to "avif", kind(ftyp("avif", "mif1", "miaf")))
        assertEquals("image/avif" to "avif", kind(ftyp("avis", "msf1")))
        assertEquals("image/heic" to "heic", kind(ftyp("heic", "mif1", "heic")))
        for (major in listOf("heix", "heim", "heis", "msf1")) assertEquals(major, "image/heic" to "heic", kind(ftyp(major)))
        // A generic HEIF brand, with AVIF among the compatible ones.
        assertEquals("image/avif" to "avif", kind(ftyp("mif1", "mif1", "avif")))
        assertEquals("image/heic" to "heic", kind(ftyp("mif1", "mif1", "heic")))
    }

    @Test
    fun anythingElseIsGeneric() {
        assertEquals("application/octet-stream" to "bin", kind(ByteArray(0)))
        assertEquals("application/octet-stream" to "bin", kind("hello, world".toByteArray()))
        assertEquals("application/octet-stream" to "bin", kind(bytes(0, 0, 0, 0x18) + "ftyp".toByteArray()))
    }
}
