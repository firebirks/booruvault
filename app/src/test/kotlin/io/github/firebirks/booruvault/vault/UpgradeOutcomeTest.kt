package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.vault.crypto.EcCurve
import io.github.firebirks.booruvault.vault.crypto.EcKeys
import io.github.firebirks.booruvault.vault.crypto.HybridKem
import io.github.firebirks.booruvault.vault.crypto.Kdf
import io.github.firebirks.booruvault.vault.crypto.toBase64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** What an upgrade leaves behind when it goes through, when it cannot, and when the header lies about it. */
class UpgradeOutcomeTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val fastKdf get() = Kdf.newParams(memoryKiB = 1024, iterations = 1)

    private fun header(root: File) = json.decodeFromString(VaultHeader.serializer(), File(root, "vault.json").readText())

    private fun writeHeader(root: File, h: VaultHeader) = File(root, "vault.json").writeText(json.encodeToString(VaultHeader.serializer(), h))

    private fun fingerprint(key: SecretKey, vault: VaultManager): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, vault.biometricIv)) }

    private suspend fun expectHeaderMismatch(block: suspend () -> Unit) {
        try {
            block()
            fail("a header that does not hold together must be said to")
        } catch (_: VaultHeaderException) {
        }
    }

    @Test
    fun aBiometricCopyUnderAHeaderOfTheOtherVersionIsAHeaderMismatch() = runBlocking {
        // A version 2 vault, its header relabelled version 1 with some P-256 key.
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("pw-123456".toCharArray(), fastKdf)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        vault.enableBiometric(Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) })
        vault.lock()
        writeHeader(root, header(root).copy(version = 1, publicKey = EcKeys.generate(EcCurve.P256).public.encoded.toBase64()))
        val relabelled = VaultManager(root, json)
        expectHeaderMismatch { relabelled.unlockWithBiometric(fingerprint(key, relabelled)) }
        assertEquals(VaultState.Locked, relabelled.state.value)

        // A version 1 vault, its header relabelled version 2 with some hybrid key.
        val old = tmp.newFolder()
        val made = LegacyVaults.create(old, "pw", json, fastKdf, biometric = true)
        writeHeader(old, header(old).copy(version = 2, publicKey = HybridKem.generate().publicKey.encoded.toBase64()))
        val raised = VaultManager(old, json)
        expectHeaderMismatch { raised.unlockWithBiometric(fingerprint(made.biometricKey!!, raised)) }
        assertEquals(VaultState.Locked, raised.state.value)
    }

    @Test
    fun theKeystoreKeyGoesWithTheBiometricCopyAnUpgradeDrops() = runBlocking {
        val dropped = AtomicInteger()

        // At a password unlock.
        val root = tmp.newFolder()
        LegacyVaults.create(root, "pw", json, fastKdf, biometric = true)
        val vault = VaultManager(root, json, onBiometricDropped = { dropped.incrementAndGet() })
        assertTrue(vault.unlock("pw".toCharArray()))
        assertEquals(1, dropped.get())
        assertFalse(vault.biometricEnabled)

        // In place, after a fingerprint opened it.
        val other = tmp.newFolder()
        val made = LegacyVaults.create(other, "pw", json, fastKdf, biometric = true)
        val opened = VaultManager(other, json, onBiometricDropped = { dropped.incrementAndGet() })
        assertTrue(opened.unlockWithBiometric(fingerprint(made.biometricKey!!, opened)))
        assertEquals(1, dropped.get())
        assertEquals(UpgradeResult.UPGRADED, opened.upgrade("pw".toCharArray()))
        assertEquals(2, dropped.get())

        // Without a copy there is no key to delete.
        val plain = tmp.newFolder()
        LegacyVaults.create(plain, "pw", json, fastKdf)
        assertTrue(VaultManager(plain, json, onBiometricDropped = { dropped.incrementAndGet() }).unlock("pw".toCharArray()))
        assertEquals(2, dropped.get())
    }

    @Test
    fun anUpgradeWhoseHeaderCannotBeWrittenIsSaidAndKeepsTheCopy() = runBlocking {
        val root = tmp.newFolder()
        LegacyVaults.create(root, "pw", json, fastKdf, biometric = true)
        val dropped = AtomicInteger()
        val vault = VaultManager(root, json, onBiometricDropped = { dropped.incrementAndGet() })
        // Something in the way of the header's new copy, as a full disk would be.
        val blocker = File(root, "vault.json.tmp")
        assertTrue(blocker.mkdir())

        assertTrue(vault.unlock("pw".toCharArray()))
        assertTrue(vault.upgradeWriteFailed.value)
        assertTrue(vault.needsUpgrade.value)
        assertTrue(vault.biometricEnabled)
        assertEquals(0, dropped.get())
        assertEquals(UpgradeResult.FAILED, vault.upgrade("pw".toCharArray()))
        assertTrue(vault.upgradeWriteFailed.value)

        // A lock forgets it; the next entry of the password, with room for the header, upgrades.
        vault.lock()
        assertFalse(vault.upgradeWriteFailed.value)
        assertTrue(blocker.delete())
        assertTrue(vault.unlock("pw".toCharArray()))
        assertFalse(vault.upgradeWriteFailed.value)
        assertFalse(vault.needsUpgrade.value)
        assertEquals(1, dropped.get())
    }
}
