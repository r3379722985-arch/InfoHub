package com.infohub.app.core

import java.util.Locale

/**
 * CJK 2-gram pre-tokenizer for SQLite FTS5/FTS4, synchronized across write & query paths.
 * Single CJK character queries automatically fall back to LIKE ESCAPE '\'.
 */
object CjkTokenizer {

    fun isCjkChar(ch: Char): Boolean {
        val code = ch.code
        return (code in 0x4E00..0x9FFF) ||
            (code in 0x3400..0x4DBF) ||
            (code in 0xF900..0xFAFF) ||
            (code in 0x3040..0x30FF) ||
            (code in 0xAC00..0xD7AF)
    }

    fun tokenizeForFts(text: String): String {
        if (text.isBlank()) return ""
        val tokens = ArrayList<String>()
        val asciiBuf = StringBuilder()
        val cjkBuf = StringBuilder()

        fun flushAscii() {
            if (asciiBuf.isNotEmpty()) {
                tokens.add(asciiBuf.toString().lowercase(Locale.ROOT))
                asciiBuf.setLength(0)
            }
        }

        fun flushCjk() {
            if (cjkBuf.isEmpty()) return
            if (cjkBuf.length == 1) {
                tokens.add(cjkBuf.toString())
            } else {
                for (i in 0 until cjkBuf.length - 1) {
                    tokens.add(cjkBuf.substring(i, i + 2))
                }
            }
            cjkBuf.setLength(0)
        }

        for (ch in text) {
            when {
                isCjkChar(ch) -> {
                    flushAscii()
                    cjkBuf.append(ch)
                }
                ch.isLetterOrDigit() || ch == '_' -> {
                    flushCjk()
                    asciiBuf.append(ch)
                }
                else -> {
                    flushAscii()
                    flushCjk()
                }
            }
        }
        flushAscii()
        flushCjk()
        return tokens.joinToString(" ")
    }

    /**
     * Builds an FTS MATCH query string from user input.
     * Returns null when query is a single CJK character or has no valid FTS tokens,
     * signaling the caller to execute the LIKE ESCAPE '\' fallback.
     */
    fun buildFtsMatchQuery(rawQuery: String): String? {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) return null

        // Single CJK character must fall back to LIKE ESCAPE
        if (trimmed.length == 1 && isCjkChar(trimmed[0])) {
            return null
        }

        val tokens = tokenizeForFts(trimmed)
            .split(' ')
            .filter { it.isNotEmpty() }
            .distinct()

        if (tokens.isEmpty()) return null
        // If any token is a single CJK char, fall back to LIKE to ensure substring recall
        if (tokens.any { it.length == 1 && isCjkChar(it[0]) }) {
            return null
        }

        return tokens.joinToString(" AND ") { token ->
            val safe = token.replace("\"", "")
            "\"$safe\""
        }
    }

    fun escapeLikePattern(raw: String): String {
        val sb = StringBuilder(raw.length + 8)
        for (ch in raw) {
            when (ch) {
                '\\', '%', '_' -> {
                    sb.append('\\')
                    sb.append(ch)
                }
                else -> sb.append(ch)
            }
        }
        return "%$sb%"
    }
}
