package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.download.QueuePreviews
import io.github.firebirks.booruvault.util.moveOver
import io.github.firebirks.booruvault.vault.crypto.EcCurve
import io.github.firebirks.booruvault.vault.crypto.EcKeys
import io.github.firebirks.booruvault.vault.crypto.Kdf
import io.github.firebirks.booruvault.vault.crypto.P256Keys
import io.github.firebirks.booruvault.vault.crypto.P256Recipient
import io.github.firebirks.booruvault.vault.crypto.Recipient
import io.github.firebirks.booruvault.vault.crypto.SealedBlob
import io.github.firebirks.booruvault.vault.crypto.SealedFile
import io.github.firebirks.booruvault.vault.crypto.SealedFormat
import io.github.firebirks.booruvault.vault.crypto.SealedOutputStream
import io.github.firebirks.booruvault.vault.crypto.VaultKeys
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.NoSuchAlgorithmException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import kotlin.random.Random

/**
 * The upgrade of a P-256 vault to hybrid keys is a re-keying: every file is re-sealed to the
 * hybrid pair before the P-256 pairs are dropped. The only files it deletes are those proven
 * damaged, which no P-256 pair reads, and it deletes them before the pairs go; a file that may
 * still read, or could not be written anew, is never deleted and holds the upgrade back.
 */
class VaultUpgradeRekeyTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** The first exception a coroutine of [scope] let out, which in the app would end it. */
    private val uncaught = AtomicReference<Throwable?>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> uncaught.compareAndSet(null, e) })
    private val fastKdf get() = Kdf.newParams(memoryKiB = 1024, iterations = 1)

    /** The files the re-keyers of a test reported deleted as damaged. */
    private val deleted = AtomicInteger()

    @After
    fun tearDown() {
        scope.cancel()
        uncaught.get()?.let { throw AssertionError("an exception was let out, which would end the app", it) }
    }

    private fun header(root: File) = json.decodeFromString(VaultHeader.serializer(), File(root, "vault.json").readText())

    private fun reads(file: File, keys: VaultKeys): ByteArray = SealedFile(file, keys).use { it.readAll() }

    /** Flips a byte in [file]'s last chunk: it fails its authentication under every key, at every read. */
    private fun damage(file: File) {
        val bytes = file.readBytes()
        bytes[bytes.size - 20] = (bytes[bytes.size - 20].toInt() xor 1).toByte()
        file.writeBytes(bytes)
    }

    /** Every sealed file of the vault at [root], where the re-keyer looks for them. */
    private fun sealedFiles(root: File): List<File> =
        listOf("media", "thumbs", "meta", QueuePreviews.DIR).flatMap { File(root, it).listFiles()?.toList().orEmpty() } +
            root.listFiles { f -> f.isFile && (f.name.endsWith(".bin") || f.name.endsWith(".corrupt")) }.orEmpty()

    /** The end of it all: the retired pairs dropped, then the marker that the format pass writes last. */
    private suspend fun awaitDone(root: File, vault: VaultManager) = withTimeout(30_000) {
        vault.rekeyPending.first { !it }
        while (!File(root, "format-3").exists()) delay(20)
    }

    /**
     * A vault as 0.7.x left it: a version 1 header, two items, a download preview and the
     * settings, all sealed to its P-256 pair; the first item's media still in version 1,
     * unpadded; [retired] P-256 pairs of a password change it had not finished; with [indexed],
     * the index listing both items. A re-keyer watches it, and with [withStore] the vault's store
     * too; the vault is locked.
     */
    private inner class Legacy(
        val root: File = tmp.newFolder(),
        biometric: Boolean = false,
        retired: Int = 0,
        scope: CoroutineScope = this@VaultUpgradeRekeyTest.scope,
        onDamagedDeleted: suspend (Int) -> Unit = { deleted.addAndGet(it) },
        openSealed: (File, VaultKeys) -> SealedFile = { f, k -> SealedFile(f, k) },
        afterEndStep: suspend (EndStep) -> Unit = {},
        listFolder: (File) -> Array<File>? = { it.listFiles() },
        indexed: Boolean = false,
        withStore: Boolean = false,
    ) {
        val made = LegacyVaults.create(root, "pw", json, fastKdf, retired = retired, biometric = biometric)
        val ids = List(2) { UUID.randomUUID().toString() }

        /** Every file sealed here, with what it holds. */
        val contents = LinkedHashMap<File, ByteArray>()
        val vault = VaultManager(root, json)
        val store: VaultStore? = if (withStore) VaultStore(root, vault, json, scope, indexQuietMs = 600_000, indexMaxWaitMs = 600_000) else null
        val rekeyer: VaultRekeyer

        init {
            val items = ids.mapIndexed { n, id ->
                val item = VaultItem(id = id, addedAt = n.toLong(), fileName = "f$n", mimeType = "image/png", size = 3_000, hasThumbnail = true)
                val version = if (n == 0) SealedFormat.OLDEST_VERSION else SealedFormat.P256_VERSION
                seal(File(root, "media/$id"), Random(n).nextBytes(3_000), SealedFormat.MEDIA_QUANTUM, version)
                seal(File(root, "thumbs/$id"), Random(10 + n).nextBytes(500))
                seal(File(root, "meta/$id"), json.encodeToString(VaultItem.serializer(), item).toByteArray())
                item
            }
            if (indexed) seal(File(root, "index.bin"), json.encodeToString(ListSerializer(VaultItem.serializer()), items.reversed()).toByteArray())
            seal(File(root, "${QueuePreviews.DIR}/${UUID.randomUUID()}"), Random(20).nextBytes(400))
            seal(File(root, "config.bin"), "{\"pageSize\":40}".toByteArray())
            rekeyer = VaultRekeyer(
                root, vault, scope,
                onDamagedDeleted = onDamagedDeleted,
                openSealed = openSealed,
                afterEndStep = afterEndStep,
                listFolder = listFolder,
                store = store,
            )
        }

        /** Seals [data] as [file] to a P-256 pair, the current one unless [to] says, in [version]. */
        fun seal(
            file: File,
            data: ByteArray,
            quantum: Int = SealedFormat.SMALL_QUANTUM,
            version: Byte = SealedFormat.P256_VERSION,
            to: Recipient = made.keys.recipient,
        ): File {
            file.parentFile!!.mkdirs()
            SealedOutputStream(file.outputStream(), to, quantum = quantum, version = version).use { it.write(data) }
            contents[file] = data
            return file
        }

        /** The cipher a fingerprint would authorise. */
        fun fingerprint(): Cipher = Cipher.getInstance("AES/GCM/NoPadding")
            .apply { init(Cipher.DECRYPT_MODE, made.biometricKey, GCMParameterSpec(128, vault.biometricIv)) }

        /** Every file sealed here is in version 3 and holds what it did, read with the vault's keys alone. */
        fun assertAllResealed(except: Set<File> = emptySet()) {
            val keys = vault.keys!!
            assertTrue(keys.retired.isEmpty())
            for ((file, data) in contents) {
                if (file in except) continue
                assertEquals(file.path, SealedFormat.VERSION, SealedFormat.versionOf(file))
                assertArrayEquals(file.path, data, reads(file, keys))
            }
        }
    }

    @Test
    fun theUpgradeReSealsEverythingAndLeavesNoP256Behind() = runBlocking {
        val v = Legacy()
        val unpadded = File(v.root, "media/${v.ids[0]}")
        assertEquals(SealedFormat.OLDEST_VERSION, SealedFormat.versionOf(unpadded))

        assertTrue(v.vault.unlock("pw".toCharArray()))
        awaitDone(v.root, v.vault)

        v.assertAllResealed()
        // The version 1 file is padded now, as every other media file.
        assertEquals(0L, unpadded.length() % SealedFormat.MEDIA_QUANTUM)
        sealedFiles(v.root).forEach { assertEquals(it.path, SealedFormat.VERSION, SealedFormat.versionOf(it)) }
        assertTrue(header(v.root).retired.isEmpty())
        assertTrue(File(v.root, "format-3").exists())
        assertEquals(0, deleted.get())
    }

    @Test
    fun aDamagedP256FileIsDeletedBeforeThePairsAreDroppedAndCounted() = runBlocking {
        val root = tmp.newFolder()
        lateinit var thumb: File
        val retiredWhenDeleted = CompletableDeferred<Int>()
        val goneAtTheStep = CompletableDeferred<Boolean>()
        val goneWhenCounted = CompletableDeferred<Boolean>()
        val v = Legacy(
            root,
            onDamagedDeleted = {
                goneWhenCounted.complete(!thumb.exists())
                deleted.addAndGet(it)
            },
            afterEndStep = { step ->
                if (step == EndStep.DAMAGED_DELETED) {
                    goneAtTheStep.complete(!thumb.exists())
                    retiredWhenDeleted.complete(header(root).retired.size)
                }
            },
        )
        thumb = File(root, "thumbs/${v.ids[1]}")
        damage(thumb)

        assertTrue(v.vault.unlock("pw".toCharArray()))
        awaitDone(root, v.vault)

        assertEquals("the P-256 pair is still held when the damaged file goes", 1, withTimeout(5_000) { retiredWhenDeleted.await() })
        assertTrue("the damaged file is gone when the step ends", withTimeout(5_000) { goneAtTheStep.await() })
        assertTrue("the damaged file is gone when the count is reported", withTimeout(5_000) { goneWhenCounted.await() })
        assertFalse(thumb.exists())
        assertEquals(1, deleted.get())
        assertTrue(header(root).retired.isEmpty())
        v.assertAllResealed(except = setOf(thumb))
    }

    @Test
    fun aDamagedMetaWhoseItemTheIndexListsIsWrittenAnewAndItsFilesStay() = runBlocking {
        val v = Legacy(indexed = true, withStore = true)
        val id = v.ids[1]
        val meta = File(v.root, "meta/$id")
        damage(meta)
        val listed = v.contents.getValue(meta)

        assertTrue(v.vault.unlock("pw".toCharArray()))
        awaitDone(v.root, v.vault)

        // Written anew from the index's copy of the item, sealed to the hybrid pair: no file is lost.
        assertEquals(SealedFormat.VERSION, SealedFormat.versionOf(meta))
        assertArrayEquals(json.decodeFromString(VaultItem.serializer(), listed.decodeToString()).let { json.encodeToString(VaultItem.serializer(), it) }.toByteArray(), reads(meta, v.vault.keys!!))
        assertEquals(0, deleted.get())
        v.assertAllResealed(except = setOf(meta))
        v.vault.lock()

        // The next start of the app: the item is listed, its media and thumbnail where they were.
        val again = VaultManager(v.root, json)
        val store = VaultStore(v.root, again, json, scope)
        assertTrue(again.unlock("pw".toCharArray()))
        withTimeout(10_000) { store.awaitLoaded() }
        assertTrue(store.items.value.any { it.id == id })
        assertArrayEquals(v.contents[File(v.root, "media/$id")], store.openMedia(id).use { it.readAll() })
        assertTrue(File(v.root, "thumbs/$id").exists())
    }

    @Test
    fun aDamagedMetaKnownNowhereIsWrittenAnewFromItsMedia() = runBlocking {
        val v = Legacy(withStore = true)
        val id = v.ids[1]
        val meta = File(v.root, "meta/$id")
        damage(meta)
        // Saved long ago: the item keeps its place in the list, not the time of the re-sealing.
        val savedAt = 1_600_000_000_000L
        assertTrue(meta.setLastModified(savedAt))

        assertTrue(v.vault.unlock("pw".toCharArray()))
        awaitDone(v.root, v.vault)

        assertEquals(SealedFormat.VERSION, SealedFormat.versionOf(meta))
        val item = json.decodeFromString(VaultItem.serializer(), reads(meta, v.vault.keys!!).decodeToString())
        assertEquals(id, item.id)
        assertEquals(3_000L, item.size)
        assertEquals(savedAt, item.addedAt)
        assertEquals(0, deleted.get())
        withTimeout(10_000) { v.store!!.items.first { list -> list.any { it.id == id } } }
        v.vault.lock()

        val again = VaultManager(v.root, json)
        val store = VaultStore(v.root, again, json, scope)
        assertTrue(again.unlock("pw".toCharArray()))
        withTimeout(10_000) { store.awaitLoaded() }
        assertTrue(store.items.value.any { it.id == id })
        assertTrue(File(v.root, "media/$id").exists())
        assertTrue(File(v.root, "thumbs/$id").exists())
    }

    @Test
    fun aDamagedMetaKnownNowhereWhoseMediaIsDamagedTooTakesItsItemOffTheList() = runBlocking {
        val v = Legacy(withStore = true)
        val gone = v.ids[1]
        damage(File(v.root, "meta/$gone"))
        damage(File(v.root, "media/$gone"))

        assertTrue(v.vault.unlock("pw".toCharArray()))
        awaitDone(v.root, v.vault)
        assertFalse(File(v.root, "meta/$gone").exists())
        assertFalse(File(v.root, "media/$gone").exists())
        assertEquals(2, deleted.get())
        v.vault.lock()

        // The app's list, read anew: the item without its metadata is not on it, and what is left of it goes.
        val again = VaultManager(v.root, json)
        val store = VaultStore(v.root, again, json, scope, indexQuietMs = 600_000, indexMaxWaitMs = 600_000)
        assertTrue(again.unlock("pw".toCharArray()))
        withTimeout(10_000) { store.awaitLoaded() }
        assertEquals(listOf(v.ids[0]), store.items.value.map { it.id })
        assertFalse(File(v.root, "thumbs/$gone").exists())
    }

    @Test
    fun aMetaThatCannotBeWrittenAnewEndsNothingAndIsTriedAgain() = runBlocking {
        val v = Legacy(indexed = true, withStore = true)
        val meta = File(v.root, "meta/${v.ids[1]}")
        val thumb = File(v.root, "thumbs/${v.ids[0]}")
        damage(meta)
        damage(thumb)
        val bytes = meta.readBytes()
        // Something in the way of the meta file's new copy, as a full storage would be.
        val blocker = File(v.root, "meta/${v.ids[1]}.tmp").apply { mkdirs() }
        File(blocker, "in the way").writeText("")

        assertTrue(v.vault.unlock("pw".toCharArray()))
        withTimeout(30_000) { while (deleted.get() < 1) delay(20) }
        delay(500)
        // The damaged thumbnail went and is counted; the meta file stays as it was, and so do the pairs.
        assertFalse(thumb.exists())
        assertEquals(1, deleted.get())
        assertArrayEquals(bytes, meta.readBytes())
        assertEquals(RetiredKey.P256, header(v.root).retired.single().kind)
        assertFalse(File(v.root, "format-3").exists())
        assertNull("nothing escaped the run", uncaught.get())

        // Room again: the run, still going, writes it anew and ends.
        assertTrue(blocker.deleteRecursively())
        awaitDone(v.root, v.vault)
        assertEquals(SealedFormat.VERSION, SealedFormat.versionOf(meta))
        assertEquals(1, deleted.get())
        v.assertAllResealed(except = setOf(meta, thumb))
    }

    @Test
    fun aMetaThatIsNeverWrittenAnewEndsTheRunUntilTheNextUnlock() = runBlocking {
        val v = Legacy(indexed = true, withStore = true)
        val meta = File(v.root, "meta/${v.ids[1]}")
        damage(meta)
        val bytes = meta.readBytes()
        val blocker = File(v.root, "meta/${v.ids[1]}.tmp").apply { mkdirs() }
        File(blocker, "in the way").writeText("")

        assertTrue(v.vault.unlock("pw".toCharArray()))
        withTimeout(60_000) { combine(v.rekeyer.held, v.rekeyer.progress) { held, progress -> held == 1 && progress == null }.first { it } }
        // Stopped with nothing dropped, and the file as it was.
        assertArrayEquals(bytes, meta.readBytes())
        assertEquals(RetiredKey.P256, header(v.root).retired.single().kind)
        assertFalse(File(v.root, "format-3").exists())
        assertEquals(0, deleted.get())

        assertTrue(blocker.deleteRecursively())
        v.vault.lock()
        assertTrue(v.vault.unlock("pw".toCharArray()))
        awaitDone(v.root, v.vault)
        assertEquals(SealedFormat.VERSION, SealedFormat.versionOf(meta))
        assertEquals(0, v.rekeyer.held.value)
        assertEquals(0, deleted.get())
    }

    @Test
    fun aMediaFileThatCannotBeReadForNowKeepsItsDamagedMeta() = runBlocking {
        val judged = AtomicInteger()
        lateinit var meta: File
        val v = Legacy(withStore = true, openSealed = { f, k ->
            if (f == meta) judged.incrementAndGet()
            SealedFile(f, k)
        })
        val id = v.ids[1]
        meta = File(v.root, "meta/$id")
        damage(meta)
        val bytes = meta.readBytes()
        // Where the media was, something that fails to open with a read error, which may pass.
        val media = File(v.root, "media/$id")
        val mediaBytes = media.readBytes()
        assertTrue(media.delete())
        assertTrue(media.mkdir())
        File(media, "in the way").writeText("")

        assertTrue(v.vault.unlock("pw".toCharArray()))
        // Given up after five tries, judged at the end, and tried again after it.
        withTimeoutOrNull(30_000) { while (judged.get() < 7) delay(50) }
        assertArrayEquals("a media file that may still read keeps its item's meta file", bytes, meta.readBytes())
        assertEquals(0, deleted.get())
        assertEquals(RetiredKey.P256, header(v.root).retired.single().kind)

        // It reads again: the meta file is written anew from it.
        assertTrue(media.deleteRecursively())
        media.writeBytes(mediaBytes)
        awaitDone(v.root, v.vault)
        assertEquals(SealedFormat.VERSION, SealedFormat.versionOf(meta))
        assertEquals(id, json.decodeFromString(VaultItem.serializer(), reads(meta, v.vault.keys!!).decodeToString()).id)
        assertEquals(0, deleted.get())
    }

    @Test
    fun aDamagedMetaIsNeverDeletedWithoutTheStore() = runBlocking {
        val v = Legacy()
        val meta = File(v.root, "meta/${v.ids[1]}")
        damage(meta)
        val bytes = meta.readBytes()

        assertTrue(v.vault.unlock("pw".toCharArray()))
        withTimeout(30_000) { v.vault.rekeyPending.first { !it } }
        delay(1_500)
        assertArrayEquals(bytes, meta.readBytes())
        assertEquals(0, deleted.get())
    }

    @Test
    fun aFileWhoseVersionCannotBeReadKeepsTheFormatMarkerUnwritten() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("pw-123456".toCharArray(), fastKdf)
        vault.lock()
        // Sealed to a P-256 pair the vault no longer lists, as one left after its pairs were dropped.
        val stray = File(root, "media/${UUID.randomUUID()}")
        SealedBlob.write(stray, P256Recipient.fromEncoded(EcKeys.generate(EcCurve.P256).public.encoded), Random(80).nextBytes(1_000))
        val failing = AtomicBoolean(true)
        val asked = CompletableDeferred<Unit>()
        VaultRekeyer(root, vault, scope, onDamagedDeleted = { deleted.addAndGet(it) }, readVersion = { f ->
            if (f == stray && failing.get()) {
                asked.complete(Unit)
                throw IOException("the storage failed the read")
            }
            SealedFormat.readVersion(f)
        })

        assertTrue(vault.unlock("pw-123456".toCharArray()))
        withTimeout(10_000) { asked.await() }
        delay(500)
        assertFalse("a read that failed says nothing: no marker", File(root, "format-3").exists())
        assertTrue(stray.exists())

        failing.set(false)
        vault.lock()
        assertTrue(vault.unlock("pw-123456".toCharArray()))
        withTimeout(10_000) { while (!File(root, "format-3").exists()) delay(20) }
        assertFalse(stray.exists())
        assertEquals(1, deleted.get())
    }

    @Test
    fun aVersion3FileWhoseVersionByteFlippedIsNeverTakenForP256() = runBlocking {
        val root = tmp.newFolder()
        // The upgrade's header is written, the vault locked before anything is re-sealed.
        val v = Legacy(root, scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { it.cancel() })
        assertTrue(v.vault.unlock("pw".toCharArray()))
        v.vault.lock()
        // A file sealed to the hybrid pair, its version byte flipped from 3 to 2 on storage.
        val flipped = File(root, "media/${UUID.randomUUID()}")
        SealedBlob.write(flipped, v.vault.recipient!!, Random(70).nextBytes(2_000))
        val bytes = flipped.readBytes().also { it[SealedFormat.MAGIC.size] = SealedFormat.P256_VERSION }
        flipped.writeBytes(bytes)

        val vault = VaultManager(root, json)
        VaultRekeyer(root, vault, scope, onDamagedDeleted = { deleted.addAndGet(it) })
        assertTrue(vault.unlock("pw".toCharArray()))
        awaitDone(root, vault)

        assertArrayEquals("a file in the shape of version 3 is not the upgrade's to delete", bytes, flipped.readBytes())
        assertEquals(0, deleted.get())
    }

    @Test
    fun aFileThatCannotBeReadIsNeverDeletedAndHoldsTheUpgradeBack() = runBlocking {
        val failing = AtomicBoolean(true)
        lateinit var x: File
        lateinit var y: File
        val v = Legacy(openSealed = { f, k ->
            when {
                !failing.get() -> SealedFile(f, k)
                f == x -> throw IOException("the storage failed the read")
                // A GeneralSecurityException, but not the file's fault.
                f == y -> throw NoSuchAlgorithmException("a provider short of an algorithm")
                else -> SealedFile(f, k)
            }
        })
        x = File(v.root, "media/${v.ids[1]}")
        y = File(v.root, "meta/${v.ids[1]}")

        assertTrue(v.vault.unlock("pw".toCharArray()))
        // The run stops, having dropped nothing, with both files counted as holding it back.
        withTimeout(30_000) { combine(v.rekeyer.held, v.rekeyer.progress) { held, progress -> held == 2 && progress == null }.first { it } }
        assertTrue(x.exists())
        assertTrue(y.exists())
        assertEquals(RetiredKey.P256, header(v.root).retired.single().kind)
        assertTrue(v.vault.rekeyPending.value)
        assertEquals(0, deleted.get())

        // The storage reads again; the next unlock finishes.
        failing.set(false)
        v.vault.lock()
        assertTrue(v.vault.unlock("pw".toCharArray()))
        awaitDone(v.root, v.vault)
        assertEquals(SealedFormat.VERSION, SealedFormat.versionOf(x))
        v.assertAllResealed()
        assertEquals(0, deleted.get())
    }

    @Test
    fun aCopyThatCannotBeWrittenNeverLeadsToDeletion() = runBlocking {
        val blocked = AtomicReference<File?>()
        val tries = AtomicInteger()
        val v = Legacy(openSealed = { f, k ->
            if (f == blocked.get()) tries.incrementAndGet()
            SealedFile(f, k)
        })
        val x = File(v.root, "media/${v.ids[1]}")
        blocked.set(x)
        // Something in the way of the copy, as a full disk would be.
        assertTrue(File(x.path + ".rekey").mkdir())

        assertTrue(v.vault.unlock("pw".toCharArray()))
        // As many tries as a damaged file is given up after: the run stops there, and keeps it.
        withTimeout(30_000) { combine(v.rekeyer.held, v.rekeyer.progress) { held, progress -> held == 1 && progress == null }.first { it } }
        // The next unlock tries as many times more.
        val before = tries.get()
        v.vault.lock()
        assertTrue(v.vault.unlock("pw".toCharArray()))
        withTimeout(30_000) { while (tries.get() < before + 5) delay(50) }
        withTimeout(30_000) { combine(v.rekeyer.held, v.rekeyer.progress) { held, progress -> held == 1 && progress == null }.first { it } }

        assertTrue(x.exists())
        assertEquals(SealedFormat.P256_VERSION, SealedFormat.versionOf(x))
        assertArrayEquals(v.contents[x], reads(x, v.vault.keys!!))
        assertEquals(RetiredKey.P256, header(v.root).retired.single().kind)
        assertTrue(v.vault.rekeyPending.value)
        assertEquals(0, deleted.get())
    }

    @Test
    fun aFileChangedSinceItWasJudgedIsNotDeleted() {
        val f = File(tmp.root, "config.bin")
        f.writeBytes(ByteArray(4_096))
        val snapshot = FileSnapshot.of(f)
        // A save lands after the judgement: another file in its place, of another length.
        val saved = File(tmp.root, "config.bin.tmp").apply { writeBytes(ByteArray(8_192)) }
        assertTrue(saved.moveOver(f))

        assertFalse(deleteIfUnchanged(f, snapshot))
        assertTrue(f.exists())
        // As it is now, it goes.
        assertTrue(deleteIfUnchanged(f, FileSnapshot.of(f)))
        assertFalse(f.exists())
    }

    @Test
    fun aCrashAfterTheDamagedFilesWereDeletedResumes() = runBlocking {
        val root = tmp.newFolder()
        val first = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val ended = CompletableDeferred<Unit>()
        // The process ends right after the damaged files are deleted.
        val v = Legacy(root, scope = first, afterEndStep = { step ->
            if (step == EndStep.DAMAGED_DELETED) {
                first.cancel()
                ended.complete(Unit)
            }
        })
        val damaged = File(root, "thumbs/${v.ids[0]}")
        damage(damaged)

        assertTrue(v.vault.unlock("pw".toCharArray()))
        withTimeout(30_000) { ended.await() }
        withTimeout(10_000) { first.coroutineContext.job.join() }
        assertEquals(RetiredKey.P256, header(root).retired.single().kind)
        assertFalse(damaged.exists())
        assertEquals(1, deleted.get())
        v.vault.lock()

        // The app starts again over the same folder.
        val vault = VaultManager(root, json)
        VaultRekeyer(root, vault, scope, onDamagedDeleted = { deleted.addAndGet(it) })
        assertTrue(vault.unlock("pw".toCharArray()))
        awaitDone(root, vault)

        assertTrue(header(root).retired.isEmpty())
        assertTrue(File(root, "format-3").exists())
        sealedFiles(root).forEach { assertEquals(it.path, SealedFormat.VERSION, SealedFormat.versionOf(it)) }
        assertEquals(1, deleted.get())
    }

    @Test
    fun aCrashAfterThePairsWereDroppedResumes() = runBlocking {
        val root = tmp.newFolder()
        val first = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val ended = CompletableDeferred<Unit>()
        // The process ends right after the P-256 pairs are dropped, before the format pass.
        val v = Legacy(root, scope = first, afterEndStep = { step ->
            if (step == EndStep.PAIRS_DROPPED) {
                first.cancel()
                ended.complete(Unit)
            }
        })

        assertTrue(v.vault.unlock("pw".toCharArray()))
        withTimeout(30_000) { ended.await() }
        withTimeout(10_000) { first.coroutineContext.job.join() }
        assertTrue(header(root).retired.isEmpty())
        assertFalse(File(root, "format-3").exists())
        // Sealed to the P-256 pair the header no longer lists.
        val planted = v.seal(File(root, "media/${UUID.randomUUID()}"), Random(30).nextBytes(2_000), SealedFormat.MEDIA_QUANTUM)
        assertEquals(SealedFormat.P256_VERSION, SealedFormat.versionOf(planted))
        v.vault.lock()

        // The app starts again over the same folder.
        val vault = VaultManager(root, json)
        VaultRekeyer(root, vault, scope, onDamagedDeleted = { deleted.addAndGet(it) })
        assertTrue(vault.unlock("pw".toCharArray()))
        awaitDone(root, vault)

        assertFalse(planted.exists())
        assertEquals(1, deleted.get())
        assertTrue(File(root, "format-3").exists())
    }

    @Test
    fun aLateWriteSealedToTheOldKeyIsReSealedNotDeleted() = runBlocking {
        val v = Legacy()
        val late = File(v.root, "downloads.bin")
        val data = "[{\"id\":1}]".toByteArray()
        val began = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val sealedTo = AtomicReference<Recipient>()
        // A save that read the P-256 key before the unlock upgraded the vault, and lands after it.
        val write = scope.launch(Dispatchers.IO) {
            v.vault.sealing { recipient ->
                sealedTo.set(recipient)
                began.complete(Unit)
                runBlocking { gate.await() }
                SealedBlob.write(late, recipient, data)
            }
        }
        withTimeout(10_000) { began.await() }

        assertTrue(v.vault.unlock("pw".toCharArray()))
        delay(500)
        gate.complete(Unit)
        withTimeout(10_000) { write.join() }
        awaitDone(v.root, v.vault)

        assertTrue(sealedTo.get() is P256Recipient)
        assertEquals(SealedFormat.VERSION, SealedFormat.versionOf(late))
        assertArrayEquals(data, SealedBlob.read(late, v.vault.keys!!))
        assertEquals(0, deleted.get())
    }

    @Test
    fun aLockMidwayResumesAtTheNextUnlock() = runBlocking {
        val v = Legacy()
        repeat(50) { v.seal(File(v.root, "media/${UUID.randomUUID()}"), Random(100 + it).nextBytes(1_000), SealedFormat.MEDIA_QUANTUM) }

        assertTrue(v.vault.unlock("pw".toCharArray()))
        val midway = withTimeout(30_000) { v.rekeyer.progress.first { it != null && it.done >= 1 } }!!
        assertEquals(RekeyKind.UPGRADE, midway.kind)
        v.vault.lock()
        assertEquals(RetiredKey.P256, header(v.root).retired.single().kind)
        // The lock only paused the run: not a file is lost, and some are still in version 2, as sealed to the P-256 pair.
        v.contents.keys.forEach { assertTrue(it.path, it.exists()) }
        assertTrue(v.contents.keys.any { SealedFormat.versionOf(it) == SealedFormat.P256_VERSION })
        assertEquals(2, header(v.root).version)

        assertTrue(v.vault.unlock("pw".toCharArray()))
        awaitDone(v.root, v.vault)
        v.assertAllResealed()
        assertEquals(0, deleted.get())
    }

    @Test
    fun aPasswordChangeDuringTheUpgradeKeepsBothPairsAndTheRunStaysTheUpgrade() = runBlocking {
        val root = tmp.newFolder()
        // The upgrade's header is written and the vault locked before any file is re-sealed.
        val v = Legacy(root, scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { it.cancel() })
        assertTrue(v.vault.unlock("pw".toCharArray()))
        assertEquals(listOf(RetiredKey.P256), header(root).retired.map { it.kind })
        val retiredP256 = header(root).retired.single().publicKey

        // The vault is open mid-upgrade, its run not begun: the password changes now.
        assertTrue(v.vault.changePassword("pw".toCharArray(), "new pw".toCharArray()))

        // The pair this vault had is retired under the new one, ahead of the P-256 pair the upgrade left.
        val after = header(root)
        assertEquals(listOf(RetiredKey.HYBRID, RetiredKey.P256), after.retired.map { it.kind })
        assertEquals(retiredP256, after.retired[1].publicKey)
        assertEquals(2, v.vault.keys!!.retired.size)
        assertTrue(v.vault.upgradeResealing.value)

        // The run begins, over both pairs: the upgrade's, whatever the password change retired meanwhile.
        val kinds = CopyOnWriteArrayList<RekeyKind>()
        val rekeyer = VaultRekeyer(root, v.vault, scope, onDamagedDeleted = { deleted.addAndGet(it) })
        val watching = scope.launch(start = CoroutineStart.UNDISPATCHED) { rekeyer.progress.collect { if (it != null) kinds.add(it.kind) } }
        awaitDone(root, v.vault)
        watching.cancel()
        assertTrue(header(root).retired.isEmpty())
        assertTrue(kinds.isNotEmpty())
        assertTrue("the run is the upgrade's, not a password change's: $kinds", kinds.all { it == RekeyKind.UPGRADE })
        // No file is left sealed to a P-256 pair, and each holds what it did, under the new password's keys.
        val keys = v.vault.keys!!
        assertTrue(keys.retired.isEmpty())
        for ((file, data) in v.contents) {
            assertEquals(file.path, SealedFormat.VERSION, SealedFormat.versionOf(file))
            assertArrayEquals(file.path, data, reads(file, keys))
        }
        sealedFiles(root).forEach { assertEquals(it.path, SealedFormat.VERSION, SealedFormat.versionOf(it)) }
        assertEquals(0, deleted.get())
        v.vault.lock()
        assertFalse(v.vault.unlock("pw".toCharArray()))
        assertTrue(v.vault.unlock("new pw".toCharArray()))
    }

    @Test
    fun writesWhileOpenOnP256AreReSealedAfterTheInPlaceUpgrade() = runBlocking {
        val v = Legacy(biometric = true)
        assertTrue(v.vault.unlockWithBiometric(v.fingerprint()))
        assertTrue(v.vault.keys is P256Keys)
        val cookies = File(v.root, "cookies.bin")
        val data = "{\"host\":\"example\"}".toByteArray()
        SealedBlob.write(cookies, v.vault.recipient!!, data)
        assertEquals(SealedFormat.P256_VERSION, SealedFormat.versionOf(cookies))

        assertEquals(UpgradeResult.UPGRADED, v.vault.upgrade("pw".toCharArray()))
        awaitDone(v.root, v.vault)

        assertEquals(SealedFormat.VERSION, SealedFormat.versionOf(cookies))
        assertArrayEquals(data, SealedBlob.read(cookies, v.vault.keys!!))
        v.assertAllResealed()
        assertEquals(0, deleted.get())
    }

    @Test
    fun aPasswordChangeNoLongerGivesUpOnAReadError() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("first".toCharArray(), fastKdf)
        val files = List(3) { n -> File(root, "media/${UUID.randomUUID()}").also { SealedBlob.write(it, vault.recipient!!, Random(n).nextBytes(1_000)) } }
        val unreadable = files[0]
        val rekeyer = VaultRekeyer(
            root, vault, scope,
            onDamagedDeleted = { deleted.addAndGet(it) },
            // Its header reads, and its first chunk does not: the two hybrid pairs are told apart there.
            openSealed = { f, k -> if (f == unreadable) SealedFile(f, k) { failingPastHeader(it) } else SealedFile(f, k) },
        )

        assertTrue(vault.changePassword("first".toCharArray(), "second".toCharArray()))
        assertEquals(1, vault.keys!!.retired.size)
        assertEquals(RekeyKind.PASSWORD, withTimeout(10_000) { rekeyer.progress.filterNotNull().first() }.kind)
        withTimeout(30_000) { combine(rekeyer.held, rekeyer.progress) { held, progress -> held == 1 && progress == null }.first { it } }

        assertEquals(RetiredKey.HYBRID, header(root).retired.single().kind)
        assertTrue(unreadable.exists())
        assertTrue(vault.rekeyPending.value)
        assertEquals(0, deleted.get())
    }

    @Test
    fun anOutcomeFoundWithKeysTheVaultNoLongerHoldsIsNotCounted() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slow = AtomicReference<File?>()
        val v = Legacy(openSealed = { f, k ->
            if (f == slow.get() && entered.count > 0) {
                entered.countDown()
                // Still reading as the vault locks and its keys are destroyed; the read then fails.
                release.await(30, TimeUnit.SECONDS)
                throw IOException("the read failed")
            }
            SealedFile(f, k)
        })
        slow.set(File(v.root, "media/${v.ids[1]}"))

        assertTrue(v.vault.unlock("pw".toCharArray()))
        assertTrue(withContext(Dispatchers.IO) { entered.await(30, TimeUnit.SECONDS) })
        v.vault.lock()
        release.countDown()
        withTimeout(10_000) { v.rekeyer.progress.first { it == null } }

        assertEquals("a read failed under destroyed keys says nothing of the file", 0, v.rekeyer.held.value)
    }

    @Test
    fun aReadErrorWhileTellingTwoP256PairsApartIsNeverTakenForDamage() = runBlocking {
        val failing = AtomicReference<File?>()
        // The upgrade retires both P-256 pairs: a file in version 1 or 2 has two that may open it.
        val v = Legacy(retired = 1, openSealed = { f, k -> if (f == failing.get()) SealedFile(f, k) { failingPastHeader(it) } else SealedFile(f, k) })
        val x = File(v.root, "meta/${v.ids[1]}")
        failing.set(x)

        assertTrue(v.vault.unlock("pw".toCharArray()))
        assertEquals(2, v.vault.keys!!.retired.count { it is P256Keys })
        withTimeout(30_000) { combine(v.rekeyer.held, v.rekeyer.progress) { held, progress -> held == 1 && progress == null }.first { it } }
        assertTrue(x.exists())
        assertEquals(SealedFormat.P256_VERSION, SealedFormat.versionOf(x))
        assertEquals(listOf(RetiredKey.P256, RetiredKey.P256), header(v.root).retired.map { it.kind })
        assertTrue(v.vault.rekeyPending.value)
        assertEquals(0, deleted.get())

        failing.set(null)
        v.vault.lock()
        assertTrue(v.vault.unlock("pw".toCharArray()))
        awaitDone(v.root, v.vault)
        v.assertAllResealed()
        assertEquals(0, deleted.get())
    }

    @Test
    fun aFolderThatCannotBeListedHoldsTheUpgradeBack() = runBlocking {
        val blocked = AtomicBoolean(true)
        val failedListings = AtomicInteger()
        val v = Legacy(listFolder = { dir ->
            if (dir.name == "thumbs" && blocked.get()) {
                failedListings.incrementAndGet()
                null
            } else {
                dir.listFiles()
            }
        })
        val thumbs = v.ids.map { File(v.root, "thumbs/$it") }

        assertTrue(v.vault.unlock("pw".toCharArray()))
        // Long past the two clean passes and the grace a run settles in, had the folder passed for empty.
        withTimeout(30_000) { while (failedListings.get() < 5) delay(50) }
        withTimeout(10_000) { v.rekeyer.held.first { it == 1 } }
        assertEquals(RetiredKey.P256, header(v.root).retired.single().kind)
        assertTrue(v.vault.rekeyPending.value)
        thumbs.forEach { assertEquals(it.path, SealedFormat.P256_VERSION, SealedFormat.versionOf(it)) }
        assertFalse(File(v.root, "format-3").exists())
        assertEquals(0, deleted.get())
        // As after five unreadable tries, the run has stopped for the next unlock.
        delay(1_500)
        assertEquals(5, failedListings.get())

        blocked.set(false)
        v.vault.lock()
        assertTrue(v.vault.unlock("pw".toCharArray()))
        awaitDone(v.root, v.vault)
        v.assertAllResealed()
        assertEquals(0, deleted.get())
    }

    @Test
    fun aPasswordChangeLeftUnfinishedBy07WaitsForTheUpgrade() = runBlocking {
        val opened = AtomicInteger()
        val v = Legacy(retired = 1, biometric = true, openSealed = { f, k ->
            opened.incrementAndGet()
            SealedFile(f, k)
        })
        // Not yet re-sealed when 0.7.x last ran: still sealed to the pair its password change retired.
        val left = v.seal(
            File(v.root, "media/${UUID.randomUUID()}"), Random(40).nextBytes(2_000), SealedFormat.MEDIA_QUANTUM,
            to = v.made.keys.retired.single().recipient,
        )

        assertTrue(v.vault.unlockWithBiometric(v.fingerprint()))
        assertTrue(v.vault.keys is P256Keys)
        assertEquals(1, v.vault.keys!!.retired.size)
        // Asked to drop the retired pair, a version 1 header keeps it.
        v.vault.retireFinished(v.vault.recipient!!)
        // Long enough for a run to have begun: none does, of either kind.
        delay(1_500)
        assertEquals(0, opened.get())
        assertNull(v.rekeyer.progress.value)
        assertEquals(0, v.rekeyer.held.value)
        val kept = header(v.root)
        assertEquals(1, kept.version)
        assertEquals(1, kept.retired.size)
        assertTrue(v.vault.rekeyPending.value)
        assertFalse(File(v.root, "format-2").exists())
        assertFalse(File(v.root, "format-3").exists())
        assertEquals(SealedFormat.P256_VERSION, SealedFormat.versionOf(left))

        // The password upgrades the vault, and the upgrade's run re-seals for both P-256 pairs.
        assertEquals(UpgradeResult.UPGRADED, v.vault.upgrade("pw".toCharArray()))
        awaitDone(v.root, v.vault)
        v.assertAllResealed()
        assertEquals(0, deleted.get())
    }

    @Test
    fun aReportThatFailsLosesNoDeletionAndTheEndGoesOn() = runBlocking {
        val reports = AtomicInteger()
        val v = Legacy(onDamagedDeleted = {
            reports.incrementAndGet()
            throw IllegalStateException("the report failed")
        })
        val thumb = File(v.root, "thumbs/${v.ids[1]}")
        damage(thumb)

        assertTrue(v.vault.unlock("pw".toCharArray()))
        awaitDone(v.root, v.vault)

        assertEquals(1, reports.get())
        assertFalse(thumb.exists())
        assertTrue(header(v.root).retired.isEmpty())
        v.assertAllResealed(except = setOf(thumb))
        // The vault keeps the count for the settings, whatever the report did.
        assertEquals(1, v.vault.upgradeDeletedPending.value)
    }

    @Test
    fun aHeaderThatCannotBeWrittenLeavesTheRunToTheNextUnlock() = runBlocking {
        val root = tmp.newFolder()
        val blocked = AtomicBoolean(true)
        val tried = CompletableDeferred<Unit>()
        val v = Legacy(root, afterEndStep = { step ->
            // Something in the way of the header's new copy, right as the pairs are to be dropped.
            if (step == EndStep.DAMAGED_DELETED && blocked.get()) {
                assertTrue(File(root, "vault.json.tmp").mkdir())
                tried.complete(Unit)
            }
        })

        assertTrue(v.vault.unlock("pw".toCharArray()))
        withTimeout(30_000) { tried.await() }
        withTimeout(10_000) { v.rekeyer.progress.first { it == null } }
        assertEquals(RetiredKey.P256, header(root).retired.single().kind)
        assertTrue(v.vault.rekeyPending.value)
        assertFalse(File(root, "format-3").exists())

        blocked.set(false)
        assertTrue(File(root, "vault.json.tmp").delete())
        v.vault.lock()
        assertTrue(v.vault.unlock("pw".toCharArray()))
        awaitDone(root, v.vault)
        v.assertAllResealed()
    }
}
