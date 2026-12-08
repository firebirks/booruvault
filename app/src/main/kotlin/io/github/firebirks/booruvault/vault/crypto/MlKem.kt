package io.github.firebirks.booruvault.vault.crypto

import org.bouncycastle.crypto.kems.MLKEMExtractor
import org.bouncycastle.crypto.kems.MLKEMGenerator
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
import java.security.GeneralSecurityException

/**
 * ML-KEM-1024 (FIPS 203) over BouncyCastle's lightweight API. The private key is kept as its
 * 64-byte seed; every random draw comes from [secureRandom].
 */
object MlKem {
    const val PUBLIC_KEY_BYTES = 1568
    const val CIPHERTEXT_BYTES = 1568
    const val SEED_BYTES = 64
    const val SECRET_BYTES = 32

    private const val Q = 3329
    private const val COEFFICIENT_BYTES = 1536
    private val parameters = MLKEMParameters.ml_kem_1024

    class KeyPair(val publicKey: ByteArray, val seed: ByteArray)
    class Encapsulation(val ciphertext: ByteArray, val secret: ByteArray)

    fun generate(): KeyPair {
        val seed = randomBytes(SEED_BYTES)
        return try {
            KeyPair(publicKeyOf(seed), seed.copyOf())
        } finally {
            seed.fill(0)
        }
    }

    fun publicKeyOf(seed: ByteArray): ByteArray = withPrivateKey(seed) { it.publicKey.copyOf() }

    /** Throws GeneralSecurityException: wrong length, or FIPS 203 §7.2 modulus check fails. */
    fun checkPublicKey(publicKey: ByteArray) {
        if (publicKey.size != PUBLIC_KEY_BYTES) throw GeneralSecurityException("bad ML-KEM key")
        // FIPS 203 §7.2: ByteEncode12(ByteDecode12(ek)) == ek, i.e. every 12-bit coefficient < q.
        // The last 32 bytes (rho) are not checked.
        for (i in 0 until COEFFICIENT_BYTES step 3) {
            val b0 = publicKey[i].toInt() and 0xff
            val b1 = publicKey[i + 1].toInt() and 0xff
            val b2 = publicKey[i + 2].toInt() and 0xff
            if ((b0 or ((b1 and 0x0f) shl 8)) >= Q || ((b1 ushr 4) or (b2 shl 4)) >= Q) {
                throw GeneralSecurityException("bad ML-KEM key")
            }
        }
    }

    /**
     * Calls [checkPublicKey] first. The secret returned is the one copy the app holds, for the
     * caller to wipe; BouncyCastle's own is destroyed here.
     */
    fun encapsulate(publicKey: ByteArray): Encapsulation {
        checkPublicKey(publicKey)
        val generated = MLKEMGenerator(secureRandom)
            .generateEncapsulated(MLKEMPublicKeyParameters(parameters, publicKey))
        try {
            // Each call of getSecret() makes a fresh copy: taken once.
            return Encapsulation(generated.encapsulation, generated.secret)
        } finally {
            generated.destroy()
        }
    }

    /** Throws GeneralSecurityException for a ciphertext that is not exactly 1568 bytes or a seed not 64. */
    fun decapsulate(seed: ByteArray, ciphertext: ByteArray): ByteArray {
        if (ciphertext.size != CIPHERTEXT_BYTES) throw GeneralSecurityException("bad ML-KEM ciphertext")
        return withPrivateKey(seed) { key ->
            val secret = MLKEMExtractor(key).extractSecret(ciphertext)
            try {
                secret.copyOf()
            } finally {
                secret.fill(0)
            }
        }
    }

    private fun <T> withPrivateKey(seed: ByteArray, block: (MLKEMPrivateKeyParameters) -> T): T {
        if (seed.size != SEED_BYTES) throw GeneralSecurityException("bad ML-KEM seed")
        val key = MLKEMPrivateKeyParameters(parameters, seed)
        try {
            return block(key)
        } finally {
            key.destroy()
        }
    }
}
