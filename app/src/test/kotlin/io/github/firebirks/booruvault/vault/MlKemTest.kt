package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.vault.crypto.MlKem
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.GeneralSecurityException

class MlKemTest {
    @Test
    fun encapsulatedSecretIsDecapsulatedWithTheSeed() {
        val pair = MlKem.generate()
        assertEquals(1568, pair.publicKey.size)
        assertEquals(64, pair.seed.size)
        val enc = MlKem.encapsulate(pair.publicKey)
        assertEquals(1568, enc.ciphertext.size)
        assertEquals(32, enc.secret.size)
        assertArrayEquals(enc.secret, MlKem.decapsulate(pair.seed, enc.ciphertext))
    }

    @Test
    fun theSeedRebuildsThePublicKey() {
        val p = MlKem.generate()
        assertArrayEquals(p.publicKey, MlKem.publicKeyOf(p.seed))
    }

    @Test
    fun eachKeyPairIsFresh() {
        assertFalse(MlKem.generate().seed.contentEquals(MlKem.generate().seed))
    }

    @Test
    fun aTamperedCiphertextYieldsAnotherSecretNotAnError() {
        val p = MlKem.generate()
        val enc = MlKem.encapsulate(p.publicKey)
        val bad = enc.ciphertext.copyOf().also { it[100] = (it[100].toInt() xor 1).toByte() }
        val secret = MlKem.decapsulate(p.seed, bad)
        assertEquals(32, secret.size)
        assertFalse(secret.contentEquals(enc.secret))
    }

    @Test
    fun aCiphertextOfTheWrongLengthIsRefused() {
        val p = MlKem.generate()
        for (size in intArrayOf(1567, 1569)) {
            assertThrows(GeneralSecurityException::class.java) { MlKem.decapsulate(p.seed, ByteArray(size)) }
        }
    }

    @Test
    fun aSeedOfTheWrongLengthIsRefused() {
        val p = MlKem.generate()
        val enc = MlKem.encapsulate(p.publicKey)
        for (size in intArrayOf(63, 65)) {
            assertThrows(GeneralSecurityException::class.java) { MlKem.publicKeyOf(ByteArray(size)) }
            assertThrows(GeneralSecurityException::class.java) { MlKem.decapsulate(ByteArray(size), enc.ciphertext) }
        }
    }

    @Test
    fun anEncapsulationKeyOfTheWrongLengthIsRefused() {
        val pk = MlKem.generate().publicKey
        for (size in intArrayOf(1567, 1569)) {
            val bad = pk.copyOf(size)
            assertThrows(GeneralSecurityException::class.java) { MlKem.checkPublicKey(bad) }
            assertThrows(GeneralSecurityException::class.java) { MlKem.encapsulate(bad) }
        }
    }

    @Test
    fun anEncapsulationKeyFailingTheModulusCheckIsRefused() {
        val pk = MlKem.generate().publicKey.copyOf()
        // First 12-bit coefficient set to q = 3329 = 0xD01: b0 = 0x01, low nibble of b1 = 0xD.
        pk[0] = 0x01
        pk[1] = ((pk[1].toInt() and 0xF0) or 0x0D).toByte()
        assertThrows(GeneralSecurityException::class.java) { MlKem.checkPublicKey(pk) }
        assertThrows(GeneralSecurityException::class.java) { MlKem.encapsulate(pk) }
    }
}
