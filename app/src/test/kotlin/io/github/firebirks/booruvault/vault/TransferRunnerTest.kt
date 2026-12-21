package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.util.Problem
import io.github.firebirks.booruvault.vault.crypto.Kdf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** An import or export a lock stops says how far it got, and what any of them came to waits to be shown. */
class TransferRunnerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val password = "pw-123456"

    private lateinit var vault: VaultManager
    private lateinit var store: VaultStore
    private lateinit var runner: TransferRunner

    @After
    fun tearDown() = scope.cancel()

    private suspend fun open() {
        val root = tmp.newFolder()
        vault = VaultManager(root, json)
        vault.create(password.toCharArray(), Kdf.newParams(memoryKiB = 1024, iterations = 1))
        store = VaultStore(root, vault, json, scope)
        store.awaitLoaded()
        runner = TransferRunner(vault, scope)
    }

    /** As the app imports a file, but for the thumbnail, which only Android makes; its keys are asked for all the same. */
    private suspend fun importFile(name: String): Imported {
        val id = store.newId()
        return try {
            val size = store.writeMedia(id) { it.write(name.toByteArray()) }
            store.openMedia(id).close()
            store.commit(VaultItem(id, System.currentTimeMillis(), name, "image/png", size))
            Imported.Done()
        } catch (e: Exception) {
            store.discard(id)
            Imported.Failed(ImportFailure(name, e.importProblem(name)))
        }
    }

    private suspend fun ended(count: Int = 1) = withTimeout(10_000) { runner.ended.first { it.size == count } }.map { it.outcome }

    @Test
    fun `an import a lock stops tells the files done from those left out`() = runBlocking {
        open()
        val files = List(5) { "file $it.png" }
        runner.start(importing = true, files.size) { progress ->
            importEach(files, store::unlocked, progress) { name ->
                if (name == files[2]) vault.lock()
                importFile(name)
            }
        }

        assertEquals(listOf(ImportResult(imported = 2, leftOut = 3)), ended())
        assertNull(runner.running.value)
        assertTrue(vault.unlock(password.toCharArray()))
        assertEquals(setOf("file 0.png", "file 1.png"), withTimeout(10_000) { store.items.first { it.size == 2 } }.mapTo(HashSet()) { it.fileName })
        // Kept through the unlock: no screen has shown it yet.
        val waiting = runner.ended.value.single()
        runner.shown(waiting)
        assertTrue(runner.ended.value.isEmpty())
    }

    @Test
    fun `an export a lock stops says how many were written and why no more`() = runBlocking {
        open()
        val exported = ArrayList<String>()
        runner.start(importing = false, 4) { progress ->
            exportEach(List(4) { "item $it" }, "Pictures", store::unlocked, progress) { name ->
                if (name == "item 0") return@exportEach Problem(Problem.Code.STORAGE_WRITE, name)
                exported += name
                if (name == "item 2") vault.lock()
                null
            }
        }

        // The folder's name is not kept behind the lock.
        assertEquals(listOf(ExportResult(2, 4, null, Problem(Problem.Code.VAULT_LOCKED))), ended())
        assertEquals(listOf("item 1", "item 2"), exported)
    }

    @Test
    fun `a file that fails is no reason to stop, and is named`() = runBlocking {
        open()
        val failure = ImportFailure("b", Problem(Problem.Code.FILE_UNREADABLE, "b"))
        val progress = ArrayList<Int>()
        val result = importEach(listOf("a", "b", "c"), store::unlocked, { done, _ -> progress += done }) {
            when (it) {
                "a" -> Imported.Done(originalLeft = true)
                "b" -> Imported.Failed(failure)
                else -> Imported.Done()
            }
        }
        assertEquals(ImportResult(imported = 2, failed = 1, firstFailure = failure, originalsNotDeleted = 1), result)
        assertEquals(listOf(0, 1, 2, 3), progress)
    }

    @Test
    fun `an outcome not shown yet loses its names at a lock, and goes with the vault`() = runBlocking {
        open()
        val named = ImportResult(imported = 1, failed = 1, firstFailure = ImportFailure("secret.png", Problem(Problem.Code.FILE_UNREADABLE, "secret.png")))
        runner.start(importing = true, 2) { named }
        assertEquals(listOf(named), ended())

        vault.lock()
        withTimeout(5_000) { runner.ended.first { it.single().outcome == ImportResult(imported = 1, failed = 1) } }

        vault.destroy()
        withTimeout(5_000) { runner.ended.first { it.isEmpty() } }
        Unit
    }

    @Test
    fun `two run one after the other, and both outcomes wait`() = runBlocking {
        open()
        val go = CompletableDeferred<Unit>()
        var order = ""
        runner.start(importing = true, 1) {
            go.await()
            order += "a"
            FileExported
        }
        withTimeout(5_000) { runner.running.first { it != null } }
        val second = runner.start(importing = false, 1) {
            order += "b"
            error("no folder")
        }
        assertEquals(Transfer(importing = true, 0, 1), runner.running.value)
        go.complete(Unit)
        second.await()
        assertEquals("ab", order)
        assertEquals(FileExported, ended(2)[0])
        assertTrue(ended(2)[1] is TransferFailed)
    }

    @Test
    fun `a copy under way ends at the lock, not at the end of the file`() {
        var buffers = 0
        val out = ByteArrayOutputStream()
        try {
            copyWiping(ByteArrayInputStream(ByteArray(1 shl 20)), out) { if (buffers++ == 1) throw VaultLockedException() }
        } catch (_: VaultLockedException) {
        }
        assertEquals(256 * 1024, out.size())
    }
}
