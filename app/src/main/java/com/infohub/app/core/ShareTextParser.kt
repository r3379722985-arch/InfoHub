package com.infohub.app.core

import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

data class ParsedShare(
    val title: String,
    val normalizedUrl: String?,
    val rawText: String,
    val dedupKey: String
)

/**
 * Parses ACTION_SEND / ACTION_PROCESS_TEXT / clipboard text into title + normalized URL
 * or plain-text note, stripping tracking query parameters and generating an idempotent dedup key.
 */
object ShareTextParser {

    private val TRACKING_PARAM_PREFIXES = listOf("utm_")

    private val TRACKING_PARAM_EXACT = setOf(
        "spm", "fbclid", "gclid", "dclid", "msclkid", "igshid",
        "mc_cid", "mc_eid", "ref_src", "ref_url", "vd_source",
        "share_source", "share_medium", "share_plat", "share_session_id",
        "share_tag", "share_from", "from", "isappinstalled", "nsukey",
        "mkt_tok", "si", "s", "t", "feature", "ab_channel"
    )

    private val TRAILING_PUNCTUATION = setOf(
        ')', ']', '}', '>', ',', '.', ';', ':', '!', '?', '"', '\'',
        '。', '，', '！', '？', '；', '：', '）', '】', '》', '”', '’', '、'
    )

    fun parse(sharedText: String, sharedSubject: String? = null): ParsedShare {
        val cleanedRaw = sharedText.trim()
        val extractedUrl = extractFirstHttpUrl(cleanedRaw)
        val normalizedUrl = extractedUrl?.let { normalizeUrl(it) }

        val remainingTitle = if (extractedUrl != null) {
            cleanedRaw.replace(extractedUrl, " ")
                .replace('\n', ' ')
                .replace('\r', ' ')
                .split(' ')
                .filter { it.isNotBlank() }
                .joinToString(" ")
                .trim(' ', '-', '|', '—', '·', '：', ':')
        } else {
            ""
        }

        val subject = sharedSubject?.trim().orEmpty()
        val title = when {
            subject.isNotBlank() -> subject.take(160)
            remainingTitle.isNotBlank() -> remainingTitle.take(160)
            normalizedUrl != null -> normalizedUrl
            else -> cleanedRaw.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(80) ?: "速记"
        }

        val dedupKey = normalizedUrl ?: ("text:" + sha256Hex(cleanedRaw))
        return ParsedShare(
            title = title,
            normalizedUrl = normalizedUrl,
            rawText = cleanedRaw,
            dedupKey = dedupKey
        )
    }

    fun extractFirstHttpUrl(text: String): String? {
        if (text.isBlank()) return null
        val lower = text.lowercase(Locale.ROOT)
        val httpIdx = lower.indexOf("http://")
        val httpsIdx = lower.indexOf("https://")
        val start = when {
            httpIdx >= 0 && httpsIdx >= 0 -> minOf(httpIdx, httpsIdx)
            httpIdx >= 0 -> httpIdx
            httpsIdx >= 0 -> httpsIdx
            else -> return null
        }

        var end = start
        while (end < text.length) {
            val ch = text[end]
            if (ch.isWhitespace() || ch == '<' || ch == '>' || ch == '"' || ch == '\'' || ch.code > 0x7E) {
                break
            }
            end++
        }
        var candidate = text.substring(start, end)
        while (candidate.isNotEmpty() && candidate.last() in TRAILING_PUNCTUATION) {
            candidate = candidate.dropLast(1)
        }
        return if (candidate.length > 8) candidate else null
    }

    fun normalizeUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        return try {
            val uri = URI(trimmed)
            val scheme = (uri.scheme ?: return trimmed).lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") return trimmed
            val host = (uri.host ?: return trimmed).lowercase(Locale.ROOT)
            val port = when {
                scheme == "http" && uri.port == 80 -> -1
                scheme == "https" && uri.port == 443 -> -1
                else -> uri.port
            }
            val rawPath = uri.rawPath.orEmpty()
            val normalizedPath = if (rawPath.length > 1 && rawPath.endsWith("/")) {
                rawPath.dropLast(1)
            } else {
                rawPath
            }

            val rawQuery = uri.rawQuery
            val filteredQuery = if (rawQuery.isNullOrBlank()) {
                null
            } else {
                val kept = rawQuery.split('&').filter { part ->
                    if (part.isBlank()) return@filter false
                    val eqIdx = part.indexOf('=')
                    val key = (if (eqIdx >= 0) part.substring(0, eqIdx) else part)
                        .lowercase(Locale.ROOT)
                    val isTracking = key in TRACKING_PARAM_EXACT ||
                        TRACKING_PARAM_PREFIXES.any { key.startsWith(it) }
                    !isTracking
                }
                if (kept.isEmpty()) null else kept.joinToString("&")
            }

            val sb = StringBuilder()
            sb.append(scheme).append("://").append(host)
            if (port > 0) sb.append(':').append(port)
            sb.append(normalizedPath)
            if (filteredQuery != null) sb.append('?').append(filteredQuery)
            sb.toString()
        } catch (_: Exception) {
            trimmed
        }
    }

    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(StandardCharsets.UTF_8))
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            hex.append(HEX_CHARS[v ushr 4])
            hex.append(HEX_CHARS[v and 0x0F])
        }
        return hex.toString()
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}
