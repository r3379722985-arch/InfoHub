package com.infohub.app.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class BriefEntry(
    val title: String,
    val sourceName: String,
    val groupName: String,
    val link: String,
    val score: Int,
    val matchedKeywords: String,
    val clusterSize: Int = 1
)

/**
 * Generates topic-grouped "Today's Top 10 Brief" in clean Markdown for clipboard or Webhook delivery.
 */
object DailyBriefGenerator {

    fun generateMarkdown(
        entries: List<BriefEntry>,
        dateMs: Long = System.currentTimeMillis(),
        maxItems: Int = 10,
        groupByTopic: Boolean = true
    ): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
        val dateStr = sdf.format(Date(dateMs))
        val top = entries
            .sortedWith(compareByDescending<BriefEntry> { it.score }.thenByDescending { it.clusterSize })
            .take(maxItems)

        val sb = StringBuilder()
        sb.append("# 拾讯今日 Top ").append(maxItems).append(" 简报 (").append(dateStr).append(")\n\n")
        if (top.isEmpty()) {
            sb.append("今日暂无符合条件的情报条目。\n")
            return sb.toString()
        }

        if (groupByTopic) {
            val grouped = top.groupBy { it.groupName.ifBlank { "综合情报" } }
            var index = 1
            for ((topic, list) in grouped) {
                sb.append("## ").append(topic).append("\n\n")
                for (item in list) {
                    appendEntry(sb, index++, item)
                }
                sb.append('\n')
            }
        } else {
            for ((idx, item) in top.withIndex()) {
                appendEntry(sb, idx + 1, item)
            }
        }
        return sb.toString().trimEnd() + "\n"
    }

    private fun appendEntry(sb: StringBuilder, index: Int, item: BriefEntry) {
        sb.append(index).append(". **").append(item.title.trim()).append("**")
        val metaParts = ArrayList<String>()
        if (item.sourceName.isNotBlank()) metaParts.add(item.sourceName)
        if (item.clusterSize > 1) metaParts.add("${item.clusterSize}个源同时报道")
        if (item.score > 0) metaParts.add("+${item.score}分")
        if (item.matchedKeywords.isNotBlank()) metaParts.add(item.matchedKeywords)
        if (metaParts.isNotEmpty()) {
            sb.append("（").append(metaParts.joinToString(" · ")).append("）")
        }
        sb.append('\n')
        if (item.link.isNotBlank()) {
            sb.append("   ").append(item.link.trim()).append('\n')
        }
    }
}
