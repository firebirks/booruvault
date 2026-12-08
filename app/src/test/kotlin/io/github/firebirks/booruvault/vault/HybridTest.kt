package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.vault.crypto.HybridBox
import io.github.firebirks.booruvault.vault.crypto.HybridKem
import io.github.firebirks.booruvault.vault.crypto.HybridPrivateKey
import io.github.firebirks.booruvault.vault.crypto.HybridPublicKey
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.GeneralSecurityException

class HybridTest {
    private val a = HybridKem.generate()
    private val b = HybridKem.generate()
    private val c = HybridKem.generate()
    private val none = byteArrayOf()

    @Test
    fun thePublicKeyEncodingIsExactAndRoundTrips() {
        assertEquals(1696, a.publicKey.encoded.size)
        assertArrayEquals(a.publicKey.encoded, HybridPublicKey.decode(a.publicKey.encoded).encoded)
    }

    @Test
    fun aPublicKeyWithTrailingMissingOrForeignBytesIsRefused() {
        val good = a.publicKey.encoded
        val badMagic = good.copyOf().also { it[3] = '3'.code.toByte() }
        val badEcLength = good.copyOf().also { it[5] = 119 }
        for (bad in listOf(good + byteArrayOf(0), good.copyOf(1695), badMagic, badEcLength, ByteArray(0), ByteArray(3))) {
            assertThrows(GeneralSecurityException::class.java) { HybridPublicKey.decode(bad) }
        }
    }

    @Test
    fun thePrivateBlobRoundTripsAndStillPairs() {
        val back = HybridPrivateKey.decode(a.privateKey.encode())
        assertTrue(HybridKem.isPair(back, a.publicKey))
        assertFalse(HybridKem.isPair(back, b.publicKey))
    }

    @Test
    fun aPrivateBlobWithTrailingBytesIsRefused() {
        val good = a.privateKey.encode()
        for (bad in listOf(good + byteArrayOf(0), good.copyOf(good.size - 1), ByteArray(0))) {
            assertThrows(GeneralSecurityException::class.java) { HybridPrivateKey.decode(bad) }
        }
    }

    @Test
    fun isPairRefusesASwappedHalf() {
        assertTrue(HybridKem.isPair(a.privateKey, a.publicKey))
        assertFalse(HybridKem.isPair(a.privateKey, HybridPublicKey.of(a.publicKey.ec, b.publicKey.kem)))
        assertFalse(HybridKem.isPair(a.privateKey, HybridPublicKey.of(b.publicKey.ec, a.publicKey.kem)))
    }

    @Test
    fun isPairRefusesTheNegatedEcPoint() {
        assertFalse(HybridKem.isPair(a.privateKey, HybridPublicKey.of(EcKeysTest.negated(a.publicKey.ec), a.publicKey.kem)))
    }

    @Test
    fun aBoxOpensWithItsKeyOnly() {
        val box = HybridBox.seal(a.publicKey, "secret".toByteArray(), "aad".toByteArray())
        assertArrayEquals("secret".toByteArray(), HybridBox.open(a.privateKey, a.publicKey, box, "aad".toByteArray()))
        assertThrows(GeneralSecurityException::class.java) {
            HybridBox.open(b.privateKey, a.publicKey, box, "aad".toByteArray())
        }
    }

    @Test
    fun aBoxOpenedWithTheRightKeyButAnotherRecipientFails() {
        val aad = "aad".toByteArray()
        val box = HybridBox.seal(a.publicKey, "secret".toByteArray(), aad)
        // The key is a's, the recipient the box is bound to is not.
        assertThrows(GeneralSecurityException::class.java) { HybridBox.open(a.privateKey, b.publicKey, box, aad) }
        assertArrayEquals("secret".toByteArray(), HybridBox.open(a.privateKey, a.publicKey, box, aad))
    }

    @Test
    fun aBoxNeedsBothHalves() {
        val mixed = HybridPublicKey.of(a.publicKey.ec, b.publicKey.kem)
        val box = HybridBox.seal(mixed, "secret".toByteArray(), none)
        assertArrayEquals("secret".toByteArray(), HybridBox.open(HybridPrivateKey(a.privateKey.ec, b.privateKey.kemSeed), mixed, box, none))
        assertThrows(GeneralSecurityException::class.java) { HybridBox.open(HybridPrivateKey(a.privateKey.ec, c.privateKey.kemSeed), mixed, box, none) }
        assertThrows(GeneralSecurityException::class.java) { HybridBox.open(HybridPrivateKey(c.privateKey.ec, b.privateKey.kemSeed), mixed, box, none) }
    }

    @Test
    fun everyRegionOfABoxIsAuthenticated() {
        val aad = "aad".toByteArray()
        val box = HybridBox.seal(a.publicKey, "secret".toByteArray(), aad)
        for (offset in listOf(10, 200, box.size - 1)) {
            val bad = box.copyOf().also { it[offset] = (it[offset].toInt() xor 1).toByte() }
            assertThrows(GeneralSecurityException::class.java) { HybridBox.open(a.privateKey, a.publicKey, bad, aad) }
        }
        assertThrows(GeneralSecurityException::class.java) { HybridBox.open(a.privateKey, a.publicKey, box, "other".toByteArray()) }
        assertThrows(GeneralSecurityException::class.java) { HybridBox.open(a.privateKey, a.publicKey, box.copyOf(50), aad) }
    }
}
