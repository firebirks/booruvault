package io.github.firebirks.booruvault.net

import io.github.firebirks.booruvault.util.HasProblem
import io.github.firebirks.booruvault.util.Problem
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException

/**
 * [url] as typed, with https in front when no scheme was, and the scheme in lower case. A
 * scheme typed twice, as a paste over the field's own https:// gives, is taken once.
 */
internal fun withScheme(url: String): String {
    val trimmed = url.trim().replace(Regex("^(https?://)+(?=https?://)", RegexOption.IGNORE_CASE), "")
    if (trimmed.isEmpty()) return trimmed
    if (!trimmed.contains("://")) return "https://$trimmed"
    val scheme = trimmed.substringBefore("://")
    return scheme.lowercase() + trimmed.substring(scheme.length)
}

/**
 * Whether [address], as [withScheme] gives it, is a plain http one that is not an onion's. The app
 * opens none, and says why where one is typed: nothing that passes is encrypted, a login or a key
 * included. The network security config has the system refuse such a connection too, wherever its
 * address comes from, a redirect or a site's own link to a file among them.
 */
internal fun isPlainHttp(address: String): Boolean = address.startsWith("http://") && !isOnionHttp(address)

/**
 * Whether [address] is the http address of an onion site. Those the app opens: only Tor reaches
 * one, and encrypts what passes up to the site itself.
 */
internal fun isOnionHttp(address: String): Boolean = address.toHttpUrlOrNull()?.let { !it.isHttps && isOnion(it.host) } == true

/** A plain http address kept from a version that took it, which no browser of the app opens. */
class PlainHttpException : IOException("plain http"), HasProblem {
    override val problem = Problem(Problem.Code.PLAIN_HTTP)
}
