package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.vault.crypto.Aead
import io.github.firebirks.booruvault.vault.crypto.Hkdf
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.GeneralSecurityException
import kotlin.random.Random

/** HKDF and the one-shot AEAD, which wipe what they hold on the way, still give what they must. */
class HkdfTest {
    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    @Test
    fun theRfc5869VectorsHold() {
        val ikm = ByteArray(22) { 0x0b }
        // A.1: a salt and an info, two blocks of output.
        assertArrayEquals(
            hex("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"),
            Hkdf.derive(ikm, hex("000102030405060708090a0b0c"), hex("f0f1f2f3f4f5f6f7f8f9"), 42),
        )
        // A.3: no salt and no info.
        assertArrayEquals(
            hex("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8"),
            Hkdf.derive(ikm, ByteArray(0), ByteArray(0), 42),
        )
    }

    @Test
    fun aSealedSecretOpensWithItsKeyAndAadOnly() {
        val key = Random(1).nextBytes(32)
        for (size in listOf(0, 1, 64, 300)) {
            val secret = Random(size).nextBytes(size)
            val box = Aead.seal(key, secret, "aad".toByteArray())
            assertArrayEquals(secret, Aead.open(key, box, "aad".toByteArray()))
            assertThrows(GeneralSecurityException::class.java) { Aead.open(key, box, "other".toByteArray()) }
            assertThrows(GeneralSecurityException::class.java) { Aead.open(Random(2).nextBytes(32), box, "aad".toByteArray()) }
        }
    }
}
