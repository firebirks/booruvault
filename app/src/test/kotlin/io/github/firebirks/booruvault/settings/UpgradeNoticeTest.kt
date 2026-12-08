package io.github.firebirks.booruvault.settings

import io.github.firebirks.booruvault.vault.LegacyVaults
import io.github.firebirks.booruvault.vault.UpgradeNotice
import io.github.firebirks.booruvault.vault.UpgradeResult
import io.github.firebirks.booruvault.vault.VaultManager
import io.github.firebirks.booruvault.vault.crypto.Kdf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/** The upgrade's notices live in the sealed settings until the user has seen them. */
class UpgradeNoticeTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val fastKdf get() = Kdf.newParams(memoryKiB = 1024, iterations = 1)

    @After
    fun tearDown() = scope.cancel()

    private class Session(val vault: VaultManager, val settings: SettingsRepository)

    private fun open(root: File) = VaultManager(root, json).let { Session(it, SettingsRepository(root, it, json, scope)) }

    private suspend fun Session.unlocked(password: String = "pw") {
        assertTrue(vault.unlock(password.toCharArray()))
        withTimeout(10_000) { settings.ready.first { it } }
    }

    private suspend fun Session.relocked() {
        vault.lock()
        withTimeout(10_000) { settings.ready.first { !it } }
    }

    @Test
    fun theUpgradeNoticeIsKeptSealedUntilCleared() = runBlocking {
        val root = tmp.newFolder()
        LegacyVaults.create(root, "pw", json, fastKdf)
        val first = open(root)
        first.unlocked()
        withTimeout(10_000) { first.settings.settings.first { it.upgradeNotice != null } }
        assertEquals(UpgradeNotice(false), first.settings.settings.value.upgradeNotice)
        withTimeout(10_000) { first.vault.upgradeNotice.first { it == null } }
        // The upgrade swapped the keys, so the settings are read again, queued behind the notice's
        // write; an edit queues behind that read. Locking first would wipe the keys it is reading with.
        first.settings.clearUpgradeDeletedFiles()
        first.relocked()

        val second = open(root)
        second.unlocked()
        assertEquals(UpgradeNotice(false), second.settings.settings.value.upgradeNotice)
        second.settings.clearUpgradeNotice()
        assertNull(second.settings.settings.value.upgradeNotice)
        second.relocked()

        val third = open(root)
        third.unlocked()
        assertNull(third.settings.settings.value.upgradeNotice)
    }

    @Test
    fun deletedFilesReportedBeforeTheSettingsAreReadAreNotLost() = runBlocking {
        val root = tmp.newFolder()
        val first = open(root)
        first.vault.create("pw-123456".toCharArray(), fastKdf)
        withTimeout(10_000) { first.settings.ready.first { it } }
        first.relocked()

        val second = open(root)
        assertTrue(second.vault.unlock("pw-123456".toCharArray()))
        // Right after the unlock, with the settings perhaps not read yet.
        val reports = listOf(
            scope.launch { second.settings.addUpgradeDeletedFiles(2) },
            scope.launch { second.settings.addUpgradeDeletedFiles(1) },
        )
        withTimeout(10_000) { reports.forEach { it.join() } }
        assertEquals(3, second.settings.settings.value.upgradeDeletedFiles)
        second.relocked()

        val third = open(root)
        third.unlocked("pw-123456")
        assertEquals(3, third.settings.settings.value.upgradeDeletedFiles)
        third.settings.clearUpgradeDeletedFiles()
        third.relocked()

        val fourth = open(root)
        fourth.unlocked("pw-123456")
        assertEquals(0, fourth.settings.settings.value.upgradeDeletedFiles)
    }

    @Test
    fun aReportThatFindsTheVaultLockedChangesNothing() = runBlocking {
        val root = tmp.newFolder()
        val session = open(root)
        session.settings.addUpgradeDeletedFiles(5)
        assertEquals(0, session.settings.settings.value.upgradeDeletedFiles)
    }

    @Test
    fun aNoticeSetByTheInPlaceUpgradeIsCopiedToSettingsAlreadyRead() = runBlocking {
        val root = tmp.newFolder()
        val legacy = LegacyVaults.create(root, "pw", json, fastKdf, biometric = true)
        val first = open(root)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            .apply { init(Cipher.DECRYPT_MODE, legacy.biometricKey, GCMParameterSpec(128, first.vault.biometricIv)) }
        assertTrue(first.vault.unlockWithBiometric(cipher))
        withTimeout(10_000) { first.settings.ready.first { it } }
        assertNull(first.settings.settings.value.upgradeNotice)
        assertEquals(UpgradeResult.UPGRADED, first.vault.upgrade("pw".toCharArray()))
        withTimeout(10_000) { first.settings.settings.first { it.upgradeNotice != null } }
        assertEquals(UpgradeNotice(true), first.settings.settings.value.upgradeNotice)
        withTimeout(10_000) { first.vault.upgradeNotice.first { it == null } }
        // The upgrade swapped the keys, so the settings are read again, queued behind the notice's
        // write; an edit queues behind that read. Locking first would wipe the keys it is reading with.
        first.settings.clearUpgradeDeletedFiles()
        first.relocked()

        val second = open(root)
        second.unlocked()
        assertEquals(UpgradeNotice(true), second.settings.settings.value.upgradeNotice)
    }

    @Test
    fun aLockDuringTheSettingsReadLeavesTheFileAndItsContentsAlone() = runBlocking {
        val root = tmp.newFolder()
        val first = open(root)
        first.vault.create("pw-123456".toCharArray(), fastKdf)
        withTimeout(10_000) { first.settings.ready.first { it } }
        first.settings.setPageSize(77)
        first.relocked()

        val vault = VaultManager(root, json)
        val reading = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        var gated = false
        val settings = SettingsRepository(root, vault, json, scope) {
            if (!gated) {
                gated = true
                reading.complete(Unit)
                runBlocking { proceed.await() }
            }
        }
        assertTrue(vault.unlock("pw-123456".toCharArray()))
        withTimeout(10_000) { reading.await() }
        // The lock lands while the read is still to be made: the keys it uses are wiped.
        vault.lock()
        proceed.complete(Unit)
        // Whatever the stale read did must not have made the settings ready, nor set the file aside.
        assertFalse(settings.ready.value)

        assertTrue(vault.unlock("pw-123456".toCharArray()))
        withTimeout(10_000) { settings.ready.first { it } }
        assertEquals(77, settings.settings.value.pageSize)
        assertTrue(File(root, "config.bin").exists())
        assertFalse(File(root, "config.bin.corrupt").exists())
    }
}
