package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.vault.crypto.EcCurve
import io.github.firebirks.booruvault.vault.crypto.EcKeys
import io.github.firebirks.booruvault.vault.crypto.EciesBox
import io.github.firebirks.booruvault.vault.crypto.Kdf
import io.github.firebirks.booruvault.vault.crypto.P256Keys
import io.github.firebirks.booruvault.vault.crypto.Recipient
import io.github.firebirks.booruvault.vault.crypto.SealedFile
import io.github.firebirks.booruvault.vault.crypto.SealedFormat
import io.github.firebirks.booruvault.vault.crypto.SealedOutputStream
import io.github.firebirks.booruvault.vault.crypto.fromBase64
import io.github.firebirks.booruvault.vault.crypto.toBase64
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.math.BigInteger
import java.security.interfaces.ECPrivateKey
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/**
 * A retired pair the header lists but that did not open at the unlock, its box damaged on storage
 * or its key refused, is missing, not gone: the files sealed to it are sound, and an older copy of
 * the header still yields its key to the password. While one is missing nothing is deleted, the
 * pairs are never dropped, and neither an upgrade nor a password change writes a header without it.
 */
class MissingRetiredKeyTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val uncaught = AtomicReference<Throwable?>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> uncaught.compareAndSet(null, e) })
    private val fastKdf get() = Kdf.newParams(memoryKiB = 1024, iterations = 1)
    private val deleted = AtomicInteger()

    @After
    fun tearDown() {
        scope.cancel()
        uncaught.get()?.let { throw AssertionError("an exception was let out, which would end the app", it) }
    }

    private fun header(root: File) = json.decodeFromString(VaultHeader.serializer(), File(root, "vault.json").readText())

    private fun writeHeader(root: File, h: VaultHeader) = File(root, "vault.json").writeText(json.encodeToString(VaultHeader.serializer(), h))

    private fun seal(file: File, to: Recipient, data: ByteArray, quantum: Int = SealedFormat.SMALL_QUANTUM): File {
        file.parentFile!!.mkdirs()
        SealedOutputStream(file.outputStream(), to, quantum = quantum).use { it.write(data) }
        return file
    }

    private fun flipLast(base64: String): String {
        val box = base64.fromBase64()
        box[box.size - 1] = (box[box.size - 1].toInt() xor 1).toByte()
        return box.toBase64()
    }

    /** The header the upgrade wrote, with the box of retired entry [index] damaged; the vault locked. */
    private suspend fun upgradedWithDamagedEntry(root: File, index: Int): VaultHeader {
        val first = VaultManager(root, json)
        assertTrue(first.unlock("pw".toCharArray()))
        first.lock()
        val upgraded = header(root)
        assertEquals(2, upgraded.version)
        val entries = upgraded.retired.toMutableList()
        entries[index] = entries[index].copy(boxedPrivateKey = flipLast(entries[index].boxedPrivateKey))
        return upgraded.copy(retired = entries).also { writeHeader(root, it) }
    }

    /** Until a run of [rekeyer] has begun and stopped again. */
    private suspend fun awaitRunStopped(rekeyer: VaultRekeyer) = withTimeout(30_000) {
        rekeyer.progress.first { it != null }
        rekeyer.progress.first { it == null }
    }

    @Test
    fun noFileIsDeletedWhileTheOnlyRetiredPairIsMissing() = runBlocking {
        val root = tmp.newFolder()
        val made = LegacyVaults.create(root, "pw", json, fastKdf)
        val files = List(3) { n -> seal(File(root, "media/${UUID.randomUUID()}"), made.keys.recipient, Random(n).nextBytes(2_000), SealedFormat.MEDIA_QUANTUM) }
        val config = seal(File(root, "config.bin"), made.keys.recipient, "{\"pageSize\":40}".toByteArray())
        val all = files + config
        val damaged = upgradedWithDamagedEntry(root, 0)

        val vault = VaultManager(root, json)
        val rekeyer = VaultRekeyer(root, vault, scope, onDamagedDeleted = { deleted.addAndGet(it) })
        assertTrue(vault.unlock("pw".toCharArray()))
        assertTrue(vault.keys!!.retired.isEmpty())
        awaitRunStopped(rekeyer)
        delay(500)

        all.forEach { assertTrue(it.path, it.exists()) }
        assertEquals(0, deleted.get())
        assertEquals(1, vault.missingRetired.value)
        assertTrue("the missing pair holds the run back", rekeyer.held.value >= 1)
        assertEquals(damaged, header(root))
        assertTrue(vault.rekeyPending.value)
        assertFalse(File(root, "format-3").exists())
        // Each is sound: the P-256 key, which an older header still yields to the password, reads it.
        all.forEach { SealedFile(it, made.keys).use { sealed -> sealed.readAll() } }

        // Locked, the vault has no missing pair to tell of.
        vault.lock()
        assertEquals(0, vault.missingRetired.value)
    }

    @Test
    fun oneOfTwoP256PairsMissingDeletesNothingAsDamagedAndDropsNeither() = runBlocking {
        val root = tmp.newFolder()
        val made = LegacyVaults.create(root, "pw", json, fastKdf, retired = 1)
        val old = made.keys.retired.single() as P256Keys
        val toOld = List(2) { n -> seal(File(root, "media/${UUID.randomUUID()}"), old.recipient, Random(50 + n).nextBytes(2_000), SealedFormat.MEDIA_QUANTUM) }
        val toCurrent = seal(File(root, "media/${UUID.randomUUID()}"), made.keys.recipient, Random(60).nextBytes(2_000), SealedFormat.MEDIA_QUANTUM)
        // The upgrade boxes the 0.7.x current pair first, then the one its password change retired.
        val damaged = upgradedWithDamagedEntry(root, 1)
        val copies = toOld.associateWith { it.readBytes() }

        val vault = VaultManager(root, json)
        val rekeyer = VaultRekeyer(root, vault, scope, onDamagedDeleted = { deleted.addAndGet(it) })
        assertTrue(vault.unlock("pw".toCharArray()))
        assertEquals(1, vault.keys!!.retired.size)
        awaitRunStopped(rekeyer)
        delay(500)

        // What the pair at hand sealed is re-sealed; what the missing one sealed stays as it was.
        assertEquals(SealedFormat.VERSION, SealedFormat.versionOf(toCurrent))
        for ((file, bytes) in copies) {
            assertTrue(file.path, file.exists())
            assertArrayEquals(bytes, file.readBytes())
            SealedFile(file, old).use { it.readAll() }
        }
        assertEquals(0, deleted.get())
        assertEquals(damaged.retired, header(root).retired)
        assertTrue(vault.rekeyPending.value)
        assertFalse(File(root, "format-3").exists())
        assertEquals(1, vault.missingRetired.value)
    }

    @Test
    fun aPasswordChangeRefusesToForgetARetiredPairThatDidNotOpen() = runBlocking {
        val root = tmp.newFolder()
        LegacyVaults.create(root, "pw", json, fastKdf, retired = 1)
        upgradedWithDamagedEntry(root, 1)
        val before = File(root, "vault.json").readBytes()

        val vault = VaultManager(root, json)
        try {
            vault.changePassword("pw".toCharArray(), "new".toCharArray())
            fail("a password change must not write a header without a pair it lists")
        } catch (_: VaultHeaderException) {
        }
        assertArrayEquals(before, File(root, "vault.json").readBytes())
        assertEquals(2, header(root).retired.size)
        // The old password still opens it, as before.
        assertTrue(vault.unlock("pw".toCharArray()))
        assertEquals(1, vault.missingRetired.value)
    }

    @Test
    fun anUpgradeWithAMissingRetiredPairOpensTheVaultOnItsVersion1Keys() = runBlocking {
        val root = tmp.newFolder()
        LegacyVaults.create(root, "pw", json, fastKdf, retired = 1, biometric = true)
        val v1 = header(root)
        writeHeader(root, v1.copy(retired = listOf(v1.retired.single().let { it.copy(boxedPrivateKey = flipLast(it.boxedPrivateKey)) })))
        val before = File(root, "vault.json").readBytes()

        val vault = VaultManager(root, json)
        assertTrue(vault.unlock("pw".toCharArray()))
        assertTrue(vault.keys is P256Keys)
        assertEquals(1, vault.missingRetired.value)
        assertTrue(vault.needsUpgrade.value)
        assertTrue(vault.upgradeWriteFailed.value)
        assertArrayEquals("the header on disk is as it was", before, File(root, "vault.json").readBytes())
        // Asked again, in place, the upgrade says so and changes nothing.
        assertEquals(UpgradeResult.FAILED, vault.upgrade("pw".toCharArray()))
        assertArrayEquals(before, File(root, "vault.json").readBytes())
        assertTrue(vault.keys is P256Keys)
    }

    @Test
    fun aRetiredKeyWhoseScalarIsZeroIsMissingNotACrash() = runBlocking {
        val root = tmp.newFolder()
        val made = LegacyVaults.create(root, "pw", json, fastKdf)
        // A version 1 header whose retired entry boxes a P-256 PKCS#8 holding the scalar 0.
        val forged = withScalar(EcKeys.generate(EcCurve.P256).private as ECPrivateKey, BigInteger.ZERO)
        val entry = RetiredKey(
            EcKeys.generate(EcCurve.P256).public.encoded.toBase64(),
            EciesBox.seal(made.keys.recipient, forged, VaultManager.RETIRED_AAD_V1).toBase64(),
        )
        writeHeader(root, header(root).copy(retired = listOf(entry)))

        val vault = VaultManager(root, json)
        assertTrue(vault.unlock("pw".toCharArray()))
        assertEquals(1, vault.missingRetired.value)
        assertTrue(vault.needsUpgrade.value)
    }

    /** [key]'s PKCS#8 encoding with its scalar replaced by [s]. */
    private fun withScalar(key: ECPrivateKey, s: BigInteger): ByteArray {
        val encoded = key.encoded
        val scalar = fixed(key.s, 32)
        val at = (0..encoded.size - scalar.size).first { i -> scalar.indices.all { encoded[i + it] == scalar[it] } }
        return encoded.copyOf().also { fixed(s, 32).copyInto(it, at) }
    }

    private fun fixed(v: BigInteger, length: Int): ByteArray {
        val raw = v.toByteArray()
        val n = minOf(raw.size, length)
        return ByteArray(length).also { raw.copyInto(it, length - n, raw.size - n, raw.size) }
    }
}
