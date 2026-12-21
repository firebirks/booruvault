package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.booru.BooruEngine
import io.github.firebirks.booruvault.booru.BooruSource
import io.github.firebirks.booruvault.net.Route
import io.github.firebirks.booruvault.net.SecureCookieJar
import io.github.firebirks.booruvault.net.TestPublicSuffixes
import io.github.firebirks.booruvault.settings.AppSettings
import io.github.firebirks.booruvault.settings.SettingsRepository
import io.github.firebirks.booruvault.util.Problem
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
import kotlinx.coroutines.CompletableDeferred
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
import okhttp3.HttpUrl.Companion.toHttpUrl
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
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.NoSuchAlgorithmException
import java.security.interfaces.ECPrivateKey
import java.security.spec.InvalidKeySpecException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/**
 * A retired entry of the header that cannot be read is one of two things. Proven damaged, its box
 * failing its own check or holding no pair of its key, with the vault's own key at hand, it can
 * never yield its pair: it is dropped, and the files only it read are given up as damaged, after
 * five tries, as any. Failed in a way that may pass, it is missing: nothing is deleted, nothing
 * dropped, no header is written without it, and the next unlock tries again.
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

    /** A vault opened with this hook fails to read the retired entries of [entries] as a provider short of an algorithm would. */
    private fun unreadable(vararg entries: RetiredKey): (RetiredKey) -> Unit {
        val keys = entries.map { it.publicKey }.toSet()
        return { if (it.publicKey in keys) throw NoSuchAlgorithmException("a provider short of an algorithm") }
    }

    /** The header the upgrade wrote at the first password entry; the vault locked. */
    private suspend fun upgraded(root: File): VaultHeader {
        val first = VaultManager(root, json)
        assertTrue(first.unlock("pw".toCharArray()))
        first.lock()
        return header(root).also { assertEquals(2, it.version) }
    }

    /** [upgraded], with the box of retired entry [index] damaged on storage. */
    private suspend fun upgradedWithDamagedEntry(root: File, index: Int): VaultHeader {
        val entries = upgraded(root).retired.toMutableList()
        entries[index] = entries[index].copy(boxedPrivateKey = flipLast(entries[index].boxedPrivateKey))
        return header(root).copy(retired = entries).also { writeHeader(root, it) }
    }

    /** Until a run of [rekeyer] has begun and stopped again. */
    private suspend fun awaitRunStopped(rekeyer: VaultRekeyer) = withTimeout(30_000) {
        rekeyer.progress.first { it != null }
        rekeyer.progress.first { it == null }
    }

    /** The end of it all: the retired pairs dropped, then the marker that the format pass writes last. */
    private suspend fun awaitDone(root: File, vault: VaultManager) = withTimeout(30_000) {
        vault.rekeyPending.first { !it }
        while (!File(root, "format-3").exists()) delay(20)
    }

    /** A re-keyer that counts the tries of [watched], and says how many it had made when the damaged files went. */
    private inner class Watched(root: File, vault: VaultManager, private val watched: () -> File?) {
        val tries = AtomicInteger()
        val triesWhenDeleted = CompletableDeferred<Int>()
        val rekeyer = VaultRekeyer(
            root, vault, scope,
            onDamagedDeleted = { deleted.addAndGet(it) },
            openSealed = { f, k ->
                if (f == watched()) tries.incrementAndGet()
                SealedFile(f, k)
            },
            afterEndStep = { if (it == EndStep.DAMAGED_DELETED) triesWhenDeleted.complete(tries.get()) },
        )
    }

    // A failure that may pass: missing.

    @Test
    fun noFileIsDeletedWhileTheOnlyRetiredPairCannotBeRead() = runBlocking {
        val root = tmp.newFolder()
        val made = LegacyVaults.create(root, "pw", json, fastKdf)
        val files = List(3) { n -> seal(File(root, "media/${UUID.randomUUID()}"), made.keys.recipient, Random(n).nextBytes(2_000), SealedFormat.MEDIA_QUANTUM) }
        val config = seal(File(root, "config.bin"), made.keys.recipient, "{\"pageSize\":40}".toByteArray())
        val all = files + config
        val listed = upgraded(root)

        val vault = VaultManager(root, json, openingRetired = unreadable(listed.retired.single()))
        val rekeyer = VaultRekeyer(root, vault, scope, onDamagedDeleted = { deleted.addAndGet(it) })
        assertTrue(vault.unlock("pw".toCharArray()))
        assertTrue(vault.keys!!.retired.isEmpty())
        awaitRunStopped(rekeyer)
        delay(500)

        all.forEach { assertTrue(it.path, it.exists()) }
        assertEquals(0, deleted.get())
        assertEquals(1, vault.missingRetired.value)
        assertEquals("a missing pair is not a file", 0, rekeyer.held.value)
        assertEquals(listed, header(root))
        assertTrue(vault.rekeyPending.value)
        assertFalse(File(root, "format-3").exists())
        all.forEach { SealedFile(it, made.keys).use { sealed -> sealed.readAll() } }
        vault.lock()
        assertEquals(0, vault.missingRetired.value)

        // It reads at the next unlock, and the upgrade ends with every file kept.
        val again = VaultManager(root, json)
        VaultRekeyer(root, again, scope, onDamagedDeleted = { deleted.addAndGet(it) })
        assertTrue(again.unlock("pw".toCharArray()))
        assertEquals(0, again.missingRetired.value)
        awaitDone(root, again)
        all.forEach { assertEquals(it.path, SealedFormat.VERSION, SealedFormat.versionOf(it)) }
        assertTrue(header(root).retired.isEmpty())
        assertEquals(0, deleted.get())
    }

    /**
     * A vault upgraded with [name] still sealed as [content] to its one retired pair, opened once
     * with that pair unreadable, with [during] run on it, then locked. Returns the vault opened
     * again, the pair at hand.
     */
    private suspend fun openedAfterAMissingPair(root: File, name: String, content: String, during: suspend (VaultManager) -> Unit): VaultManager {
        val made = LegacyVaults.create(root, "pw", json, fastKdf)
        seal(File(root, name), made.keys.recipient, content.toByteArray())
        val listed = upgraded(root)
        val vault = VaultManager(root, json, openingRetired = unreadable(listed.retired.single()))
        during(vault)
        vault.lock()
        return VaultManager(root, json)
    }

    private val mine = AppSettings(
        sources = listOf(BooruSource("mine", "Mine", BooruEngine.DANBOORU, "https://example.org", "me", "key")),
        blacklist = "spoilers",
        tagUses = mapOf("mine" to mapOf("sky" to 2)),
    )

    private suspend fun SettingsRepository.read() = withTimeout(5_000) { ready.first { it } }

    @Test
    fun settingsAPairMissingForNowSealedComeBackOnceItReads() = runBlocking {
        val root = tmp.newFolder()
        val again = openedAfterAMissingPair(root, "config.bin", json.encodeToString(AppSettings.serializer(), mine)) { vault ->
            val settings = SettingsRepository(root, vault, json, scope)
            assertTrue(vault.unlock("pw".toCharArray()))
            settings.read()
            assertEquals("for now the defaults", AppSettings().sources, settings.settings.value.sources)
            assertEquals(Problem.Code.SETTINGS_UNREADABLE, withTimeout(5_000) { settings.failures.first() }.code)
            // What the app notes on its own, as the user looks for something, is no setting.
            settings.recordTagUses("mine", listOf("sky", "sea"))
            assertTrue(File(root, "config.bin").exists())
        }

        val settings = SettingsRepository(root, again, json, scope)
        assertTrue(again.unlock("pw".toCharArray()))
        settings.read()

        val merged = mine.copy(tagUses = mapOf("mine" to mapOf("sky" to 3, "sea" to 1)))
        withTimeout(5_000) { settings.settings.first { it == merged } }
        assertFalse(File(root, "config.bin.corrupt").exists())
        // And they are on storage again, not only in memory.
        again.lock()
        withTimeout(5_000) { settings.ready.first { !it } }
        assertTrue(again.unlock("pw".toCharArray()))
        settings.read()
        assertEquals(merged, settings.settings.value)
    }

    @Test
    fun settingsMadeWhileAPairWasMissingAreNotWrittenOver() = runBlocking {
        val root = tmp.newFolder()
        val again = openedAfterAMissingPair(root, "config.bin", json.encodeToString(AppSettings.serializer(), mine)) { vault ->
            val settings = SettingsRepository(root, vault, json, scope)
            assertTrue(vault.unlock("pw".toCharArray()))
            settings.read()
            settings.setBlacklist("newer")
        }

        val settings = SettingsRepository(root, again, json, scope)
        assertTrue(again.unlock("pw".toCharArray()))
        settings.read()

        assertEquals("newer", settings.settings.value.blacklist)
        assertTrue("the older ones are kept aside still", File(root, "config.bin.corrupt").exists())
    }

    @Test
    fun cookiesAPairMissingForNowSealedComeBackOnceItReads() = runBlocking {
        check(TestPublicSuffixes.installed)
        val root = tmp.newFolder()
        val url = "https://booru.example.org/".toHttpUrl()
        val later = System.currentTimeMillis() + 86_400_000L
        val login = """{"name":"session","value":"login","expiresAt":$later,"domain":"booru.example.org","path":"/","secure":true,"httpOnly":true,"hostOnly":true}"""
        val again = openedAfterAMissingPair(root, "cookies.bin", """{"direct":{"cookies":[$login]}}""") { vault ->
            SecureCookieJar(root, vault, json, scope)
            assertTrue(vault.unlock("pw".toCharArray()))
            withTimeout(5_000) { while (!File(root, "cookies.bin.corrupt").exists()) delay(20) }
        }

        val jar = SecureCookieJar(root, again, json, scope)
        assertTrue(again.unlock("pw".toCharArray()))
        withTimeout(5_000) { while (jar.keptCookies(Route.DIRECT, url).isEmpty()) delay(20) }
        assertEquals("login", jar.keptCookies(Route.DIRECT, url).single().value)
        assertFalse(File(root, "cookies.bin.corrupt").exists())
    }

    @Test
    fun cookiesClearedWhileAPairWasMissingStayCleared() = runBlocking {
        check(TestPublicSuffixes.installed)
        val root = tmp.newFolder()
        openedAfterAMissingPair(root, "cookies.bin", """{"direct":{"cookies":[]}}""") { vault ->
            val jar = SecureCookieJar(root, vault, json, scope)
            assertTrue(vault.unlock("pw".toCharArray()))
            withTimeout(5_000) { while (!File(root, "cookies.bin.corrupt").exists()) delay(20) }
            jar.clear()
        }
        assertFalse(File(root, "cookies.bin.corrupt").exists())
    }

    @Test
    fun oneOfTwoPairsThatCannotBeReadDeletesNothingAndDropsNeither() = runBlocking {
        val root = tmp.newFolder()
        val made = LegacyVaults.create(root, "pw", json, fastKdf, retired = 1)
        val old = made.keys.retired.single() as P256Keys
        val toOld = List(2) { n -> seal(File(root, "media/${UUID.randomUUID()}"), old.recipient, Random(50 + n).nextBytes(2_000), SealedFormat.MEDIA_QUANTUM) }
        val toCurrent = seal(File(root, "media/${UUID.randomUUID()}"), made.keys.recipient, Random(60).nextBytes(2_000), SealedFormat.MEDIA_QUANTUM)
        // The upgrade boxes the 0.7.x current pair first, then the one its password change retired.
        val listed = upgraded(root)
        val copies = toOld.associateWith { it.readBytes() }

        val vault = VaultManager(root, json, openingRetired = unreadable(listed.retired[1]))
        val rekeyer = VaultRekeyer(root, vault, scope, onDamagedDeleted = { deleted.addAndGet(it) })
        assertTrue(vault.unlock("pw".toCharArray()))
        assertEquals(1, vault.keys!!.retired.size)
        awaitRunStopped(rekeyer)
        delay(500)

        // What the pair at hand sealed is re-sealed; what the missing one sealed stays as it was.
        assertEquals(SealedFormat.VERSION, SealedFormat.versionOf(toCurrent))
        for ((file, bytes) in copies) {
            assertArrayEquals(file.path, bytes, file.readBytes())
            SealedFile(file, old).use { it.readAll() }
        }
        assertEquals(0, deleted.get())
        assertEquals(listed.retired, header(root).retired)
        assertTrue(vault.rekeyPending.value)
        assertFalse(File(root, "format-3").exists())
        assertEquals(1, vault.missingRetired.value)
    }

    @Test
    fun aPasswordChangeRefusesWhileARetiredKeyCannotBeRead() = runBlocking {
        val root = tmp.newFolder()
        LegacyVaults.create(root, "pw", json, fastKdf, retired = 1)
        val listed = upgraded(root)
        val before = File(root, "vault.json").readBytes()

        val vault = VaultManager(root, json, openingRetired = unreadable(listed.retired[1]))
        try {
            vault.changePassword("pw".toCharArray(), "new".toCharArray())
            fail("a password change must not write a header without a pair it lists")
        } catch (_: VaultHeaderException) {
        }
        assertArrayEquals(before, File(root, "vault.json").readBytes())
        assertTrue(vault.unlock("pw".toCharArray()))
        assertEquals(1, vault.missingRetired.value)
    }

    @Test
    fun anUpgradeWhileARetiredKeyCannotBeReadOpensTheVaultOnItsVersion1Keys() = runBlocking {
        val root = tmp.newFolder()
        LegacyVaults.create(root, "pw", json, fastKdf, retired = 1, biometric = true)
        val before = File(root, "vault.json").readBytes()

        val vault = VaultManager(root, json, openingRetired = unreadable(header(root).retired.single()))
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
    fun aProviderFailureAtTheOpenIsNoProofOfDamage() = runBlocking {
        // As JCA says a provider it could not set up: a key "no installed provider supports", or one
        // a provider refuses, at the open, which is no decoding of the entry's bytes.
        val failures = listOf(
            InvalidKeyException("No installed provider supports this key", NoSuchAlgorithmException("could not instantiate")),
            InvalidKeyException("refused by the provider"),
        )
        for (failure in failures) {
            val root = tmp.newFolder()
            LegacyVaults.create(root, "pw", json, fastKdf, retired = 1)
            val before = File(root, "vault.json").readBytes()
            val vault = VaultManager(root, json, openingRetired = { throw failure })
            assertTrue(vault.unlock("pw".toCharArray()))
            assertTrue(failure.message, vault.keys is P256Keys)
            assertEquals(failure.message, 1, vault.missingRetired.value)
            assertArrayEquals(failure.message, before, File(root, "vault.json").readBytes())
        }
    }

    @Test
    fun aPublicKeyThatFailsToDecodeAgainIsNoProofOfDamage() = runBlocking {
        val root = tmp.newFolder()
        LegacyVaults.create(root, "pw", json, fastKdf, retired = 1)
        val before = File(root, "vault.json").readBytes()
        // Decoded when the header was read: failing now, it fails as a native parse short of memory would.
        val vault = VaultManager(root, json, decodingRetiredKey = { throw InvalidKeySpecException("the parse could not finish") })
        assertTrue(vault.unlock("pw".toCharArray()))
        assertTrue(vault.keys is P256Keys)
        assertEquals(1, vault.missingRetired.value)
        assertArrayEquals(before, File(root, "vault.json").readBytes())
    }

    /** A version 1 vault at [root] whose one retired entry boxes [content], sealed as a box is: authenticated. */
    private fun withRetiredContent(root: File, content: ByteArray) {
        val made = LegacyVaults.create(root, "pw", json, fastKdf)
        val entry = RetiredKey(
            EcKeys.generate(EcCurve.P256).public.encoded.toBase64(),
            EciesBox.seal(made.keys.recipient, content, VaultManager.RETIRED_AAD_V1).toBase64(),
        )
        writeHeader(root, header(root).copy(retired = listOf(entry)))
    }

    /** The vault at [root], opened with [decoding] as the platform's decoding of a retired key, kept a retired pair missing; nothing changed. */
    private suspend fun assertMissingWhen(root: File, decoding: (RetiredKey) -> Unit) {
        val before = File(root, "vault.json").readBytes()
        val vault = VaultManager(root, json, decodingRetiredContent = decoding)
        assertTrue(vault.unlock(if (header(root).version == 1) "pw".toCharArray() else "pw-123456".toCharArray()))
        assertEquals(1, vault.missingRetired.value)
        assertArrayEquals(before, File(root, "vault.json").readBytes())
    }

    @Test
    fun aKeyThePlatformRefusesThatBouncyCastleReadsWhole() = runBlocking {
        // A P-256 key, in a version 1 header.
        val p256 = tmp.newFolder()
        LegacyVaults.create(p256, "pw", json, fastKdf, retired = 1)
        assertMissingWhen(p256) { throw InvalidKeySpecException("the native parse returned nothing") }

        // A hybrid one, its P-384 key within, in a version 2 header after a password change.
        val hybrid = tmp.newFolder()
        VaultManager(hybrid, json).apply {
            create("first-pw".toCharArray(), fastKdf)
            assertTrue(changePassword("first-pw".toCharArray(), "pw-123456".toCharArray()))
        }
        assertEquals(listOf(RetiredKey.HYBRID), header(hybrid).retired.map { it.kind })
        assertMissingWhen(hybrid) { throw InvalidKeySpecException("the native parse returned nothing") }
    }

    @Test
    fun aRuntimeFailureUnderADecodeIsNoProofOfDamage() = runBlocking {
        // Even of bytes that are no key: what failed was the platform, as a native allocation does.
        for (failure in listOf(
            GeneralSecurityException("malformed hybrid private key", IllegalStateException("BN allocation failed")),
            InvalidKeySpecException("parse", NullPointerException("address == 0")),
        )) {
            val root = tmp.newFolder()
            withRetiredContent(root, Random(1).nextBytes(100))
            assertMissingWhen(root) { throw failure }
        }
    }

    @Test
    fun noKeyOrAKeyOfAnotherCurveInAnAuthenticatedBoxIsProof() = runBlocking {
        for (content in listOf(Random(1).nextBytes(100), EcKeys.generate(EcCurve.P384).private.encoded)) {
            val root = tmp.newFolder()
            withRetiredContent(root, content)
            val vault = VaultManager(root, json)
            assertTrue(vault.unlock("pw".toCharArray()))
            // Dropped: the upgrade went through, with the vault's own P-256 pair alone retired.
            assertEquals(0, vault.missingRetired.value)
            assertFalse(vault.needsUpgrade.value)
            assertEquals(1, header(root).retired.size)
        }
    }

    @Test
    fun aBoxWhoseEphemeralKeyTakesAnotherFormIsProof() = runBlocking {
        val root = tmp.newFolder()
        LegacyVaults.create(root, "pw", json, fastKdf, retired = 1)
        val v1 = header(root)
        val box = v1.retired.single().boxedPrivateKey.fromBase64()
        // The box: the key's length, an X.509 P-256 key whose point is its last 65 bytes, then the AEAD.
        val keyEnd = 2 + (((box[0].toInt() and 0xff) shl 8) or (box[1].toInt() and 0xff))
        val prefix = keyEnd - 65
        assertEquals(0x04, box[prefix].toInt())
        // Flipped to the hybrid form with y's own parity: BouncyCastle reads it, the platform does not.
        box[prefix] = (0x06 + (box[keyEnd - 1].toInt() and 1)).toByte()
        writeHeader(root, v1.copy(retired = listOf(v1.retired.single().copy(boxedPrivateKey = box.toBase64()))))

        val vault = VaultManager(root, json)
        assertTrue(vault.unlock("pw".toCharArray()))
        assertEquals(0, vault.missingRetired.value)
        assertFalse(vault.needsUpgrade.value)
        assertEquals(1, header(root).retired.size)
    }

    @Test
    fun aBoxThatStorageGivesBackWholeIsNoProofOfDamage() = runBlocking {
        val root = tmp.newFolder()
        LegacyVaults.create(root, "pw", json, fastKdf, retired = 1)
        val whole = File(root, "vault.json").readBytes()
        val v1 = header(root)
        writeHeader(root, v1.copy(retired = listOf(v1.retired.single().let { it.copy(boxedPrivateKey = flipLast(it.boxedPrivateKey)) })))
        // The vault reads its header with a box that fails; read again, the header holds it whole.
        val vault = VaultManager(root, json)
        File(root, "vault.json").writeBytes(whole)

        assertTrue(vault.unlock("pw".toCharArray()))
        assertTrue(vault.keys is P256Keys)
        assertEquals(1, vault.missingRetired.value)
        assertArrayEquals(whole, File(root, "vault.json").readBytes())

        // The next start reads it whole, and the upgrade keeps the pair.
        val again = VaultManager(root, json)
        assertTrue(again.unlock("pw".toCharArray()))
        assertEquals(2, header(root).retired.size)
    }

    // Proven damage: dropped.

    @Test
    fun aRetiredKeyWhoseBoxFailsItsCheckIsDroppedAndOnlyWhatItSealedGoes() = runBlocking {
        val root = tmp.newFolder()
        val made = LegacyVaults.create(root, "pw", json, fastKdf, retired = 1)
        val old = made.keys.retired.single() as P256Keys
        val toOld = List(2) { n -> seal(File(root, "media/${UUID.randomUUID()}"), old.recipient, Random(50 + n).nextBytes(2_000), SealedFormat.MEDIA_QUANTUM) }
        val toCurrent = seal(File(root, "media/${UUID.randomUUID()}"), made.keys.recipient, Random(60).nextBytes(2_000), SealedFormat.MEDIA_QUANTUM)
        upgradedWithDamagedEntry(root, 1)

        val vault = VaultManager(root, json)
        val watched = Watched(root, vault) { toOld[0] }
        assertTrue(vault.unlock("pw".toCharArray()))
        assertEquals(1, vault.keys!!.retired.size)
        assertEquals("proven damage is not missing", 0, vault.missingRetired.value)
        awaitDone(root, vault)

        toOld.forEach { assertFalse(it.path, it.exists()) }
        assertEquals(2, deleted.get())
        assertTrue("given up after five tries, not at first look", withTimeout(5_000) { watched.triesWhenDeleted.await() } >= 5)
        assertEquals(SealedFormat.VERSION, SealedFormat.versionOf(toCurrent))
        assertArrayEquals(Random(60).nextBytes(2_000), SealedFile(toCurrent, vault.keys!!).use { it.readAll() })
        assertTrue(header(root).retired.isEmpty())
    }

    @Test
    fun aVersion1VaultWithADamagedRetiredKeyIsUpgradedAndEndsWithNoP256Left() = runBlocking {
        val root = tmp.newFolder()
        val made = LegacyVaults.create(root, "pw", json, fastKdf, retired = 1)
        val old = made.keys.retired.single() as P256Keys
        val toOld = List(2) { n -> seal(File(root, "media/${UUID.randomUUID()}"), old.recipient, Random(70 + n).nextBytes(2_000), SealedFormat.MEDIA_QUANTUM) }
        val toCurrent = seal(File(root, "media/${UUID.randomUUID()}"), made.keys.recipient, Random(80).nextBytes(2_000), SealedFormat.MEDIA_QUANTUM)
        val config = seal(File(root, "config.bin"), made.keys.recipient, "{\"pageSize\":40}".toByteArray())
        val v1 = header(root)
        writeHeader(root, v1.copy(retired = listOf(v1.retired.single().let { it.copy(boxedPrivateKey = flipLast(it.boxedPrivateKey)) })))

        val vault = VaultManager(root, json)
        val watched = Watched(root, vault) { toOld[0] }
        assertTrue(vault.unlock("pw".toCharArray()))
        // Upgraded at once: the damaged entry is left out, the 0.7.x pair retired.
        assertFalse(vault.needsUpgrade.value)
        assertFalse(vault.upgradeWriteFailed.value)
        assertEquals(0, vault.missingRetired.value)
        assertEquals(listOf(RetiredKey.P256), header(root).retired.map { it.kind })
        assertFalse(header(root).retired.any { it.publicKey == v1.retired.single().publicKey })
        awaitDone(root, vault)

        toOld.forEach { assertFalse(it.path, it.exists()) }
        assertEquals(2, deleted.get())
        assertTrue("given up after five tries, not at first look", withTimeout(5_000) { watched.triesWhenDeleted.await() } >= 5)
        for (file in listOf(toCurrent, config)) assertEquals(file.path, SealedFormat.VERSION, SealedFormat.versionOf(file))
        assertArrayEquals(Random(80).nextBytes(2_000), SealedFile(toCurrent, vault.keys!!).use { it.readAll() })
        assertTrue(header(root).retired.isEmpty())
        assertEquals(2, header(root).version)
    }

    @Test
    fun aPasswordChangeDropsARetiredKeyWhoseBoxFailsItsCheck() = runBlocking {
        val root = tmp.newFolder()
        LegacyVaults.create(root, "pw", json, fastKdf, retired = 1)
        val damaged = upgradedWithDamagedEntry(root, 1)

        val vault = VaultManager(root, json)
        assertTrue(vault.changePassword("pw".toCharArray(), "new".toCharArray()))
        val after = header(root)
        // The hybrid pair the upgrade made, and the P-256 pair that still opens.
        assertEquals(listOf(RetiredKey.HYBRID, RetiredKey.P256), after.retired.map { it.kind })
        assertEquals(damaged.retired[0].publicKey, after.retired[1].publicKey)
        assertFalse(after.retired.any { it.publicKey == damaged.retired[1].publicKey })
        assertEquals(0, vault.missingRetired.value)
    }

    @Test
    fun aRetiredKeyWhoseScalarIsZeroIsDroppedNotACrash() = runBlocking {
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
        assertEquals(0, vault.missingRetired.value)
        assertFalse(vault.needsUpgrade.value)
        assertEquals(listOf(made.keys.recipient.encoded.toBase64()), header(root).retired.map { it.publicKey })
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
