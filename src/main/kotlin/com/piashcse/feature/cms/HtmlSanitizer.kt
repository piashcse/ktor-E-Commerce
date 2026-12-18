@file:Suppress("LoopWithTooManyJumpStatements", "CyclomaticComplexMethod", "ComplexCondition")

package com.piashcse.feature.cms

import com.piashcse.utils.validator.ValidationException
import java.util.ArrayDeque

/**
 * Allowlist HTML sanitizer for CMS page bodies.
 *
 * The sanitizer tokenizes input rather than running regex replacements over
 * arbitrary HTML: only known-safe tags/attributes are emitted, every text node
 * and attribute value is entity-decoded and re-escaped, raw-text elements are
 * dropped together with their contents, unclosed tags are balanced, and URL
 * attributes are rejected when their normalized scheme is not allowed.
 */
internal object HtmlSanitizer {
    private val allowedTags =
        setOf(
            "p",
            "br",
            "hr",
            "strong",
            "b",
            "em",
            "i",
            "u",
            "s",
            "blockquote",
            "ul",
            "ol",
            "li",
            "h1",
            "h2",
            "h3",
            "h4",
            "h5",
            "h6",
            "a",
            "img",
            "code",
            "pre",
            "span",
            "div",
            "table",
            "thead",
            "tbody",
            "tfoot",
            "tr",
            "th",
            "td",
            "figure",
            "figcaption",
            "small",
            "sub",
            "sup",
            "mark",
            "abbr",
            "dl",
            "dt",
            "dd",
        )

    private val voidTags = setOf("br", "hr", "img")

    /** Foreign/raw-text elements are dropped with everything until their closing tag. */
    private val rawDropTags =
        setOf(
            "script",
            "style",
            "iframe",
            "object",
            "embed",
            "template",
            "noscript",
            "svg",
            "math",
            "form",
            "textarea",
            "title",
            "xmp",
            "noembed",
            "noframes",
            "plaintext",
        )

    private val globalAttributes = setOf("title", "lang", "dir", "class")
    private val tagAttributes =
        mapOf(
            "a" to setOf("href", "target", "rel"),
            "img" to setOf("src", "alt", "width", "height", "loading"),
            "td" to setOf("colspan", "rowspan"),
            "th" to setOf("colspan", "rowspan", "scope"),
        )
    private val hrefSchemes = setOf("http", "https", "mailto", "tel")
    private val srcSchemes = setOf("http", "https")
    private val relTokens = setOf("noopener", "noreferrer", "nofollow", "noopener noreferrer", "external")
    private val relSeparator = Regex("\\s+")
    private val dimensionPattern = Regex("^\\d{1,4}$")
    private val spanPattern = Regex("^\\d{1,3}$")
    private val langPattern = Regex("^[A-Za-z0-9-]{1,35}$")
    private val classPattern = Regex("^[A-Za-z0-9 _-]{1,200}$")
    private val schemePattern = Regex("^([a-z][a-z0-9+.-]*):")
    private val scopeTokens = setOf("row", "col", "rowgroup", "colgroup")
    private val dirTokens = setOf("ltr", "rtl", "auto")
    private val legacyNamedEntities = setOf("amp", "lt", "gt", "quot", "nbsp", "colon", "tab", "newline")

    private val namedEntities =
        mapOf(
            "amp" to "&",
            "lt" to "<",
            "gt" to ">",
            "quot" to "\"",
            "apos" to "'",
            "nbsp" to "\u00A0",
            "colon" to ":",
            "tab" to "\t",
            "newline" to "\n",
            "sol" to "/",
            "bsol" to "\\",
            "semi" to ";",
            "lpar" to "(",
            "rpar" to ")",
            "num" to "#",
            "percnt" to "%",
            "period" to ".",
            "comma" to ",",
            "plus" to "+",
            "equals" to "=",
            "excl" to "!",
            "quest" to "?",
            "ast" to "*",
            "hyphen" to "-",
            "copy" to "\u00A9",
            "reg" to "\u00AE",
            "trade" to "\u2122",
            "mdash" to "\u2014",
            "ndash" to "\u2013",
            "hellip" to "\u2026",
            "laquo" to "\u00AB",
            "raquo" to "\u00BB",
            "euro" to "\u20AC",
            "pound" to "\u00A3",
            "yen" to "\u00A5",
            "cent" to "\u00A2",
            "middot" to "\u00B7",
            "bull" to "\u2022",
            "times" to "\u00D7",
            "divide" to "\u00F7",
            "deg" to "\u00B0",
            "plusmn" to "\u00B1",
        )

    fun sanitize(html: String): String {
        val out = StringBuilder(html.length)
        val stack = ArrayDeque<String>()
        var index = 0
        while (index < html.length) {
            val ch = html[index]
            if (ch != '<') {
                val next = html.indexOf('<', index).let { if (it == -1) html.length else it }
                out.append(escapeText(decodeEntities(html.substring(index, next))))
                index = next
                continue
            }

            when {
                html.startsWith("<!--", index) -> {
                    val end = html.indexOf("-->", index + 4)
                    index = if (end == -1) html.length else end + 3
                }
                html.startsWith("<![CDATA[", index, ignoreCase = true) -> {
                    val end = html.indexOf("]]>", index + 9)
                    index = if (end == -1) html.length else end + 3
                }
                html.startsWith("<!", index) || html.startsWith("<?", index) -> {
                    val end = html.indexOf('>', index + 2)
                    index = if (end == -1) html.length else end + 1
                }
                index + 1 < html.length && html[index + 1] == '/' -> {
                    val closing = parseClosingTag(html, index)
                    if (closing == null) {
                        out.append("&lt;")
                        index += 1
                    } else {
                        val name = closing.name
                        if (name in allowedTags && name !in voidTags && stack.contains(name)) {
                            while (stack.isNotEmpty() && stack.peekLast() != name) {
                                out.append("</${stack.removeLast()}>")
                            }
                            if (stack.isNotEmpty()) {
                                stack.removeLast()
                                out.append("</$name>")
                            }
                        }
                        index = closing.nextIndex
                    }
                }
                index + 1 < html.length && html[index + 1].isLetter() -> {
                    val parsed = parseOpeningTag(html, index)
                    if (parsed == null) {
                        out.append("&lt;")
                        index += 1
                    } else {
                        index = parsed.nextIndex
                        if (parsed.name in rawDropTags) {
                            index = skipElementContent(html, index, parsed.name)
                            continue
                        }
                        if (parsed.name !in allowedTags) continue
                        val tag = parsed.name
                        val attributes = sanitizeAttributes(tag, parsed.attributes)
                        if (tag == "a" && attributes["target"] == "_blank") {
                            val rel =
                                attributes["rel"]
                                    .orEmpty()
                                    .split(' ')
                                    .filter { it.isNotBlank() }
                                    .toMutableSet()
                            rel += "noopener"
                            rel += "noreferrer"
                            attributes["rel"] = rel.joinToString(" ")
                        }
                        out.append('<').append(tag)
                        attributes.forEach { (name, value) ->
                            out
                                .append(' ')
                                .append(name)
                                .append("=\"")
                                .append(escapeAttribute(value))
                                .append('"')
                        }
                        out.append('>')
                        if (tag !in voidTags) {
                            if (parsed.selfClosing) {
                                out.append("</$tag>")
                            } else {
                                stack.addLast(tag)
                            }
                        }
                    }
                }
                else -> {
                    out.append("&lt;")
                    index += 1
                }
            }
        }
        while (stack.isNotEmpty()) {
            out.append("</${stack.removeLast()}>")
        }
        return out.toString()
    }

    private data class ClosingTag(
        val name: String,
        val nextIndex: Int,
    )

    private data class OpeningTag(
        val name: String,
        val attributes: List<Pair<String, String?>>,
        val selfClosing: Boolean,
        val nextIndex: Int,
    )

    private fun parseClosingTag(
        html: String,
        start: Int,
    ): ClosingTag? {
        var i = start + 2
        while (i < html.length && html[i].isWhitespace()) i++
        val nameStart = i
        while (i < html.length && isTagNameChar(html[i])) i++
        if (i == nameStart) return null
        val name = html.substring(nameStart, i).lowercase()
        val end = html.indexOf('>', i)
        if (end == -1) return null
        return ClosingTag(name, end + 1)
    }

    private fun parseOpeningTag(
        html: String,
        start: Int,
    ): OpeningTag? {
        var i = start + 1
        val nameStart = i
        while (i < html.length && isTagNameChar(html[i])) i++
        if (i == nameStart) return null
        val name = html.substring(nameStart, i).lowercase()
        val attrs = mutableListOf<Pair<String, String?>>()
        var selfClosing = false
        while (i < html.length) {
            while (i < html.length && (html[i].isWhitespace() || html[i] == '/')) {
                if (html[i] == '/') selfClosing = true
                i++
            }
            if (i >= html.length) break
            if (html[i] == '>') {
                i++
                break
            }
            if (html[i] == '<') {
                // Broken tag: stop before nested tag; the next loop handles it as text/markup.
                break
            }
            val attrStart = i
            while (i < html.length &&
                !html[i].isWhitespace() &&
                html[i] != '=' &&
                html[i] != '>' &&
                html[i] != '/' &&
                html[i] != '<'
            ) {
                i++
            }
            if (i == attrStart) {
                i++
                continue
            }
            val attrName = html.substring(attrStart, i).lowercase()
            while (i < html.length && html[i].isWhitespace()) i++
            var value: String? = null
            if (i < html.length && html[i] == '=') {
                i++
                while (i < html.length && html[i].isWhitespace()) i++
                if (i < html.length && (html[i] == '"' || html[i] == '\'')) {
                    val quote = html[i]
                    i++
                    val valueStart = i
                    while (i < html.length && html[i] != quote) i++
                    value = html.substring(valueStart, i)
                    if (i < html.length) i++
                } else {
                    val valueStart = i
                    while (i < html.length && !html[i].isWhitespace() && html[i] != '>') i++
                    value = html.substring(valueStart, i)
                }
            }
            attrs += attrName to value
        }
        return OpeningTag(name, attrs, selfClosing, i)
    }

    private fun skipElementContent(
        html: String,
        from: Int,
        tag: String,
    ): Int {
        if (tag == "plaintext") return html.length
        val lowered = html.lowercase()
        var search = from
        while (search < lowered.length) {
            val closing = lowered.indexOf("</$tag", search)
            if (closing == -1) return html.length
            val afterName = closing + 2 + tag.length
            if (afterName >= lowered.length ||
                lowered[afterName].isWhitespace() ||
                lowered[afterName] == '>'
            ) {
                val end = lowered.indexOf('>', afterName)
                return if (end == -1) html.length else end + 1
            }
            search = closing + 2
        }
        return html.length
    }

    private fun sanitizeAttributes(
        tag: String,
        raw: List<Pair<String, String?>>,
    ): LinkedHashMap<String, String> {
        val allowedForTag = tagAttributes[tag].orEmpty()
        val result = linkedMapOf<String, String>()
        raw.forEach { (rawName, rawValue) ->
            val name = rawName.lowercase()
            if (name.startsWith("on")) return@forEach
            if (name in globalAttributes || name in allowedForTag) {
                val decoded = decodeEntities(rawValue.orEmpty())
                val cleaned =
                    when (name) {
                        "href" -> validateUrl(tag, name, decoded, hrefSchemes)
                        "src" -> validateUrl(tag, name, decoded, srcSchemes)
                        "target" -> decoded.trim().lowercase().takeIf { it == "_blank" || it == "_self" }
                        "rel" ->
                            decoded
                                .lowercase()
                                .split(relSeparator)
                                .filter { it in relTokens }
                                .distinct()
                                .joinToString(" ")
                        "width", "height" -> decoded.trim().takeIf { dimensionPattern.matches(it) }
                        "colspan", "rowspan" -> decoded.trim().takeIf { spanPattern.matches(it) }
                        "scope" -> decoded.trim().lowercase().takeIf { it in scopeTokens }
                        "loading" -> decoded.trim().lowercase().takeIf { it == "lazy" || it == "eager" }
                        "dir" -> decoded.trim().lowercase().takeIf { it in dirTokens }
                        "lang" -> decoded.trim().takeIf { langPattern.matches(it) }
                        "class" -> decoded.trim().takeIf { classPattern.matches(it) }
                        else -> decoded
                    }
                if (cleaned != null) result[name] = cleaned
            }
        }
        return result
    }

    private fun validateUrl(
        tag: String,
        attr: String,
        decoded: String,
        allowedSchemes: Set<String>,
    ): String {
        val compact =
            decoded
                .trim()
                .filterNot { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }
                .lowercase()
        val scheme = schemePattern.find(compact)?.groupValues?.get(1)
        if (scheme != null && scheme !in allowedSchemes) {
            throw ValidationException("CMS body contains a disallowed URI scheme")
        }
        // Reject protocol-relative URLs in content links/images? They are valid
        // https/http URLs in browsers; allow only explicit http(s) or site-relative.
        if (compact.startsWith("//")) {
            return decoded.trim()
        }
        if (scheme == null && compact.contains(':') && !compact.startsWith("/") && !compact.startsWith("#") && !compact.startsWith("?")) {
            // Unknown scheme-like prefix (for example an entity-decoded control
            // sequence) is treated as unsafe.
            val colon = compact.indexOf(':')
            val slash = compact.indexOf('/')
            if (slash == -1 || colon < slash) {
                throw ValidationException("CMS body contains a disallowed URI scheme")
            }
        }
        return decoded.trim()
    }

    private fun isTagNameChar(ch: Char): Boolean = ch.isLetterOrDigit() || ch == '-' || ch == ':' || ch == '_'

    private fun decodeEntities(value: String): String {
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch != '&') {
                out.append(ch)
                i++
                continue
            }
            val semi = value.indexOf(';', i + 1)
            if (i + 1 < value.length && value[i + 1] == '#') {
                // Numeric character references may omit the trailing semicolon
                // (e.g. `&#106avascript:`), so consume the longest valid run.
                var cursor = i + 2
                val hex = cursor < value.length && (value[cursor] == 'x' || value[cursor] == 'X')
                if (hex) cursor++
                val digitsStart = cursor
                while (cursor < value.length &&
                    (if (hex) value[cursor].isDigit() || value[cursor].lowercaseChar() in 'a'..'f' else value[cursor].isDigit())
                ) {
                    cursor++
                }
                val digits = value.substring(digitsStart, cursor)
                if (digits.isNotEmpty()) {
                    val code = digits.toLongOrNull(if (hex) 16 else 10)?.toInt()
                    if (code != null && code in 0..0x10FFFF && code !in 0xD800..0xDFFF) {
                        out.appendCodePoint(code)
                        i = if (cursor < value.length && value[cursor] == ';') cursor + 1 else cursor
                        continue
                    }
                }
            } else if (semi != -1 && semi - i <= 32) {
                val name = value.substring(i + 1, semi).lowercase()
                val entity = namedEntities[name]
                if (entity != null) {
                    out.append(entity)
                    i = semi + 1
                    continue
                }
            } else {
                // A few legacy entities are valid without a semicolon; decode
                // only the well-known short names so the rest stays literal.
                val nameEnd =
                    (i + 1 until value.length)
                        .firstOrNull { !value[it].isLetterOrDigit() }
                        ?: value.length
                val name = value.substring(i + 1, nameEnd).lowercase()
                if (name in legacyNamedEntities && nameEnd > i + 1) {
                    val next = value.getOrNull(nameEnd)
                    if (next == null || next != '=') {
                        out.append(namedEntities.getValue(name))
                        i = nameEnd
                        continue
                    }
                }
            }
            out.append('&')
            i++
        }
        return out.toString()
    }

    private fun escapeText(value: String): String =
        value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

    private fun escapeAttribute(value: String): String =
        value
            .replace("&", "&amp;")
            .replace("\"", "&quot;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
}
