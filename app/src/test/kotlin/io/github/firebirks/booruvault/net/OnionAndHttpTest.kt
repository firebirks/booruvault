package io.github.firebirks.booruvault.net

import io.github.firebirks.booruvault.util.Problem
import io.github.firebirks.booruvault.util.toProblem
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.UnknownServiceException

/**
 * With Tor off an onion address leads nowhere, and the network's resolver must not be asked for
 * one: it would learn which hidden service the phone was after. And no address but an onion's is
 * opened over plain http, nor is a cookie ever sent over it.
 */
class OnionAndHttpTest {
    init {
        check(TestPublicSuffixes.installed)
    }

    private fun refusal(enabled: Boolean, host: String): Exception {
        try {
            TorAwareDns { enabled }.lookup(host)
        } catch (e: Exception) {
            return e
        }
        fail("$host was looked up")
        error("unreachable")
    }

    @Test
    fun `an onion name is never looked up, Tor on or off`() {
        val off = refusal(enabled = false, "duckduckgogg42xjoc72x3sjasowoarfbgcmvfimaftt6twagswzczad.onion")
        assertTrue(off is OnionWithoutTorException)
        assertEquals(Problem.Code.ONION_NEEDS_TOR, off.toProblem().code)
        assertTrue(refusal(enabled = false, "Example.ONION.") is OnionWithoutTorException)
        assertTrue(refusal(enabled = true, "example.onion") is TorDnsBlockedException)
    }

    @Test
    fun `only names that end in onion are onion addresses`() {
        assertTrue(isOnion("abc.onion"))
        assertTrue(isOnion("ABC.Onion."))
        assertFalse(isOnion("onion.example.com"))
        assertFalse(isOnion("example.onionsite"))
        // An address needs no lookup at all.
        assertEquals("127.0.0.1", TorAwareDns { false }.lookup("127.0.0.1").single().hostAddress)
    }

    @Test
    fun `an address typed without encryption is told from one with it, however it is typed`() {
        for (typed in listOf("http://booru.example.org", " HTTP://booru.example.org/", "https://http://booru.example.org", "http://127.0.0.1:8080", "http://")) {
            assertTrue(typed, isPlainHttp(withScheme(typed)))
        }
        for (typed in listOf("https://booru.example.org", "booru.example.org", "HTTPS://http.example.org", "http", "")) {
            assertFalse(typed, isPlainHttp(withScheme(typed)))
        }
        assertEquals("https://booru.example.org", withScheme("https://HTTPS://booru.example.org"))
    }

    @Test
    fun `an onion alone may be plain http`() {
        for (typed in listOf("http://abc.onion", " HTTP://www.ABC.Onion./", "http://abc.onion:8080/index.php?tags={tags}&pid={page}", "http://abc.onion/{tags}")) {
            assertFalse(typed, isPlainHttp(withScheme(typed)))
            assertTrue(typed, isOnionHttp(withScheme(typed)))
        }
        // The onion is in the address, but not where the connection goes.
        for (typed in listOf("http://abc.onion.example.org", "http://abc.onion@example.org", "http://example.org/abc.onion", "http://example.org#.onion", "http://example.onionsite")) {
            assertTrue(typed, isPlainHttp(withScheme(typed)))
        }
        assertFalse(isOnionHttp("https://abc.onion"))
    }

    @Test
    fun `a browser opened on an http onion stays on it, and goes nowhere else unencrypted`() {
        assertTrue(Challenge.allowedNavigation("abc.onion", "http", "http", "www.abc.onion"))
        assertTrue(Challenge.allowedNavigation("abc.onion", "http", "https", "abc.onion"))
        assertTrue(Challenge.allowedNavigation("abc.onion", "http", "https", Challenge.CHALLENGE_HOST))
        assertFalse(Challenge.allowedNavigation("abc.onion", "http", "http", Challenge.CHALLENGE_HOST))
        assertFalse(Challenge.allowedNavigation("abc.onion", "http", "http", "other.onion"))
        assertFalse("not down from https", Challenge.allowedNavigation("abc.onion", "https", "http", "abc.onion"))
        assertFalse(Challenge.allowedNavigation("example.org", "http", "http", "booru.example.org"))
        assertTrue(Challenge.allowedNavigation("example.org", "https", "https", "booru.example.org"))
    }

    @Test
    fun `a cookie from an onion served over http goes back to it, and to no other host`() {
        val url = "http://abc.onion/index.php".toHttpUrl()
        val cookie = Challenge.browserCookie("session", "login", url, "abc.onion", System.currentTimeMillis() + 60_000, httpOnly = true)!!
        assertTrue(cookie.matches(url))
        assertFalse(cookie.matches("http://other.onion/index.php".toHttpUrl()))
    }

    @Test
    fun `a connection the system refuses for want of encryption says so`() {
        // As the client puts it, from a source kept from before, a redirect or a file's address.
        val refused = UnknownServiceException("CLEARTEXT communication to booru.example.org not permitted by network security policy")
        assertEquals(Problem.Code.PLAIN_HTTP, refused.toProblem().code)
        assertEquals(Problem.Code.PLAIN_HTTP, IOException("the request failed", refused).toProblem().code)
        assertEquals(Problem.Code.NETWORK, UnknownServiceException("Unable to find acceptable protocols").toProblem().code)
        assertEquals(Problem.Code.PLAIN_HTTP, PlainHttpException().toProblem().code)
    }

    @Test
    fun `a cookie from a page served over https stays on https`() {
        val url = "https://booru.example.org/index.php".toHttpUrl()
        val cookie = Challenge.browserCookie("session", "login", url, "example.org", System.currentTimeMillis() + 60_000, httpOnly = false)!!
        assertTrue(cookie.secure)
        assertFalse(cookie.matches("http://booru.example.org/index.php".toHttpUrl()))
        val clearance = Challenge.browserCookie(Challenge.CLEARANCE_COOKIE, "pass", url, "example.org", System.currentTimeMillis() + 60_000, httpOnly = true)!!
        assertTrue("the clearance is the whole site's", clearance.matches("https://img.example.org/a.jpg".toHttpUrl()))
    }
}
