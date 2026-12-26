package com.infohub.app.core

import java.util.Locale

data class JsonListRule(
    val itemsPath: String = "items",
    val titlePath: String = "title",
    val linkPath: String = "url",
    val summaryPath: String = "summary"
)

data class HtmlListRule(
    val hrefPrefix: String = "",
    val minTitleLen: Int = 6,
    val maxItems: Int = 30
)

/**
 * Custom rule extraction engine for non-RSS sources:
 * - JSON_LIST: extracts items from nested JSON arrays via dot-separated paths.
 * - HTML_LIST: linear-time <a> tag scanner (zero backtracking regex, ReDoS-safe)
 *   filtering by href prefix and minimum title length, resolving relative URLs automatically.
 */
object CustomRuleParser {

    fun parseJsonRuleConfig(configJson: String): JsonListRule {
        if (configJson.isBlank()) return JsonListRule()
        val map = MiniJson.parseObject(configJson)
        return JsonListRule(
            itemsPath = (map["itemsPath"] as? String).orEmpty().trim(),
            titlePath = (map["titlePath"] as? String).orEmpty().trim().ifBlank { "title" },
            linkPath = (map["linkPath"] as? String).orEmpty().trim().ifBlank { "url" },
            summaryPath = (map["summaryPath"] as? String).orEmpty().trim()
        )
    }

    fun parseHtmlRuleConfig(configJson: String): HtmlListRule {
        if (configJson.isBlank()) return HtmlListRule()
        val map = MiniJson.parseObject(configJson)
        return HtmlListRule(
            hrefPrefix = (map["hrefPrefix"] as? String).orEmpty().trim(),
            minTitleLen = ((map["minTitleLen"] as? Number)?.toInt() ?: 6).coerceIn(1, 200),
            maxItems = ((map["maxItems"] as? Number)?.toInt() ?: 30).coerceIn(1, 100)
        )
    }

    fun serializeJsonRuleConfig(rule: JsonListRule): String = MiniJson.stringify(
        mapOf(
            "itemsPath" to rule.itemsPath,
            "titlePath" to rule.titlePath,
            "linkPath" to rule.linkPath,
            "summaryPath" to rule.summaryPath
        )
    )

    fun serializeHtmlRuleConfig(rule: HtmlListRule): String = MiniJson.stringify(
        mapOf(
            "hrefPrefix" to rule.hrefPrefix,
            "minTitleLen" to rule.minTitleLen,
            "maxItems" to rule.maxItems
        )
    )

    fun parseJsonList(
        bytes: ByteArray,
        baseUrl: String,
        rule: JsonListRule,
        contentType: String? = null
    ): List<ParsedFeedItem> {
        if (bytes.size.toLong() > BoundedInputStream.LIMIT_FEED_BYTES) {
            throw SizeLimitExceededException(BoundedInputStream.LIMIT_FEED_BYTES)
        }
        val text = CharsetSniffer.decode(bytes, contentType).trim()
        if (text.isEmpty()) return emptyList()

        val listAny: List<*> = if (text.startsWith("[")) {
            MiniJson.parseArray(text)
        } else {
            val root = MiniJson.parseObject(text)
            if (rule.itemsPath.isBlank()) {
                emptyList<Any>()
            } else {
                extractByPath(root, rule.itemsPath) as? List<*> ?: emptyList<Any>()
            }
        }

        val items = ArrayList<ParsedFeedItem>()
        val seen = HashSet<String>()
        for (entry in listAny.take(80)) {
            val obj = entry as? Map<*, *> ?: continue
            val rawTitle = extractStringByPath(obj, rule.titlePath).trim()
            val rawLink = extractStringByPath(obj, rule.linkPath).trim()
            val rawSummary = if (rule.summaryPath.isNotBlank()) {
                extractStringByPath(obj, rule.summaryPath).trim()
            } else {
                ""
            }
            val resolvedLink = FeedParser.resolveLink(baseUrl, rawLink)
            if (rawTitle.isBlank() || resolvedLink.isBlank()) continue
            if (!seen.add(resolvedLink)) continue

            items.add(
                ParsedFeedItem(
                    guid = resolvedLink,
                    title = HtmlEntityDecoder.decode(rawTitle),
                    link = resolvedLink,
                    summary = HtmlEntityDecoder.decode(rawSummary).take(500),
                    author = "",
                    publishedAt = 0L
                )
            )
        }
        return items
    }

    /**
     * Linear-time O(N) HTML anchor extractor (zero backtracking regex, safe against ReDoS).
     */
    fun parseHtmlList(
        bytes: ByteArray,
        baseUrl: String,
        rule: HtmlListRule,
        contentType: String? = null
    ): List<ParsedFeedItem> {
        if (bytes.size.toLong() > BoundedInputStream.LIMIT_WEB_BYTES) {
            throw SizeLimitExceededException(BoundedInputStream.LIMIT_WEB_BYTES)
        }
        val html = CharsetSniffer.decode(bytes, contentType)
        val lower = html.lowercase(Locale.ROOT)
        val n = html.length
        val items = ArrayList<ParsedFeedItem>()
        val seen = HashSet<String>()

        var pos = 0
        while (pos < n && items.size < rule.maxItems) {
            val aStart = lower.indexOf("<a", pos)
            if (aStart < 0) break
            val afterA = aStart + 2
            if (afterA >= n || (!lower[afterA].isWhitespace() && lower[afterA] != '>')) {
                pos = afterA
                continue
            }
            val openEnd = lower.indexOf('>', afterA)
            if (openEnd < 0) break

            val closeStart = lower.indexOf("</a>", openEnd + 1)
            if (closeStart < 0) break

            val attrText = html.substring(afterA, openEnd)
            val attrs = ReadabilityExtractor.parseTagAttributes(attrText)
            val rawHref = attrs["href"]?.trim().orEmpty()

            if (rawHref.isNotEmpty() && !rawHref.startsWith("#") && !rawHref.startsWith("javascript:", ignoreCase = true)) {
                val resolvedLink = FeedParser.resolveLink(baseUrl, rawHref)
                val prefixOk = rule.hrefPrefix.isBlank() ||
                    rawHref.startsWith(rule.hrefPrefix, ignoreCase = true) ||
                    resolvedLink.contains(rule.hrefPrefix, ignoreCase = true)

                if (resolvedLink.isNotBlank() && prefixOk) {
                    val innerRaw = html.substring(openEnd + 1, closeStart)
                    val cleanTitle = stripInnerHtmlTags(innerRaw).trim()
                    if (cleanTitle.length >= rule.minTitleLen && seen.add(resolvedLink)) {
                        items.add(
                            ParsedFeedItem(
                                guid = resolvedLink,
                                title = cleanTitle.take(200),
                                link = resolvedLink,
                                summary = "",
                                author = "",
                                publishedAt = 0L
                            )
                        )
                    }
                }
            }
            pos = closeStart + 4
        }
        return items
    }

    private fun extractByPath(root: Map<*, *>, path: String): Any? {
        var current: Any? = root
        for (segment in path.split('.')) {
            val key = segment.trim()
            if (key.isEmpty()) continue
            current = when (val cur = current) {
                is Map<*, *> -> cur[key]
                is List<*> -> key.toIntOrNull()?.let { idx -> cur.getOrNull(idx) }
                else -> return null
            }
            if (current == null) return null
        }
        return current
    }

    private fun extractStringByPath(root: Map<*, *>, path: String): String {
        val value = extractByPath(root, path) ?: return ""
        return value.toString()
    }

    private fun stripInnerHtmlTags(raw: String): String {
        val sb = StringBuilder(raw.length)
        var inTag = false
        for (ch in raw) {
            when {
                ch == '<' -> inTag = true
                ch == '>' -> inTag = false
                !inTag -> sb.append(ch)
            }
        }
        val decoded = HtmlEntityDecoder.decode(sb.toString())
        return decoded.replace('\n', ' ').replace('\r', ' ')
            .split(' ').filter { it.isNotEmpty() }.joinToString(" ")
    }
}
