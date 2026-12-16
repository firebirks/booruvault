package io.github.firebirks.booruvault.net

import okhttp3.Call
import okhttp3.Callback
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A route switch has to end what is being read along the old route, a video playing for one. The
 * dispatcher no longer knows such a call: its answer began, and the rest is between the reader
 * and the socket.
 */
class LiveCallsTest {
    private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val open = CopyOnWriteArrayList<Socket>()
    private val live = LiveCalls()

    // Longer than the test waits: a read that only timed out would show.
    private val client = OkHttpClient.Builder()
        .readTimeout(60, TimeUnit.SECONDS)
        .eventListener(object : EventListener() {} + live)
        .build()

    init {
        // "/whole" is answered whole, anything else with the start of a long body and then silence.
        // Each connection answers once, and says so, or the client would ask on it again.
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                open += socket
                thread(isDaemon = true) {
                    runCatching {
                        val reader = socket.getInputStream().bufferedReader()
                        val whole = reader.readLine().contains("/whole")
                        while (reader.readLine()?.isNotEmpty() == true) Unit
                        val output = socket.getOutputStream()
                        output.write("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: ${if (whole) 4 else 10_000_000}\r\n\r\nbody".toByteArray())
                        output.flush()
                    }
                }
            }
        }
    }

    @After
    fun tearDown() {
        server.close()
        open.forEach { runCatching { it.close() } }
        client.dispatcher.executorService.shutdown()
    }

    private fun start(path: String): Response {
        val answered = CompletableFuture<Response>()
        client.newCall(Request.Builder().url("http://127.0.0.1:${server.localPort}/$path").build()).enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                answered.complete(response)
            }

            override fun onFailure(call: Call, e: IOException) {
                answered.completeExceptionally(e)
            }
        })
        return answered.get(10, TimeUnit.SECONDS)
    }

    private fun awaitIdleDispatcher() {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (client.dispatcher.runningCallsCount() > 0 && System.nanoTime() < until) Thread.sleep(5)
        assertEquals(0, client.dispatcher.runningCallsCount())
    }

    @Test
    fun `a call whose answer is still being read is under way though the dispatcher has let it go`() {
        start("stalled").use { response ->
            val source = response.body.source()
            source.require(4)
            awaitIdleDispatcher()
            // What a route switch did before: it reaches nothing here.
            client.dispatcher.cancelAll()
            assertEquals(1, live.now().size)

            val ended = CompletableFuture<Throwable?>()
            thread(isDaemon = true) { ended.complete(runCatching { source.readByteArray() }.exceptionOrNull()) }
            live.now().forEach { it.cancel() }
            val failure = ended.get(10, TimeUnit.SECONDS)
            assertTrue("was $failure", failure is IOException)
        }
        assertTrue(live.now().isEmpty())
    }

    @Test
    fun `a call read to the end, closed early or failed is no longer under way`() {
        assertEquals("body", start("whole").use { it.body.string() })
        assertTrue(live.now().isEmpty())

        start("stalled").close()
        assertTrue(live.now().isEmpty())

        val nobody = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        try {
            client.newCall(Request.Builder().url("http://127.0.0.1:$nobody/").build()).execute().close()
            fail("nobody listens there")
        } catch (_: IOException) {
            assertTrue(live.now().isEmpty())
        }
    }
}
