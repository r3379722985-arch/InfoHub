// FILE: KeywordRadar.kt
package com.infohub.app.core

import java.util.Locale
import kotlin.math.abs

data class KeywordRule(
    val id: Long = 0L,
    val keyword: String,
    val weight: Int,
    val isBlock: Boolean = false,
    val enabled: Boolean = true
)

data class RadarScoreResult(
    val score: Int,
    val blocked: Boolean,
    val matchedKeywords: List<String>
)

/**
 * Keyword radar scoring engine: positive weighting + negative/block filtering.
 * Uses linear case-insensitive matching with ASCII alphanumeric word boundaries
 * (zero regex ReDoS risk) and deduplicates case-insensitive equivalent rules.
 */
object KeywordRadar {

    const val HIGH_SCORE_THRESHOLD: Int = 4

    private class MergedRule(
        val originalKeyword: String,
        val normalizedKeyword: String,
        var weight: Int,
        var isBlock: Boolean
    )

    fun evaluate(title: String, summary: String, rules: List<KeywordRule>): RadarScoreResult {
        if (rules.isEmpty()) return RadarScoreResult(0, false, emptyList())

        val mergedRules = LinkedHashMap<String, MergedRule>()
        for (rule in rules) {
            if (!rule.enabled) continue
            val kw = rule.keyword.trim()
            if (kw.isEmpty()) continue
            val kwLower = kw.lowercase(Locale.ROOT)

            val existing = mergedRules[kwLower]
            if (existing == null) {
                mergedRules[kwLower] = MergedRule(
                    originalKeyword = kw,
                    normalizedKeyword = kwLower,
                    weight = rule.weight,
                    isBlock = rule.isBlock
                )
            } else {
                if (abs(rule.weight.toLong()) > abs(existing.weight.toLong())) {
                    existing.weight = rule.weight
                }
                if (rule.isBlock) {
                    existing.isBlock = true
                }
            }
        }

        if (mergedRules.isEmpty()) return RadarScoreResult(0, false, emptyList())

        val titleLower = title.lowercase(Locale.ROOT)
        val summaryLower = summary.lowercase(Locale.ROOT)

        var totalScore = 0
        var blocked = false
        val matched = ArrayList<String>()

        for (rule in mergedRules.values) {
            val inTitle = matchesKeyword(titleLower, rule.normalizedKeyword)
            val inSummary = !inTitle && matchesKeyword(summaryLower, rule.normalizedKeyword)
            if (inTitle || inSummary) {
                if (rule.isBlock) {
                    blocked = true
                }
                totalScore += rule.weight
                if (rule.weight > 0) {
                    matched.add(rule.originalKeyword)
                }
            }
        }

        return RadarScoreResult(
            score = totalScore,
            blocked = blocked,
            matchedKeywords = matched
        )
    }

    private fun isAsciiAlphaNum(c: Char): Boolean {
        return (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9')
    }

    private fun matchesKeyword(textLower: String, kwLower: String): Boolean {
        if (kwLower.isEmpty() || textLower.length < kwLower.length) return false
        val checkStart = isAsciiAlphaNum(kwLower[0])
        val checkEnd = isAsciiAlphaNum(kwLower[kwLower.length - 1])

        var fromIndex = 0
        val maxStart = textLower.length - kwLower.length
        while (fromIndex <= maxStart) {
            val idx = textLower.indexOf(kwLower, fromIndex)
            if (idx < 0) return false
            val endIdx = idx + kwLower.length
            val startOk = !checkStart || idx == 0 || !isAsciiAlphaNum(textLower[idx - 1])
            val endOk = !checkEnd || endIdx == textLower.length || !isAsciiAlphaNum(textLower[endIdx])
            if (startOk && endOk) return true
            fromIndex = idx + 1
        }
        return false
    }
}
