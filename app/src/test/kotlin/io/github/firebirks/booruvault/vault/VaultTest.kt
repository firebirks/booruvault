package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.vault.crypto.HybridKem
import io.github.firebirks.booruvault.vault.crypto.HybridKeys
import io.github.firebirks.booruvault.vault.crypto.HybridPublicKey
import io.github.firebirks.booruvault.vault.crypto.HybridRecipient
import io.github.firebirks.booruvault.vault.crypto.Kdf
import io.github.firebirks.booruvault.vault.crypto.P256Keys
import io.github.firebirks.booruvault.vault.crypto.P256Recipient
import io.github.firebirks.booruvault.vault.crypto.SealedBlob
import io.github.firebirks.booruvault.vault.crypto.fromBase64
import io.github.firebirks.booruvault.vault.crypto.SealedFile
import io.github.firebirks.booruvault.vault.crypto.SealedFormat
import io.github.firebirks.booruvault.vault.crypto.SealedOutputStream
import io.github.firebirks.booruvault.util.Problem
import io.github.firebirks.booruvault.util.ProblemException
import io.github.firebirks.booruvault.util.moveOver
import io.github.firebirks.booruvault.vault.crypto.toBase64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.random.Random

class VaultTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val fastKdf get() = Kdf.newParams(memoryKiB = 1024, iterations = 1)

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun aHeaderThatIsNotJsonMakesTheVaultDamagedRatherThanThrowing() = runBlocking {
        val root = tmp.newFolder()
        File(root, "vault.json").writeText("{ this is not a header")
        val vault = VaultManager(root, json)
        assertEquals(VaultState.Damaged, vault.state.value)
        assertNull(vault.recipient)
        assertFalse(vault.unlock("anything".toCharArray()))
        // The one way on: delete it and start over.
        vault.destroy()
        assertEquals(VaultState.Missing, vault.state.value)
        vault.create("fresh start".toCharArray(), fastKdf)
        assertTrue(vault.state.value is VaultState.Unlocked)
    }

    @Test
    fun aNewVaultTakesInNothingADeletionCutShortLeftBehind() = runBlocking {
        val root = tmp.newFolder()
        // What is left when the app ends after the header went and before the rest did.
        val left = listOf("meta/a", "media/a", "thumbs/a", "config.bin", "index.bin", "format-3").map { File(root, it) }
        left.forEach {
            it.parentFile!!.mkdirs()
            it.writeText("sealed to a key that is gone")
        }
        val vault = VaultManager(root, json)
        assertEquals(VaultState.Missing, vault.state.value)
        vault.create("pw".toCharArray(), fastKdf)
        assertEquals(listOf("vault.json"), root.list()!!.toList())
        assertTrue(VaultManager(root, json).unlock("pw".toCharArray()))
    }

    @Test
    fun aDeletionTakesTheHeaderFirstAndTheKeystoreKeyWithIt() = runBlocking {
        val root = tmp.newFolder()
        val media = File(root, "media/a")
        val dropped = java.util.concurrent.atomic.AtomicInteger()
        lateinit var vault: VaultManager
        vault = VaultManager(root, json, onBiometricDropped = {
            dropped.incrementAndGet()
            // Were the app to end here, nothing would be left that a password opens.
            assertFalse(File(root, "vault.json").exists())
            assertEquals(VaultState.Missing, vault.state.value)
            assertTrue(media.exists())
        })
        vault.create("pw".toCharArray(), fastKdf)
        media.parentFile!!.mkdirs()
        media.writeText("sealed")
        assertEquals(0, dropped.get())
        vault.destroy()
        assertEquals(1, dropped.get())
        assertFalse(root.exists())
    }

    @Test
    fun aHeaderThatCannotBeLookedAtIsNotAVaultStillToBeMade() = runBlocking {
        val root = tmp.newFolder()
        VaultManager(root, json).create("pw".toCharArray(), fastKdf)
        val header = File(root, "vault.json")
        val missing = VaultManager(tmp.newFolder(), json)
        assertEquals(VaultState.Missing, missing.state.value)
        // The folder lets nothing in it be looked at: the header seems not to exist.
        assertTrue(root.setExecutable(false))
        try {
            // Root looks at anything: there the case cannot be made.
            assumeFalse(header.exists())
            val vault = VaultManager(root, json)
            assertEquals(VaultState.Damaged, vault.state.value)
            try {
                vault.create("another".toCharArray(), fastKdf)
                fail("a new vault must not be written over one that may be there")
            } catch (_: IllegalStateException) {
            }
            root.setExecutable(true)
            vault.reread()
            assertTrue(vault.unlock("pw".toCharArray()))
        } finally {
            root.setExecutable(true)
        }
    }

    @Test
    fun aHeaderOfALaterVersionIsDamagedToThisApp() = runBlocking {
        val root = tmp.newFolder()
        VaultManager(root, json).create("pw".toCharArray(), fastKdf)
        val file = File(root, "vault.json")
        val header = json.parseToJsonElement(file.readText()).jsonObject
        file.writeText(json.encodeToString(JsonObject.serializer(), JsonObject(header + ("version" to JsonPrimitive(3)))))
        assertEquals(VaultState.Damaged, VaultManager(root, json).state.value)
    }

    @Test
    fun aNewVaultHasAVersion2HybridHeader() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("pw".toCharArray(), fastKdf)
        val header = json.decodeFromString(VaultHeader.serializer(), File(root, "vault.json").readText())
        assertEquals(2, header.version)
        assertTrue(vault.recipient is HybridRecipient)
        HybridPublicKey.decode(header.publicKey.fromBase64())
        assertTrue(vault.keys is HybridKeys)
        vault.lock()
        assertTrue(VaultManager(root, json).apply { unlock("pw".toCharArray()) }.keys is HybridKeys)
    }

    private fun fingerprintCipher(vault: VaultManager, made: LegacyVaults.Made) =
        javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            .apply { init(javax.crypto.Cipher.DECRYPT_MODE, made.biometricKey, javax.crypto.spec.GCMParameterSpec(128, vault.biometricIv)) }

    @Test
    fun aVersion1VaultStillUnlocks() = runBlocking {
        val root = tmp.newFolder()
        val made = LegacyVaults.create(root, "old pw", json, fastKdf)
        val vault = VaultManager(root, json)
        assertEquals(VaultState.Locked, vault.state.value)
        assertTrue(vault.recipient is P256Recipient)
        val file = File(root, "blob")
        SealedBlob.write(file, vault.recipient!!, byteArrayOf(1, 2, 3))
        assertFalse(vault.unlock("wrong".toCharArray()))
        assertTrue(vault.unlock("old pw".toCharArray()))
        // The password entry upgrades it: hybrid keys now, the P-256 pair kept for what it sealed.
        assertTrue(vault.keys is HybridKeys)
        assertArrayEquals(byteArrayOf(1, 2, 3), SealedBlob.read(file, vault.keys!!))
        assertEquals(made.keys.recipient.encoded.toList(), vault.keys!!.retired.single().recipient.encoded.toList())
        assertEquals(2, json.decodeFromString(VaultHeader.serializer(), File(root, "vault.json").readText()).version)
    }

    @Test
    fun aVersion1VaultWithRetiredPairsOpensThemAsP256() = runBlocking {
        val root = tmp.newFolder()
        val made = LegacyVaults.create(root, "old pw", json, fastKdf, retired = 2, biometric = true)
        val vault = VaultManager(root, json)
        assertTrue(vault.rekeyPending.value)
        assertTrue(vault.unlockWithBiometric(fingerprintCipher(vault, made)))
        val retired = vault.keys!!.retired
        assertEquals(2, retired.size)
        assertTrue(retired.all { it is P256Keys })
        assertEquals(made.keys.retired.map { it.recipient.encoded.toList() }, retired.map { it.recipient.encoded.toList() })
    }

    @Test
    fun aRetiredEntryOfAVersion1HeaderIsP256WhateverItsKindSays() = runBlocking {
        val root = tmp.newFolder()
        val made = LegacyVaults.create(root, "old pw", json, fastKdf, retired = 1, biometric = true)
        val headerFile = File(root, "vault.json")
        val header = json.decodeFromString(VaultHeader.serializer(), headerFile.readText())
        headerFile.writeText(json.encodeToString(VaultHeader.serializer(), header.copy(retired = header.retired.map { it.copy(kind = RetiredKey.HYBRID) })))
        assertTrue(json.decodeFromString(VaultHeader.serializer(), headerFile.readText()).retired.all { it.kind == RetiredKey.HYBRID })

        val vault = VaultManager(root, json)
        assertTrue(vault.state.value is VaultState.Locked)
        assertTrue(vault.unlockWithBiometric(fingerprintCipher(vault, made)))
        val retired = vault.keys!!.retired.single()
        assertTrue(retired is P256Keys)
        assertArrayEquals(made.keys.retired.single().recipient.encoded, retired.recipient.encoded)
    }

    @Test
    fun aVersion2HeaderRelabelledVersion1IsDamaged() = runBlocking {
        val root = tmp.newFolder()
        VaultManager(root, json).create("pw".toCharArray(), fastKdf)
        val headerFile = File(root, "vault.json")
        val header = json.decodeFromString(VaultHeader.serializer(), headerFile.readText())
        // A hybrid key is no P-256 key, whatever the version says.
        headerFile.writeText(json.encodeToString(VaultHeader.serializer(), header.copy(version = 1)))
        val relabelled = VaultManager(root, json)
        assertEquals(VaultState.Damaged, relabelled.state.value)
        assertFalse(relabelled.unlock("pw".toCharArray()))
    }

    @Test
    fun aPasswordChangeOnAVersion1VaultWritesVersion2AndRetiresTheP256Pairs() = runBlocking {
        val root = tmp.newFolder()
        val made = LegacyVaults.create(root, "old pw", json, fastKdf, retired = 1)
        val vault = VaultManager(root, json)
        val oldBlob = File(root, "blob")
        SealedBlob.write(oldBlob, vault.recipient!!, byteArrayOf(7))
        assertTrue(vault.changePassword("old pw".toCharArray(), "new pw".toCharArray()))
        val header = json.decodeFromString(VaultHeader.serializer(), File(root, "vault.json").readText())
        assertEquals(2, header.version)
        assertEquals(listOf("p256", "p256"), header.retired.map { it.kind })
        val reopened = VaultManager(root, json)
        assertTrue(reopened.unlock("new pw".toCharArray()))
        assertEquals(2, reopened.keys!!.retired.size)
        assertTrue(reopened.keys!!.retired.all { it is P256Keys })
        assertArrayEquals(byteArrayOf(7), SealedBlob.read(oldBlob, reopened.keys!!))
        assertTrue(made.keys.retired.single().recipient.encoded.contentEquals(reopened.keys!!.retired.last().recipient.encoded))
    }

    @Test
    fun aSwappedMlKemHalfIsRefused() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("pw".toCharArray(), fastKdf)
        val own = vault.keys!!.recipient as HybridRecipient
        vault.lock()
        val other = HybridKem.generate().publicKey
        val headerFile = File(root, "vault.json")
        val header = json.decodeFromString(VaultHeader.serializer(), headerFile.readText())
        val swapped = HybridPublicKey.of(own.key.ec, other.kem).encoded
        headerFile.writeText(json.encodeToString(VaultHeader.serializer(), header.copy(publicKey = swapped.toBase64())))
        val reopened = VaultManager(root, json)
        try {
            reopened.unlock("pw".toCharArray())
            fail("a public key with another ML-KEM half must not unlock")
        } catch (_: VaultHeaderException) {
        }
        assertTrue(reopened.state.value is VaultState.Locked)
    }

    @Test
    fun aHybridKeyWithTrailingBytesMakesTheHeaderDamaged() = runBlocking {
        val root = tmp.newFolder()
        VaultManager(root, json).create("pw".toCharArray(), fastKdf)
        val headerFile = File(root, "vault.json")
        val header = json.decodeFromString(VaultHeader.serializer(), headerFile.readText())
        val longer = header.publicKey.fromBase64() + 0.toByte()
        headerFile.writeText(json.encodeToString(VaultHeader.serializer(), header.copy(publicKey = longer.toBase64())))
        assertEquals(VaultState.Damaged, VaultManager(root, json).state.value)
    }

    @Test
    fun aRetiredKeyOfAnUnknownKindMakesTheHeaderDamaged() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("pw".toCharArray(), fastKdf)
        assertTrue(vault.changePassword("pw".toCharArray(), "pw2".toCharArray()))
        val headerFile = File(root, "vault.json")
        val header = json.decodeFromString(VaultHeader.serializer(), headerFile.readText())
        val odd = header.copy(retired = header.retired.map { it.copy(kind = "rsa") })
        headerFile.writeText(json.encodeToString(VaultHeader.serializer(), odd))
        assertEquals(VaultState.Damaged, VaultManager(root, json).state.value)
    }

    @Test
    fun aRetiredKeyWhoseKindDoesNotFitItsPublicKeyMakesTheHeaderDamaged() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("pw".toCharArray(), fastKdf)
        assertTrue(vault.changePassword("pw".toCharArray(), "pw2".toCharArray()))
        val headerFile = File(root, "vault.json")
        val header = json.decodeFromString(VaultHeader.serializer(), headerFile.readText())
        val flipped = header.copy(retired = header.retired.map { it.copy(kind = "p256") })
        headerFile.writeText(json.encodeToString(VaultHeader.serializer(), flipped))
        assertEquals(VaultState.Damaged, VaultManager(root, json).state.value)
        val longer = header.copy(retired = header.retired.map { it.copy(publicKey = (it.publicKey.fromBase64() + 0.toByte()).toBase64()) })
        headerFile.writeText(json.encodeToString(VaultHeader.serializer(), longer))
        assertEquals(VaultState.Damaged, VaultManager(root, json).state.value)
    }

    @Test
    fun aPasswordChangeRetiresAHybridPairAsHybrid() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("first".toCharArray(), fastKdf)
        val oldRecipient = vault.recipient!!
        val file = File(root, "blob")
        SealedBlob.write(file, oldRecipient, byteArrayOf(5, 6))
        assertTrue(vault.changePassword("first".toCharArray(), "second".toCharArray()))
        val header = json.decodeFromString(VaultHeader.serializer(), File(root, "vault.json").readText())
        assertEquals("hybrid", header.retired.single().kind)
        assertArrayEquals(byteArrayOf(5, 6), SealedBlob.read(file, vault.keys!!))
        vault.lock()
        val reopened = VaultManager(root, json)
        assertTrue(reopened.unlock("second".toCharArray()))
        val retired = reopened.keys!!.retired.single()
        assertTrue(retired is HybridKeys)
        assertArrayEquals(oldRecipient.encoded, retired.recipient.encoded)
        assertArrayEquals(byteArrayOf(5, 6), SealedBlob.read(file, reopened.keys!!))
    }

    @Test
    fun aVersion1BiometricCopyStillUnlocks() = runBlocking {
        val root = tmp.newFolder()
        val made = LegacyVaults.create(root, "pw", json, fastKdf, biometric = true)
        val vault = VaultManager(root, json)
        assertTrue(vault.biometric.value)
        val decrypt = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            .apply { init(javax.crypto.Cipher.DECRYPT_MODE, made.biometricKey, javax.crypto.spec.GCMParameterSpec(128, vault.biometricIv)) }
        assertTrue(vault.unlockWithBiometric(decrypt))
        assertTrue(vault.keys is P256Keys)
    }

    @Test
    fun enablingBiometricOnALockedVaultFails() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("pw".toCharArray(), fastKdf)
        vault.lock()
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val encrypt = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").apply { init(javax.crypto.Cipher.ENCRYPT_MODE, key) }
        try {
            vault.enableBiometric(encrypt)
            fail("a locked vault has no key to wrap")
        } catch (e: IllegalStateException) {
            assertEquals("vault locked", e.message)
        }
    }

    @Test
    fun aHeaderWhoseFieldsDoNotDecodeIsDamagedAtStartNotAtTheUnlock() = runBlocking {
        val root = tmp.newFolder()
        VaultManager(root, json).create("pw".toCharArray(), fastKdf)
        val file = File(root, "vault.json")
        val header = json.parseToJsonElement(file.readText()).jsonObject
        file.writeText(json.encodeToString(JsonObject.serializer(), JsonObject(header + ("publicKey" to JsonPrimitive("not base64!")))))
        assertEquals(VaultState.Damaged, VaultManager(root, json).state.value)
    }

    @Test
    fun passwordUnlocksAndWrongPasswordDoesNot() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("correct horse".toCharArray(), fastKdf)
        assertTrue(vault.state.value is VaultState.Unlocked)
        vault.lock()

        val reopened = VaultManager(root, json)
        assertTrue(reopened.state.value is VaultState.Locked)
        assertFalse(reopened.unlock("wrong".toCharArray()))
        assertTrue(reopened.unlock("correct horse".toCharArray()))
    }

    @Test
    fun theSealingKeyIsDecodedOncePerHeader() = runBlocking {
        val vault = VaultManager(tmp.newFolder(), json)
        vault.create("first password".toCharArray(), fastKdf)
        val first = vault.recipient!!
        assertTrue(first === vault.recipient)
        assertTrue(vault.changePassword("first password".toCharArray(), "second password".toCharArray()))
        val second = vault.recipient!!
        assertFalse(second === first)
        assertTrue(second === vault.recipient)
        // Locked, the header is the same: so is the key.
        vault.lock()
        assertTrue(second === vault.recipient)
    }

    @Test
    fun changePasswordReplacesTheKeyPair() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("first".toCharArray(), fastKdf)
        val store = VaultStore(root, vault, json, scope)
        val rekeyer = VaultRekeyer(root, vault, scope)
        val data = Random(1).nextBytes(10_000)
        add(store, data, "a")
        awaitItems(store, 1)
        val oldHeader = File(root, "vault.json").readBytes()

        assertFalse(vault.changePassword("nope".toCharArray(), "second".toCharArray()))
        assertTrue(vault.changePassword("first".toCharArray(), "second".toCharArray()))
        assertTrue(vault.rekeyPending.value)
        // Readable throughout, first through the retired pair and then through the new one.
        assertArrayEquals(data, store.openMedia(store.items.value.single().id).use { it.readAll() })
        withTimeout(20_000) { vault.rekeyPending.first { !it } }
        assertFalse(File(root, "vault.json").readText().contains("boxedPrivateKey"))
        vault.lock()
        assertFalse(vault.unlock("first".toCharArray()))
        assertTrue(vault.unlock("second".toCharArray()))
        awaitItems(store, 1)
        val item = store.items.value.single()
        assertArrayEquals(data, store.openMedia(item.id).use { it.readAll() })
        assertEquals(1, File(root, "media").listFiles()!!.size)

        // An old copy of the header with the old password opens, but reads nothing.
        val stale = tmp.newFolder()
        // Only the sealed files: the index beside them may be mid-write, and is not what this reads.
        File(root, "media").copyRecursively(File(stale, "media"))
        File(stale, "vault.json").writeBytes(oldHeader)
        val staleVault = VaultManager(stale, json)
        assertTrue(staleVault.unlock("first".toCharArray()))
        try {
            SealedFile(File(stale, "media/${item.id}"), staleVault.keys!!).use { it.readAll() }
            fail("the re-sealed file must not open with the retired key")
        } catch (_: java.security.GeneralSecurityException) {
        }
        Unit
    }

    @Test
    fun aWriteBegunUnderTheOldPairThatLandsDuringAPassIsResealed() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("first".toCharArray(), fastKdf)
        val store = VaultStore(root, vault, json, scope)
        val rekeyer = VaultRekeyer(root, vault, scope)
        // Enough files for a pass to take a while, so that a write can land while one runs.
        val media = File(root, "media").apply { mkdirs() }
        repeat(800) { n -> SealedOutputStream(File(media, store.newId()).outputStream(), vault.recipient!!).use { it.write(n) } }
        val data = Random(5).nextBytes(10_000)
        val id = store.newId()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        // A download that read the recipient before the password change.
        val download = scope.launch {
            store.writeMedia(id) { out ->
                started.complete(Unit)
                release.await()
                out.write(data)
            }
        }
        started.await()
        assertTrue(vault.changePassword("first".toCharArray(), "second".toCharArray()))
        // The first pass re-seals the files and the second finds nothing to do; the write lands in
        // the middle of the third, after its listing, and that pass would be the second clean one.
        var passes = 0
        var last = -1
        withTimeout(60_000) {
            rekeyer.progress.first { p ->
                if (p != null && p.done < last) passes++
                last = p?.done ?: last
                p != null && passes >= 2 && p.done in p.total / 5..p.total * 3 / 5
            }
        }
        release.complete(Unit)
        download.join()
        withTimeout(60_000) { vault.rekeyPending.first { !it } }
        SealedFile(File(media, id), vault.keys!!).use { assertArrayEquals(data, it.readAll()) }
    }

    @Test
    fun rekeyingResumesAfterRestart() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("first".toCharArray(), fastKdf)
        val store = VaultStore(root, vault, json, scope)
        val contents = List(3) { Random(it).nextBytes(3_000) }
        contents.forEachIndexed { i, data -> add(store, data, "f$i") }
        awaitItems(store, 3)
        // No rekeyer here: the change is recorded, nothing is re-sealed, and the app "restarts".
        assertTrue(vault.changePassword("first".toCharArray(), "second".toCharArray()))
        vault.lock()

        val restarted = VaultManager(root, json)
        assertTrue(restarted.rekeyPending.value)
        val restartedStore = VaultStore(root, restarted, json, scope)
        val rekeyer = VaultRekeyer(root, restarted, scope)
        assertTrue(restarted.unlock("second".toCharArray()))
        awaitItems(restartedStore, 3)
        withTimeout(20_000) { restarted.rekeyPending.first { !it } }
        restarted.lock()

        // Everything reads with the new pair alone.
        val fresh = VaultManager(root, json)
        assertFalse(fresh.rekeyPending.value)
        val freshStore = VaultStore(root, fresh, json, scope)
        assertTrue(fresh.unlock("second".toCharArray()))
        awaitItems(freshStore, 3)
        assertTrue(fresh.keys!!.retired.isEmpty())
        freshStore.items.value.sortedBy { it.fileName }.forEachIndexed { i, item ->
            assertArrayEquals(contents[i], freshStore.openMedia(item.id).use { it.readAll() })
        }
    }

    @Test
    fun aFileThatCannotBeRewrittenKeepsTheRetiredPair() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("first".toCharArray(), fastKdf)
        val store = VaultStore(root, vault, json, scope)
        val rekeyer = VaultRekeyer(root, vault, scope)
        val data = Random(2).nextBytes(10_000)
        add(store, data, "a")
        awaitItems(store, 1)
        // Something in the way of the new copy, as a full disk would be.
        val media = File(root, "media").listFiles()!!.single()
        val obstacle = File(media.path + ".rekey").apply { mkdir() }
        File(obstacle, "x").writeText("")

        assertTrue(vault.changePassword("first".toCharArray(), "second".toCharArray()))
        // The run ends, rather than go over the vault for as long as the file cannot be written:
        // the file is counted as held, and the old pair, which still reads it, is kept.
        withTimeout(20_000) { combine(rekeyer.held, rekeyer.progress) { held, progress -> held == 1 && progress == null }.first { it } }
        assertNull("no pass begins again by itself", withTimeoutOrNull(3_000) { rekeyer.progress.first { it != null } })
        assertEquals(1, rekeyer.held.value)
        assertTrue(vault.rekeyPending.value)
        assertArrayEquals(data, store.openMedia(store.items.value.single().id).use { it.readAll() })

        // Room again: the next unlock finishes.
        obstacle.deleteRecursively()
        vault.lock()
        assertTrue(vault.unlock("second".toCharArray()))
        withTimeout(20_000) { vault.rekeyPending.first { !it } }
        assertEquals(0, rekeyer.held.value)
        awaitItems(store, 1)
        assertArrayEquals(data, store.openMedia(store.items.value.single().id).use { it.readAll() })
    }

    @Test
    fun aRetireMeantForAPairReplacedMeanwhileDropsNothing() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("first".toCharArray(), fastKdf)
        val store = VaultStore(root, vault, json, scope)
        assertTrue(vault.changePassword("first".toCharArray(), "second".toCharArray()))
        val second = vault.keys!!.recipient
        val data = Random(4).nextBytes(10_000)
        add(store, data, "a")
        awaitItems(store, 1)

        // The first change's rekeyer re-sealed everything to the second pair and was waiting for
        // the vault while a second change retired that pair too; it gets the vault after it.
        assertTrue(vault.changePassword("second".toCharArray(), "third".toCharArray()))
        vault.retireFinished(second)

        assertTrue(vault.rekeyPending.value)
        vault.lock()
        assertTrue(vault.unlock("third".toCharArray()))
        awaitItems(store, 1)
        assertArrayEquals(data, store.openMedia(store.items.value.single().id).use { it.readAll() })
    }

    @Test
    fun aFileDamagedPastItsFirstChunkIsGivenUp() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("first".toCharArray(), fastKdf)
        val store = VaultStore(root, vault, json, scope)
        VaultRekeyer(root, vault, scope)
        add(store, Random(3).nextBytes(200_000), "a")
        awaitItems(store, 1)
        // It opens, as its first chunk is sound, but cannot be read to the end under any key.
        val media = File(root, "media").listFiles()!!.single()
        val bytes = media.readBytes()
        bytes[bytes.size - 100] = (bytes[bytes.size - 100].toInt() xor 1).toByte()
        media.writeBytes(bytes)

        assertTrue(vault.changePassword("first".toCharArray(), "second".toCharArray()))
        withTimeout(20_000) { vault.rekeyPending.first { !it } }
        Unit
    }

    @Test
    fun itemsWrittenWhileLockedAppearOnUnlock() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("pw".toCharArray(), fastKdf)
        val store = VaultStore(root, vault, json, scope)
        vault.lock()
        withTimeout(5000) { store.items.first { it.isEmpty() } }

        val data = Random(2).nextBytes(70_000)
        add(store, data, "locked")
        // Nothing readable while locked, and the media is not stored in clear.
        assertTrue(store.items.value.isEmpty())
        val stored = File(root, "media").listFiles()!!.single().readBytes()
        assertFalse(stored.toList().windowed(32).any { it == data.copyOfRange(100, 132).toList() })

        assertTrue(vault.unlock("pw".toCharArray()))
        awaitItems(store, 1)
        val item = store.items.value.single()
        assertEquals("locked", item.fileName)
        assertArrayEquals(data, store.openMedia(item.id).use { it.readAll() })
    }

    @Test
    fun indexSurvivesRestartAndIsRebuiltWhenLost() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("pw".toCharArray(), fastKdf)
        val store = VaultStore(root, vault, json, scope)
        repeat(3) { add(store, Random(it).nextBytes(500), "f$it") }
        awaitItems(store, 3)

        File(root, "index.bin").delete()
        val restarted = VaultManager(root, json)
        val restartedStore = VaultStore(root, restarted, json, scope)
        assertTrue(restarted.unlock("pw".toCharArray()))
        awaitItems(restartedStore, 3)
        // The list is published first and the rebuilt index written right after.
        withTimeout(5000) { while (!File(root, "index.bin").exists()) kotlinx.coroutines.delay(20) }
    }

    @Test
    fun duplicatesFromTheSamePostAreDropped() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("pw".toCharArray(), fastKdf)
        val store = VaultStore(root, vault, json, scope)
        vault.lock()
        add(store, byteArrayOf(1, 2, 3), "one", postId = 42)
        add(store, byteArrayOf(1, 2, 3), "two", postId = 42)
        assertTrue(vault.unlock("pw".toCharArray()))
        awaitItems(store, 1)
        assertEquals(1, File(root, "media").listFiles()!!.size)
    }

    @Test
    fun deleteRemovesFiles() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("pw".toCharArray(), fastKdf)
        val store = VaultStore(root, vault, json, scope)
        add(store, byteArrayOf(9), "x")
        awaitItems(store, 1)
        store.delete(setOf(store.items.value.single().id))
        assertTrue(store.items.value.isEmpty())
        assertTrue(File(root, "media").listFiles()!!.isEmpty())
        assertTrue(File(root, "meta").listFiles()!!.isEmpty())
    }

    @Test
    fun biometricCopyIsReportedAndUnlocks() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("pw".toCharArray(), fastKdf)
        assertFalse(vault.biometric.value)
        // A plain AES key stands in for the Keystore one, which only exists on a device.
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val encrypt = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").apply { init(javax.crypto.Cipher.ENCRYPT_MODE, key) }
        vault.enableBiometric(encrypt)
        assertTrue(vault.biometric.value)
        vault.lock()

        val reopened = VaultManager(root, json)
        assertTrue("the setting must survive a restart", reopened.biometric.value)
        val decrypt = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            .apply { init(javax.crypto.Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, reopened.biometricIv)) }
        assertTrue(reopened.unlockWithBiometric(decrypt))
        reopened.disableBiometric()
        assertFalse(reopened.biometric.value)
    }

    @Test
    fun tamperedPublicKeyIsRefused() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("pw".toCharArray(), fastKdf)
        vault.lock()
        // Someone with write access swaps the public key for their own, keeping the wrapped private key.
        val headerFile = File(root, "vault.json")
        val header = json.decodeFromString(VaultHeader.serializer(), headerFile.readText())
        val foreign = HybridKem.generate().publicKey.encoded
        headerFile.writeText(json.encodeToString(VaultHeader.serializer(), header.copy(publicKey = foreign.toBase64())))

        val reopened = VaultManager(root, json)
        try {
            reopened.unlock("pw".toCharArray())
            fail("a header whose public key is not the private key's must not unlock")
        } catch (_: VaultHeaderException) {
        }
        assertTrue(reopened.state.value is VaultState.Locked)
    }

    @Test
    fun filesOfTheUnpaddedFormatAreResealedAtUnlock() = runBlocking {
        val root = tmp.newFolder()
        // A vault of 0.7.x, whose P-256 files the format pass brings to the padded format.
        val made = LegacyVaults.create(root, "first", json, fastKdf, biometric = true)
        val vault = VaultManager(root, json)
        // A fingerprint keeps the vault on its P-256 pair, which these files are sealed to.
        assertTrue(vault.unlockWithBiometric(fingerprintCipher(vault, made)))
        val store = VaultStore(root, vault, json, scope)
        val data = Random(12).nextBytes(10_000)
        add(store, data, "a")
        awaitItems(store, 1)
        val media = File(root, "media/${store.items.value.single().id}")
        // As an earlier version of the app left it: sealed to the same key, without padding.
        val unpadded = File(media.path + ".old")
        SealedOutputStream(unpadded.outputStream(), vault.recipient!!, version = 1).use { it.write(data) }
        assertTrue(unpadded.moveOver(media))
        assertEquals(1.toByte(), SealedFormat.versionOf(media))

        VaultRekeyer(root, vault, scope)
        withTimeout(20_000) {
            while (SealedFormat.versionOf(media) != SealedFormat.P256_VERSION) kotlinx.coroutines.delay(50)
            // The pass that left nothing behind says so, and the files are not looked over again.
            while (!File(root, "format-${SealedFormat.P256_VERSION}").exists()) kotlinx.coroutines.delay(50)
        }
        assertEquals(0L, media.length() % SealedFormat.MEDIA_QUANTUM)
        assertArrayEquals(data, store.openMedia(store.items.value.single().id).use { it.readAll() })
        // Nothing else of the vault is left in the old format, each padded to the small
        // quantum, and no re-keying was begun.
        assertTrue(vault.keys!!.retired.isEmpty())
        listOf("meta", "thumbs").flatMap { File(root, it).listFiles()?.toList().orEmpty() }.plus(File(root, "index.bin"))
            .filter { it.isFile }.forEach {
                assertEquals(it.name, SealedFormat.P256_VERSION, SealedFormat.versionOf(it))
                assertEquals(it.name, 0L, it.length() % SealedFormat.SMALL_QUANTUM)
            }
    }

    @Test
    fun aFileOfTheOldFormatCutShortDoesNotKeepTheFormatPassFromBeingDone() = runBlocking {
        val root = tmp.newFolder()
        // A vault of 0.7.x, whose P-256 files the format pass brings to the padded format.
        val made = LegacyVaults.create(root, "first", json, fastKdf, biometric = true)
        val vault = VaultManager(root, json)
        // A fingerprint keeps the vault on its P-256 pair, which these files are sealed to.
        assertTrue(vault.unlockWithBiometric(fingerprintCipher(vault, made)))
        val store = VaultStore(root, vault, json, scope)
        add(store, Random(13).nextBytes(200_000), "a")
        add(store, Random(14).nextBytes(3_000), "b")
        awaitItems(store, 2)
        val (cut, whole) = store.items.value.sortedBy { it.fileName }.map { File(root, "media/${it.id}") }
        // As a power cut left them under the old app: one whole, one short of its last chunk.
        for (file in listOf(cut, whole)) {
            val data = store.openMedia(file.name).use { it.readAll() }
            val old = File(file.path + ".old")
            SealedOutputStream(old.outputStream(), vault.recipient!!, version = 1).use { it.write(data) }
            assertTrue(old.moveOver(file))
        }
        cut.writeBytes(cut.readBytes().let { it.copyOf(it.size - 20_000) })

        VaultRekeyer(root, vault, scope)
        withTimeout(20_000) {
            // The whole one is brought to the current format; the cut one cannot be, and does
            // not stand in the way of the marker that spares the scan from then on.
            while (SealedFormat.versionOf(whole) != SealedFormat.P256_VERSION) kotlinx.coroutines.delay(50)
            while (!File(root, "format-${SealedFormat.P256_VERSION}").exists()) kotlinx.coroutines.delay(50)
        }
        assertEquals(1.toByte(), SealedFormat.versionOf(cut))
        assertTrue(File(root, "media").listFiles()!!.none { it.name.endsWith(".rekey") })
    }

    @Test
    fun aFileOfTheOldFormatCutWithinItsHeaderDoesNotKeepTheFormatPassFromBeingDone() = runBlocking {
        val root = tmp.newFolder()
        // A vault of 0.7.x, whose P-256 files the format pass brings to the padded format.
        val made = LegacyVaults.create(root, "first", json, fastKdf, biometric = true)
        val vault = VaultManager(root, json)
        // A fingerprint keeps the vault on its P-256 pair, which these files are sealed to.
        assertTrue(vault.unlockWithBiometric(fingerprintCipher(vault, made)))
        val store = VaultStore(root, vault, json, scope)
        add(store, Random(15).nextBytes(3_000), "a")
        add(store, Random(16).nextBytes(3_000), "b")
        awaitItems(store, 2)
        val (cut, whole) = store.items.value.sortedBy { it.fileName }.map { File(root, "media/${it.id}") }
        for (file in listOf(cut, whole)) {
            val data = store.openMedia(file.name).use { it.readAll() }
            val old = File(file.path + ".old")
            SealedOutputStream(old.outputStream(), vault.recipient!!, version = 1).use { it.write(data) }
            assertTrue(old.moveOver(file))
        }
        // Cut within its header: its version still reads, and the file ends before the rest of it.
        cut.writeBytes(cut.readBytes().copyOf(12))

        VaultRekeyer(root, vault, scope)
        withTimeout(20_000) {
            // The whole one is brought to the current format; the cut one ends where it ends at
            // every unlock, and must not stand in the way of the marker either.
            while (SealedFormat.versionOf(whole) != SealedFormat.P256_VERSION) kotlinx.coroutines.delay(50)
            while (!File(root, "format-${SealedFormat.P256_VERSION}").exists()) kotlinx.coroutines.delay(50)
        }
        assertEquals(1.toByte(), SealedFormat.versionOf(cut))
    }

    @Test
    fun aHeaderThatReadsAgainTakesTheVaultFromDamagedToLocked() = runBlocking {
        val root = tmp.newFolder()
        VaultManager(root, json).create("first".toCharArray(), fastKdf)
        val headerFile = File(root, "vault.json")
        val good = headerFile.readBytes()
        headerFile.writeText("{ not a header")
        val vault = VaultManager(root, json)
        assertEquals(VaultState.Damaged, vault.state.value)
        // Read again while still unreadable: nothing changes, and nothing offers to start over.
        vault.reread()
        assertEquals(VaultState.Damaged, vault.state.value)
        headerFile.writeBytes(good)
        vault.reread()
        assertEquals(VaultState.Locked, vault.state.value)
        assertTrue(vault.unlock("first".toCharArray()))
    }

    @Test
    fun metadataNoRestoreWouldTakeIsRefusedAtCommit() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("pw".toCharArray(), fastKdf)
        val store = VaultStore(root, vault, json, scope)
        val id = store.newId()
        val size = store.writeMedia(id) { it.write(byteArrayOf(1, 2, 3)) }
        val tags = List(20_000) { "t".repeat(200) + it }
        try {
            store.commit(VaultItem(id = id, addedAt = 0, fileName = "a", mimeType = "image/png", size = size, tags = tags))
            fail("metadata over what a restore takes must not be committed")
        } catch (e: ProblemException) {
            assertEquals(Problem.Code.BAD_RESPONSE, e.problem.code)
        }
        assertFalse(File(root, "meta/$id").exists())
    }

    private suspend fun add(store: VaultStore, data: ByteArray, name: String, postId: Long? = null) {
        val id = store.newId()
        val size = store.writeMedia(id) { it.write(data) }
        store.commit(
            VaultItem(
                id = id, addedAt = System.currentTimeMillis(), fileName = name, mimeType = "image/png", size = size,
                sourceId = postId?.let { "test" }, postId = postId,
            ),
        )
    }

    private suspend fun awaitItems(store: VaultStore, count: Int) {
        withTimeout(10_000) { store.items.first { it.size == count } }
    }

    @Test
    fun absurdKdfParametersAreRefusedAsDamage() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("pw".toCharArray(), fastKdf)
        vault.lock()
        // Whoever can write the header could ask Argon2 for memory the process does not have.
        val headerFile = File(root, "vault.json")
        val header = json.decodeFromString(VaultHeader.serializer(), headerFile.readText())
        headerFile.writeText(json.encodeToString(VaultHeader.serializer(), header.copy(kdf = header.kdf.copy(memoryKiB = 512 * 1024))))

        val reopened = VaultManager(root, json)
        try {
            reopened.unlock("pw".toCharArray())
            fail("a header asking for 512 MiB must be refused, not attempted")
        } catch (_: VaultHeaderException) {
        }
        assertTrue(reopened.state.value is VaultState.Locked)
    }

    @Test
    fun kdfCeilingsStayWithinAPhonesHeap() {
        // 256 MiB and ten passes: above that a phone would sooner kill the process than finish.
        assertEquals(256 * 1024, Kdf.MAX_MEMORY_KIB)
        assertEquals(10, Kdf.MAX_ITERATIONS)
        val written = Kdf.newParams()
        assertTrue(Kdf.sane(written))
        assertTrue(Kdf.sane(written.copy(memoryKiB = Kdf.MAX_MEMORY_KIB, iterations = Kdf.MAX_ITERATIONS)))
        assertFalse(Kdf.sane(written.copy(memoryKiB = Kdf.MAX_MEMORY_KIB + 1)))
        assertFalse(Kdf.sane(written.copy(iterations = Kdf.MAX_ITERATIONS + 1)))
        assertFalse(Kdf.sane(written.copy(memoryKiB = Kdf.MIN_MEMORY_KIB - 1)))
        assertFalse(Kdf.sane(written.copy(iterations = 0)))
    }

    @Test
    fun aMetaFileNamingAnotherIdIsIgnored() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("pw".toCharArray(), fastKdf)
        val store = VaultStore(root, vault, json, scope)
        add(store, byteArrayOf(1, 2, 3), "a.jpg")
        awaitItems(store, 1)
        val real = store.items.value.single()
        // A forged meta file, sealed to the public key, that names a path outside the vault.
        val forged = real.copy(id = "../../escape")
        val metaDir = File(root, "meta")
        val bytes = json.encodeToString(VaultItem.serializer(), forged).toByteArray()
        io.github.firebirks.booruvault.vault.crypto.SealedBlob.write(File(metaDir, "forged"), vault.recipient!!, bytes)
        vault.lock()
        vault.unlock("pw".toCharArray())
        awaitItems(store, 1)
        assertEquals(listOf(real.id), store.items.value.map { it.id })
        try {
            store.openMedia("../../escape")
            fail("an id that is not a UUID must be refused")
        } catch (_: IllegalArgumentException) {
        }
    }
}
