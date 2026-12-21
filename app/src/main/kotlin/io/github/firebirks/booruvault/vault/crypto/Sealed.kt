package io.github.firebirks.booruvault.vault.crypto

import io.github.firebirks.booruvault.util.moveOver
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.PrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.InvalidKeySpecException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.security.auth.Destroyable

/** The vault's public key together with the exact bytes it is stored as, which feed the KDF. */
sealed interface Recipient {
    val encoded: ByteArray
}

/** A P-256 public key: what a vault not yet upgraded is sealed to. */
class P256Recipient(val key: ECPublicKey, override val encoded: ByteArray) : Recipient {
    companion object {
        fun fromEncoded(encoded: ByteArray) = P256Recipient(EcKeys.legacyP256PublicKey(encoded), encoded)
    }
}

/** A hybrid P-384 + ML-KEM-1024 public key. */
class HybridRecipient(val key: HybridPublicKey) : Recipient {
    override val encoded: ByteArray get() = key.encoded

    companion object {
        fun fromEncoded(encoded: ByteArray) = HybridRecipient(HybridPublicKey.decode(encoded))
    }
}

/**
 * The vault's key pair, plus any [retired] pairs whose files are still being re-sealed after a
 * password change. A reader tries the current pair first, then the retired ones.
 */
sealed class VaultKeys {
    abstract val recipient: Recipient
    abstract val retired: List<VaultKeys>

    /** A copy of the same kind, with the same recipient and private key, holding [retired]. */
    abstract fun withRetired(retired: List<VaultKeys>): VaultKeys

    /**
     * Asks the private key, and every directly retired one, to wipe itself; a key that cannot
     * stops none of the others. A hybrid pair also wipes its ML-KEM seed. The platform's EC keys
     * cannot be wiped this way: their native copy is cleared only when the GC frees it, so this
     * is a try, not a guarantee.
     */
    fun destroyPrivateKeys() {
        (listOf(this) + retired).forEach { keys ->
            when (keys) {
                is P256Keys -> (keys.privateKey as? Destroyable)?.let { runCatching { it.destroy() } }
                is HybridKeys -> runCatching { keys.privateKey.wipe() }
            }
        }
    }
}

/** A P-256 key pair. */
class P256Keys(
    override val recipient: P256Recipient,
    val privateKey: PrivateKey,
    override val retired: List<VaultKeys> = emptyList(),
) : VaultKeys() {
    override fun withRetired(retired: List<VaultKeys>) = P256Keys(recipient, privateKey, retired)
}

/** A hybrid P-384 + ML-KEM-1024 key pair. */
class HybridKeys(
    override val recipient: HybridRecipient,
    val privateKey: HybridPrivateKey,
    override val retired: List<VaultKeys> = emptyList(),
) : VaultKeys() {
    override fun withRetired(retired: List<VaultKeys>) = HybridKeys(recipient, privateKey, retired)
}

/**
 * A sealed file that fails the format's own checks: a header no writer of the format makes, a
 * file cut short of its own accounting, padding that is not the format's, or no pair at hand that
 * opens it. Only the file's bytes and the keys decide it, so every read of the same bytes with the
 * same keys fails the same way; a failed read, or a provider short of an algorithm, never throws it.
 */
class SealedFormatException(message: String, cause: Throwable? = null) : GeneralSecurityException(message, cause)

/**
 * Whether this is a sealed file failing the format's own checks, which no later read of the same
 * bytes with the same keys will mend: a [SealedFormatException]; a chunk whose tag does not
 * match, which AES-GCM reports as an [javax.crypto.AEADBadTagException], a [BadPaddingException]
 * as a provider without that class reports it; or an end before the format's own accounting says.
 * A failed read is not one, nor a provider short of an algorithm, though that is a
 * [GeneralSecurityException] too.
 */
internal fun Throwable.isSealedFormatFailure(): Boolean =
    this is SealedFormatException || this is BadPaddingException || this is EOFException

/**
 * A file sealed to the vault's public key: a key encapsulation and HKDF-SHA256 wrapping a chunked
 * AES-256-GCM stream in the style of the STREAM construction.
 *
 * Anyone holding the public key can write one, which is what lets downloads land in the vault
 * while it is locked; only the private key, unlocked by the password, can read it back.
 *
 * The KEM is ECIES on P-256 in versions 1 and 2, and the hybrid of ECDH on P-384 and ML-KEM-1024
 * in version 3, which is written for a hybrid recipient: a file stays secret unless both are
 * broken. The stream key is derived from the KEM's secret, the salt, the header up to and
 * including the ciphertext, and the recipient's encoding, under the label "BooruVault sealed
 * stream v1" for versions 1 and 2 and "BooruVault sealed stream v3" for version 3.
 *
 * Layout:
 * ```
 * "BVS1" | version(1) | chunkSize(4) | salt(16) | ephemeralKeyLength(2) | ephemeralKey(X.509)
 *        | (version 3 only) kemCiphertextLength(2) | kemCiphertext
 * chunk 0 .. chunk n-1, each AES-GCM(plaintext[≤ chunkSize]) || tag(16)
 * ```
 * In version 3 the ephemeral key is a P-384 key of exactly 120 bytes, the ciphertext is
 * ML-KEM-1024's, exactly 1568, and the chunk size is [DEFAULT_CHUNK]; a reader refuses any other.
 * The nonce of chunk i is prefix(7) || i(4) || last(1), so chunks cannot be reordered and a
 * file truncated on a chunk boundary fails authentication instead of reading short. The whole
 * header is the associated data of every chunk. Every chunk except the last is full, which
 * makes any plaintext offset addressable without reading what comes before it.
 *
 * Since version 2 the plaintext ends with padding: zero bytes, then its own length as a
 * big-endian int in the last [TRAILER] bytes, from [TRAILER] to [MAX_PADDING] bytes in all,
 * chosen so that the file's length on disk is a multiple of a quantum the writer picks:
 * [MEDIA_QUANTUM] for media, [SMALL_QUANTUM] for the rest. The padding is sealed with the rest,
 * so the file's length says nothing of the payload's beyond the quantum it falls in, and a
 * reader strips what the trailer names without needing to know the quantum. Version 1 files,
 * with no padding, are still read; they are written anew by the background re-sealing.
 */
object SealedFormat {
    val MAGIC = byteArrayOf('B'.code.toByte(), 'V'.code.toByte(), 'S'.code.toByte(), '1'.code.toByte())

    /** The version written for a hybrid recipient: 3, padded, with the hybrid KEM. */
    const val VERSION: Byte = 3

    /** The version written for a P-256 recipient, a locked vault not yet upgraded: 2, padded. */
    const val P256_VERSION: Byte = 2

    /** The oldest version still read: 1, unpadded. */
    const val OLDEST_VERSION: Byte = 1
    const val DEFAULT_CHUNK = 64 * 1024
    const val TAG = 16

    /**
     * A media file's length on disk is a multiple of this: one chunk. A site's API states the
     * size of every post, so the exact size would name the post; this hides it among every
     * size within the same 64 KiB, at a cost of up to that much storage per file.
     */
    const val MEDIA_QUANTUM = 64 * 1024

    /**
     * Every other sealed file's length on disk is a multiple of this: the storage's own block,
     * so it costs nothing. Metadata is a few hundred bytes and a thumbnail tens of KiB, and
     * no one outside the app knows their sizes; what is hidden is the exact length alone.
     */
    const val SMALL_QUANTUM = 4 * 1024

    /** The bytes at the very end of the padding that say how long it is, itself included. */
    const val TRAILER = 4

    /**
     * The most padding bytes a file carries: two of the largest quantum, since every chunk the
     * padding runs into brings a tag of its own, which skips some lengths.
     */
    const val MAX_PADDING = 2 * MEDIA_QUANTUM
    private const val SALT = 16
    private const val PREFIX = 7
    private val INFO_V1 = "BooruVault sealed stream v1".toByteArray()
    private val INFO_V3 = "BooruVault sealed stream v3".toByteArray()

    /** [kemCiphertext] is set from version 3 on. */
    internal class Header(
        val bytes: ByteArray,
        val version: Byte,
        val chunkSize: Int,
        val salt: ByteArray,
        val ephemeralKey: ByteArray,
        val kemCiphertext: ByteArray? = null,
    ) {
        val padded: Boolean get() = version >= 2
    }

    /** The version a file sealed to [recipient] is written with. */
    fun versionFor(recipient: Recipient): Byte = if (recipient is HybridRecipient) VERSION else P256_VERSION

    internal class StreamKey(val key: SecretKeySpec, val prefix: ByteArray)

    internal fun newHeader(chunkSize: Int, ephemeralKey: ByteArray, kemCiphertext: ByteArray?, version: Byte): Header {
        require(version in OLDEST_VERSION..VERSION) { "unknown sealed version $version" }
        require((version == VERSION) == (kemCiphertext != null)) { "only version $VERSION carries a KEM ciphertext" }
        val salt = randomBytes(SALT)
        val buffer = ByteBuffer.allocate(MAGIC.size + 1 + 4 + SALT + 2 + ephemeralKey.size + (if (kemCiphertext != null) 2 + kemCiphertext.size else 0))
        buffer.put(MAGIC).put(version).putInt(chunkSize).put(salt)
            .putShort(ephemeralKey.size.toShort()).put(ephemeralKey)
        if (kemCiphertext != null) buffer.putShort(kemCiphertext.size.toShort()).put(kemCiphertext)
        return Header(buffer.array(), version, chunkSize, salt, ephemeralKey, kemCiphertext)
    }

    internal fun readHeader(input: RandomAccessFile): Header {
        val fixed = ByteArray(MAGIC.size + 1 + 4 + SALT + 2)
        input.seek(0)
        input.readFully(fixed)
        val buffer = ByteBuffer.wrap(fixed)
        val magic = ByteArray(MAGIC.size).also { buffer.get(it) }
        if (!magic.contentEquals(MAGIC)) throw SealedFormatException("not a sealed vault file")
        val version = buffer.get()
        if (version !in OLDEST_VERSION..VERSION) throw SealedFormatException("unsupported sealed version $version")
        val chunkSize = buffer.getInt()
        if (chunkSize !in 1024..(16 shl 20)) throw SealedFormatException("bad chunk size")
        // Only this app writes version 3, always in chunks of one size: a file asking for others
        // would have every reader hold buffers of its choosing before anything is authenticated.
        if (version == VERSION && chunkSize != DEFAULT_CHUNK) throw SealedFormatException("bad chunk size")
        val salt = ByteArray(SALT).also { buffer.get(it) }
        val keyLength = buffer.getShort().toInt() and 0xffff
        if (version == VERSION) return readHybridHeader(input, fixed, chunkSize, salt, keyLength)
        if (keyLength !in 1..512) throw SealedFormatException("bad key length")
        val ephemeralKey = ByteArray(keyLength)
        input.readFully(ephemeralKey)
        return Header(fixed + ephemeralKey, version, chunkSize, salt, ephemeralKey)
    }

    /** Version 3 is strict: exact lengths, and a canonical P-384 key. */
    private fun readHybridHeader(input: RandomAccessFile, fixed: ByteArray, chunkSize: Int, salt: ByteArray, keyLength: Int): Header {
        if (keyLength != EcCurve.P384.spkiBytes) throw SealedFormatException("bad key length")
        val ephemeralKey = ByteArray(keyLength)
        input.readFully(ephemeralKey)
        headerKey { EcKeys.publicKey(ephemeralKey, EcCurve.P384) }
        val lengthField = ByteArray(2)
        input.readFully(lengthField)
        if ((ByteBuffer.wrap(lengthField).getShort().toInt() and 0xffff) != MlKem.CIPHERTEXT_BYTES) throw SealedFormatException("bad ciphertext length")
        val kemCiphertext = ByteArray(MlKem.CIPHERTEXT_BYTES)
        input.readFully(kemCiphertext)
        return Header(fixed + ephemeralKey + lengthField + kemCiphertext, VERSION, chunkSize, salt, ephemeralKey, kemCiphertext)
    }

    /**
     * A header's ephemeral key, as [decode] makes it: bytes that are not a key, or not a sound
     * one, fail the format's own check. A provider short of an algorithm is let through as it is.
     */
    internal inline fun <T> headerKey(decode: () -> T): T = try {
        decode()
    } catch (e: InvalidKeyException) {
        throw SealedFormatException("bad ephemeral key", e)
    } catch (e: InvalidKeySpecException) {
        throw SealedFormatException("bad ephemeral key", e)
    }

    /**
     * The version a sealed [file] was written with, read from its first bytes alone, or null for
     * a file that is not one: shorter than the magic and the version, or with another magic.
     * Throws [IOException] when the read fails, which says nothing of the file. Cheap enough to
     * ask of every file of the vault at each unlock.
     */
    fun readVersion(file: File): Byte? = RandomAccessFile(file, "r").use { raf ->
        val head = ByteArray(MAGIC.size + 1)
        var n = 0
        while (n < head.size) {
            val read = raf.read(head, n, head.size - n)
            if (read < 0) return null
            n += read
        }
        if (head.copyOf(MAGIC.size).contentEquals(MAGIC)) head[MAGIC.size] else null
    }

    /** [readVersion], with null for a read that fails as well. */
    fun versionOf(file: File): Byte? = try {
        readVersion(file)
    } catch (_: IOException) {
        null
    }

    /**
     * Whether [file] is sealed for a P-256 pair: its header reads as a version 1 or 2 one whose
     * ephemeral key is a P-256 key. False for anything else: a version 3 header, or one in the
     * shape of version 3 whatever its version byte says, its key a P-384 one; a header that does
     * not read as the format's, a file cut short within it among them; or no sealed file at all.
     * Throws [IOException] when the read fails, which says nothing of the file, and passes on a
     * provider short of an algorithm.
     */
    internal fun isP256Sealed(file: File): Boolean {
        val header = try {
            RandomAccessFile(file, "r").use { readHeader(it) }
        } catch (_: SealedFormatException) {
            return false
        } catch (_: EOFException) {
            return false
        }
        if (header.version !in OLDEST_VERSION..P256_VERSION) return false
        return try {
            EcKeys.legacyP256PublicKey(header.ephemeralKey)
            true
        } catch (_: InvalidKeyException) {
            false
        } catch (_: InvalidKeySpecException) {
            false
        }
    }

    /**
     * How many padding bytes bring a file of [headerLength] header bytes and [plain] payload
     * bytes, in chunks of [chunkSize], to a length on disk that is a multiple of [quantum]: the
     * fewest that do, from [TRAILER] up. The padding may run into chunks of its own, whose tags
     * count too, so the search goes chunk by chunk: within one, the length on disk grows with
     * the payload one for one, and the first payload length that lands on the quantum is taken
     * if it fits the chunk.
     */
    internal fun paddingFor(headerLength: Int, plain: Long, chunkSize: Int, quantum: Int): Int {
        require(quantum in 1..MEDIA_QUANTUM) { "quantum out of range" }
        val least = plain + TRAILER
        var chunks = maxOf(1, (least + chunkSize - 1) / chunkSize)
        while (true) {
            val lowest = maxOf((chunks - 1) * chunkSize + 1, least)
            val highest = chunks * chunkSize
            if (lowest <= highest) {
                val wanted = Math.floorMod(-(headerLength + TAG * chunks), quantum.toLong())
                val total = lowest + Math.floorMod(wanted - lowest, quantum.toLong())
                if (total <= highest) {
                    val padding = total - plain
                    if (padding > MAX_PADDING) throw IllegalStateException("no padding brings the file to a multiple of $quantum")
                    return padding.toInt()
                }
            }
            chunks++
        }
    }

    /** Derives the stream's key from the KEM's secret [ikm], which it wipes. */
    internal fun streamKey(ikm: ByteArray, header: Header, recipient: Recipient): StreamKey {
        val label = if (header.version == VERSION) INFO_V3 else INFO_V1
        var material: ByteArray? = null
        try {
            material = Hkdf.derive(ikm, header.salt, label + header.bytes + recipient.encoded, 32 + PREFIX)
            return StreamKey(SecretKeySpec(material, 0, 32, "AES"), material.copyOfRange(32, 32 + PREFIX))
        } finally {
            ikm.fill(0)
            material?.fill(0)
        }
    }

    internal fun nonce(prefix: ByteArray, index: Long, last: Boolean): GCMParameterSpec {
        require(index in 0..0xffffffffL) { "stream too long" }
        val nonce = ByteBuffer.allocate(12).put(prefix).putInt(index.toInt()).put(if (last) 1 else 0).array()
        return GCMParameterSpec(TAG * 8, nonce)
    }
}

/**
 * Writes a sealed stream. Closing it pads the file to a multiple of [quantum] and writes the
 * final chunk; a stream abandoned midway stays unreadable. [version] is the format written: 3
 * for a hybrid recipient and no other, 2 for a P-256 one, which tests may also give 1 to check
 * that it still reads.
 */
class SealedOutputStream(
    private val out: OutputStream,
    private val recipient: Recipient,
    chunkSize: Int = SealedFormat.DEFAULT_CHUNK,
    private val quantum: Int = SealedFormat.MEDIA_QUANTUM,
    version: Byte = SealedFormat.versionFor(recipient),
) : OutputStream() {
    private val header: SealedFormat.Header
    private val streamKey: SealedFormat.StreamKey
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val buffer = ByteArray(chunkSize)
    private val output = ByteArray(chunkSize + SealedFormat.TAG)
    private var buffered = 0
    private var index = 0L
    private var closed = false

    /** Plaintext bytes written so far. */
    var bytesWritten = 0L
        private set

    init {
        require((version == SealedFormat.VERSION) == (recipient is HybridRecipient)) { "version $version cannot be written for this recipient" }
        require(version != SealedFormat.VERSION || chunkSize == SealedFormat.DEFAULT_CHUNK) { "version $version is written in chunks of ${SealedFormat.DEFAULT_CHUNK}" }
        when (recipient) {
            is HybridRecipient -> {
                val encapsulated = HybridKem.encapsulate(recipient.key)
                header = try {
                    SealedFormat.newHeader(chunkSize, encapsulated.ephemeralKey, encapsulated.kemCiphertext, version)
                } catch (e: Throwable) {
                    encapsulated.ikm.fill(0)
                    throw e
                }
                streamKey = SealedFormat.streamKey(encapsulated.ikm, header, recipient)
            }
            is P256Recipient -> {
                val ephemeral = EcKeys.generate(EcCurve.P256)
                header = SealedFormat.newHeader(chunkSize, ephemeral.public.encoded, null, version)
                streamKey = SealedFormat.streamKey(EcKeys.agree(ephemeral.private, recipient.key), header, recipient)
            }
        }
        out.write(header.bytes)
    }

    override fun write(b: Int) {
        write(byteArrayOf(b.toByte()), 0, 1)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (closed) throw IOException("stream closed")
        append(b, off, len)
        bytesWritten += len
    }

    private fun append(b: ByteArray, off: Int, len: Int) {
        var offset = off
        var remaining = len
        while (remaining > 0) {
            // A full buffer is only known not to be the last chunk once more data arrives.
            if (buffered == buffer.size) emit(last = false)
            val n = minOf(remaining, buffer.size - buffered)
            System.arraycopy(b, offset, buffer, buffered, n)
            buffered += n
            offset += n
            remaining -= n
        }
    }

    /** Appends the padding that brings the file to a multiple of the size quantum; see [SealedFormat]. */
    private fun pad() {
        val padding = SealedFormat.paddingFor(header.bytes.size, index * buffer.size + buffered, buffer.size, quantum)
        val zeros = ByteArray(minOf(padding - SealedFormat.TRAILER, 8 * 1024))
        var remaining = padding - SealedFormat.TRAILER
        while (remaining > 0) {
            val n = minOf(remaining, zeros.size)
            append(zeros, 0, n)
            remaining -= n
        }
        append(ByteBuffer.allocate(SealedFormat.TRAILER).putInt(padding).array(), 0, SealedFormat.TRAILER)
    }

    private fun emit(last: Boolean) {
        cipher.init(Cipher.ENCRYPT_MODE, streamKey.key, SealedFormat.nonce(streamKey.prefix, index, last))
        cipher.updateAAD(header.bytes)
        val n = cipher.doFinal(buffer, 0, buffered, output, 0)
        out.write(output, 0, n)
        index++
        buffered = 0
    }

    override fun flush() = out.flush()

    override fun close() {
        if (closed) return
        closed = true
        try {
            if (header.padded) pad()
            emit(last = true)
            out.flush()
        } finally {
            buffer.fill(0)
            out.close()
        }
    }

    /**
     * Drops the stream with no final chunk, for a file that is to be deleted: nothing more is
     * written or synced, and the plaintext held for the next chunk is wiped.
     */
    fun abandon() {
        if (closed) return
        closed = true
        buffer.fill(0)
        runCatching { out.close() }
    }
}

/**
 * Random-access reader for a sealed file. Thread-safe; decrypted chunks never leave memory.
 * [open] gives the file's storage; tests make its reads fail.
 */
class SealedFile internal constructor(file: File, keys: VaultKeys, open: (File) -> RandomAccessFile) : Closeable {
    constructor(file: File, keys: VaultKeys) : this(file, keys, { RandomAccessFile(it, "r") })

    private val raf = open(file)
    private val header: SealedFormat.Header
    private lateinit var streamKey: SealedFormat.StreamKey
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val cipherChunk: Int
    private val chunkCount: Long
    private val fileLength: Long
    private val ciphertext: ByteArray
    private val plain: ByteArray
    private var plainIndex = -1L
    private var plainLength = 0

    /** Plaintext length in bytes, the padding left out. */
    val size: Long

    /** The key pair this file is sealed to: the vault's current one, or a retired one. */
    val sealedTo: Recipient

    /** The format version the file was written with; see [SealedFormat.VERSION]. */
    val version: Byte

    init {
        try {
            header = SealedFormat.readHeader(raf)
            version = header.version
            cipherChunk = header.chunkSize + SealedFormat.TAG
            fileLength = raf.length()
            val body = fileLength - header.bytes.size
            if (body < SealedFormat.TAG) throw SealedFormatException("truncated sealed file")
            chunkCount = (body + cipherChunk - 1) / cipherChunk
            val lastLength = body - (chunkCount - 1) * cipherChunk
            if (lastLength < SealedFormat.TAG) throw SealedFormatException("truncated sealed file")
            val sealedLength = body - chunkCount * SealedFormat.TAG
            // Only the pairs of the file's kind, among the current and retired ones, can open it.
            val all = listOf(keys) + keys.retired
            val candidates = if (version == SealedFormat.VERSION) all.filterIsInstance<HybridKeys>() else all.filterIsInstance<P256Keys>()
            if (candidates.isEmpty()) throw SealedFormatException("sealed to a key the vault no longer has")
            // Taken once a pair may open the file: an older version's chunks are as large as it says.
            ciphertext = ByteArray(cipherChunk)
            plain = ByteArray(header.chunkSize)
            sealedTo = if (candidates.size == 1) {
                streamKey = streamKeyFor(candidates[0])
                candidates[0].recipient
            } else {
                // Nothing in the header says which pair a file is sealed to; the first chunk tells.
                // A tag that does not match says "not this pair". Anything else, a failed read
                // among them, says nothing of the pair, and is thrown as it is.
                candidates.firstOrNull { candidate ->
                    streamKey = streamKeyFor(candidate)
                    try {
                        load(0)
                        true
                    } catch (e: BadPaddingException) {
                        false
                    }
                }?.recipient ?: throw SealedFormatException("sealed to a key the vault no longer has")
            }
            size = if (header.padded) sealedLength - paddingLength(sealedLength) else sealedLength
        } catch (e: Throwable) {
            // Out of memory too: the file must not stay open behind it.
            raf.close()
            throw e
        }
    }

    /**
     * How many padding bytes end the [sealedLength] bytes of plaintext: what the trailer says,
     * once every byte before it that it counts is found to be zero. Anything else is a file
     * that was not written by this format.
     */
    private fun paddingLength(sealedLength: Long): Int {
        if (sealedLength < SealedFormat.TRAILER) throw SealedFormatException("missing padding")
        val trailer = ByteArray(SealedFormat.TRAILER)
        readWithin(sealedLength, sealedLength - SealedFormat.TRAILER, trailer, 0, trailer.size)
        val padding = ByteBuffer.wrap(trailer).getInt()
        if (padding < SealedFormat.TRAILER || padding > SealedFormat.MAX_PADDING || padding > sealedLength) throw SealedFormatException("bad padding")
        val zeros = ByteArray(minOf(padding - SealedFormat.TRAILER, 8 * 1024))
        var position = sealedLength - padding
        val end = sealedLength - SealedFormat.TRAILER
        while (position < end) {
            val n = readWithin(sealedLength, position, zeros, 0, minOf(zeros.size.toLong(), end - position).toInt())
            if (n <= 0) throw EOFException()
            for (i in 0 until n) if (zeros[i] != 0.toByte()) throw SealedFormatException("bad padding")
            position += n
        }
        return padding
    }

    private fun streamKeyFor(candidate: VaultKeys): SealedFormat.StreamKey = when (candidate) {
        is HybridKeys -> {
            val kemCiphertext = header.kemCiphertext ?: throw SealedFormatException("no KEM ciphertext")
            SealedFormat.streamKey(HybridKem.decapsulate(candidate.privateKey, header.ephemeralKey, kemCiphertext), header, candidate.recipient)
        }
        is P256Keys -> {
            val ephemeral = SealedFormat.headerKey { EcKeys.legacyP256PublicKey(header.ephemeralKey) }
            SealedFormat.streamKey(EcKeys.agree(candidate.privateKey, ephemeral), header, candidate.recipient)
        }
    }

    /** Reads up to [length] bytes at [position]; returns -1 at the end. */
    @Synchronized
    fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int = readWithin(size, position, dst, offset, length)

    /** [read], over the first [limit] bytes of the plaintext: the whole of it, padding included, while the padding is being measured. */
    private fun readWithin(limit: Long, position: Long, dst: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (position >= limit) return -1
        var pos = position
        var out = offset
        var remaining = minOf(length.toLong(), limit - position).toInt()
        var total = 0
        while (remaining > 0) {
            val index = pos / header.chunkSize
            val within = (pos % header.chunkSize).toInt()
            load(index)
            val n = minOf(remaining, plainLength - within)
            if (n <= 0) throw EOFException()
            System.arraycopy(plain, within, dst, out, n)
            pos += n
            out += n
            remaining -= n
            total += n
        }
        return total
    }

    private fun load(index: Long) {
        if (index == plainIndex) return
        plainIndex = -1
        val last = index == chunkCount - 1
        val start = header.bytes.size + index * cipherChunk
        val length = if (last) (fileLength - start).toInt() else cipherChunk
        raf.seek(start)
        raf.readFully(ciphertext, 0, length)
        cipher.init(Cipher.DECRYPT_MODE, streamKey.key, SealedFormat.nonce(streamKey.prefix, index, last))
        cipher.updateAAD(header.bytes)
        plainLength = cipher.doFinal(ciphertext, 0, length, plain, 0)
        plainIndex = index
    }

    /** Reads and authenticates the whole file. For small files such as metadata and thumbnails. */
    fun readAll(): ByteArray {
        require(size <= Int.MAX_VALUE - 64) { "file too large to read at once" }
        val out = ByteArray(size.toInt())
        var pos = 0
        while (pos < out.size) {
            val n = read(pos.toLong(), out, pos, out.size - pos)
            if (n < 0) throw EOFException()
            pos += n
        }
        // An empty unpadded file still has its final chunk, and only decrypting it proves it is
        // genuine; a padded one had its last chunk decrypted for the padding when opened.
        if (out.isEmpty()) synchronized(this) { load(0) }
        return out
    }

    fun inputStream(start: Long = 0): InputStream = object : InputStream() {
        private var position = start

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = this@SealedFile.read(position, b, off, len)
            if (n > 0) position += n
            return n
        }

        override fun skip(n: Long): Long {
            val skipped = n.coerceIn(0, size - position)
            position += skipped
            return skipped
        }

        override fun available(): Int = (size - position).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
    }

    @Synchronized
    override fun close() {
        plain.fill(0)
        plainIndex = -1
        raf.close()
    }
}

/** Small whole files sealed to the vault: written atomically, readable only when unlocked. */
object SealedBlob {
    /** One writer at a time for each file: two at once would write over each other's copy. */
    fun write(file: File, recipient: Recipient, bytes: ByteArray) = synchronized(FileLocks.of(file)) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        try {
            // Synced before the rename, as the vault header is, so a power cut right after it
            // leaves the previous file in place rather than an empty new one.
            SealedOutputStream(SyncedFileOutputStream(tmp).buffered(), recipient, quantum = SealedFormat.SMALL_QUANTUM).use { it.write(bytes) }
            if (!tmp.moveOver(file)) throw IOException("cannot write ${file.name}")
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    /** Null when the file does not exist. The caller wipes the result once decoded. */
    fun read(file: File, keys: VaultKeys): ByteArray? =
        if (!file.exists()) null else SealedFile(file, keys).use { it.readAll() }
}

/**
 * Locks taken by whatever puts a sealed file in place or takes it away, per path: the vault's
 * saves and deletions, and [io.github.firebirks.booruvault.vault.VaultRekeyer], whose copy must
 * not land over a file replaced or deleted after it last looked. Striped, so the paths of a
 * large vault do not each keep a lock of their own; two files that share one wait for each other
 * a moment. No one holds two at once, but through [holdingBoth], which takes them in one order.
 */
object FileLocks {
    private val stripes = Array(64) { Any() }

    fun of(file: File): Any = stripes[stripeOf(file)]

    /** Runs [action] under the locks of [one] and [other], for a file that takes the other's place. */
    fun <T> holdingBoth(one: File, other: File, action: () -> T): T {
        val a = stripeOf(one)
        val b = stripeOf(other)
        return synchronized(stripes[minOf(a, b)]) { synchronized(stripes[maxOf(a, b)]) { action() } }
    }

    private fun stripeOf(file: File): Int = Math.floorMod(file.absolutePath.hashCode(), stripes.size)

    /** Deletes [file] under its lock. */
    fun delete(file: File): Boolean = synchronized(of(file)) { file.delete() }
}

/**
 * Synced to storage as it closes, the first time only: Android's finalizer closes a stream again
 * even if it was closed, and a sync then would fail on the released descriptor.
 */
internal class SyncedFileOutputStream(file: File) : FileOutputStream(file) {
    @Volatile
    private var closed = false

    override fun close() {
        if (closed) return
        closed = true
        try {
            fd.sync()
        } finally {
            super.close()
        }
    }

    /** Closes without a sync, for a file that is to be deleted. */
    fun abandon() {
        if (closed) return
        closed = true
        super.close()
    }
}
