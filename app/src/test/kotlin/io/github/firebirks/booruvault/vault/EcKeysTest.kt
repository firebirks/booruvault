package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.vault.crypto.EcCurve
import io.github.firebirks.booruvault.vault.crypto.EcKeys
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec

class EcKeysTest {
    private val p384 = EcKeys.generate(EcCurve.P384).public.encoded
    private val p256 = EcKeys.generate(EcCurve.P256).public.encoded

    private fun flipLast(key: ByteArray) = key.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }

    @Test
    fun aCanonicalP384KeyIsAccepted() {
        assertEquals(120, p384.size)
        assertArrayEquals(p384, EcKeys.publicKey(p384, EcCurve.P384).encoded)
    }

    @Test
    fun aCanonicalP256KeyIsAccepted() {
        assertEquals(91, p256.size)
        assertArrayEquals(p256, EcKeys.publicKey(p256, EcCurve.P256).encoded)
    }

    @Test
    fun aP256KeyWhereP384IsDueIsRefused() {
        assertThrows(GeneralSecurityException::class.java) { EcKeys.publicKey(p256, EcCurve.P384) }
        assertThrows(GeneralSecurityException::class.java) { EcKeys.publicKey(p384, EcCurve.P256) }
    }

    @Test
    fun trailingBytesAreRefused() {
        assertThrows(GeneralSecurityException::class.java) { EcKeys.publicKey(p384 + byteArrayOf(0), EcCurve.P384) }
    }

    @Test
    fun aCompressedPointIsRefused() {
        // 0..1 SEQ header, 2..19 AlgorithmIdentifier, 20..22 BIT STRING header, 23 = 0x04, 24..71 X, 72..119 Y.
        val compressed = byteArrayOf(0x30, 0x46) + p384.copyOfRange(2, 20) +
            byteArrayOf(0x03, 0x32, 0x00, (2 + (p384[119].toInt() and 1)).toByte()) + p384.copyOfRange(24, 72)
        assertThrows(GeneralSecurityException::class.java) { EcKeys.publicKey(compressed, EcCurve.P384) }
    }

    @Test
    fun aNonCanonicalEncodingOfAValidPointIsRefused() {
        var key = p384
        while (key[119].toInt() and 1 != 0) key = EcKeys.generate(EcCurve.P384).public.encoded
        val padded = key.copyOf().also { it[22] = 1 } // BIT STRING unused-bits byte
        assertThrows(GeneralSecurityException::class.java) { EcKeys.publicKey(padded, EcCurve.P384) }
    }

    @Test
    fun aPointOffTheCurveIsRefused() {
        assertThrows(GeneralSecurityException::class.java) { EcKeys.publicKey(flipLast(p384), EcCurve.P384) }
        assertThrows(GeneralSecurityException::class.java) { EcKeys.legacyP256PublicKey(flipLast(p256)) }
    }

    @Test
    fun theLegacyDecoderTakesWhatThePlatformWritesOnP256Only() {
        assertArrayEquals(p256, EcKeys.legacyP256PublicKey(p256).encoded)
        assertThrows(GeneralSecurityException::class.java) { EcKeys.legacyP256PublicKey(p384) }
    }

    @Test
    fun aPrivateKeyOfAnotherCurveIsRefused() {
        assertThrows(GeneralSecurityException::class.java) {
            EcKeys.privateKey(EcKeys.generate(EcCurve.P256).private.encoded, EcCurve.P384)
        }
        assertThrows(GeneralSecurityException::class.java) {
            EcKeys.privateKey(EcKeys.generate(EcCurve.P384).private.encoded, EcCurve.P256)
        }
    }

    @Test
    fun isPairTellsPairsApartOnBothCurves() {
        for (curve in EcCurve.values()) {
            val a = EcKeys.generate(curve)
            val b = EcKeys.generate(curve)
            assertTrue(EcKeys.isPair(a.private, a.public as ECPublicKey))
            assertFalse(EcKeys.isPair(a.private, b.public as ECPublicKey))
        }
    }

    @Test
    fun isPairRefusesTheNegatedPublicPointOnBothCurves() {
        for (curve in EcCurve.values()) {
            val a = EcKeys.generate(curve)
            val public = a.public as ECPublicKey
            // -Q shares Q's x-coordinate, which is all an ECDH secret is made of.
            assertTrue(EcKeys.isPair(a.private, public))
            assertFalse(EcKeys.isPair(a.private, negated(public)))
        }
    }

    @Test
    fun isPairStillAcceptsWhatThePlatformDecodes() {
        for (curve in EcCurve.values()) {
            val a = EcKeys.generate(curve)
            val private = EcKeys.privateKey(a.private.encoded, curve)
            val public = EcKeys.publicKey(a.public.encoded, curve)
            assertTrue(EcKeys.isPair(private, public))
        }
    }

    companion object {
        /** The point -Q of [key], on the same curve: (x, p - y). */
        fun negated(key: ECPublicKey): ECPublicKey {
            val p = (key.params.curve.field as ECFieldFp).p
            val point = ECPoint(key.w.affineX, p - key.w.affineY)
            return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, key.params)) as ECPublicKey
        }
    }
}
