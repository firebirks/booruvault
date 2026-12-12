package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.vault.crypto.Kdf
import io.github.firebirks.booruvault.vault.crypto.SealedFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.random.Random

/** A lock that lands while the store reads with the keys it wipes says nothing of the files read. */
class StoreLockRaceTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val fastKdf get() = Kdf.newParams(memoryKiB = 1024, iterations = 1)
    private val password = "correct horse"

    @After
    fun tearDown() = scope.cancel()

    /** A vault at [root] holding [count] items, all in its index; locked. */
    private suspend fun vaultWithIndex(root: File, count: Int) {
        val vault = VaultManager(root, json)
        val store = VaultStore(root, vault, json, scope, indexQuietMs = 0, indexMaxWaitMs = 0)
        vault.create(password.toCharArray(), fastKdf)
        repeat(count) { n ->
            val id = store.newId()
            val size = store.writeMedia(id) { it.write(Random(n).nextBytes(300)) }
            store.commit(VaultItem(id = id, addedAt = n.toLong(), fileName = "f$n", mimeType = "image/png", size = size))
        }
        withTimeout(10_000) { store.items.first { it.size == count } }
        val index = File(root, "index.bin")
        withTimeout(10_000) {
            while (true) {
                val listed = runCatching {
                    SealedFile(index, vault.keys!!).use { json.decodeFromString(ListSerializer(VaultItem.serializer()), it.readAll().decodeToString()) }.size
                }.getOrNull()
                if (listed == count) break
                delay(20)
            }
        }
        vault.lock()
    }

    @Test
    fun aLockWhileTheIndexIsReadLeavesTheIndexAsItWas() = runBlocking {
        val root = tmp.newFolder()
        vaultWithIndex(root, 25)
        val index = File(root, "index.bin")
        val before = index.readBytes()

        val vault = VaultManager(root, json)
        val reading = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        var gated = false
        val store = VaultStore(root, vault, json, scope) {
            if (!gated) {
                gated = true
                reading.complete(Unit)
                runBlocking { proceed.await() }
            }
        }
        assertTrue(vault.unlock(password.toCharArray()))
        withTimeout(10_000) { reading.await() }
        // The lock lands as the index is about to be read: the keys the read uses are wiped.
        vault.lock()
        proceed.complete(Unit)
        delay(1_000)

        assertArrayEquals("an index the wiped keys could not read is not sealed over", before, index.readBytes())
        assertEquals(0, store.indexWrites)
        // The next unlock finds the whole list where it was.
        assertTrue(vault.unlock(password.toCharArray()))
        withTimeout(10_000) { store.awaitLoaded() }
        assertEquals(25, store.items.value.size)
        assertEquals(0, store.indexWrites)
    }

    @Test
    fun anOpenThatFailsAsTheVaultLocksSaysTheVaultIsLocked() = runBlocking {
        val root = tmp.newFolder()
        vaultWithIndex(root, 1)
        val vault = VaultManager(root, json)
        val store = VaultStore(root, vault, json, scope)
        assertTrue(vault.unlock(password.toCharArray()))
        withTimeout(10_000) { store.awaitLoaded() }
        val id = store.items.value.single().id
        val keys = vault.keys!!
        // Taken just before the lock, as an open racing it would.
        vault.lock()
        assertThrows(VaultLockedException::class.java) { store.open(File(root, "media/$id"), keys).close() }
        Unit
    }
}
