package com.piashcse.feature.cms

import com.piashcse.utils.validator.ValidationException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HtmlSanitizerTest {
    @Test
    fun `keeps basic allowlisted markup and escapes text`() {
        assertEquals(
            "<p>Hello <strong>world</strong></p>",
            HtmlSanitizer.sanitize("<p>Hello <strong>world</strong></p>"),
        )
        assertEquals(
            "<p>1 &lt; 2 &amp; 3</p>",
            HtmlSanitizer.sanitize("<p>1 < 2 &amp; 3</p>"),
        )
    }

    @Test
    fun `drops scripts styles iframes and their contents`() {
        val out =
            HtmlSanitizer.sanitize(
                "<p>safe</p><script>alert(1)</script><style>body{}</style><iframe src=x>fallback</iframe>",
            )
        assertEquals("<p>safe</p>", out)
    }

    @Test
    fun `unclosed raw text element drops the remainder`() {
        assertEquals(
            "<p>safe</p>",
            HtmlSanitizer.sanitize("<p>safe</p><script>alert(1)"),
        )
    }

    @Test
    fun `balances unclosed allowed tags`() {
        assertEquals(
            "<p><b>Hello</b></p>",
            HtmlSanitizer.sanitize("<p><b>Hello"),
        )
    }

    @Test
    fun `drops slash-separated event handlers`() {
        val out = HtmlSanitizer.sanitize("""<img/src="https://cdn.example/a.png"/onerror="alert(1)">""")
        assertTrue(out.startsWith("<img "))
        assertContains(out, "src=\"https://cdn.example/a.png\"")
        assertFalse(out.contains("onerror", ignoreCase = true))
        assertFalse(out.contains("alert", ignoreCase = true))
    }

    @Test
    fun `rejects named entity obfuscated javascript urls`() {
        assertFailsWith<ValidationException> {
            HtmlSanitizer.sanitize("""<a href="java&Tab;script:alert(1)">x</a>""")
        }
        assertFailsWith<ValidationException> {
            HtmlSanitizer.sanitize("""<a href="javascript&colon;alert(1)">x</a>""")
        }
    }

    @Test
    fun `rejects numeric entity obfuscated javascript urls including missing semicolons`() {
        assertFailsWith<ValidationException> {
            HtmlSanitizer.sanitize("""<a href="jav&#x61;script:alert(1)">x</a>""")
        }
        assertFailsWith<ValidationException> {
            HtmlSanitizer.sanitize("""<a href="&#106avascript:alert(1)">x</a>""")
        }
        assertFailsWith<ValidationException> {
            HtmlSanitizer.sanitize("""<a href="javascript&#58;alert(1)">x</a>""")
        }
    }

    @Test
    fun `rejects data image urls`() {
        assertFailsWith<ValidationException> {
            HtmlSanitizer.sanitize("""<img src="data:image/svg+xml;base64,PHN2Zz4=">""")
        }
    }

    @Test
    fun `hardens links and strips comments and doctypes`() {
        val out =
            HtmlSanitizer.sanitize(
                """<!doctype html><!-- comment --><a href="https://example.com" target="_blank" onclick="x()">site</a>""",
            )
        assertContains(out, """href="https://example.com"""")
        assertContains(out, """rel="noopener noreferrer"""")
        assertFalse(out.contains("onclick", ignoreCase = true))
        assertFalse(out.contains("comment"))
    }
}
