package com.infohub.app.core

import java.util.Locale

enum class HighlightColor(val label: String, val argb: Int) {
    YELLOW("黄", 0x66FDE047),
    GREEN("绿", 0x6686EFAC),
    BLUE("蓝", 0x6693C5FD),
    PINK("粉", 0x66F9A8D4);

    companion object {
        fun fromName(name: String?): HighlightColor {
            val upper = name?.trim()?.uppercase(Locale.ROOT).orEmpty()
            return entries.firstOrNull { it.name == upper } ?: YELLOW
        }
    }
}

data class TextHighlight(
    val id: Long = 0L,
    val clipId: Long = 0L,
    val startOffset: Int,
    val endOffset: Int,
    val color: HighlightColor,
    val quote: String = "",
    val createdAt: Long = 0L
)

/**
 * Multi-color highlight range validator & JSON serializer/deserializer with bounds clamping.
 */
object HighlightCodec {

    fun clampRange(start: Int, end: Int, textLength: Int): Pair<Int, Int>? {
        if (textLength <= 0) return null
        val low = minOf(start, end).coerceIn(0, textLength)
        val high = maxOf(start, end).coerceIn(0, textLength)
        return if (high > low) Pair(low, high) else null
    }

    fun sanitizeForText(highlights: List<TextHighlight>, textLength: Int): List<TextHighlight> {
        if (textLength <= 0 || highlights.isEmpty()) return emptyList()
        val out = ArrayList<TextHighlight>(highlights.size)
        for (h in highlights) {
            val range = clampRange(h.startOffset, h.endOffset, textLength) ?: continue
            out.add(h.copy(startOffset = range.first, endOffset = range.second))
        }
        return out
    }

    fun serialize(highlights: List<TextHighlight>): String {
        val list = highlights.map { h ->
            mapOf(
                "start" to h.startOffset,
                "end" to h.endOffset,
                "color" to h.color.name,
                "quote" to h.quote,
                "createdAt" to h.createdAt
            )
        }
        return MiniJson.stringify(list)
    }

    fun deserialize(json: String, clipId: Long = 0L): List<TextHighlight> {
        if (json.isBlank()) return emptyList()
        val arr = MiniJson.parseArray(json)
        val out = ArrayList<TextHighlight>(arr.size)
        for (entry in arr) {
            val obj = entry as? Map<*, *> ?: continue
            val start = (obj["start"] as? Number)?.toInt() ?: continue
            val end = (obj["end"] as? Number)?.toInt() ?: continue
            if (start < 0 || end <= start) continue
            val color = HighlightColor.fromName(obj["color"] as? String)
            val quote = (obj["quote"] as? String).orEmpty()
            val createdAt = (obj["createdAt"] as? Number)?.toLong() ?: 0L
            out.add(
                TextHighlight(
                    clipId = clipId,
                    startOffset = start,
                    endOffset = end,
                    color = color,
                    quote = quote,
                    createdAt = createdAt
                )
            )
        }
        return out
    }
}
