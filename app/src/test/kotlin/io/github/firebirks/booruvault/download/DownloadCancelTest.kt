package io.github.firebirks.booruvault.download

import io.github.firebirks.booruvault.booru.BooruEngine
import io.github.firebirks.booruvault.booru.BooruSource
import io.github.firebirks.booruvault.booru.Post
import io.github.firebirks.booruvault.booru.Rating
import io.github.firebirks.booruvault.settings.SettingsRepository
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
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Cancelling a download must end it at once, even when the server has gone quiet: a read blocked
 * on an idle socket would otherwise keep its place among the three parallel transfers until the
 * read timeout, and then report a failure over the cancellation.
 */
class DownloadCancelTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val fastKdf get() = Kdf.newParams(memoryKiB = 1024, iterations = 1)
    private val source = BooruSource("safebooru-donmai", "Safebooru", BooruEngine.DANBOORU, "https://safebooru.donmai.us")

    /** Shorter than the test's own waits: a cancellation that only waited for it would show. */
    // Long enough that no stalled transfer times out within the test: the server cuts them instead.
    private val readTimeoutMs = 30_000L

    @After
    fun tearDown() {
        managerScope.cancel()
        scope.cancel()
    }

    /** Answers every request with the headers and the start of a long body, then says nothing more. */
    private class StallingServer : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val open = CopyOnWriteArrayList<Socket>()
        val port: Int get() = server.localPort

        /** How many connections were ever made to it. */
        val accepted = AtomicInteger()

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    open += socket
                    accepted.incrementAndGet()
                    thread(isDaemon = true) {
                        runCatching {
                            val reader = socket.getInputStream().bufferedReader()
                            while (reader.readLine()?.isNotEmpty() == true) Unit
                            val output = socket.getOutputStream()
                            output.write("HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: 10000000\r\n\r\n".toByteArray())
                            output.write(ByteArray(300 * 1024))
                            output.flush()
                            // The socket stays open and silent from here on.
                        }
                    }
                }
            }
        }

        /** Cuts every connection accepted so far; the transfers on them fail, as a read cut short does. */
        fun dropConnections() {
            open.forEach { runCatching { it.close() } }
            open.clear()
        }

        override fun close() {
            dropConnections()
            server.close()
        }
    }

    private fun post(id: Long, port: Int) = Post(
        source.id, id, null, null, "http://127.0.0.1:$port/$id.jpg", 1, 1, "jpg",
        rating = Rating.GENERAL, postUrl = "https://safebooru.donmai.us/posts/$id",
    )

    private suspend fun manager(): DownloadManager {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        val settings = SettingsRepository(root, vault, json, scope)
        vault.create("pw-123456".toCharArray(), fastKdf)
        withTimeout(5000) { settings.ready.first { it } }
        val store = VaultStore(root, vault, json, scope)
        val client = OkHttpClient.Builder().readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS).build()
        return DownloadManager({}, { error("no API needed") }, client, { false }, { _, _ -> false }, store, vault, settings, json, root, managerScope)
    }

    private fun DownloadManager.status(id: Long) = tasks.value.single { it.post.id == id }.status

    @Test
    fun `a retry made while the cancelled job unwinds keeps its own status and can be cancelled again`() = runBlocking {
        StallingServer().use { server ->
            val downloads = manager()
            downloads.enqueue(listOf(post(1, server.port)), source)
            withTimeout(10_000) { downloads.tasks.first { list -> list.single().bytes > 0 } }
            val key = downloads.tasks.value.single().key

            downloads.cancel(key)
            downloads.retry(key)
            // The old job is still unwinding, or has just finished: once it is done for sure, the
            // retry must not read as cancelled, and must still be the job the key names.
            delay(1500)
            val status = downloads.status(1)
            assertTrue("was $status", status == DownloadStatus.RUNNING || status == DownloadStatus.QUEUED)
            downloads.cancel(key)
            withTimeout(5000) { downloads.tasks.first { list -> list.single().status == DownloadStatus.CANCELLED } }
        }
        Unit
    }

    @Test
    fun `cancelling a download the server went quiet on ends it at once and frees its place`() = runBlocking {
        StallingServer().use { server ->
            val downloads = manager()
            // Three transfers under way, each stalled after its first bytes, and a fourth waiting for a place.
            downloads.enqueue((1L..4L).map { post(it, server.port) }, source)
            withTimeout(10_000) { downloads.tasks.first { list -> list.count { it.bytes > 0 } == 3 } }
            assertEquals(DownloadStatus.QUEUED, downloads.status(4))

            val cancelled = downloads.tasks.value.first { it.bytes > 0 }
            downloads.cancel(cancelled.key)

            // The place is free well before the read timeout could have freed it: the fourth is
            // under way, its first bytes in, so its connection is one the server holds too.
            withTimeout(10_000) { downloads.tasks.first { list -> list.single { it.post.id == 4L }.bytes > 0 } }
            // The transfers left stalled are cut by the server and fail, as a read cut short does;
            // the one the user cancelled, whose read was cut the same way, is not taken for a failure.
            server.dropConnections()
            withTimeout(10_000) {
                downloads.tasks.first { list -> list.filter { it.post.id != cancelled.post.id }.all { it.status == DownloadStatus.FAILED } }
            }
            assertEquals(DownloadStatus.CANCELLED, downloads.status(cancelled.post.id))
        }
    }

    @Test
    fun `one download that was stopped can be removed on its own, and one under way cannot`() = runBlocking {
        StallingServer().use { server ->
            val downloads = manager()
            downloads.enqueue(listOf(post(1, server.port), post(2, server.port)), source)
            withTimeout(10_000) { downloads.tasks.first { list -> list.all { it.bytes > 0 } } }
            val first = downloads.tasks.value.single { it.post.id == 1L }.key
            val second = downloads.tasks.value.single { it.post.id == 2L }.key
            downloads.cancel(first)
            withTimeout(5000) { downloads.tasks.first { list -> list.single { it.key == first }.status == DownloadStatus.CANCELLED } }

            downloads.remove(second)
            downloads.remove(first)
            assertEquals(listOf(2L), downloads.tasks.value.map { it.post.id })
            assertEquals(DownloadStatus.RUNNING, downloads.status(2))
        }
        Unit
    }

    @Test
    fun `removing what is finished keeps what was cancelled, which can be retried, and removing what failed takes it`() = runBlocking {
        StallingServer().use { server ->
            val downloads = manager()
            downloads.enqueue(listOf(post(1, server.port)), source)
            withTimeout(10_000) { downloads.tasks.first { list -> list.single().bytes > 0 } }
            downloads.cancel(downloads.tasks.value.single().key)
            withTimeout(5000) { downloads.tasks.first { list -> list.single().status == DownloadStatus.CANCELLED } }

            downloads.clearFinished()
            assertEquals(DownloadStatus.CANCELLED, downloads.status(1))
            downloads.clearFailed()
            assertTrue(downloads.tasks.value.isEmpty())
        }
        Unit
    }

    @Test
    fun `a route switch stops what is under way and what waits, and nothing goes on by itself`() = runBlocking {
        StallingServer().use { server ->
            val downloads = manager()
            downloads.enqueue((1L..5L).map { post(it, server.port) }, source)
            withTimeout(10_000) { downloads.tasks.first { list -> list.count { it.bytes > 0 } == 3 } }

            downloads.routeSwitched()
            withTimeout(5000) { downloads.tasks.first { list -> list.all { it.status == DownloadStatus.CANCELLED } } }
            // The places are free now: what waited for one must not take it along the new route,
            // and what was cut must not ask for its rest there.
            delay(1000)
            assertEquals(3, server.accepted.get())
            assertTrue(downloads.tasks.value.all { it.status == DownloadStatus.CANCELLED })

            // They stay listed, and go out again when the user says so.
            downloads.retryFailed()
            withTimeout(10_000) { downloads.tasks.first { list -> list.count { it.bytes > 0 } == 3 } }
            downloads.cancelAll()
        }
        Unit
    }

    @Test
    fun `downloads take their places in the order they were queued`() = runBlocking {
        // Many times over: left to chance, the order comes out right most of the time.
        repeat(25) {
            StallingServer().use { server ->
                val downloads = manager()
                downloads.enqueue((1L..6L).map { post(it, server.port) }, source)
                withTimeout(10_000) { downloads.tasks.first { list -> list.count { it.bytes > 0 } == 3 } }
                assertEquals(listOf(1L, 2L, 3L), downloads.tasks.value.filter { it.bytes > 0 }.map { it.post.id })
                assertTrue(downloads.tasks.value.filter { it.post.id > 3 }.all { it.status == DownloadStatus.QUEUED })

                // The place one of them gives up goes to the first still waiting, not to any of them.
                downloads.cancel(downloads.tasks.value.single { it.post.id == 2L }.key)
                withTimeout(10_000) { downloads.tasks.first { list -> list.any { it.post.id > 3 && it.bytes > 0 } } }
                assertEquals(listOf(4L), downloads.tasks.value.filter { it.post.id > 3 && it.status != DownloadStatus.QUEUED }.map { it.post.id })
                downloads.cancelAll()
            }
        }
    }
}
