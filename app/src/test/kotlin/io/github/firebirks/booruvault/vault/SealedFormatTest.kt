package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.vault.crypto.EcCurve
import io.github.firebirks.booruvault.vault.crypto.EcKeys
import io.github.firebirks.booruvault.vault.crypto.HybridKem
import io.github.firebirks.booruvault.vault.crypto.HybridKeys
import io.github.firebirks.booruvault.vault.crypto.HybridPrivateKey
import io.github.firebirks.booruvault.vault.crypto.HybridPublicKey
import io.github.firebirks.booruvault.vault.crypto.HybridRecipient
import io.github.firebirks.booruvault.vault.crypto.P256Keys
import io.github.firebirks.booruvault.vault.crypto.P256Recipient
import io.github.firebirks.booruvault.vault.crypto.SealedFile
import io.github.firebirks.booruvault.vault.crypto.SealedFormat
import io.github.firebirks.booruvault.vault.crypto.SealedFormatException
import io.github.firebirks.booruvault.vault.crypto.SealedOutputStream
import io.github.firebirks.booruvault.vault.crypto.VaultKeys
import io.github.firebirks.booruvault.vault.crypto.isSealedFormatFailure
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.GeneralSecurityException
import java.security.NoSuchAlgorithmException
import kotlin.random.Random

class SealedFormatTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun newHybridKeys(retired: List<VaultKeys> = emptyList()): HybridKeys =
        HybridKem.generate().let { HybridKeys(HybridRecipient(it.publicKey), it.privateKey, retired) }

    private fun newP256Keys(retired: List<VaultKeys> = emptyList()): P256Keys =
        EcKeys.generate(EcCurve.P256).let { P256Keys(P256Recipient.fromEncoded(it.public.encoded), it.private, retired) }

    private val keys = newHybridKeys()
    private val p256Keys = newP256Keys()

    /** Version 3 is written in chunks of its one size; the older versions here in small ones, which exercise their boundaries. */
    private fun seal(
        data: ByteArray,
        quantum: Int = SealedFormat.MEDIA_QUANTUM,
        to: VaultKeys = keys,
        version: Byte = SealedFormat.versionFor(to.recipient),
        chunk: Int = if (version == SealedFormat.VERSION) SealedFormat.DEFAULT_CHUNK else 1024,
    ): File {
        val file = tmp.newFile()
        SealedOutputStream(file.outputStream(), to.recipient, chunk, quantum, version).use { out ->
            // Uneven writes exercise the chunk boundary logic.
            var pos = 0
            val random = Random(7)
            while (pos < data.size) {
                val n = minOf(data.size - pos, random.nextInt(1, 3000))
                out.write(data, pos, n)
                pos += n
            }
        }
        return file
    }

    @Test
    fun roundTripsAcrossSizes() {
        val chunk = SealedFormat.DEFAULT_CHUNK
        for (size in listOf(0, 1, 1023, 1024, 1025, 5000, chunk - 1, chunk, chunk + 1, 2 * chunk, 150_000)) {
            val data = Random(size).nextBytes(size)
            val file = seal(data)
            SealedFile(file, keys).use {
                assertEquals(size.toLong(), it.size)
                assertArrayEquals("size $size", data, it.readAll())
            }
        }
        // In chunks of 1 KiB, as a version 2 file may be.
        for (size in listOf(0, 1, 1023, 1024, 1025, 2048, 5000, 100_000)) {
            val data = Random(size).nextBytes(size)
            SealedFile(seal(data, to = p256Keys), p256Keys).use {
                assertEquals(size.toLong(), it.size)
                assertArrayEquals("size $size", data, it.readAll())
            }
        }
    }

    @Test
    fun randomAccessReadsMatch() {
        val data = Random(1).nextBytes(50_000)
        val file = seal(data)
        SealedFile(file, keys).use { sealed ->
            val random = Random(2)
            repeat(200) {
                val pos = random.nextInt(0, data.size)
                val len = random.nextInt(1, 4000)
                val buffer = ByteArray(len)
                val n = sealed.read(pos.toLong(), buffer, 0, len)
                val expected = minOf(len, data.size - pos)
                assertEquals(expected, n)
                assertArrayEquals(data.copyOfRange(pos, pos + n), buffer.copyOf(n))
            }
            assertEquals(-1, sealed.read(data.size.toLong(), ByteArray(4), 0, 4))
        }
    }

    @Test
    fun streamReadsEverything() {
        val data = Random(3).nextBytes(10_000)
        SealedFile(seal(data), keys).use { sealed ->
            assertArrayEquals(data, sealed.inputStream().readBytes())
        }
    }

    @Test
    fun ciphertextDoesNotContainPlaintext() {
        val data = ByteArray(4096) { 'A'.code.toByte() }
        val bytes = seal(data).readBytes()
        assertEquals(-1, bytes.toList().windowed(64).indexOfFirst { window -> window.all { it == 'A'.code.toByte() } })
    }

    @Test
    fun sameInputSealsDifferently() {
        val data = Random(4).nextBytes(3000)
        assertNotEquals(seal(data).readBytes().toList(), seal(data).readBytes().toList())
    }

    @Test
    fun tamperingIsDetected() {
        val data = Random(5).nextBytes(5000)
        val file = seal(data)
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(raf.length() - 40)
            val b = raf.read()
            raf.seek(raf.length() - 40)
            raf.write(b xor 1)
        }
        expectFailure { SealedFile(file, keys).use { it.readAll() } }
    }

    @Test
    fun truncationAtChunkBoundaryIsDetected() {
        for ((to, size) in listOf(keys to 150_000, p256Keys to 4096)) {
            val file = seal(Random(6).nextBytes(size), to = to)
            // Drop the final chunk: the one before it was not sealed as last, so it must not verify.
            val bytes = file.readBytes()
            val chunk = java.nio.ByteBuffer.wrap(bytes, 5, 4).int + 16
            val body = bytes.size - headerLength(bytes)
            val lastChunk = (body % chunk).let { if (it == 0) chunk else it }
            file.writeBytes(bytes.copyOf(bytes.size - lastChunk))
            expectFailure { SealedFile(file, to).use { it.readAll() } }
        }
    }

    /** Magic (4), version (1), chunk size (4), salt (16), key length (at 25..26), the key the length names, and in version 3 the ML-KEM ciphertext with its length. */
    private fun headerLength(bytes: ByteArray): Int {
        if (bytes[4] == SealedFormat.VERSION) return 4 + 1 + 4 + 16 + 2 + 120 + 2 + 1568
        val keyLength = ((bytes[25].toInt() and 0xff) shl 8) or (bytes[26].toInt() and 0xff)
        return 4 + 1 + 4 + 16 + 2 + keyLength
    }

    @Test
    fun everyFileIsAMultipleOfItsQuantumWhateverItHolds() {
        for (quantum in listOf(SealedFormat.MEDIA_QUANTUM, SealedFormat.SMALL_QUANTUM)) {
            val sizes = (0..40).toList() + listOf(1000, 1023, 1024, 1025, 2047, 2048, 2049, 3000, 100_000, 200_000) +
                // Payloads on either side of the quantum, where the padding is least or greatest.
                (-140..140 step 7).map { quantum + it } + (-140..140 step 7).map { 2 * quantum - 118 - 16 * 128 + it }
            for (size in sizes.filter { it >= 0 }) {
                val data = Random(size).nextBytes(size)
                val file = seal(data, quantum = quantum)
                assertEquals("quantum $quantum size $size", 0L, file.length() % quantum)
                SealedFile(file, keys).use {
                    assertEquals("quantum $quantum size $size", size.toLong(), it.size)
                    assertEquals(SealedFormat.VERSION, it.version)
                    assertArrayEquals("quantum $quantum size $size", data, it.readAll())
                }
            }
        }
    }

    @Test
    fun theLengthOnDiskSaysOnlyWhichQuantumThePayloadFallsIn() {
        // Media payloads from a byte to tens of KiB all seal to a file of the same length.
        val lengths = listOf(1, 300, 5000, 20_000, 40_000).map { seal(ByteArray(it)).length() }
        assertEquals(1, lengths.toSet().size)
        assertEquals(0L, lengths.first() % SealedFormat.MEDIA_QUANTUM)
        // A small file costs a block, not a chunk: the same payloads under the small quantum.
        val small = listOf(1, 300, 2000).map { seal(ByteArray(it), quantum = SealedFormat.SMALL_QUANTUM).length() }
        assertEquals(1, small.toSet().size)
        assertEquals(SealedFormat.SMALL_QUANTUM.toLong(), small.first())
    }

    @Test
    fun randomAccessAndStreamingStopShortOfThePadding() {
        val data = Random(9).nextBytes(5000)
        SealedFile(seal(data), keys).use { sealed ->
            assertArrayEquals(data, sealed.inputStream().readBytes())
            val tail = ByteArray(200)
            assertEquals(3, sealed.read(4997, tail, 0, tail.size))
            assertArrayEquals(data.copyOfRange(4997, 5000), tail.copyOf(3))
            assertEquals(-1, sealed.read(5000, tail, 0, tail.size))
        }
    }

    @Test
    fun unpaddedFilesOfTheFirstVersionStillRead() {
        for (size in listOf(0, 1, 1024, 5000)) {
            val data = Random(size).nextBytes(size)
            val file = seal(data, to = p256Keys, version = 1)
            assertEquals(1.toByte(), SealedFormat.versionOf(file))
            SealedFile(file, p256Keys).use {
                assertEquals(size.toLong(), it.size)
                assertEquals(1.toByte(), it.version)
                assertArrayEquals(data, it.readAll())
            }
        }
        assertEquals(SealedFormat.VERSION, SealedFormat.versionOf(seal(ByteArray(10))))
        assertEquals(SealedFormat.P256_VERSION, SealedFormat.versionOf(seal(ByteArray(10), to = p256Keys)))
        assertEquals(null, SealedFormat.versionOf(tmp.newFile().apply { writeText("not sealed") }))
    }

    @Test
    fun theMostPaddingIsJustUnderTwoQuanta() {
        // The worst case: the payload ends just where a chunk's tag skips the lengths that fit.
        assertEquals(131_059, SealedFormat.paddingFor(118, 267_845_639L, 65536, SealedFormat.MEDIA_QUANTUM))
        assertEquals(8_179, SealedFormat.paddingFor(118, 16_248_839L, 65536, SealedFormat.SMALL_QUANTUM))
        assertTrue(131_059 <= SealedFormat.MAX_PADDING)
    }

    @Test
    fun paddingAlwaysExistsAndIsTheLeast() {
        // For every way the payload can end against the chunks, one padding from the trailer up
        // fits, and none shorter would.
        val header = 118
        for (quantum in listOf(SealedFormat.MEDIA_QUANTUM, SealedFormat.SMALL_QUANTUM)) {
            for (chunk in listOf(1024, SealedFormat.DEFAULT_CHUNK)) {
                val plains = (0L..3000L) + (1L..40L).map { quantum - 118 - 16 - it } + listOf(100_000L, 1_000_000L)
                for (plain in plains) {
                    val k = SealedFormat.paddingFor(header, plain, chunk, quantum)
                    assertTrue("quantum $quantum chunk $chunk plain $plain padding $k", k in SealedFormat.TRAILER..SealedFormat.MAX_PADDING)
                    fun length(padding: Int): Long {
                        val total = plain + padding
                        return header + total + ((total + chunk - 1) / chunk) * SealedFormat.TAG
                    }
                    assertEquals("quantum $quantum chunk $chunk plain $plain", 0L, length(k) % quantum)
                    for (shorter in SealedFormat.TRAILER until k) assertTrue(length(shorter) % quantum != 0L)
                }
            }
        }
    }

    /** The length of the header [file] opens with, as the reader parses it. */
    private fun parsedHeaderLength(file: File): Int = RandomAccessFile(file, "r").use { SealedFormat.readHeader(it).bytes.size }

    @Test
    fun theHeaderLengthsTheTestsAssumeAreTheOnesTheReaderParses() {
        val v3 = seal(Random(1).nextBytes(10)).readBytes()
        assertEquals(1717, parsedHeaderLength(seal(Random(1).nextBytes(10))))
        assertEquals(1717, headerLength(v3))
        for (version in listOf<Byte>(1, 2)) {
            val file = seal(Random(2).nextBytes(10), to = p256Keys, version = version)
            assertEquals(118, parsedHeaderLength(file))
            assertEquals(118, headerLength(file.readBytes()))
        }
    }

    @Test
    fun paddingToTheQuantumHoldsWithTheVersion3Header() {
        // The same search as for the shorter header, over the 1717 bytes of version 3, whose one chunk size is the default.
        val header = 1717
        val chunk = SealedFormat.DEFAULT_CHUNK
        for (quantum in listOf(SealedFormat.MEDIA_QUANTUM, SealedFormat.SMALL_QUANTUM)) {
            val plains = (0L..3000L) + (1L..40L).map { quantum - header - 16 - it } + (-40L..40L).map { chunk + it } +
                (-40L..40L).map { 2L * chunk + it } + listOf(100_000L, 1_000_000L)
            for (plain in plains.filter { it >= 0 }) {
                val k = SealedFormat.paddingFor(header, plain, chunk, quantum)
                assertTrue("quantum $quantum plain $plain padding $k", k in SealedFormat.TRAILER..SealedFormat.MAX_PADDING)
                fun length(padding: Int): Long {
                    val total = plain + padding
                    return header + total + ((total + chunk - 1) / chunk) * SealedFormat.TAG
                }
                assertEquals("quantum $quantum plain $plain", 0L, length(k) % quantum)
                for (shorter in SealedFormat.TRAILER until k) assertTrue(length(shorter) % quantum != 0L)
            }
        }
    }

    @Test
    fun aVersion3FileIsAMultipleOfItsQuantumWhereTheHeaderDecidesTheLength() {
        for (quantum in listOf(SealedFormat.MEDIA_QUANTUM, SealedFormat.SMALL_QUANTUM)) {
            // Payloads that end just under or over the first quantum, which the 1717-byte header and the tag move.
            val sizes = (-60..60 step 3).map { quantum - 1717 - 16 - SealedFormat.TRAILER + it }
            for (size in sizes.filter { it >= 0 }) {
                val data = Random(size).nextBytes(size)
                val file = seal(data, quantum = quantum)
                assertEquals("quantum $quantum size $size", 0L, file.length() % quantum)
                SealedFile(file, keys).use { assertArrayEquals("quantum $quantum size $size", data, it.readAll()) }
            }
        }
    }

    @Test
    fun wrongKeyFails() {
        val file = seal(Random(8).nextBytes(2000))
        expectFailure { SealedFile(file, newHybridKeys()).use { it.readAll() } }
        val p256File = seal(Random(8).nextBytes(2000), to = p256Keys)
        expectFailure { SealedFile(p256File, newP256Keys()).use { it.readAll() } }
    }

    private fun expectFailure(block: () -> Unit) {
        try {
            block()
            fail("expected an authentication failure")
        } catch (_: GeneralSecurityException) {
        } catch (_: java.io.IOException) {
        }
    }

    @Test
    fun retiredPairStillReadsAndIsReported() {
        val data = Random(11).nextBytes(5_000)
        val file = seal(data, to = p256Keys)
        val newKeys = newP256Keys(retired = listOf(p256Keys))
        SealedFile(file, newKeys).use { sealed ->
            assertArrayEquals(data, sealed.readAll())
            assertArrayEquals(p256Keys.recipient.encoded, sealed.sealedTo.encoded)
        }
        SealedFile(file, p256Keys).use { assertArrayEquals(p256Keys.recipient.encoded, it.sealedTo.encoded) }
        try {
            SealedFile(file, newKeys.withRetired(emptyList())).use { it.readAll() }
            fail("a pair the file was not sealed to must not read it")
        } catch (_: GeneralSecurityException) {
        }
    }

    @Test
    fun writesVersion3ForAHybridRecipientAnd2ForAP256One() {
        assertEquals(3.toByte(), SealedFormat.versionOf(seal(ByteArray(10))))
        assertEquals(2.toByte(), SealedFormat.versionOf(seal(ByteArray(10), to = p256Keys)))
        SealedFile(seal(ByteArray(10)), keys).use { assertEquals(3.toByte(), it.version) }
    }

    @Test
    fun aP256RecipientCannotWriteVersion3() {
        assertThrows(IllegalArgumentException::class.java) {
            SealedOutputStream(java.io.ByteArrayOutputStream(), p256Keys.recipient, version = 3)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SealedOutputStream(java.io.ByteArrayOutputStream(), keys.recipient, version = 2)
        }
    }

    @Test
    fun version3PadsToBothQuanta() {
        for (quantum in listOf(SealedFormat.MEDIA_QUANTUM, SealedFormat.SMALL_QUANTUM)) {
            for (size in listOf(0, 1, 70_000)) {
                val data = Random(size).nextBytes(size)
                val file = seal(data, quantum = quantum)
                assertEquals("quantum $quantum size $size", 0L, file.length() % quantum)
                SealedFile(file, keys).use { assertArrayEquals("quantum $quantum size $size", data, it.readAll()) }
            }
        }
    }

    @Test
    fun aVersion3FileIsNotReadByP256KeysNorAVersion2ByHybridOnes() {
        val v3 = seal(Random(1).nextBytes(100))
        val v2 = seal(Random(2).nextBytes(100), to = p256Keys)
        assertThrows(GeneralSecurityException::class.java) { SealedFile(v3, p256Keys).use { it.readAll() } }
        assertThrows(GeneralSecurityException::class.java) { SealedFile(v2, keys).use { it.readAll() } }
    }

    @Test
    fun everyRegionOfAVersion3HeaderIsAuthenticated() {
        val data = Random(3).nextBytes(3000)
        val length = seal(data).length().toInt()
        for (offset in listOf(9, 40, 200, 1700, length - 1)) {
            val file = seal(data)
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(offset.toLong())
                val b = raf.read()
                raf.seek(offset.toLong())
                raf.write(b xor 1)
            }
            assertThrows("offset $offset", GeneralSecurityException::class.java) { SealedFile(file, keys).use { it.readAll() } }
        }
    }

    @Test
    fun aVersion3HeaderWithAWrongLengthFieldIsRefused() {
        for ((offset, value) in listOf(25 to 119, 25 to 121, 147 to 1567, 147 to 1569)) {
            val file = seal(Random(4).nextBytes(100))
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(offset.toLong())
                raf.writeShort(value)
            }
            assertThrows("offset $offset value $value", GeneralSecurityException::class.java) { SealedFile(file, keys).use { it.readAll() } }
        }
    }

    @Test
    fun aFileNeedsBothHalvesOfTheKey() {
        val a = HybridKem.generate()
        val b = HybridKem.generate()
        val c = HybridKem.generate()
        val mixed = HybridRecipient(HybridPublicKey.of(a.publicKey.ec, b.publicKey.kem))
        val data = Random(5).nextBytes(500)
        val file = seal(data, to = HybridKeys(mixed, a.privateKey))
        SealedFile(file, HybridKeys(mixed, HybridPrivateKey(a.privateKey.ec, b.privateKey.kemSeed))).use {
            assertArrayEquals(data, it.readAll())
        }
        assertThrows(GeneralSecurityException::class.java) {
            SealedFile(file, HybridKeys(mixed, HybridPrivateKey(a.privateKey.ec, c.privateKey.kemSeed))).use { it.readAll() }
        }
        assertThrows(GeneralSecurityException::class.java) {
            SealedFile(file, HybridKeys(mixed, HybridPrivateKey(c.privateKey.ec, b.privateKey.kemSeed))).use { it.readAll() }
        }
    }

    @Test
    fun aRetiredHybridPairStillReadsItsFilesAndIsNamed() {
        val data = Random(6).nextBytes(5_000)
        val old = newHybridKeys()
        val file = seal(data, to = old)
        val current = newHybridKeys(retired = listOf(old))
        SealedFile(file, current).use { sealed ->
            assertArrayEquals(data, sealed.readAll())
            assertArrayEquals(old.recipient.encoded, sealed.sealedTo.encoded)
        }
        val fresh = seal(data, to = current)
        SealedFile(fresh, current).use { assertArrayEquals(current.recipient.encoded, it.sealedTo.encoded) }
        assertThrows(GeneralSecurityException::class.java) { SealedFile(file, current.withRetired(emptyList())).use { it.readAll() } }
    }

    @Test
    fun aReadErrorWhileTellingThePairsApartIsThrownAsItIs() {
        val oldHybrid = newHybridKeys()
        val oldP256 = newP256Keys()
        val hybrid = seal(Random(9).nextBytes(5_000), to = oldHybrid)
        val p256 = seal(Random(10).nextBytes(5_000), to = oldP256)
        // Several pairs of each file's kind: only the first chunk tells which one sealed it.
        val current = newHybridKeys(retired = listOf(newHybridKeys(), oldHybrid, newP256Keys(), oldP256))
        for (file in listOf(hybrid, p256)) {
            val e = assertThrows(IOException::class.java) { SealedFile(file, current) { failingPastHeader(it) }.close() }
            assertFalse("a failed read is not the file's fault", e.isSealedFormatFailure())
            // Read as it is, the same file tells its pair.
            SealedFile(file, current).use { it.readAll() }
        }
    }

    @Test
    fun everyFailureOfTheFormatIsKnownAsOne() {
        val data = Random(11).nextBytes(3_000)
        val length = seal(data).length().toInt()
        val headerLength = 1717
        fun failure(file: File, keys: VaultKeys) = runCatching { SealedFile(file, keys).use { it.readAll() } }.exceptionOrNull()
        // A byte flipped in every field of a version 3 header, in a chunk, in the last tag.
        for (offset in listOf(0, 4, 5, 7, 15, 26, 30, 140, 148, 1000, headerLength + 10, length - 1)) {
            val file = seal(data)
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(offset.toLong())
                val b = raf.read()
                raf.seek(offset.toLong())
                raf.write(b xor 1)
            }
            val e = failure(file, keys)
            assertTrue("offset $offset: $e", e != null && e.isSealedFormatFailure())
        }
        // Cut short anywhere.
        for (cut in listOf(3, 30, 200, headerLength + 10, headerLength + 1024 + 16 + 5, length - 1)) {
            val file = seal(data)
            RandomAccessFile(file, "rw").use { it.setLength(cut.toLong()) }
            val e = failure(file, keys)
            assertTrue("cut at $cut: $e", e != null && e.isSealedFormatFailure())
        }
        // A version 2 file whose P-256 ephemeral key does not decode, or is off the curve.
        for (offset in listOf(30, 110)) {
            val file = seal(data, to = p256Keys)
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(offset.toLong())
                val b = raf.read()
                raf.seek(offset.toLong())
                raf.write(b xor 1)
            }
            val e = failure(file, p256Keys)
            assertTrue("version 2 offset $offset: $e", e != null && e.isSealedFormatFailure())
        }
        // What the file's bytes do not decide is not one.
        assertFalse(IOException("the storage failed the read").isSealedFormatFailure())
        assertFalse(NoSuchAlgorithmException("a provider short of it").isSealedFormatFailure())
        assertFalse(GeneralSecurityException("any other").isSealedFormatFailure())
    }

    @Test
    fun aVersion3HeaderClaimingAnotherChunkSizeIsRefused() {
        for (claimed in listOf(4096, 16 shl 20)) {
            val file = seal(Random(12).nextBytes(500))
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(5)
                raf.writeInt(claimed)
            }
            // Refused by the format's own check, before any buffer of that size is taken.
            assertThrows("claimed $claimed", SealedFormatException::class.java) { SealedFile(file, keys).close() }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SealedOutputStream(java.io.ByteArrayOutputStream(), keys.recipient, chunkSize = 4096)
        }
    }

    @Test
    fun theFileIsClosedWhateverStopsItsOpening() {
        val file = seal(Random(13).nextBytes(500))
        var closed = false
        val starved = object : RandomAccessFile(file, "r") {
            override fun length(): Long = throw OutOfMemoryError("as a large chunk would")

            override fun close() {
                closed = true
                super.close()
            }
        }
        assertThrows(OutOfMemoryError::class.java) { SealedFile(file, keys) { starved }.close() }
        assertTrue(closed)
    }

    @Test
    fun onlyAVersion1Or2HeaderWithAP256KeyIsTakenForP256() {
        assertTrue(SealedFormat.isP256Sealed(seal(ByteArray(10), to = p256Keys)))
        assertTrue(SealedFormat.isP256Sealed(seal(ByteArray(10), to = p256Keys, version = 1)))
        val v3 = seal(ByteArray(10))
        assertFalse(SealedFormat.isP256Sealed(v3))
        // Its version byte flipped to 2 or 1: the shape, and the key, are still version 3's.
        for (flipped in listOf(SealedFormat.P256_VERSION, SealedFormat.OLDEST_VERSION)) {
            val bytes = v3.readBytes().also { it[SealedFormat.MAGIC.size] = flipped }
            assertFalse(SealedFormat.isP256Sealed(tmp.newFile().apply { writeBytes(bytes) }))
        }
        assertFalse(SealedFormat.isP256Sealed(tmp.newFile().apply { writeText("not sealed") }))
        assertFalse(SealedFormat.isP256Sealed(tmp.newFile()))
    }

    @Test
    fun aFileThatCannotBeReadHasNoVersionToTell() {
        assertEquals(null, SealedFormat.readVersion(tmp.newFile().apply { writeText("BVS") }))
        assertEquals(null, SealedFormat.readVersion(tmp.newFile().apply { writeText("not sealed") }))
        assertThrows(IOException::class.java) { SealedFormat.readVersion(File(tmp.root, "gone")) }
        assertEquals(null, SealedFormat.versionOf(File(tmp.root, "gone")))
    }
}

/**
 * Opens [file] as storage whose every read past the sealed header fails, as a failing card's
 * would: the header reads, and no chunk does.
 */
internal fun failingPastHeader(file: File): RandomAccessFile {
    val headerLength = RandomAccessFile(file, "r").use { SealedFormat.readHeader(it).bytes.size }
    return object : RandomAccessFile(file, "r") {
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (filePointer >= headerLength) throw IOException("the storage failed the read")
            return super.read(b, off, len)
        }
    }
}
