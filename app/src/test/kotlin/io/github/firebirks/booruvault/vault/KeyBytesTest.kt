package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.vault.crypto.EcCurve
import io.github.firebirks.booruvault.vault.crypto.EcKeys
import io.github.firebirks.booruvault.vault.crypto.HybridKem
import io.github.firebirks.booruvault.vault.crypto.HybridPrivateKey
import io.github.firebirks.booruvault.vault.crypto.KeyBytes
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** BouncyCastle's own reading of key bytes, the second opinion on a refusal by the platform. */
class KeyBytesTest {
    @Test
    fun soundKeysOfTheCurveAskedForAreWellFormed() {
        for (curve in EcCurve.values()) {
            val pair = EcKeys.generate(curve)
            assertTrue(curve.name, KeyBytes.wellFormedPrivate(pair.private.encoded, curve))
            assertTrue(curve.name, KeyBytes.wellFormedPublic(pair.public.encoded, curve))
        }
        assertTrue(HybridPrivateKey.wellFormed(HybridKem.generate().privateKey.encode()))
    }

    @Test
    fun keysOfAnotherCurveOrNoKeysAreNot() {
        val p256 = EcKeys.generate(EcCurve.P256)
        val p384 = EcKeys.generate(EcCurve.P384)
        assertFalse(KeyBytes.wellFormedPrivate(p384.private.encoded, EcCurve.P256))
        assertFalse(KeyBytes.wellFormedPublic(p256.public.encoded, EcCurve.P384))
        for (garbage in listOf(ByteArray(0), Random(1).nextBytes(100), p256.private.encoded + byteArrayOf(0))) {
            assertFalse(KeyBytes.wellFormedPrivate(garbage, EcCurve.P256))
            assertFalse(KeyBytes.wellFormedPublic(garbage, EcCurve.P256))
        }
        // A point off the curve: the last byte of y flipped.
        val offCurve = p384.public.encoded.also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertFalse(KeyBytes.wellFormedPublic(offCurve, EcCurve.P384))
        // A hybrid blob cut short, or holding a P-256 key.
        val hybrid = HybridKem.generate().privateKey.encode()
        assertFalse(HybridPrivateKey.wellFormed(hybrid.copyOf(hybrid.size - 1)))
        assertFalse(HybridPrivateKey.wellFormed(ByteArray(10)))
    }
}
