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

    /** [key] with the 12-bit coefficient number [index] (of 1024) set to [value], laid out as FIPS 203 ByteEncode12 does. */
    private fun withCoefficient(key: ByteArray, index: Int, value: Int): ByteArray {
        val out = key.copyOf()
        val at = index / 2 * 3
        if (index % 2 == 0) {
            out[at] = value.toByte()
            out[at + 1] = ((out[at + 1].toInt() and 0xF0) or (value shr 8)).toByte()
        } else {
            out[at + 1] = ((out[at + 1].toInt() and 0x0F) or ((value and 0x0F) shl 4)).toByte()
            out[at + 2] = (value shr 4).toByte()
        }
        return out
    }

    @Test
    fun aGeneratedEncapsulationKeyPassesTheModulusCheck() {
        MlKem.checkPublicKey(MlKem.generate().publicKey)
    }

    @Test
    fun theSecondCoefficientOfAGroupIsCheckedToo() {
        // The second coefficient of the first three bytes: b1's high nibble holds its low four bits, b2 the rest.
        val pk = withCoefficient(MlKem.generate().publicKey, 1, 3329)
        assertEquals(0x01, pk[1].toInt() and 0xF0 ushr 4)
        assertEquals(0xD0, pk[2].toInt() and 0xFF)
        assertThrows(GeneralSecurityException::class.java) { MlKem.checkPublicKey(pk) }
        assertThrows(GeneralSecurityException::class.java) { MlKem.encapsulate(pk) }
    }

    @Test
    fun theLastCoefficientsAreCheckedAtBytes1533To1535() {
        val base = MlKem.generate().publicKey
        for (index in intArrayOf(1022, 1023)) {
            val pk = withCoefficient(base, index, 3329)
            // Only the last three bytes of the coefficients changed.
            for (i in 0 until 1533) assertEquals(base[i], pk[i])
            assertThrows(GeneralSecurityException::class.java) { MlKem.checkPublicKey(pk) }
        }
        // The bytes after them, the seed rho, are not coefficients: any value passes.
        val rho = base.copyOf().also { for (i in 1536 until 1568) it[i] = 0xFF.toByte() }
        MlKem.checkPublicKey(rho)
    }

    @Test
    fun theLargestCoefficientBelowQIsAcceptedAnd4095IsRefused() {
        val base = MlKem.generate().publicKey
        for (index in intArrayOf(0, 1, 1022, 1023)) {
            MlKem.checkPublicKey(withCoefficient(base, index, 3328))
            assertThrows(GeneralSecurityException::class.java) { MlKem.checkPublicKey(withCoefficient(base, index, 4095)) }
        }
    }
}
