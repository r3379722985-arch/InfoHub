// FILE: FeedParser.kt
package com.infohub.app.core

import java.net.URI
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.Month
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.ResolverStyle
import java.time.format.SignStyle
import java.time.temporal.ChronoField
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

    private val STRICT_ISO_DATE: DateTimeFormatter = DateTimeFormatter
        .ofPattern("uuuu-MM-dd", Locale.US)
        .withResolverStyle(ResolverStyle.STRICT)

    private val STRICT_TIME: DateTimeFormatter = DateTimeFormatterBuilder()
        .appendValue(ChronoField.HOUR_OF_DAY, 1, 2, SignStyle.NOT_NEGATIVE)
        .appendLiteral(':')
        .appendValue(ChronoField.MINUTE_OF_HOUR, 2)
        .optionalStart()
        .appendLiteral(':')
        .appendValue(ChronoField.SECOND_OF_MINUTE, 2)
        .optionalStart()
        .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
        .optionalEnd()
        .optionalEnd()
        .toFormatter(Locale.US)
        .withResolverStyle(ResolverStyle.STRICT)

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
            try {
                return Instant.parse(s).toEpochMilli()
            } catch (_: Exception) {
            }
            try {
                return OffsetDateTime.parse(s).toInstant().toEpochMilli()
            } catch (_: Exception) {
            }
            parseIsoLikeDateTime(s)
                ?: parseRfcDateTime(s)
                ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    private fun parseIsoLikeDateTime(s: String): Long? {
        if (s.length < 10) return null
        if (s[4] != '-' || s[7] != '-') return null

        val datePart = s.substring(0, 10)
        val localDate = try {
            LocalDate.parse(datePart, STRICT_ISO_DATE)
        } catch (_: Exception) {
            return null
        }

        if (s.length == 10) {
            return localDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }

        val sep = s[10]
        if (sep != 'T' && sep != 't' && sep != ' ') return null
        val rest = s.substring(11).trim()
        if (rest.isEmpty()) return null

        val (timePart, tzPart) = splitTimeAndZone(rest)
        val localTime = try {
            LocalTime.parse(timePart, STRICT_TIME)
        } catch (_: Exception) {
            return null
        }

        val zone = if (tzPart.isEmpty()) {
            ZoneOffset.UTC
        } else {
            parseZone(tzPart) ?: return null
        }

        return ZonedDateTime.of(localDate, localTime, zone).toInstant().toEpochMilli()
    }

    private fun parseRfcDateTime(s: String): Long? {
        val commaIdx = s.indexOf(',')
        val expectedDow: DayOfWeek?
        val body: String
        if (commaIdx >= 0) {
            expectedDow = parseEnglishDayOfWeek(s.substring(0, commaIdx).trim()) ?: return null
            body = s.substring(commaIdx + 1).trim()
        } else {
            expectedDow = null
            body = s
        }

        val tokens = splitWhitespace(body)
        if (tokens.size != 4 && tokens.size != 5) return null

        val dayStr = tokens[0]
        if (dayStr.length !in 1..2 || !dayStr.all { it in '0'..'9' }) return null
        val day = dayStr.toIntOrNull() ?: return null

        val month = parseEnglishMonth(tokens[1]) ?: return null

        val yearStr = tokens[2]
        if (yearStr.length != 4 || !yearStr.all { it in '0'..'9' }) return null
        val year = yearStr.toIntOrNull() ?: return null

        val localDate = try {
            LocalDate.of(year, month, day)
        } catch (_: Exception) {
            return null
        }
        if (expectedDow != null && localDate.dayOfWeek != expectedDow) return null

        val (timePart, inlineTz) = splitTimeAndZone(tokens[3])
        val localTime = try {
            LocalTime.parse(timePart, STRICT_TIME)
        } catch (_: Exception) {
            return null
        }

        val zone = when (tokens.size) {
            4 -> if (inlineTz.isEmpty()) ZoneOffset.UTC else (parseZone(inlineTz) ?: return null)
            5 -> {
                if (inlineTz.isNotEmpty()) return null
                parseZone(tokens[4]) ?: return null
            }
            else -> return null
        }

        return ZonedDateTime.of(localDate, localTime, zone).toInstant().toEpochMilli()
    }

    private fun splitTimeAndZone(raw: String): Pair<String, String> {
        var i = 0
        val len = raw.length
        while (i < len) {
            val c = raw[i]
            if ((c in '0'..'9') || c == ':' || c == '.') {
                i++
            } else {
                break
            }
        }
        return raw.substring(0, i) to raw.substring(i).trim()
    }

    private fun parseZone(rawTz: String): ZoneId? {
        val tz = rawTz.trim()
        if (tz.isEmpty()) return null
        val upper = tz.uppercase(Locale.ROOT)
        when (upper) {
            "Z", "UT", "UTC", "GMT" -> return ZoneOffset.UTC
            "EST" -> return ZoneOffset.ofHours(-5)
            "EDT" -> return ZoneOffset.ofHours(-4)
            "CST" -> return ZoneOffset.ofHours(-6)
            "CDT" -> return ZoneOffset.ofHours(-5)
            "MST" -> return ZoneOffset.ofHours(-7)
            "MDT" -> return ZoneOffset.ofHours(-6)
            "PST" -> return ZoneOffset.ofHours(-8)
            "PDT" -> return ZoneOffset.ofHours(-7)
            "BST" -> return ZoneOffset.ofHours(1)
            "CET" -> return ZoneOffset.ofHours(1)
            "CEST" -> return ZoneOffset.ofHours(2)
            "JST" -> return ZoneOffset.ofHours(9)
        }

        if (tz[0] == '+' || tz[0] == '-') {
            return try {
                ZoneOffset.of(tz)
            } catch (_: Exception) {
                null
            }
        }

        if ((upper.startsWith("GMT") || upper.startsWith("UTC")) && tz.length > 3) {
            val offsetPart = tz.substring(3)
            if (offsetPart[0] == '+' || offsetPart[0] == '-') {
                return try {
                    ZoneOffset.of(offsetPart)
                } catch (_: Exception) {
                    null
                }
            }
        }

        if (ZoneId.SHORT_IDS.containsKey(upper)) {
            return try {
                ZoneId.of(upper, ZoneId.SHORT_IDS)
            } catch (_: Exception) {
                null
            }
        }

        return try {
            ZoneId.of(tz)
        } catch (_: Exception) {
            null
        }
    }

    private fun splitWhitespace(s: String): List<String> {
        val result = ArrayList<String>(5)
        var i = 0
        val len = s.length
        while (i < len) {
            while (i < len && s[i].isWhitespace()) i++
            if (i >= len) break
            val start = i
            while (i < len && !s[i].isWhitespace()) i++
            result.add(s.substring(start, i))
        }
        return result
    }

    private fun parseEnglishDayOfWeek(token: String): DayOfWeek? {
        return when (token.lowercase(Locale.ROOT)) {
            "mon", "monday" -> DayOfWeek.MONDAY
            "tue", "tuesday" -> DayOfWeek.TUESDAY
            "wed", "wednesday" -> DayOfWeek.WEDNESDAY
            "thu", "thursday" -> DayOfWeek.THURSDAY
            "fri", "friday" -> DayOfWeek.FRIDAY
            "sat", "saturday" -> DayOfWeek.SATURDAY
            "sun", "sunday" -> DayOfWeek.SUNDAY
            else -> null
        }
    }

    private fun parseEnglishMonth(token: String): Month? {
        return when (token.lowercase(Locale.ROOT)) {
            "jan", "january" -> Month.JANUARY
            "feb", "february" -> Month.FEBRUARY
            "mar", "march" -> Month.MARCH
            "apr", "april" -> Month.APRIL
            "may" -> Month.MAY
            "jun", "june" -> Month.JUNE
            "jul", "july" -> Month.JULY
            "aug", "august" -> Month.AUGUST
            "sep", "sept", "september" -> Month.SEPTEMBER
            "oct", "october" -> Month.OCTOBER
            "nov", "november" -> Month.NOVEMBER
            "dec", "december" -> Month.DECEMBER
            else -> null
        }
    }
}
