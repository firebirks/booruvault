package io.github.firebirks.booruvault.vault.crypto

import org.bouncycastle.crypto.ec.CustomNamedCurves
import org.bouncycastle.math.ec.FixedPointCombMultiplier
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.NoSuchAlgorithmException
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPublicKeySpec
import java.security.spec.ECPoint
import java.security.spec.EllipticCurve
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal val secureRandom = SecureRandom()

fun randomBytes(n: Int): ByteArray = ByteArray(n).also(secureRandom::nextBytes)

fun ByteArray.toBase64(): String = Base64.getEncoder().encodeToString(this)
fun String.fromBase64(): ByteArray = Base64.getDecoder().decode(this)

/** Handling of secrets in memory that the app owns and can therefore overwrite. */
object Secrets {
    /** UTF-8 bytes of [chars] without an intermediate String; the caller wipes the result. */
    fun utf8(chars: CharArray): ByteArray {
        val encoded = Charsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
            .encode(CharBuffer.wrap(chars))
        val out = ByteArray(encoded.remaining())
        encoded.get(out)
        if (encoded.hasArray()) encoded.array().fill(0)
        return out
    }

    fun wipe(chars: CharArray) = chars.fill('\u0000')
}

/** RFC 5869 HKDF with HMAC-SHA256. */
object Hkdf {
    /** Every block of output the app holds on the way, the pseudorandom key among them, is wiped. */
    fun derive(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..255 * 32)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        val out = ByteArray(length)
        var block = ByteArray(0)
        try {
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            var pos = 0
            var counter = 1
            while (pos < length) {
                mac.update(block)
                mac.update(info)
                mac.update(counter.toByte())
                val next = mac.doFinal()
                // T(n - 1) is the key's material too: wiped before it is let go.
                block.fill(0)
                block = next
                val n = minOf(block.size, length - pos)
                System.arraycopy(block, 0, out, pos, n)
                pos += n
                counter++
            }
            return out
        } catch (e: Throwable) {
            out.fill(0)
            throw e
        } finally {
            prk.fill(0)
            block.fill(0)
        }
    }
}

/** One-shot AES-256-GCM for small secrets. Output is nonce(12) || ciphertext || tag(16). */
object Aead {
    private const val NONCE = 12
    private const val TAG_BITS = 128

    /** What a sealed blob holds beyond its plaintext: the nonce and the tag. */
    const val OVERHEAD = NONCE + TAG_BITS / 8

    fun seal(key: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray {
        val nonce = randomBytes(NONCE)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(aad)
        return nonce + cipher.doFinal(plaintext)
    }

    /**
     * Throws [GeneralSecurityException] when the key is wrong or the data was altered. The
     * plaintext is written into an array the app owns: a provider that decrypts into one of its
     * own and returns a copy would leave the plaintext, a private key, where nothing wipes it.
     */
    fun open(key: ByteArray, blob: ByteArray, aad: ByteArray): ByteArray {
        if (blob.size < NONCE + 16) throw GeneralSecurityException("ciphertext too short")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, blob, 0, NONCE))
        cipher.updateAAD(aad)
        val out = ByteArray(cipher.getOutputSize(blob.size - NONCE))
        val n = try {
            cipher.doFinal(blob, NONCE, blob.size - NONCE, out, 0)
        } catch (e: Throwable) {
            out.fill(0)
            throw e
        }
        if (n == out.size) return out
        return try {
            out.copyOf(n)
        } finally {
            out.fill(0)
        }
    }
}

/**
 * A small secret sealed to a public key: ECIES with a fresh P-256 pair, ECDH, HKDF-SHA256 and
 * AES-256-GCM. Output is ephemeralKeyLength(2) || ephemeralKey(X.509) || nonce || ciphertext || tag.
 */
object EciesBox {
    private val INFO = "BooruVault key box v1".toByteArray()

    fun seal(recipient: P256Recipient, plaintext: ByteArray, aad: ByteArray): ByteArray {
        val ephemeral = EcKeys.generate(EcCurve.P256)
        val ephemeralKey = ephemeral.public.encoded
        val key = boxKey(EcKeys.agree(ephemeral.private, recipient.key), ephemeralKey, recipient)
        val box = try {
            Aead.seal(key, plaintext, aad + ephemeralKey)
        } finally {
            key.fill(0)
        }
        return java.nio.ByteBuffer.allocate(2 + ephemeralKey.size + box.size)
            .putShort(ephemeralKey.size.toShort()).put(ephemeralKey).put(box).array()
    }

    /**
     * Throws [GeneralSecurityException] when [keys] are not the pair the box was sealed to, or the
     * box was altered: a tag that does not match ([javax.crypto.BadPaddingException]), or the box's
     * own bytes, its lengths or its ephemeral key, failing their checks ([BoxFormatException]).
     */
    fun open(keys: P256Keys, blob: ByteArray, aad: ByteArray): ByteArray {
        if (blob.size < 2) throw BoxFormatException("box too short")
        val length = ((blob[0].toInt() and 0xff) shl 8) or (blob[1].toInt() and 0xff)
        if (length !in 1..512 || blob.size < 2 + length + Aead.OVERHEAD) throw BoxFormatException("bad box")
        val ephemeralKey = blob.copyOfRange(2, 2 + length)
        val ephemeral = ephemeralKeyOfBox(ephemeralKey, EcCurve.P256) { EcKeys.legacyP256PublicKey(ephemeralKey) }
        val key = boxKey(EcKeys.agree(keys.privateKey, ephemeral), ephemeralKey, keys.recipient)
        return try {
            Aead.open(key, blob.copyOfRange(2 + length, blob.size), aad + ephemeralKey)
        } finally {
            key.fill(0)
        }
    }

    private fun boxKey(shared: ByteArray, ephemeralKey: ByteArray, recipient: P256Recipient): ByteArray = try {
        Hkdf.derive(shared, ByteArray(0), INFO + ephemeralKey + recipient.encoded, 32)
    } finally {
        shared.fill(0)
    }
}

/**
 * A box ([EciesBox], [HybridBox]) whose own bytes fail their checks: lengths that do not hold, or
 * an ephemeral key that does not decode. The box's bytes alone decide it, as they decide a
 * [SealedFormatException]; a provider short of an algorithm never throws it.
 */
class BoxFormatException(message: String, cause: Throwable? = null) : GeneralSecurityException(message, cause)

/** [decode] of a box's own layout: what fails it, a provider short of an algorithm aside, is the box's [BoxFormatException]. */
internal inline fun <T> boxFormat(decode: () -> T): T = try {
    decode()
} catch (e: BoxFormatException) {
    throw e
} catch (e: NoSuchAlgorithmException) {
    throw e
} catch (e: GeneralSecurityException) {
    throw BoxFormatException("bad box", e)
}

/**
 * [decode] of a box's ephemeral key, [spki] on [curve]. Refused, it is the box's
 * [BoxFormatException] only when [KeyBytes] refuses the same bytes too: a key BouncyCastle reads
 * whole was refused for the platform's own reasons, and that failure is thrown as it is.
 */
internal inline fun <T> ephemeralKeyOfBox(spki: ByteArray, curve: EcCurve, decode: () -> T): T = try {
    decode()
} catch (e: NoSuchAlgorithmException) {
    throw e
} catch (e: GeneralSecurityException) {
    if (KeyBytes.wellFormedPublic(spki, curve)) throw e
    throw BoxFormatException("bad ephemeral key", e)
}

/** The two named curves the vault uses, with the size of a canonical uncompressed X.509 public key on each. */
enum class EcCurve(val jcaName: String, val spkiBytes: Int) {
    P256("secp256r1", 91),
    P384("secp384r1", 120);

    /** The curve's parameters, taken once from a key the platform generates on it. */
    internal val params: ECParameterSpec by lazy {
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec(jcaName), secureRandom)
        }.generateKeyPair().let { (it.public as ECPublicKey).params }
    }
}

/** EC key handling for the vault's key pairs, strict about which curve a key is on. */
object EcKeys {
    fun generate(curve: EcCurve): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec(curve.jcaName), secureRandom)
    }.generateKeyPair()

    /**
     * The canonical named-curve uncompressed X.509 encoding of a point of [curve], byte for byte:
     * on the curve and not the identity. Anything else throws [GeneralSecurityException].
     */
    fun publicKey(x509: ByteArray, curve: EcCurve): ECPublicKey {
        if (x509.size != curve.spkiBytes) throw InvalidKeyException("unexpected public key length")
        val key = decodePublic(x509, curve)
        val canonical = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(key.w, curve.params)).encoded
        if (!canonical.contentEquals(x509)) throw InvalidKeyException("public key is not canonical")
        return key
    }

    /** For what 0.7.x wrote: any encoding the platform decodes, but still refused off P-256 or off the curve. */
    fun legacyP256PublicKey(x509: ByteArray): ECPublicKey = decodePublic(x509, EcCurve.P256)

    /** Refuses a key on another curve. */
    fun privateKey(pkcs8: ByteArray, curve: EcCurve): PrivateKey {
        val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
        val params = (key as? ECPrivateKey)?.params ?: throw InvalidKeyException("not an EC private key")
        if (!sameCurve(params, curve.params)) throw InvalidKeyException("private key is on another curve")
        return key
    }

    fun agree(privateKey: PrivateKey, publicKey: PublicKey): ByteArray =
        KeyAgreement.getInstance("ECDH").run {
            init(privateKey)
            doPhase(publicKey, true)
            generateSecret()
        }

    /**
     * Whether [publicKey] is exactly [privateKey]'s: the point s·G, computed from the private
     * scalar s with BouncyCastle's fixed-point multiplier on the same named curve, is [publicKey]'s
     * point, both coordinates. An ECDH check would not do: it sees only x, which -Q shares with Q.
     * The scalar is read from the key as a [java.math.BigInteger], which cannot be wiped.
     */
    fun isPair(privateKey: PrivateKey, publicKey: ECPublicKey): Boolean {
        val curve = EcCurve.values().firstOrNull { sameCurve(publicKey.params, it.params) } ?: return false
        val ec = privateKey as? ECPrivateKey ?: return false
        if (!sameCurve(ec.params, curve.params)) return false
        val domain = CustomNamedCurves.getByName(curve.jcaName) ?: return false
        val s = ec.s ?: return false
        if (s.signum() <= 0 || s >= domain.n) return false
        val point = FixedPointCombMultiplier().multiply(domain.g, s).normalize()
        if (point.isInfinity) return false
        val x = point.affineXCoord.toBigInteger()
        val y = point.affineYCoord.toBigInteger()
        return x == publicKey.w.affineX && y == publicKey.w.affineY
    }

    private fun decodePublic(x509: ByteArray, curve: EcCurve): ECPublicKey {
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(x509)) as? ECPublicKey
            ?: throw InvalidKeyException("not an EC public key")
        if (!sameCurve(key.params, curve.params)) throw InvalidKeyException("public key is on another curve")
        requireOnCurve(key.w, curve.params.curve)
        return key
    }

    private fun sameCurve(a: ECParameterSpec, b: ECParameterSpec) =
        a.curve == b.curve && a.generator == b.generator && a.order == b.order && a.cofactor == b.cofactor

    /** `0 <= x, y < p` and `y^2 = x^3 + ax + b (mod p)`; the identity is refused. */
    private fun requireOnCurve(point: ECPoint, curve: EllipticCurve) {
        if (point == ECPoint.POINT_INFINITY) throw InvalidKeyException("public key is the identity")
        val p = (curve.field as? ECFieldFp)?.p ?: throw InvalidKeyException("not a prime field")
        val x = point.affineX
        val y = point.affineY
        if (x.signum() < 0 || y.signum() < 0 || x >= p || y >= p) throw InvalidKeyException("coordinate out of range")
        val left = y.multiply(y).mod(p)
        val right = x.multiply(x).multiply(x).add(curve.a.multiply(x)).add(curve.b).mod(p)
        if (left != right) throw InvalidKeyException("point is not on the curve")
    }
}
