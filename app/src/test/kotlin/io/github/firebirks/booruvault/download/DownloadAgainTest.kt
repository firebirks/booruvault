package io.github.firebirks.booruvault.download

import io.github.firebirks.booruvault.booru.BooruApi
import io.github.firebirks.booruvault.booru.BooruEngine
import io.github.firebirks.booruvault.booru.BooruSource
import io.github.firebirks.booruvault.booru.Post
import io.github.firebirks.booruvault.booru.Rating
import io.github.firebirks.booruvault.booru.TagSuggestion
import io.github.firebirks.booruvault.settings.SettingsRepository
import io.github.firebirks.booruvault.ui.browse.SaveState
import io.github.firebirks.booruvault.ui.browse.saveStatesOf
import io.github.firebirks.booruvault.util.Problem
import io.github.firebirks.booruvault.vault.VaultItem
import io.github.firebirks.booruvault.vault.VaultManager
import io.github.firebirks.booruvault.vault.VaultStore
import io.github.firebirks.booruvault.vault.crypto.Kdf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Whether a post can be downloaded is the vault's to say, not a row left in the list by an earlier download. */
class DownloadAgainTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val source = BooruSource("board", "Board", BooruEngine.GELBOORU_HTML, "https://board.example")
    private val asked = CopyOnWriteArrayList<String>()
    private val status = AtomicInteger(200)
    private val gate = CountDownLatch(1)
    private lateinit var root: File
    private lateinit var vault: VaultManager
    private lateinit var settings: SettingsRepository
    private lateinit var store: VaultStore

    @After
    fun tearDown() {
        gate.countDown()
        managerScope.cancel()
        scope.cancel()
    }

    /** Reads every post's page as an explicit one. */
    private val api = object : BooruApi {
        override suspend fun posts(tags: String, page: Int, limit: Int) = emptyList<Post>()
        override suspend fun autocomplete(query: String) = emptyList<TagSuggestion>()
        override suspend fun resolve(post: Post) = post.copy(needsResolve = false, rating = Rating.EXPLICIT, fileUrl = "https://board.example/${post.id}.jpg")
    }

    private suspend fun manager(): DownloadManager {
        root = tmp.newFolder()
        vault = VaultManager(root, json)
        settings = SettingsRepository(root, vault, json, scope)
        vault.create("pw-123456".toCharArray(), Kdf.newParams(memoryKiB = 1024, iterations = 1))
        withTimeout(5000) { settings.ready.first { it } }
        store = VaultStore(root, vault, json, scope)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            asked += chain.request().url.encodedPath
            if (chain.request().url.encodedPath == "/$GATED.jpg") gate.await(20, TimeUnit.SECONDS)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_2).code(status.get()).message("")
                .body(chain.request().url.encodedPath.toResponseBody("image/jpeg".toMediaType())).build()
        }.build()
        return DownloadManager({}, { api }, client, { false }, { _, _ -> false }, store, vault, settings, json, root, managerScope, timeoutRetryPauseMs = 0)
    }

    private fun post(id: Long, md5: String? = null) = Post(
        source.id, id, "https://board.example/p$id.jpg", null, "https://board.example/$id.jpg", 1, 1, "jpg",
        rating = Rating.GENERAL, md5 = md5, postUrl = "https://board.example/post/$id",
    )

    private suspend fun DownloadManager.settled() =
        withTimeout(30_000) { tasks.first { list -> list.isNotEmpty() && list.none { it.active } } }

    private suspend fun DownloadManager.shown(post: Post) =
        saveStatesOf(store.held.first(), tasks.value)["${source.id}/${post.id}"] ?: SaveState.NONE

    @Test
    fun `a post deleted from the vault is downloaded again, in place of its old row`() = runBlocking {
        val downloads = manager()
        downloads.enqueue(listOf(post(1)), source)
        val first = downloads.settled().single()
        assertEquals(DownloadStatus.DONE, first.status)
        // Saved from the moment it is done, though the list follows a little later.
        assertEquals(SaveState.SAVED, downloads.shown(post(1)))
        assertEquals("already there", 0, downloads.enqueue(listOf(post(1)), source))
        val item = withTimeout(5000) { store.items.first { it.isNotEmpty() } }.single()

        store.delete(setOf(item.id))
        assertEquals(SaveState.NONE, downloads.shown(post(1)))
        assertEquals(1, downloads.enqueue(listOf(post(1)), source))

        val again = downloads.settled().single()
        assertEquals(DownloadStatus.DONE, again.status)
        assertTrue(again.key != first.key)
        assertEquals(1L, withTimeout(5000) { store.items.first { it.isNotEmpty() } }.single().postId)
        // The old row's preview is the new one's: the site is not asked for it twice.
        assertEquals(listOf("/1.jpg", "/p1.jpg", "/1.jpg"), asked.toList())
        assertTrue(File(File(root, QueuePreviews.DIR), again.previewId).isFile)
    }

    @Test
    fun `a post a filter turned away is downloaded once the filter is lifted`() = runBlocking {
        val downloads = manager()
        val listed = post(2).copy(needsResolve = true)
        downloads.enqueue(listOf(listed), source)
        val skipped = downloads.settled().single()
        assertEquals(Problem.Code.FILTERED, skipped.problem?.code)
        assertEquals(SaveState.NONE, downloads.shown(listed))

        settings.setRatings(setOf(Rating.GENERAL, Rating.EXPLICIT))
        // The filters reach the downloads a moment after they are set.
        withTimeout(10_000) {
            while (downloads.settled().single().status != DownloadStatus.DONE) {
                downloads.enqueue(listOf(listed), source)
                delay(20)
            }
        }
        assertEquals(2L, withTimeout(5000) { store.items.first { it.isNotEmpty() } }.single().postId)
    }

    @Test
    fun `a new download takes the place of one that failed`() = runBlocking {
        val downloads = manager()
        status.set(404)
        downloads.enqueue(listOf(post(3), post(4)), source)
        assertTrue(downloads.settled().all { it.status == DownloadStatus.FAILED })
        status.set(200)

        assertEquals(1, downloads.enqueue(listOf(post(3)), source))

        assertEquals(mapOf(4L to DownloadStatus.FAILED, 3L to DownloadStatus.DONE), downloads.settled().associate { it.post.id to it.status })
    }

    @Test
    fun `behind a lock a row that is done still says the post is there`() = runBlocking {
        val downloads = manager()
        settings.setDownloadWhileLocked(true)
        withTimeout(5_000) { while (!downloads.goesOnLocked()) delay(20) }
        withTimeout(5_000) { downloads.tasks.first { list -> list.any { it.post.id == 5L && it.status == DownloadStatus.DONE } } }
        withTimeout(5_000) { store.items.first { it.isNotEmpty() } }

        vault.lock()
        delay(300)

        assertFalse(store.unlocked)
        assertEquals("the queue is still there", 2, downloads.tasks.value.size)
        assertEquals("the vault cannot be asked", 0, downloads.enqueue(listOf(post(5)), source))
        assertEquals("one never queued still can be", 1, downloads.enqueue(listOf(post(7)), source))
        gate.countDown()
    }

    /** Queues one download that ends and one that waits at [gate], and says whether a lock would leave them going. */
    private fun DownloadManager.goesOnLocked(): Boolean {
        if (tasks.value.isEmpty()) enqueue(listOf(post(5), post(GATED)), source)
        return workingWhileLocked
    }

    @Test
    fun `a post skipped for a copy saved from another site shows as saved while that copy is there`() {
        val item = VaultItem("x", 0, "a.jpg", "image/jpeg", 1, sourceId = "other", postId = 9, md5 = "ABCD")
        val row = DownloadTask(1, post(6, md5 = "abcd"), source, DownloadStatus.SKIPPED, problem = Problem(Problem.Code.ALREADY_IN_VAULT))
        assertEquals(SaveState.SAVED, saveStatesOf(listOf(item), listOf(row))["board/6"])
        assertEquals(null, saveStatesOf(emptyList(), listOf(row))["board/6"])
        assertEquals(SaveState.QUEUED, saveStatesOf(emptyList(), listOf(row.copy(status = DownloadStatus.RUNNING)))["board/6"])
    }

    private companion object {
        const val GATED = 6L
    }
}
