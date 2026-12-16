package io.github.firebirks.booruvault.booru

import io.github.firebirks.booruvault.util.Problem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import org.jsoup.parser.StreamParser

// MAX_TEXT_BODY bounds what a site may send, not what it becomes once parsed. Measured with the
// libraries the app ships: 8 MiB of `[1,1,1,...]` parses to over 300 MB of JSON values, and 8 MiB
// of `<b>x<b>x...` to over 400 MB of HTML elements; jsoup's reconstruction of formatting elements
// can make 13 elements of a single tag. A phone's heap is often 256 MB, and the error is not an
// Exception. So the values, tags, elements and attributes are counted, and an answer past these
// limits is refused as a bad one. Real answers stay far below them: a list page of 100 posts holds
// some tens of thousands of JSON values, a booru's page some thousands of elements.

/** The most values a JSON answer may hold. Parsed, a value takes up to about 110 bytes. */
const val MAX_JSON_VALUES = 200_000

/** The most tags, end tags and comments a page may hold: each may make one text node besides. */
const val MAX_PAGE_TAGS = 200_000

/** The most elements a page may make. One takes up to about 160 bytes, more with its text. */
const val MAX_PAGE_ELEMENTS = 100_000

/** The most attributes a page's elements may hold in all, copies made by the parser included. */
const val MAX_PAGE_ATTRIBUTES = 400_000

/**
 * At most how many values [text] holds as JSON: every value but the first comes after a comma, a
 * colon or an opening bracket. The same marks inside strings count too, which only errs high.
 */
internal fun jsonValueCount(text: String): Int = text.count { it == ',' || it == ':' || it == '[' || it == '{' }

/** [text] as JSON, refused as a bad answer if it is not JSON or would take too much memory. */
internal fun Json.parseAnswer(text: String): JsonElement {
    if (jsonValueCount(text) > MAX_JSON_VALUES) throw BooruFormatException(Problem.Code.BAD_RESPONSE)
    return try {
        parseToJsonElement(text)
    } catch (e: Exception) {
        throw BooruFormatException(Problem.Code.BAD_RESPONSE, e)
    } catch (e: OutOfMemoryError) {
        throw BooruFormatException(Problem.Code.BAD_RESPONSE, e)
    }
}

/**
 * At most how many nodes other than elements [html] makes: text and comments come one after each
 * tag, end tag or comment at most. Script text that looks like tags counts too, which errs high.
 */
internal fun pageTagCount(html: String): Int {
    var count = 0
    for (i in 0 until html.length - 1) {
        if (html[i] != '<') continue
        val next = html[i + 1]
        if (next.isLetter() || next == '/' || next == '!' || next == '?') count++
    }
    return count
}

/**
 * Parses a site's page, refused as a bad answer once it makes more than the limits above allow.
 * The elements are counted as the parser closes them, so a page is given up before it fills the
 * memory, whatever the parser makes of it.
 */
internal fun parsePage(html: String, pageUrl: String): Document {
    if (pageTagCount(html) > MAX_PAGE_TAGS) throw BooruFormatException(Problem.Code.BAD_RESPONSE)
    StreamParser(Parser.htmlParser()).use { parser ->
        parser.parse(html, pageUrl)
        var elements = 0
        var attributes = 0L
        val closed = parser.iterator()
        while (closed.hasNext()) {
            val element = closed.next()
            elements++
            attributes += element.attributesSize()
            if (elements > MAX_PAGE_ELEMENTS || attributes > MAX_PAGE_ATTRIBUTES) {
                throw BooruFormatException(Problem.Code.BAD_RESPONSE)
            }
        }
        return parser.document()
    }
}

private val pageLock = Any()

/**
 * Runs [read], which parses a page and takes what the app needs from it, one page at a time: the
 * viewer looks up a post and both its neighbours at once, and a download may look up another, so
 * their pages would otherwise sit in memory together. Should a page still exhaust the memory, the
 * error is turned into a bad answer, since what it filled is let go of here.
 */
internal fun <T> readPage(read: () -> T): T = synchronized(pageLock) {
    try {
        read()
    } catch (e: OutOfMemoryError) {
        throw BooruFormatException(Problem.Code.BAD_RESPONSE, e)
    }
}

/** The most tags kept of a post: real ones carry a few hundred at most. */
const val MAX_POST_TAGS = 1_000

/** The longest tag kept: the boorus themselves refuse names far shorter. */
const val MAX_TAG_LENGTH = 200

/** The longest address, or other text of a site's, kept of a post. */
const val MAX_POST_TEXT = 8_192

/**
 * [this] with no more of the site's text than a post needs. What is kept goes into the vault's
 * metadata when the post is saved, and into the info sheet and the filters before that: a site
 * could otherwise send a post with megabytes of tags, which every later screen would carry and no
 * backup holding it would restore. Tags too long are left out rather than cut, which would make
 * them other tags; addresses too long are left out too, and a cut one would lead nowhere.
 */
fun Post.bounded(): Post {
    val keptTags = if (tags.size <= MAX_POST_TAGS && tags.all { it.name.length <= MAX_TAG_LENGTH }) {
        tags
    } else {
        tags.asSequence().filter { it.name.length <= MAX_TAG_LENGTH }.take(MAX_POST_TAGS).toList()
    }
    val texts = listOf(previewUrl, sampleUrl, fileUrl, md5, source, postUrl, fileExt)
    if (keptTags === tags && texts.all { (it?.length ?: 0) <= MAX_POST_TEXT }) return this
    fun String?.kept() = this?.takeIf { it.length <= MAX_POST_TEXT }
    return copy(
        previewUrl = previewUrl.kept(),
        sampleUrl = sampleUrl.kept(),
        fileUrl = fileUrl.kept(),
        md5 = md5.kept(),
        source = source.kept(),
        postUrl = postUrl.kept().orEmpty(),
        fileExt = fileExt.kept() ?: "bin",
        tags = keptTags,
    )
}
