package io.github.firebirks.booruvault.download

import io.github.firebirks.booruvault.booru.BooruEngine
import io.github.firebirks.booruvault.booru.BooruSource
import io.github.firebirks.booruvault.booru.Post
import io.github.firebirks.booruvault.booru.Rating
import io.github.firebirks.booruvault.settings.SettingsRepository
import io.github.firebirks.booruvault.util.Problem
import io.github.firebirks.booruvault.vault.VaultManager
import io.github.firebirks.booruvault.vault.VaultStore
import io.github.firebirks.booruvault.vault.crypto.Kdf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** A site may answer a file's address with a page of its own and a status that says all is well: it is not the file. */
class DownloadPageTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val source = BooruSource("web", "Web", BooruEngine.HTML_GENERIC, "https://example.org")
    private val post = Post(source.id, 1, "https://example.org/p1.jpg", null, "https://example.org/1.jpg", 1, 1, "jpg", rating = Rating.GENERAL, postUrl = "https://example.org/")
    private lateinit var root: File
    private lateinit var store: VaultStore

    @After
    fun tearDown() {
        managerScope.cancel()
        scope.cancel()
    }

    /** Answers with what [typeOf] says a path is, 200 each time. */
    private suspend fun manager(typeOf: (String) -> String?): DownloadManager {
        root = tmp.newFolder()
        val vault = VaultManager(root, json)
        val settings = SettingsRepository(root, vault, json, scope)
        vault.create("pw-123456".toCharArray(), Kdf.newParams(memoryKiB = 1024, iterations = 1))
        withTimeout(5000) { settings.ready.first { it } }
        store = VaultStore(root, vault, json, scope)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val type = typeOf(chain.request().url.encodedPath)?.toMediaType()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_2).code(200).message("")
                .body("<html>Log in to see this</html>".toResponseBody(type)).build()
        }.build()
        return DownloadManager({}, { error("no API needed") }, client, { false }, { _, _ -> false }, store, vault, settings, json, root, managerScope, timeoutRetryPauseMs = 0)
    }

    private suspend fun DownloadManager.settled() =
        withTimeout(30_000) { tasks.first { list -> list.isNotEmpty() && list.none { it.active } }.single() }

    @Test
    fun `a page served in place of the file fails the download and is not saved`() = runBlocking {
        for (type in listOf("text/html; charset=utf-8", "TEXT/HTML", "application/xhtml+xml")) {
            val downloads = manager { type }
            downloads.enqueue(listOf(post), source)

            val task = downloads.settled()

            assertEquals(type, DownloadStatus.FAILED, task.status)
            assertEquals(type, Problem.Code.BAD_RESPONSE, task.problem?.code)
            assertTrue(type, store.items.value.isEmpty())
            assertTrue(type, File(root, "media").listFiles().isNullOrEmpty())
        }
    }

    @Test
    fun `a page served in place of the preview leaves none`() = runBlocking {
        val downloads = manager { path -> if (path == "/p1.jpg") "text/html" else "image/jpeg" }
        downloads.enqueue(listOf(post), source)

        val task = downloads.settled()

        assertEquals(DownloadStatus.DONE, task.status)
        assertFalse(withTimeout(5000) { store.items.first { it.isNotEmpty() } }.single().hasThumbnail)
        assertNull(downloads.previews.bytes(task.previewId, post.previewUrl, source))
    }

    @Test
    fun `a file whose host does not say what it is, or says something vague, is saved`() = runBlocking {
        for (type in listOf(null, "application/octet-stream")) {
            val downloads = manager { type }
            downloads.enqueue(listOf(post), source)
            assertEquals("$type", DownloadStatus.DONE, downloads.settled().status)
        }
    }
}
