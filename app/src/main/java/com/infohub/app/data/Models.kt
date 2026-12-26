package com.infohub.app.data

import com.infohub.app.core.CircuitState

enum class SourceType(val code: String, val label: String) {
    FEED("FEED", "订阅源"),
    WEBPAGE("WEBPAGE", "网页监控"),
    JSON_LIST("JSON_LIST", "JSON规则"),
    HTML_LIST("HTML_LIST", "HTML规则");

    companion object {
        fun fromCode(code: String?): SourceType =
            entries.firstOrNull { it.code == code } ?: FEED
    }
}

data class InfoSource(
    val id: Long,
    val name: String,
    val url: String,
    val siteUrl: String,
    val groupName: String,
    val type: SourceType,
    val enabled: Boolean,
    val etag: String,
    val lastModified: String,
    val lastContentHash: String,
    val lastStatusCode: Int,
    val lastLatencyMs: Long,
    val notModifiedCount: Int,
    val consecutiveFailures: Int,
    val circuitState: CircuitState,
    val cooldownUntilWallMs: Long,
    val cooldownUntilElapsedMs: Long,
    val lastError: String,
    val lastCheckedAt: Long,
    val ruleConfig: String = ""
)

data class RadarItem(
    val id: Long,
    val sourceId: Long,
    val sourceName: String,
    val groupName: String,
    val guid: String,
    val title: String,
    val link: String,
    val normalizedUrl: String,
    val summary: String,
    val author: String,
    val publishedAt: Long,
    val fetchedAt: Long,
    val score: Int,
    val blocked: Boolean,
    val matchedKeywords: String,
    val isRead: Boolean,
    val isClipped: Boolean = false,
    val clusterRootId: Long = 0L,
    val clusterCount: Int = 1
)

data class ClipItem(
    val id: Long,
    val dedupKey: String,
    val title: String,
    val url: String,
    val content: String,
    val wordCount: Int,
    val readingMinutes: Int,
    val tags: String,
    val note: String,
    val isStarred: Boolean,
    val isRead: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
    val aiSummary: String = "",
    val aiKeyPoints: String = "",
    val aiTags: String = ""
)

data class PendingClip(
    val id: Long,
    val dedupKey: String,
    val rawTitle: String,
    val normalizedUrl: String,
    val rawText: String,
    val createdAt: Long
)

data class LocalSearchHit(
    val itemType: String,
    val itemId: Long,
    val title: String,
    val snippet: String,
    val url: String,
    val meta: String,
    val timestamp: Long
)

data class RefreshSummary(
    val totalSources: Int,
    val updatedCount: Int,
    val notModifiedCount: Int,
    val newItemsCount: Int,
    val failedCount: Int,
    val skippedCircuitCount: Int,
    val highScoreNewItems: List<RadarItem> = emptyList()
)
