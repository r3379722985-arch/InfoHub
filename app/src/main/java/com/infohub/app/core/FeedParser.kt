package com.infohub.app.core

import java.net.URI
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

data class ParsedFeed(
    val title: String,
    val siteUrl: String,
    val items: List<ParsedFeedItem>
)

data class ParsedFeedItem(
    val guid: String,
    val title: String,
    val link: String,
    val summary: String,
    val author: String,
    val publishedAt: Long
)

/**
 * Native parser for RSS 2.0, Atom 1.0, and JSON Feed 1.1:
 * - Enforces 2MB input bound via BoundedInputStream.
 * - Sniffs BOM/XML encoding/meta charset and strips \uFEFF.
 * - Disables DOCDECL (anti-XXE) and concatenates mixed TEXT/CDSECT using next() loops (never nextText()).
 * - Resolves relative links against baseUrl via URI(baseUrl).resolve(link).
 */
object FeedParser {

    fun parse(
        bytes: ByteArray,
        baseUrl: String,
        contentTypeHeader: String? = null
    ): ParsedFeed {
        if (bytes.size.toLong() > BoundedInputStream.LIMIT_FEED_BYTES) {
            throw SizeLimitExceededException(BoundedInputStream.LIMIT_FEED_BYTES)
        }
        val text = CharsetSniffer.decode(bytes, contentTypeHeader).trim()
        if (text.isEmpty()) {
            return ParsedFeed("", baseUrl, emptyList())
        }
        return if (text.startsWith("{")) {
            parseJsonFeed(text, baseUrl)
        } else {
            parseXmlFeed(text, baseUrl)
        }
    }

    private fun parseJsonFeed(jsonText: String, baseUrl: String): ParsedFeed {
        val root = MiniJson.parseObject(jsonText)
        val feedTitle = (root["title"] as? String).orEmpty().trim()
        val homeUrl = resolveLink(baseUrl, (root["home_page_url"] as? String).orEmpty())
        val rawItems = root["items"] as? List<*> ?: emptyList<Any>()
        val items = ArrayList<ParsedFeedItem>(rawItems.size)

        for (entry in rawItems) {
            val obj = entry as? Map<*, *> ?: continue
            val rawLink = (obj["url"] as? String)
                ?: (obj["external_url"] as? String)
                ?: ""
            val resolvedLink = resolveLink(baseUrl, rawLink)
            val title = (obj["title"] as? String).orEmpty().trim()
            val summaryRaw = (obj["summary"] as? String)
                ?: (obj["content_text"] as? String)
                ?: (obj["content_html"] as? String)?.let { ReadabilityExtractor.extract(it).content }
                ?: ""
            val summary = summaryRaw.trim().take(600)
            val id = (obj["id"] as? String)?.trim().orEmpty()
                .ifBlank { resolvedLink.ifBlank { ShareTextParser.sha256Hex(title + summary) } }

            val authorObj = (obj["authors"] as? List<*>)?.firstOrNull() as? Map<*, *>
                ?: obj["author"] as? Map<*, *>
            val author = (authorObj?.get("name") as? String).orEmpty().trim()

            val dateStr = (obj["date_published"] as? String) ?: (obj["date_modified"] as? String)
            val publishedAt = parseTimestamp(dateStr)

            if (title.isNotBlank() || resolvedLink.isNotBlank()) {
                items.add(
                    ParsedFeedItem(
                        guid = id,
                        title = title.ifBlank { resolvedLink },
                        link = resolvedLink,
                        summary = summary,
                        author = author,
                        publishedAt = publishedAt
                    )
                )
            }
        }
        return ParsedFeed(title = feedTitle, siteUrl = homeUrl, items = items)
    }

    private fun parseXmlFeed(xmlText: String, baseUrl: String): ParsedFeed {
        val reader = XmlStreamFactory.createReader(xmlText)
        var feedTitle = ""
        var siteUrl = baseUrl
        val items = ArrayList<ParsedFeedItem>()

        var ev = reader.eventType
        while (ev != XmlStreamReader.END_DOCUMENT) {
            if (ev == XmlStreamReader.START_TAG) {
                val tag = localName(reader.name)
                when (tag) {
                    "rss", "rdf" -> {
                        val (t, s, list) = parseRssChannel(reader, baseUrl)
                        if (t.isNotBlank()) feedTitle = t
                        if (s.isNotBlank()) siteUrl = s
                        items.addAll(list)
                        break
                    }
                    "feed" -> {
                        val (t, s, list) = parseAtomFeed(reader, baseUrl)
                        if (t.isNotBlank()) feedTitle = t
                        if (s.isNotBlank()) siteUrl = s
                        items.addAll(list)
                        break
                    }
                }
            }
            ev = reader.next()
        }
        return ParsedFeed(title = feedTitle, siteUrl = siteUrl, items = items)
    }

    private fun parseRssChannel(
        reader: XmlStreamReader,
        baseUrl: String
    ): Triple<String, String, List<ParsedFeedItem>> {
        var feedTitle = ""
        var siteUrl = baseUrl
        val items = ArrayList<ParsedFeedItem>()
        var inItem = false

        var itemGuid = ""
        var itemTitle = ""
        var itemLink = ""
        var itemSummary = ""
        var itemAuthor = ""
        var itemDate = 0L

        var ev = reader.next()
        while (ev != XmlStreamReader.END_DOCUMENT) {
            when (ev) {
                XmlStreamReader.START_TAG -> {
                    val tag = localName(reader.name)
                    if (tag == "item") {
                        inItem = true
                        itemGuid = ""
                        itemTitle = ""
                        itemLink = ""
                        itemSummary = ""
                        itemAuthor = ""
                        itemDate = 0L
                    } else if (inItem) {
                        when (tag) {
                            "title" -> itemTitle = readMixedText(reader, "title")
                            "link" -> itemLink = readMixedText(reader, "link")
                            "guid" -> itemGuid = readMixedText(reader, "guid")
                            "description", "encoded", "summary" -> {
                                val raw = readMixedText(reader, tag)
                                if (itemSummary.isBlank() || tag == "encoded") {
                                    itemSummary = cleanSnippet(raw)
                                }
                            }
                            "author", "creator" -> {
                                val a = readMixedText(reader, tag)
                                if (a.isNotBlank()) itemAuthor = a
                            }
                            "pubdate", "date" -> {
                                itemDate = parseTimestamp(readMixedText(reader, tag))
                            }
                        }
                    } else {
                        when (tag) {
                            "title" -> if (feedTitle.isBlank()) feedTitle = readMixedText(reader, "title")
                            "link" -> {
                                val l = readMixedText(reader, "link")
                                if (l.isNotBlank()) siteUrl = resolveLink(baseUrl, l)
                            }
                        }
                    }
                }
                XmlStreamReader.END_TAG -> {
                    if (localName(reader.name) == "item" && inItem) {
                        val resolved = resolveLink(baseUrl, itemLink)
                        val cleanTitle = HtmlEntityDecoder.decode(itemTitle).trim()
                        val guid = itemGuid.trim().ifBlank {
                            resolved.ifBlank { ShareTextParser.sha256Hex(cleanTitle + itemSummary) }
                        }
                        if (cleanTitle.isNotBlank() || resolved.isNotBlank()) {
                            items.add(
                                ParsedFeedItem(
                                    guid = guid,
                                    title = cleanTitle.ifBlank { resolved },
                                    link = resolved,
                                    summary = itemSummary.take(600),
                                    author = itemAuthor.trim(),
                                    publishedAt = itemDate
                                )
                            )
                        }
                        inItem = false
                    }
                }
            }
            ev = reader.next()
        }
        return Triple(HtmlEntityDecoder.decode(feedTitle).trim(), siteUrl, items)
    }

    private fun parseAtomFeed(
        reader: XmlStreamReader,
        baseUrl: String
    ): Triple<String, String, List<ParsedFeedItem>> {
        var feedTitle = ""
        var siteUrl = baseUrl
        val items = ArrayList<ParsedFeedItem>()
        var inEntry = false
        var inAuthor = false

        var entryId = ""
        var entryTitle = ""
        var entryLink = ""
        var entrySummary = ""
        var entryAuthor = ""
        var entryDate = 0L

        var ev = reader.next()
        while (ev != XmlStreamReader.END_DOCUMENT) {
            when (ev) {
                XmlStreamReader.START_TAG -> {
                    val tag = localName(reader.name)
                    when {
                        tag == "entry" -> {
                            inEntry = true
                            entryId = ""
                            entryTitle = ""
                            entryLink = ""
                            entrySummary = ""
                            entryAuthor = ""
                            entryDate = 0L
                        }
                        inEntry -> {
                            when (tag) {
                                "title" -> entryTitle = readMixedText(reader, "title")
                                "id" -> entryId = readMixedText(reader, "id")
                                "link" -> {
                                    val rel = reader.getAttributeIgnoreCase("rel").orEmpty().lowercase(Locale.ROOT)
                                    val href = reader.getAttributeIgnoreCase("href").orEmpty().trim()
                                    if (href.isNotEmpty() && (rel.isEmpty() || rel == "alternate" || entryLink.isEmpty())) {
                                        entryLink = href
                                    }
                                }
                                "summary", "content" -> {
                                    val raw = readMixedText(reader, tag)
                                    if (entrySummary.isBlank() || tag == "summary") {
                                        entrySummary = cleanSnippet(raw)
                                    }
                                }
                                "author" -> inAuthor = true
                                "name" -> if (inAuthor) entryAuthor = readMixedText(reader, "name")
                                "updated", "published" -> {
                                    val ts = parseTimestamp(readMixedText(reader, tag))
                                    if (ts > 0L && (entryDate == 0L || tag == "published")) {
                                        entryDate = ts
                                    }
                                }
                            }
                        }
                        else -> {
                            when (tag) {
                                "title" -> if (feedTitle.isBlank()) feedTitle = readMixedText(reader, "title")
                                "link" -> {
                                    val rel = reader.getAttributeIgnoreCase("rel").orEmpty().lowercase(Locale.ROOT)
                                    val href = reader.getAttributeIgnoreCase("href").orEmpty().trim()
                                    if (href.isNotEmpty() && (rel.isEmpty() || rel == "alternate")) {
                                        siteUrl = resolveLink(baseUrl, href)
                                    }
                                }
                            }
                        }
                    }
                }
                XmlStreamReader.END_TAG -> {
                    val tag = localName(reader.name)
                    if (tag == "author") inAuthor = false
                    if (tag == "entry" && inEntry) {
                        val resolved = resolveLink(baseUrl, entryLink)
                        val cleanTitle = HtmlEntityDecoder.decode(entryTitle).trim()
                        val guid = entryId.trim().ifBlank {
                            resolved.ifBlank { ShareTextParser.sha256Hex(cleanTitle + entrySummary) }
                        }
                        if (cleanTitle.isNotBlank() || resolved.isNotBlank()) {
                            items.add(
                                ParsedFeedItem(
                                    guid = guid,
                                    title = cleanTitle.ifBlank { resolved },
                                    link = resolved,
                                    summary = entrySummary.take(600),
                                    author = entryAuthor.trim(),
                                    publishedAt = entryDate
                                )
                            )
                        }
                        inEntry = false
                    }
                }
            }
            ev = reader.next()
        }
        return Triple(HtmlEntityDecoder.decode(feedTitle).trim(), siteUrl, items)
    }

    /**
     * Reads mixed XML content using a next() loop concatenating TEXT and CDSECT
     * instead of XmlPullParser.nextText(), avoiding crashes on nested child tags.
     */
    private fun readMixedText(reader: XmlStreamReader, enclosingTagLocalName: String): String {
        val sb = StringBuilder()
        var depth = 1
        while (depth > 0) {
            val ev = reader.next()
            when (ev) {
                XmlStreamReader.END_DOCUMENT -> break
                XmlStreamReader.START_TAG -> depth++
                XmlStreamReader.END_TAG -> {
                    depth--
                    if (depth == 0 && localName(reader.name) == enclosingTagLocalName) {
                        break
                    }
                }
                XmlStreamReader.TEXT, XmlStreamReader.CDSECT -> {
                    reader.text?.let { sb.append(it) }
                }
            }
        }
        return sb.toString().trim()
    }

    private fun cleanSnippet(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return if (trimmed.contains('<') && trimmed.contains('>')) {
            ReadabilityExtractor.extract(trimmed).content
                .replace('\n', ' ')
                .trim()
                .take(600)
        } else {
            HtmlEntityDecoder.decode(trimmed)
                .replace('\n', ' ')
                .trim()
                .take(600)
        }
    }

    private fun localName(rawName: String?): String {
        if (rawName.isNullOrEmpty()) return ""
        val colon = rawName.indexOf(':')
        val local = if (colon >= 0) rawName.substring(colon + 1) else rawName
        return local.lowercase(Locale.ROOT)
    }

    fun resolveLink(baseUrl: String, rawLink: String): String {
        val trimmed = rawLink.trim()
        if (trimmed.isEmpty()) return ""
        return try {
            val resolved = URI(baseUrl).resolve(trimmed)
            val scheme = resolved.scheme?.lowercase(Locale.ROOT)
            if (scheme == "http" || scheme == "https") resolved.toString() else ""
        } catch (_: Exception) {
            if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed
            } else {
                ""
            }
        }
    }

    fun parseTimestamp(raw: String?): Long {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return 0L
        return try {
            Instant.parse(s).toEpochMilli()
        } catch (_: Exception) {
            try {
                OffsetDateTime.parse(s).toInstant().toEpochMilli()
            } catch (_: Exception) {
                try {
                    ZonedDateTime.parse(s, DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toInstant()
                        .toEpochMilli()
                } catch (_: Exception) {
                    0L
                }
            }
        }
    }
}
