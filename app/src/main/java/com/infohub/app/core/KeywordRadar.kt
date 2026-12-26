package com.infohub.app.core

import java.util.Locale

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
 * Uses linear case-insensitive substring matching (zero regex ReDoS risk).
 */
object KeywordRadar {

    const val HIGH_SCORE_THRESHOLD: Int = 4

    fun evaluate(title: String, summary: String, rules: List<KeywordRule>): RadarScoreResult {
        if (rules.isEmpty()) return RadarScoreResult(0, false, emptyList())
        val titleLower = title.lowercase(Locale.ROOT)
        val summaryLower = summary.lowercase(Locale.ROOT)

        var totalScore = 0
        var blocked = false
        val matched = ArrayList<String>()

        for (rule in rules) {
            if (!rule.enabled) continue
            val kw = rule.keyword.trim()
            if (kw.isEmpty()) continue
            val kwLower = kw.lowercase(Locale.ROOT)

            val inTitle = titleLower.contains(kwLower)
            val inSummary = !inTitle && summaryLower.contains(kwLower)
            if (inTitle || inSummary) {
                if (rule.isBlock) {
                    blocked = true
                }
                totalScore += rule.weight
                if (rule.weight > 0) {
                    matched.add(kw)
                }
            }
        }
        return RadarScoreResult(
            score = totalScore,
            blocked = blocked,
            matchedKeywords = matched.distinct()
        )
    }
}
