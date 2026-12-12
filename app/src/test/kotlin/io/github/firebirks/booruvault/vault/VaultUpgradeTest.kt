package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.vault.crypto.HybridKeys
import io.github.firebirks.booruvault.vault.crypto.Kdf
import io.github.firebirks.booruvault.vault.crypto.P256Keys
import io.github.firebirks.booruvault.vault.crypto.SealedBlob
import io.github.firebirks.booruvault.vault.crypto.toBase64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

class VaultUpgradeTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true }
    private val fastKdf get() = Kdf.newParams(memoryKiB = 1024, iterations = 1)

    private fun header(root: File) = json.decodeFromString(VaultHeader.serializer(), File(root, "vault.json").readText())

    private fun fingerprint(vault: VaultManager, made: LegacyVaults.Made): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding")
            .apply { init(Cipher.DECRYPT_MODE, made.biometricKey, GCMParameterSpec(128, vault.biometricIv)) }

    @Test
    fun aPasswordUnlockUpgradesAVersion1Vault() = runBlocking {
        val root = tmp.newFolder()
        val legacy = LegacyVaults.create(root, "pw", json, fastKdf)
        val vault = VaultManager(root, json)
        val config = File(root, "config.bin")
        val data = byteArrayOf(4, 5, 6)
        SealedBlob.write(config, legacy.keys.recipient, data)
        assertTrue(vault.needsUpgrade.value)
        assertFalse(vault.upgradeResealing.value)
        assertTrue(vault.unlock("pw".toCharArray()))
        val header = header(root)
        assertEquals(2, header.version)
        assertEquals("p256", header.retired.single().kind)
        assertEquals(legacy.keys.recipient.encoded.toBase64(), header.retired.single().publicKey)
        val keys = vault.keys
        assertTrue(keys is HybridKeys)
        assertTrue(keys!!.retired.single() is P256Keys)
        assertArrayEquals(data, SealedBlob.read(config, keys))
        assertFalse(vault.needsUpgrade.value)
        assertTrue(vault.upgradeResealing.value)
        assertTrue(vault.rekeyPending.value)
        assertEquals(UpgradeNotice(false), vault.upgradeNotice.value)
        vault.upgradeNoticeTaken()
        assertNull(vault.upgradeNotice.value)
        vault.lock()
        assertTrue(VaultManager(root, json).unlock("pw".toCharArray()))
    }

    @Test
    fun theUpgradeKeepsTheKdfAndRunsArgon2Once() = runBlocking {
        val root = tmp.newFolder()
        LegacyVaults.create(root, "pw", json, fastKdf)
        val before = header(root)
        val calls = AtomicInteger()
        val vault = VaultManager(root, json, derive = { password, params ->
            calls.incrementAndGet()
            Kdf.derive(password, params)
        })
        assertTrue(vault.unlock("pw".toCharArray()))
        assertEquals(1, calls.get())
        assertEquals(before.kdf, header(root).kdf)
        assertEquals(before.createdAt, header(root).createdAt)
    }

    @Test
    fun retiredP256PairsOfAVersion1HeaderAreCarriedOver() = runBlocking {
        val root = tmp.newFolder()
        val legacy = LegacyVaults.create(root, "pw", json, fastKdf, retired = 1)
        val vault = VaultManager(root, json)
        val oldBlob = File(root, "old.bin")
        SealedBlob.write(oldBlob, legacy.keys.retired.single().recipient, byteArrayOf(9))
        assertTrue(vault.unlock("pw".toCharArray()))
        val header = header(root)
        assertEquals(listOf("p256", "p256"), header.retired.map { it.kind })
        assertEquals(legacy.keys.recipient.encoded.toBase64(), header.retired[0].publicKey)
        assertEquals(legacy.keys.retired.single().recipient.encoded.toBase64(), header.retired[1].publicKey)
        assertArrayEquals(byteArrayOf(9), SealedBlob.read(oldBlob, vault.keys!!))
        vault.lock()
        val reopened = VaultManager(root, json)
        assertTrue(reopened.unlock("pw".toCharArray()))
        assertEquals(2, reopened.keys!!.retired.size)
        assertArrayEquals(byteArrayOf(9), SealedBlob.read(oldBlob, reopened.keys!!))
    }

    @Test
    fun aHeaderThatCannotBeWrittenLeavesTheVaultOpenOnP256() = runBlocking {
        val root = tmp.newFolder()
        LegacyVaults.create(root, "pw", json, fastKdf)
        val before = File(root, "vault.json").readBytes()
        val vault = VaultManager(root, json)
        val blocker = File(root, "vault.json.tmp")
        assertTrue(blocker.mkdir())
        assertTrue(vault.unlock("pw".toCharArray()))
        assertTrue(vault.keys is P256Keys)
        assertArrayEquals(before, File(root, "vault.json").readBytes())
        assertTrue(vault.needsUpgrade.value)
        assertNull(vault.upgradeNotice.value)
        assertTrue(blocker.delete())
        vault.lock()
        assertTrue(vault.unlock("pw".toCharArray()))
        assertEquals(2, header(root).version)
        assertTrue(vault.keys is HybridKeys)
    }

    @Test
    fun aWrongPasswordIsStillFalseAndChangesNothing() = runBlocking {
        val root = tmp.newFolder()
        LegacyVaults.create(root, "pw", json, fastKdf)
        val before = File(root, "vault.json").readBytes()
        val vault = VaultManager(root, json)
        assertFalse(vault.unlock("wrong".toCharArray()))
        assertArrayEquals(before, File(root, "vault.json").readBytes())
        assertTrue(vault.needsUpgrade.value)
        assertNull(vault.upgradeNotice.value)
    }

    @Test
    fun theBiometricCopyIsDroppedAndTheNoticeSaysItWasOn() = runBlocking {
        val root = tmp.newFolder()
        LegacyVaults.create(root, "pw", json, fastKdf, biometric = true)
        val vault = VaultManager(root, json)
        assertTrue(vault.biometric.value)
        assertTrue(vault.unlock("pw".toCharArray()))
        assertFalse(vault.biometric.value)
        assertNull(header(root).biometricWrapped)
        assertNull(header(root).biometricIv)
        assertEquals(UpgradeNotice(true), vault.upgradeNotice.value)
    }

    @Test
    fun aFingerprintOpensAVersion1VaultOnP256AndThePasswordUpgradesItInPlace() = runBlocking {
        val root = tmp.newFolder()
        val legacy = LegacyVaults.create(root, "pw", json, fastKdf, biometric = true)
        val vault = VaultManager(root, json)
        assertTrue(vault.unlockWithBiometric(fingerprint(vault, legacy)))
        assertTrue(vault.keys is P256Keys)
        assertTrue(vault.needsUpgrade.value)
        val before = File(root, "vault.json").readBytes()
        assertEquals(UpgradeResult.WRONG_PASSWORD, vault.upgrade("wrong".toCharArray()))
        assertArrayEquals(before, File(root, "vault.json").readBytes())
        assertTrue(vault.keys is P256Keys)
        assertEquals(UpgradeResult.UPGRADED, vault.upgrade("pw".toCharArray()))
        val keys = vault.keys as HybridKeys
        assertTrue(keys.retired.single() is P256Keys)
        assertFalse(vault.needsUpgrade.value)
        assertEquals(2, header(root).version)
        assertFalse(vault.biometric.value)
        assertEquals(UpgradeNotice(true), vault.upgradeNotice.value)
        assertEquals(UpgradeResult.NOT_NEEDED, vault.upgrade("pw".toCharArray()))
    }

    @Test
    fun anUpgradeThatCannotWriteFailsAndLeavesTheVaultAsItWas() = runBlocking {
        val root = tmp.newFolder()
        val legacy = LegacyVaults.create(root, "pw", json, fastKdf, biometric = true)
        val vault = VaultManager(root, json)
        assertTrue(vault.unlockWithBiometric(fingerprint(vault, legacy)))
        val before = File(root, "vault.json").readBytes()
        assertTrue(File(root, "vault.json.tmp").mkdir())
        assertEquals(UpgradeResult.FAILED, vault.upgrade("pw".toCharArray()))
        assertArrayEquals(before, File(root, "vault.json").readBytes())
        assertTrue(vault.keys is P256Keys)
        assertTrue(vault.needsUpgrade.value)
        assertTrue(vault.biometric.value)
        assertNull(vault.upgradeNotice.value)
    }

    @Test
    fun aLockDuringTheInPlaceUpgradeWins() = runBlocking {
        val root = tmp.newFolder()
        val legacy = LegacyVaults.create(root, "pw", json, fastKdf, biometric = true)
        val gate = CompletableDeferred<Unit>()
        val deriving = CountDownLatch(1)
        var slow = false
        val vault = VaultManager(root, json, derive = { password, params ->
            if (slow) {
                deriving.countDown()
                runBlocking { gate.await() }
            }
            Kdf.derive(password, params)
        })
        assertTrue(vault.unlockWithBiometric(fingerprint(vault, legacy)))
        slow = true
        val upgrade = async(Dispatchers.Default) { vault.upgrade("pw".toCharArray()) }
        try {
            assertTrue(deriving.await(10, TimeUnit.SECONDS))
            vault.lock()
        } finally {
            gate.complete(Unit)
        }
        assertEquals(UpgradeResult.UPGRADED, withTimeout(10_000) { upgrade.await() })
        assertEquals(VaultState.Locked, vault.state.value)
        assertEquals(2, header(root).version)
        assertFalse(vault.needsUpgrade.value)
    }

    @Test
    fun aPasswordChangeOnAVersion1VaultUpgradesIt() = runBlocking {
        val root = tmp.newFolder()
        LegacyVaults.create(root, "pw", json, fastKdf, biometric = true)
        val vault = VaultManager(root, json)
        assertTrue(vault.changePassword("pw".toCharArray(), "new pw".toCharArray()))
        val header = header(root)
        assertEquals(2, header.version)
        assertEquals("p256", header.retired.single().kind)
        assertEquals(UpgradeNotice(true), vault.upgradeNotice.value)
        assertFalse(vault.needsUpgrade.value)
        assertTrue(vault.upgradeResealing.value)
        vault.lock()
        assertFalse(vault.unlock("pw".toCharArray()))
        assertTrue(vault.unlock("new pw".toCharArray()))
    }

    @Test
    fun aFingerprintTurnedOnAgainAfterTheUpgradeOpensTheVault() = runBlocking {
        val root = tmp.newFolder()
        LegacyVaults.create(root, "pw", json, fastKdf, biometric = true)
        val vault = VaultManager(root, json)
        assertTrue(vault.unlock("pw".toCharArray()))
        assertFalse(vault.biometric.value)
        val config = File(root, "config.bin")
        SealedBlob.write(config, vault.recipient!!, byteArrayOf(8, 9))

        // A new Keystore key stands in as a plain AES key; the copy it seals is of the hybrid key.
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        vault.enableBiometric(Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) })
        assertTrue(vault.biometric.value)
        assertEquals(2, header(root).version)
        assertEquals(true, header(root).biometricWrapped != null)
        vault.lock()

        val reopened = VaultManager(root, json)
        assertTrue(reopened.biometric.value)
        assertFalse(reopened.needsUpgrade.value)
        val fingerprint = Cipher.getInstance("AES/GCM/NoPadding")
            .apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, reopened.biometricIv)) }
        assertTrue(reopened.unlockWithBiometric(fingerprint))
        val keys = reopened.keys
        assertTrue(keys is HybridKeys)
        assertTrue(keys!!.retired.single() is P256Keys)
        assertArrayEquals(byteArrayOf(8, 9), SealedBlob.read(config, keys))
        assertNull(reopened.upgradeNotice.value)
    }

    @Test
    fun aVersion2VaultNeedsNoUpgrade() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("pw".toCharArray(), fastKdf)
        assertEquals(UpgradeResult.NOT_NEEDED, vault.upgrade("pw".toCharArray()))
        assertFalse(vault.needsUpgrade.value)
        assertFalse(vault.upgradeResealing.value)
        assertNull(vault.upgradeNotice.value)
    }
}
