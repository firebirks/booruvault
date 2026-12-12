package io.github.firebirks.booruvault.net

import io.github.firebirks.booruvault.vault.VaultManager
import io.github.firebirks.booruvault.vault.crypto.Kdf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The vault swapping its keys while it stays open takes nothing from the session's cookies. */
class CookieKeySwapTest {
    init {
        check(TestPublicSuffixes.installed)
    }

    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val board = "https://safebooru.donmai.us/posts.json".toHttpUrl()

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun aKeySwapKeepsTheSessionsCookies() = runBlocking {
        val root = tmp.newFolder()
        val vault = VaultManager(root, json)
        vault.create("test password".toCharArray(), Kdf.newParams(memoryKiB = 1024, iterations = 1))
        val jar = SecureCookieJar(root, vault, json, scope)
        val visit = Cookie.parse(board, "visit=1; Path=/")!!
        // The jar reads the vault on a thread of its own once it is open; until then it keeps nothing.
        withTimeout(5_000) {
            while (jar.cookiesFor(Route.DIRECT, board).none { it.name == "visit" }) {
                jar.saveFromResponse(Route.DIRECT, board, listOf(visit))
                delay(20)
            }
        }

        // A password change swaps the keys of the open vault, as the upgrade and its end do.
        assertTrue(vault.changePassword("test password".toCharArray(), "another password".toCharArray()))
        delay(1_000)

        assertTrue("a cookie of the session, never written, is still there", jar.cookiesFor(Route.DIRECT, board).any { it.name == "visit" })
    }
}
