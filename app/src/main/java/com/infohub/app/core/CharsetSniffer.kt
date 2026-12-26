package com.infohub.app.core

import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Sniffs character encoding from BOM, HTTP Content-Type header, XML declaration,
 * or HTML <meta charset>, then decodes and strips leading BOM (\uFEFF).
 */
object CharsetSniffer {

    fun sniffCharset(bytes: ByteArray, contentTypeHeader: String? = null): Charset {
        // 1. BOM check
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return StandardCharsets.UTF_8
        }
        if (bytes.size >= 2) {
            if (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
                return StandardCharsets.UTF_16BE
            }
            if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
                return StandardCharsets.UTF_16LE
            }
        }

        // 2. HTTP Content-Type header
        extractCharsetFromHeader(contentTypeHeader)?.let { name ->
            resolveCharsetOrNull(name)?.let { return it }
        }

        // 3. Sniff head bytes (first 2048 bytes) in ISO-8859-1 without backtracking regex
        val headLen = minOf(bytes.size, 2048)
        val head = String(bytes, 0, headLen, StandardCharsets.ISO_8859_1)

        // XML declaration: <?xml version="1.0" encoding="GBK"?>
        extractXmlEncoding(head)?.let { name ->
            resolveCharsetOrNull(name)?.let { return it }
        }

        // HTML meta charset: <meta charset="gb2312"> or <meta http-equiv="content-type" content="text/html; charset=gbk">
        extractHtmlMetaCharset(head)?.let { name ->
            resolveCharsetOrNull(name)?.let { return it }
        }

        return StandardCharsets.UTF_8
    }

    fun decode(bytes: ByteArray, contentTypeHeader: String? = null): String {
        val charset = sniffCharset(bytes, contentTypeHeader)
        val raw = String(bytes, charset)
        return stripBom(raw)
    }

    fun stripBom(text: String): String {
        return if (text.isNotEmpty() && text[0] == '\uFEFF') {
            text.substring(1)
        } else {
            text
        }
    }

    private fun extractCharsetFromHeader(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val lower = header.lowercase(Locale.ROOT)
        val idx = lower.indexOf("charset=")
        if (idx < 0) return null
        val start = idx + "charset=".length
        return readTokenValue(header, start)
    }

    private fun extractXmlEncoding(head: String): String? {
        val xmlStart = head.indexOf("<?xml")
        if (xmlStart < 0) return null
        val xmlEnd = head.indexOf("?>", xmlStart + 5)
        if (xmlEnd < 0) return null
        val decl = head.substring(xmlStart, xmlEnd)
        val lower = decl.lowercase(Locale.ROOT)
        val encIdx = lower.indexOf("encoding")
        if (encIdx < 0) return null
        val eqIdx = decl.indexOf('=', encIdx + 8)
        if (eqIdx < 0) return null
        return readQuotedOrTokenValue(decl, eqIdx + 1)
    }

    private fun extractHtmlMetaCharset(head: String): String? {
        val lower = head.lowercase(Locale.ROOT)
        var pos = 0
        while (pos < lower.length) {
            val metaStart = lower.indexOf("<meta", pos)
            if (metaStart < 0) break
            val metaEnd = lower.indexOf('>', metaStart + 5)
            if (metaEnd < 0) break
            val tag = head.substring(metaStart, metaEnd)
            val tagLower = lower.substring(metaStart, metaEnd)
            val csIdx = tagLower.indexOf("charset")
            if (csIdx >= 0) {
                val eqIdx = tag.indexOf('=', csIdx + 7)
                if (eqIdx >= 0) {
                    val value = readQuotedOrTokenValue(tag, eqIdx + 1)
                    if (!value.isNullOrBlank()) return value
                }
            }
            pos = metaEnd + 1
        }
        return null
    }

    private fun readQuotedOrTokenValue(s: String, fromIndex: Int): String? {
        var i = fromIndex
        while (i < s.length && s[i].isWhitespace()) i++
        if (i >= s.length) return null
        val quote = s[i]
        if (quote == '"' || quote == '\'') {
            val end = s.indexOf(quote, i + 1)
            return if (end > i + 1) s.substring(i + 1, end).trim() else null
        }
        return readTokenValue(s, i)
    }

    private fun readTokenValue(s: String, fromIndex: Int): String? {
        var i = fromIndex
        while (i < s.length && (s[i].isWhitespace() || s[i] == '"' || s[i] == '\'')) i++
        val start = i
        while (i < s.length && !s[i].isWhitespace() && s[i] != ';' && s[i] != '"' && s[i] != '\'' && s[i] != '>') {
            i++
        }
        return if (i > start) s.substring(start, i).trim() else null
    }

    private fun resolveCharsetOrNull(rawName: String): Charset? {
        val normalized = when (rawName.trim().lowercase(Locale.ROOT)) {
            "gb2312", "gbk", "x-gbk" -> "GB18030"
            "utf8" -> "UTF-8"
            else -> rawName.trim()
        }
        return try {
            Charset.forName(normalized)
        } catch (_: Exception) {
            null
        }
    }
}
