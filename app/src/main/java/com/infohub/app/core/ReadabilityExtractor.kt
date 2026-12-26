package com.infohub.app.core

import java.net.URI
import java.util.Locale
import kotlin.math.ceil

data class ReadableArticle(
    val title: String,
    val content: String,
    val wordCount: Int,
    val readingMinutes: Int
)

data class DiscoveredFeed(
    val title: String,
    val url: String,
    val type: String
)

/**
 * Pure Kotlin linear-time HTML readability extractor & <link rel="alternate"> feed discoverer.
 * Zero backtracking regexes (ReDoS-safe), enforces 2MB text limit, strips boilerplate tags,
 * decodes HTML entities, and computes word count + estimated reading time.
 */
object ReadabilityExtractor {

    const val MAX_HTML_CHARS: Int = 2 * 1024 * 1024

    private val DROP_CONTENT_TAGS = setOf(
        "script", "style", "nav", "aside", "footer", "noscript",
        "header", "form", "svg", "iframe", "template", "canvas"
    )

    private val BLOCK_BREAK_TAGS = setOf(
        "p", "div", "br", "hr", "li", "ul", "ol", "blockquote", "pre",
        "h1", "h2", "h3", "h4", "h5", "h6", "tr", "section", "article", "main", "dt", "dd"
    )

    fun extract(rawHtml: String, fallbackTitle: String = ""): ReadableArticle {
        val html = if (rawHtml.length > MAX_HTML_CHARS) {
            rawHtml.substring(0, MAX_HTML_CHARS)
        } else {
            rawHtml
        }

        val extractedTitle = extractTitle(html).ifBlank { fallbackTitle.ifBlank { "无标题文档" } }
        val focusedRegion = extractMainRegion(html) ?: html
        val bodyText = stripToReadableText(focusedRegion)

        val finalContent = if (bodyText.length < 80 && focusedRegion !== html) {
            stripToReadableText(html)
        } else {
            bodyText
        }

        val (wordCount, minutes) = computeReadingStats(finalContent)
        return ReadableArticle(
            title = extractedTitle,
            content = finalContent,
            wordCount = wordCount,
            readingMinutes = minutes
        )
    }

    fun computeReadingStats(text: String): Pair<Int, Int> {
        var cjkCount = 0
        var asciiWords = 0
        var inAsciiWord = false

        for (ch in text) {
            when {
                CjkTokenizer.isCjkChar(ch) -> {
                    cjkCount++
                    inAsciiWord = false
                }
                ch.isLetterOrDigit() -> {
                    if (!inAsciiWord) {
                        asciiWords++
                        inAsciiWord = true
                    }
                }
                else -> {
                    inAsciiWord = false
                }
            }
        }
        val total = cjkCount + asciiWords
        val rawMinutes = (cjkCount / 350.0) + (asciiWords / 220.0)
        val minutes = maxOf(1, ceil(rawMinutes).toInt())
        return Pair(total, minutes)
    }

    /**
     * Discovers RSS / Atom / JSON Feed URLs from <link rel="alternate" ...> tags in linear time.
     */
    fun discoverFeedUrls(rawHtml: String, baseUrl: String): List<DiscoveredFeed> {
        val html = if (rawHtml.length > 512_000) rawHtml.substring(0, 512_000) else rawHtml
        val lower = html.lowercase(Locale.ROOT)
        val results = ArrayList<DiscoveredFeed>()
        val seen = HashSet<String>()
        val baseUri = try {
            URI(baseUrl)
        } catch (_: Exception) {
            null
        }

        var pos = 0
        while (pos < lower.length) {
            val tagStart = lower.indexOf("<link", pos)
            if (tagStart < 0) break
            val nextChar = if (tagStart + 5 < lower.length) lower[tagStart + 5] else ' '
            if (!nextChar.isWhitespace() && nextChar != '>' && nextChar != '/') {
                pos = tagStart + 5
                continue
            }
            val tagEnd = lower.indexOf('>', tagStart + 5)
            if (tagEnd < 0) break

            val tagContent = html.substring(tagStart + 5, tagEnd)
            val attrs = parseTagAttributes(tagContent)
            val rel = attrs["rel"]?.lowercase(Locale.ROOT).orEmpty()
            val type = attrs["type"]?.lowercase(Locale.ROOT).orEmpty()
            val href = attrs["href"]?.trim().orEmpty()

            val isAlternate = rel.split(' ', '\t', '\n').any { it == "alternate" }
            val isFeedType = type.contains("rss+xml") ||
                type.contains("atom+xml") ||
                type.contains("feed+json") ||
                type == "application/json" && href.contains("feed", ignoreCase = true)

            if (isAlternate && isFeedType && href.isNotEmpty()) {
                val resolved = resolveUrl(baseUri, href)
                if (resolved != null && seen.add(resolved)) {
                    val title = HtmlEntityDecoder.decode(attrs["title"].orEmpty()).trim()
                    results.add(DiscoveredFeed(title = title, url = resolved, type = type))
                }
            }
            pos = tagEnd + 1
        }
        return results
    }

    private fun extractTitle(html: String): String {
        val lower = html.lowercase(Locale.ROOT)
        // Prefer og:title when clean
        var pos = 0
        while (pos < minOf(lower.length, 32_768)) {
            val mStart = lower.indexOf("<meta", pos)
            if (mStart < 0) break
            val mEnd = lower.indexOf('>', mStart + 5)
            if (mEnd < 0) break
            val attrs = parseTagAttributes(html.substring(mStart + 5, mEnd))
            val prop = (attrs["property"] ?: attrs["name"]).orEmpty().lowercase(Locale.ROOT)
            if (prop == "og:title" || prop == "twitter:title") {
                val content = HtmlEntityDecoder.decode(attrs["content"].orEmpty()).trim()
                if (content.isNotBlank()) return collapseInlineSpaces(content)
            }
            pos = mEnd + 1
        }

        // Fallback to <title>
        val tStart = lower.indexOf("<title")
        if (tStart >= 0) {
            val gt = lower.indexOf('>', tStart + 6)
            if (gt >= 0) {
                val tEnd = lower.indexOf("</title", gt + 1)
                if (tEnd > gt) {
                    val titleText = HtmlEntityDecoder.decode(html.substring(gt + 1, tEnd))
                    val cleaned = collapseInlineSpaces(titleText)
                    if (cleaned.isNotBlank()) return cleaned
                }
            }
        }

        // Fallback to <h1>
        val h1Start = lower.indexOf("<h1")
        if (h1Start >= 0) {
            val gt = lower.indexOf('>', h1Start + 3)
            if (gt >= 0) {
                val h1End = lower.indexOf("</h1", gt + 1)
                if (h1End > gt) {
                    val text = stripToReadableText(html.substring(gt + 1, h1End))
                    if (text.isNotBlank()) return collapseInlineSpaces(text)
                }
            }
        }
        return ""
    }

    private fun extractMainRegion(html: String): String? {
        val lower = html.lowercase(Locale.ROOT)
        for (tag in listOf("article", "main")) {
            val openIdx = findTagStart(lower, tag, 0)
            if (openIdx >= 0) {
                val gt = lower.indexOf('>', openIdx + tag.length + 1)
                if (gt >= 0) {
                    val closeIdx = lower.lastIndexOf("</$tag")
                    if (closeIdx > gt) {
                        val candidate = html.substring(gt + 1, closeIdx)
                        if (candidate.length >= 120) return candidate
                    }
                }
            }
        }
        return null
    }

    private fun findTagStart(lowerHtml: String, tagName: String, fromIndex: Int): Int {
        val needle = "<$tagName"
        var pos = fromIndex
        while (pos < lowerHtml.length) {
            val idx = lowerHtml.indexOf(needle, pos)
            if (idx < 0) return -1
            val after = idx + needle.length
            if (after < lowerHtml.length) {
                val ch = lowerHtml[after]
                if (ch.isWhitespace() || ch == '>' || ch == '/') return idx
            }
            pos = after
        }
        return -1
    }

    private fun stripToReadableText(html: String): String {
        val out = StringBuilder(minOf(html.length, 65536))
        val n = html.length
        var i = 0
        var dropTag: String? = null
        var dropDepth = 0

        while (i < n) {
            val ch = html[i]
            if (ch == '<') {
                // HTML comment <!-- ... -->
                if (i + 3 < n && html[i + 1] == '!' && html[i + 2] == '-' && html[i + 3] == '-') {
                    val endComment = html.indexOf("-->", i + 4)
                    i = if (endComment >= 0) endComment + 3 else n
                    continue
                }
                val gt = html.indexOf('>', i + 1)
                if (gt < 0) break

                val tagToken = html.substring(i + 1, gt).trim()
                if (tagToken.isNotEmpty()) {
                    val isClosing = tagToken[0] == '/'
                    val isSelfClosing = tagToken.endsWith('/')
                    val nameStart = if (isClosing) 1 else 0
                    var nameEnd = nameStart
                    while (nameEnd < tagToken.length &&
                        !tagToken[nameEnd].isWhitespace() &&
                        tagToken[nameEnd] != '/'
                    ) {
                        nameEnd++
                    }
                    val tagName = tagToken.substring(nameStart, nameEnd).lowercase(Locale.ROOT)

                    if (dropTag != null) {
                        if (tagName == dropTag) {
                            if (isClosing) {
                                dropDepth--
                                if (dropDepth <= 0) {
                                    dropTag = null
                                    dropDepth = 0
                                }
                            } else if (!isSelfClosing) {
                                dropDepth++
                            }
                        }
                    } else {
                        if (!isClosing && !isSelfClosing && tagName in DROP_CONTENT_TAGS) {
                            dropTag = tagName
                            dropDepth = 1
                        } else if (tagName in BLOCK_BREAK_TAGS) {
                            out.append('\n')
                        }
                    }
                }
                i = gt + 1
            } else {
                if (dropTag == null) {
                    out.append(ch)
                }
                i++
            }
        }

        val decoded = HtmlEntityDecoder.decode(out.toString())
        return normalizeParagraphs(decoded)
    }

    private fun normalizeParagraphs(text: String): String {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val paragraphs = ArrayList<String>()
        for (rawLine in lines) {
            val cleaned = collapseInlineSpaces(rawLine)
            if (cleaned.isNotEmpty()) {
                paragraphs.add(cleaned)
            }
        }
        return paragraphs.joinToString("\n\n")
    }

    private fun collapseInlineSpaces(s: String): String {
        val sb = StringBuilder(s.length)
        var prevSpace = true
        for (ch in s) {
            if (ch.isWhitespace() || ch == '\u00A0') {
                if (!prevSpace) {
                    sb.append(' ')
                    prevSpace = true
                }
            } else {
                sb.append(ch)
                prevSpace = false
            }
        }
        if (sb.isNotEmpty() && sb[sb.length - 1] == ' ') {
            sb.setLength(sb.length - 1)
        }
        return sb.toString()
    }

    internal fun parseTagAttributes(tagBody: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        var i = 0
        val n = tagBody.length
        while (i < n) {
            while (i < n && (tagBody[i].isWhitespace() || tagBody[i] == '/')) i++
            if (i >= n) break
            val keyStart = i
            while (i < n && !tagBody[i].isWhitespace() && tagBody[i] != '=' && tagBody[i] != '/') i++
            val key = tagBody.substring(keyStart, i).lowercase(Locale.ROOT)
            while (i < n && tagBody[i].isWhitespace()) i++
            if (i < n && tagBody[i] == '=') {
                i++
                while (i < n && tagBody[i].isWhitespace()) i++
                if (i < n) {
                    val quote = tagBody[i]
                    val value = if (quote == '"' || quote == '\'') {
                        val end = tagBody.indexOf(quote, i + 1)
                        if (end >= 0) {
                            val v = tagBody.substring(i + 1, end)
                            i = end + 1
                            v
                        } else {
                            i = n
                            ""
                        }
                    } else {
                        val vStart = i
                        while (i < n && !tagBody[i].isWhitespace()) i++
                        tagBody.substring(vStart, i)
                    }
                    if (key.isNotEmpty()) map[key] = value
                }
            }
        }
        return map
    }

    private fun resolveUrl(baseUri: URI?, href: String): String? {
        return try {
            val resolved = if (baseUri != null) baseUri.resolve(href) else URI(href)
            val scheme = resolved.scheme?.lowercase(Locale.ROOT)
            if (scheme == "http" || scheme == "https") resolved.toString() else null
        } catch (_: Exception) {
            null
        }
    }
}
