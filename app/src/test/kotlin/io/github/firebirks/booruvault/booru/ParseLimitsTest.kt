package io.github.firebirks.booruvault.booru

import io.github.firebirks.booruvault.util.Problem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Answers that would take far more memory parsed than they weigh are refused before they do. */
class ParseLimitsTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun refused(block: () -> Unit) {
        try {
            block()
            fail("expected the answer to be refused")
        } catch (e: BooruFormatException) {
            assertEquals(Problem.Code.BAD_RESPONSE, e.problem.code)
        }
    }

    @Test
    fun `JSON within the limit is read`() {
        val text = "[" + "1,".repeat(MAX_JSON_VALUES - 1) + "1]"
        assertEquals(MAX_JSON_VALUES, (json.parseAnswer(text) as JsonArray).size)
    }

    @Test
    fun `JSON with too many values is refused`() {
        refused { json.parseAnswer("[" + "1,".repeat(MAX_JSON_VALUES) + "1]") }
    }

    @Test
    fun `JSON that is not JSON is a bad answer`() {
        refused { json.parseAnswer("{\"a\":") }
    }

    @Test
    fun `a page with too many tags is refused`() {
        refused { parsePage("<b>x".repeat(MAX_PAGE_TAGS + 1), "https://example.org/") }
    }

    @Test
    fun `elements the parser makes of few tags are counted`() {
        // Each <p> after twelve open formatting elements makes the parser recreate all twelve:
        // 13 elements a tag, so the tags stay under their limit while the elements do not.
        val formatting = (0 until 12).joinToString("") { "<b id=$it>" }
        val tags = MAX_PAGE_ELEMENTS / 13 + 1000
        val html = "<p>$formatting" + "<p>x".repeat(tags)
        assertTrue(pageTagCount(html) < MAX_PAGE_TAGS)
        refused { parsePage(html, "https://example.org/") }
    }

    @Test
    fun `attributes are counted, copies included`() {
        val many = (0 until 40).joinToString(" ") { "a$it=$it" }
        val formatting = (0 until 12).joinToString("") { "<b id=$it $many>" }
        val html = "<p>$formatting" + "<p>x".repeat(1000)
        refused { parsePage(html, "https://example.org/") }
    }

    @Test
    fun `an ordinary page parses as it always did`() {
        val html = """
            <!DOCTYPE html><html><head><title>t</title><script>if (a<b && c>d) {}</script></head>
            <body><div class="thumbs"><a href="/p/1"><img src="/t/1.jpg" title="a b c"></a>
            <a href='/p/2'><img src=/t/2.jpg></a><!-- note --><table><td>cell</table></div></body></html>
        """.trimIndent()
        assertEquals(Jsoup.parse(html, "https://example.org/").outerHtml(), parsePage(html, "https://example.org/").outerHtml())
    }

    private fun post(tags: List<String>, url: String = "https://example.org/f.jpg") = Post(
        sourceId = "s", id = 1, previewUrl = url, sampleUrl = null, fileUrl = url, width = 1, height = 1, fileExt = "jpg",
        tags = tags.map { Tag(it) }, postUrl = "https://example.org/p/1",
    )

    @Test
    fun `an ordinary post is kept as it is`() {
        val ordinary = post(List(300) { "tag_$it" })
        assertSame(ordinary, ordinary.bounded())
    }

    @Test
    fun `a post's tags and addresses are bounded`() {
        val tooLong = "x".repeat(MAX_TAG_LENGTH + 1)
        val hostile = post(listOf(tooLong) + List(MAX_POST_TAGS + 5) { "tag_$it" }, url = "https://example.org/" + "a".repeat(MAX_POST_TEXT))
        val kept = hostile.bounded()
        assertEquals(MAX_POST_TAGS, kept.tags.size)
        assertEquals("tag_0", kept.tags.first().name)
        assertNull(kept.fileUrl)
        assertNull(kept.previewUrl)
        assertEquals(hostile.postUrl, kept.postUrl)
    }

    @Test
    fun `running out of memory over a page is a bad answer`() {
        refused { readPage { throw OutOfMemoryError("test") } }
    }
}
