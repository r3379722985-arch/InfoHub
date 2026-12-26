package com.infohub.app.core

import java.util.Locale

/**
 * Hand-written linear-time HTML/XML entity decoder (zero backtracking regex).
 */
object HtmlEntityDecoder {

    private val NAMED_ENTITIES: Map<String, String> = mapOf(
        "amp" to "&",
        "lt" to "<",
        "gt" to ">",
        "quot" to "\"",
        "apos" to "'",
        "nbsp" to " ",
        "mdash" to "—",
        "ndash" to "–",
        "hellip" to "…",
        "copy" to "©",
        "reg" to "®",
        "trade" to "™",
        "ldquo" to "“",
        "rdquo" to "”",
        "lsquo" to "‘",
        "rsquo" to "’",
        "bull" to "•",
        "middot" to "·",
        "laquo" to "«",
        "raquo" to "»",
        "times" to "×",
        "divide" to "÷",
        "plusmn" to "±",
        "euro" to "€",
        "yen" to "¥",
        "pound" to "£",
        "cent" to "¢",
        "deg" to "°",
        "larr" to "←",
        "rarr" to "→",
        "uarr" to "↑",
        "darr" to "↓",
        "ensp" to " ",
        "emsp" to " ",
        "thinsp" to " ",
        "zwj" to "",
        "zwnj" to ""
    )

    fun decode(input: String): String {
        if (input.indexOf('&') < 0) return input
        val sb = StringBuilder(input.length)
        var i = 0
        val n = input.length
        while (i < n) {
            val c = input[i]
            if (c != '&') {
                sb.append(c)
                i++
                continue
            }
            val semi = findEntityEnd(input, i + 1)
            if (semi < 0) {
                sb.append(c)
                i++
                continue
            }
            val entity = input.substring(i + 1, semi)
            val decoded = decodeEntity(entity)
            if (decoded != null) {
                sb.append(decoded)
                i = semi + 1
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    private fun findEntityEnd(s: String, start: Int): Int {
        val maxEnd = minOf(s.length, start + 12)
        for (idx in start until maxEnd) {
            val ch = s[idx]
            if (ch == ';') return idx
            if (ch == '&' || ch.isWhitespace() || ch == '<') return -1
        }
        return -1
    }

    private fun decodeEntity(entity: String): String? {
        if (entity.isEmpty()) return null
        if (entity[0] == '#') {
            if (entity.length < 2) return null
            val codePoint = try {
                if (entity[1] == 'x' || entity[1] == 'X') {
                    entity.substring(2).toInt(16)
                } else {
                    entity.substring(1).toInt(10)
                }
            } catch (_: NumberFormatException) {
                return null
            }
            if (codePoint <= 0 || !Character.isValidCodePoint(codePoint)) return null
            return String(Character.toChars(codePoint))
        }
        return NAMED_ENTITIES[entity] ?: NAMED_ENTITIES[entity.lowercase(Locale.ROOT)]
    }
}
