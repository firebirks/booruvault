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
import kotlinx.coroutines.async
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
            scope.launch { second.vault.addUpgradeDeleted(2) },
            scope.launch { second.vault.addUpgradeDeleted(1) },
        )
        withTimeout(10_000) { reports.forEach { it.join() } }
        withTimeout(10_000) { second.settings.settings.first { it.upgradeDeletedFiles == 3 } }
        withTimeout(10_000) { second.vault.upgradeDeletedPending.first { it == 0 } }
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
    fun aReportThatFindsTheVaultLockedIsKeptUntilTheSettingsAreRead() = runBlocking {
        val root = tmp.newFolder()
        val first = open(root)
        first.vault.create("pw-123456".toCharArray(), fastKdf)
        withTimeout(10_000) { first.settings.ready.first { it } }
        first.relocked()

        // The files went as the vault locked, before the settings could hold their count.
        first.vault.addUpgradeDeleted(5)
        assertEquals(0, first.settings.settings.value.upgradeDeletedFiles)
        assertEquals(5, first.vault.upgradeDeletedPending.value)
        first.unlocked("pw-123456")
        withTimeout(10_000) { first.settings.settings.first { it.upgradeDeletedFiles == 5 } }
        withTimeout(10_000) { first.vault.upgradeDeletedPending.first { it == 0 } }
        first.relocked()

        val second = open(root)
        second.unlocked("pw-123456")
        assertEquals(5, second.settings.settings.value.upgradeDeletedFiles)
    }

    @Test
    fun aNoticeThatCannotBeSealedStaysWithTheVaultAndShowsOnce() = runBlocking {
        val root = tmp.newFolder()
        LegacyVaults.create(root, "pw", json, fastKdf)
        // Something in the way of the settings' new copy, as a full disk would be.
        val blocker = File(root, "config.bin.tmp")
        assertTrue(blocker.mkdirs())
        File(blocker, "in the way").writeText("")
        val session = open(root)
        val failed = scope.async { session.settings.failures.first() }

        session.unlocked()
        withTimeout(10_000) { failed.await() }
        // Not shown from memory: the vault still holds it, and copies it once it can be sealed.
        assertNull(session.settings.settings.value.upgradeNotice)
        assertEquals(UpgradeNotice(false), session.vault.upgradeNotice.value)

        assertTrue(blocker.deleteRecursively())
        session.relocked()
        session.unlocked()
        withTimeout(10_000) { session.settings.settings.first { it.upgradeNotice != null } }
        withTimeout(10_000) { session.vault.upgradeNotice.first { it == null } }
        // Closed, it does not come back.
        session.settings.clearUpgradeNotice()
        session.relocked()
        session.unlocked()
        assertNull(session.settings.settings.value.upgradeNotice)
    }

    @Test
    fun aCountThatCannotBeSealedStaysWithTheVault() = runBlocking {
        val root = tmp.newFolder()
        val session = open(root)
        session.vault.create("pw-123456".toCharArray(), fastKdf)
        withTimeout(10_000) { session.settings.ready.first { it } }
        // Something in the way of the settings' new copy, as a full disk would be.
        val blocker = File(root, "config.bin.tmp")
        assertTrue(blocker.mkdir())
        File(blocker, "in the way").writeText("")
        val failed = scope.async { session.settings.failures.first() }

        session.vault.addUpgradeDeleted(2)
        withTimeout(10_000) { failed.await() }
        // Not in the settings, where a later edit would seal it while the vault still holds it.
        assertEquals(0, session.settings.settings.value.upgradeDeletedFiles)
        assertEquals(2, session.vault.upgradeDeletedPending.value)

        assertTrue(blocker.deleteRecursively())
        session.relocked()
        session.unlocked("pw-123456")
        withTimeout(10_000) { session.settings.settings.first { it.upgradeDeletedFiles == 2 } }
        withTimeout(10_000) { session.vault.upgradeDeletedPending.first { it == 0 } }
        Unit
    }

    @Test
    fun aVaultDeletedOrRestoredTellsNothingOfTheOneBefore() = runBlocking {
        val root = tmp.newFolder()
        LegacyVaults.create(root, "pw", json, fastKdf)
        // No settings to copy them: the upgrade's notice and a count stay with the vault.
        val vault = VaultManager(root, json)
        assertTrue(vault.unlock("pw".toCharArray()))
        vault.addUpgradeDeleted(3)
        assertEquals(UpgradeNotice(false), vault.upgradeNotice.value)

        vault.destroy()
        assertNull(vault.upgradeNotice.value)
        assertEquals(0, vault.upgradeDeletedPending.value)

        val other = tmp.newFolder()
        VaultManager(other, json).create("pw-123456".toCharArray(), fastKdf)
        vault.addUpgradeDeleted(4)
        vault.adopt(other)
        assertEquals(0, vault.upgradeDeletedPending.value)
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
        // An edit queues behind the stale read, which holds the repository's mutex until it is done:
        // once the edit is answered, whatever the read did has been done. It must not have made the
        // settings ready (the edit is refused), nor set the file aside.
        settings.setPageSize(5)
        assertFalse(settings.ready.value)

        assertTrue(vault.unlock("pw-123456".toCharArray()))
        withTimeout(10_000) { settings.ready.first { it } }
        assertEquals(77, settings.settings.value.pageSize)
        assertTrue(File(root, "config.bin").exists())
        assertFalse(File(root, "config.bin.corrupt").exists())
    }
}
