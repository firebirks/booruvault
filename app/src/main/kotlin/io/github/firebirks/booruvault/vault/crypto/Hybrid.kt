package io.github.firebirks.booruvault.vault.crypto

import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.interfaces.ECPublicKey
import javax.security.auth.Destroyable

private val PUBLIC_MAGIC = "BVK2".toByteArray(Charsets.US_ASCII)
private val PRIVATE_MAGIC = "BVP2".toByteArray(Charsets.US_ASCII)

/** Runs [block] on a big-endian view of [bytes]; any length problem becomes a [GeneralSecurityException]. */
private inline fun <T> parsing(bytes: ByteArray, what: String, block: (ByteBuffer) -> T): T = try {
    block(ByteBuffer.wrap(bytes))
} catch (e: GeneralSecurityException) {
    throw e
} catch (e: RuntimeException) {
    throw GeneralSecurityException("malformed $what", e)
}

private fun ByteBuffer.u16(): Int = short.toInt() and 0xffff

private fun ByteBuffer.bytes(n: Int): ByteArray {
    if (n < 0 || n > remaining()) throw GeneralSecurityException("truncated")
    return ByteArray(n).also { get(it) }
}

private fun ByteBuffer.magic(expected: ByteArray) {
    if (!bytes(expected.size).contentEquals(expected)) throw GeneralSecurityException("wrong magic")
}

/** A P-384 key and an ML-KEM-1024 encapsulation key, which together are one recipient. */
class HybridPublicKey private constructor(val ec: ECPublicKey, val kem: ByteArray, val encoded: ByteArray) {
    companion object {
        const val ENCODED_BYTES = 4 + 2 + 120 + 2 + MlKem.PUBLIC_KEY_BYTES

        fun of(ec: ECPublicKey, kem: ByteArray): HybridPublicKey {
            val ecEncoded = ec.encoded ?: throw GeneralSecurityException("EC key has no encoding")
            val strictEc = EcKeys.publicKey(ecEncoded, EcCurve.P384)
            MlKem.checkPublicKey(kem)
            val kemCopy = kem.copyOf()
            val encoded = ByteBuffer.allocate(ENCODED_BYTES)
                .put(PUBLIC_MAGIC).putShort(ecEncoded.size.toShort()).put(ecEncoded)
                .putShort(kemCopy.size.toShort()).put(kemCopy).array()
            return HybridPublicKey(strictEc, kemCopy, encoded)
        }

        /** Strict; [GeneralSecurityException] on anything but the exact layout. */
        fun decode(encoded: ByteArray): HybridPublicKey = parsing(encoded, "hybrid public key") { buffer ->
            if (encoded.size != ENCODED_BYTES) throw GeneralSecurityException("unexpected hybrid public key length")
            buffer.magic(PUBLIC_MAGIC)
            if (buffer.u16() != EcCurve.P384.spkiBytes) throw GeneralSecurityException("bad EC length")
            val ec = EcKeys.publicKey(buffer.bytes(EcCurve.P384.spkiBytes), EcCurve.P384)
            if (buffer.u16() != MlKem.PUBLIC_KEY_BYTES) throw GeneralSecurityException("bad ML-KEM length")
            of(ec, buffer.bytes(MlKem.PUBLIC_KEY_BYTES))
        }
    }
}

/** The P-384 private key and the 64-byte ML-KEM seed. */
class HybridPrivateKey(val ec: PrivateKey, val kemSeed: ByteArray) {
    /** A fresh array; the caller wipes it. */
    fun encode(): ByteArray {
        val pkcs8 = ec.encoded ?: throw GeneralSecurityException("EC private key has no encoding")
        try {
            if (pkcs8.size !in 1..512) throw GeneralSecurityException("unexpected PKCS#8 length")
            return ByteBuffer.allocate(4 + 2 + pkcs8.size + 2 + kemSeed.size)
                .put(PRIVATE_MAGIC).putShort(pkcs8.size.toShort()).put(pkcs8)
                .putShort(kemSeed.size.toShort()).put(kemSeed).array()
        } finally {
            pkcs8.fill(0)
        }
    }

    /** Wipes the seed, and the EC key too where the platform lets it be destroyed. */
    fun wipe() {
        kemSeed.fill(0)
        try {
            (ec as? Destroyable)?.destroy()
        } catch (_: Exception) {
            // Not every platform key can be destroyed.
        }
    }

    companion object {
        /**
         * Whether [blob] has the layout [decode] reads, its P-384 key well formed as BouncyCastle
         * reads it ([KeyBytes]): a second opinion on a refusal by the platform. Nothing is thrown;
         * the key's bytes copied out are wiped.
         */
        fun wellFormed(blob: ByteArray): Boolean {
            var pkcs8: ByteArray? = null
            return try {
                val buffer = ByteBuffer.wrap(blob)
                val magic = ByteArray(PRIVATE_MAGIC.size).also { buffer.get(it) }
                val n = buffer.u16()
                if (!magic.contentEquals(PRIVATE_MAGIC) || n !in 1..512 || n > buffer.remaining()) return false
                pkcs8 = ByteArray(n).also { buffer.get(it) }
                buffer.remaining() == 2 + MlKem.SEED_BYTES && buffer.u16() == MlKem.SEED_BYTES &&
                    KeyBytes.wellFormedPrivate(pkcs8, EcCurve.P384)
            } catch (e: RuntimeException) {
                false
            } finally {
                pkcs8?.fill(0)
            }
        }

        fun decode(blob: ByteArray): HybridPrivateKey = parsing(blob, "hybrid private key") { buffer ->
            buffer.magic(PRIVATE_MAGIC)
            val n = buffer.u16()
            if (n !in 1..512) throw GeneralSecurityException("bad PKCS#8 length")
            val pkcs8 = buffer.bytes(n)
            val ec = try {
                EcKeys.privateKey(pkcs8, EcCurve.P384)
            } finally {
                pkcs8.fill(0)
            }
            if (buffer.u16() != MlKem.SEED_BYTES) throw GeneralSecurityException("bad seed length")
            val seed = buffer.bytes(MlKem.SEED_BYTES)
            if (buffer.hasRemaining()) {
                seed.fill(0)
                throw GeneralSecurityException("trailing bytes")
            }
            HybridPrivateKey(ec, seed)
        }
    }
}

class HybridKeyPair(val publicKey: HybridPublicKey, val privateKey: HybridPrivateKey)

/** The KEM: ECDH on P-384 and ML-KEM-1024, whose two secrets are concatenated for the caller's HKDF. */
object HybridKem {
    class Encapsulated(val ephemeralKey: ByteArray, val kemCiphertext: ByteArray, val ikm: ByteArray)

    fun generate(): HybridKeyPair {
        val ec = EcKeys.generate(EcCurve.P384)
        val kem = MlKem.generate()
        return try {
            HybridKeyPair(
                HybridPublicKey.of(ec.public as ECPublicKey, kem.publicKey),
                HybridPrivateKey(ec.private, kem.seed.copyOf()),
            )
        } finally {
            kem.seed.fill(0)
        }
    }

    fun isPair(privateKey: HybridPrivateKey, publicKey: HybridPublicKey): Boolean {
        if (!EcKeys.isPair(privateKey.ec, publicKey.ec)) return false
        val derived = MlKem.publicKeyOf(privateKey.kemSeed)
        return MessageDigest.isEqual(derived, publicKey.kem)
    }

    /**
     * ikm = ECDH-P384 secret (48) || ML-KEM secret (32); the caller wipes it. The ephemeral key is
     * held to the strict encoding a reader asks for: what is written must read back.
     */
    fun encapsulate(recipient: HybridPublicKey): Encapsulated {
        val ephemeral = EcKeys.generate(EcCurve.P384)
        val ephemeralKey = ephemeral.public.encoded ?: throw GeneralSecurityException("EC key has no encoding")
        EcKeys.publicKey(ephemeralKey, EcCurve.P384)
        val ecdh = EcKeys.agree(ephemeral.private, recipient.ec)
        var secret: ByteArray? = null
        try {
            val encapsulation = MlKem.encapsulate(recipient.kem)
            secret = encapsulation.secret
            return Encapsulated(ephemeralKey, encapsulation.ciphertext, ecdh + secret)
        } finally {
            ecdh.fill(0)
            secret?.fill(0)
        }
    }

    /** Validates both inputs strictly (P-384 canonical, ciphertext 1568); returns ikm. */
    fun decapsulate(key: HybridPrivateKey, ephemeralKey: ByteArray, kemCiphertext: ByteArray): ByteArray {
        val ephemeral = EcKeys.publicKey(ephemeralKey, EcCurve.P384)
        val secret = MlKem.decapsulate(key.kemSeed, kemCiphertext)
        var ecdh: ByteArray? = null
        try {
            ecdh = EcKeys.agree(key.ec, ephemeral)
            return ecdh + secret
        } finally {
            ecdh?.fill(0)
            secret.fill(0)
        }
    }
}

/** A small secret sealed to a [HybridPublicKey]; the successor of [EciesBox]. */
object HybridBox {
    private val INFO = "BooruVault key box v2".toByteArray()

    fun seal(recipient: HybridPublicKey, plaintext: ByteArray, aad: ByteArray): ByteArray {
        val encapsulated = HybridKem.encapsulate(recipient)
        val key = boxKey(encapsulated.ikm, encapsulated.ephemeralKey, encapsulated.kemCiphertext, recipient)
        val box = try {
            Aead.seal(key, plaintext, aad + encapsulated.ephemeralKey + encapsulated.kemCiphertext)
        } finally {
            key.fill(0)
        }
        return ByteBuffer.allocate(2 + encapsulated.ephemeralKey.size + 2 + encapsulated.kemCiphertext.size + box.size)
            .putShort(encapsulated.ephemeralKey.size.toShort()).put(encapsulated.ephemeralKey)
            .putShort(encapsulated.kemCiphertext.size.toShort()).put(encapsulated.kemCiphertext)
            .put(box).array()
    }

    /**
     * Throws [GeneralSecurityException] when [key] is not the pair the box was sealed to, or the
     * box was altered: a tag that does not match ([javax.crypto.BadPaddingException]), or the box's
     * own bytes, its lengths or its ephemeral key, failing their checks ([BoxFormatException]),
     * which are made before any key is used.
     */
    fun open(key: HybridPrivateKey, recipient: HybridPublicKey, blob: ByteArray, aad: ByteArray): ByteArray {
        val (ephemeralKey, ciphertext, sealed) = boxFormat {
            parsing(blob, "box") { buffer ->
                if (buffer.u16() != EcCurve.P384.spkiBytes) throw GeneralSecurityException("bad box")
                val ephemeralKey = buffer.bytes(EcCurve.P384.spkiBytes)
                if (buffer.u16() != MlKem.CIPHERTEXT_BYTES) throw GeneralSecurityException("bad box")
                val ciphertext = buffer.bytes(MlKem.CIPHERTEXT_BYTES)
                if (buffer.remaining() < Aead.OVERHEAD) throw GeneralSecurityException("bad box")
                Triple(ephemeralKey, ciphertext, buffer.bytes(buffer.remaining()))
            }
        }
        ephemeralKeyOfBox(ephemeralKey, EcCurve.P384) { EcKeys.publicKey(ephemeralKey, EcCurve.P384) }
        val derived = boxKey(HybridKem.decapsulate(key, ephemeralKey, ciphertext), ephemeralKey, ciphertext, recipient)
        try {
            return Aead.open(derived, sealed, aad + ephemeralKey + ciphertext)
        } finally {
            derived.fill(0)
        }
    }

    private fun boxKey(ikm: ByteArray, ephemeralKey: ByteArray, ciphertext: ByteArray, recipient: HybridPublicKey): ByteArray = try {
        Hkdf.derive(ikm, ByteArray(0), INFO + ephemeralKey + ciphertext + recipient.encoded, 32)
    } finally {
        ikm.fill(0)
    }
}
