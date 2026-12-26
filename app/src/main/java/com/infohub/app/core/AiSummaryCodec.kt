package com.infohub.app.core

data class AiSummaryResult(
    val summary: String,
    val keyPoints: List<String>,
    val tags: List<String>
)

/**
 * Pure-Kotlin OpenAI-compatible Chat Completions request builder and tolerant response parser.
 * Handles raw JSON, Markdown ```json ... ``` fenced blocks, and prose-wrapped JSON gracefully.
 */
object AiSummaryCodec {

    private const val MAX_CONTENT_CHARS = 6000

    fun buildChatCompletionsRequest(model: String, title: String, content: String): String {
        val clippedContent = content.trim().take(MAX_CONTENT_CHARS)
        val systemPrompt = "你是信息提炼助手。请严格输出 JSON 对象，不要包含多余说明，字段为：" +
            "summary（3句话中文摘要字符串）、keyPoints（3条核心要点的字符串数组）、tags（3到5个简短中文或英文标签字符串数组）。"
        val userPrompt = "标题：$title\n\n正文：\n$clippedContent"

        val payload = mapOf(
            "model" to model.trim(),
            "temperature" to 0.2,
            "messages" to listOf(
                mapOf("role" to "system", "content" to systemPrompt),
                mapOf("role" to "user", "content" to userPrompt)
            )
        )
        return MiniJson.stringify(payload)
    }

    fun buildEndpointUrl(baseUrl: String): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        return if (trimmed.endsWith("/chat/completions")) {
            trimmed
        } else {
            "$trimmed/chat/completions"
        }
    }

    fun parseChatCompletionsResponse(rawResponseJson: String): AiSummaryResult {
        val root = MiniJson.parseObject(rawResponseJson)
        val choices = root["choices"] as? List<*>
        val first = choices?.firstOrNull() as? Map<*, *>
        val message = first?.get("message") as? Map<*, *>
        val rawContent = (message?.get("content") as? String)?.trim().orEmpty()
        if (rawContent.isEmpty()) {
            throw IllegalStateException("AI 响应中未包含有效内容")
        }
        return parseModelContent(rawContent)
    }

    fun parseModelContent(rawContent: String): AiSummaryResult {
        val jsonCandidate = extractJsonObject(rawContent)
        if (jsonCandidate != null) {
            val obj = MiniJson.parseObject(jsonCandidate)
            val summary = (obj["summary"] as? String)?.trim().orEmpty()
            val keyPoints = ((obj["keyPoints"] as? List<*>) ?: (obj["key_points"] as? List<*>))
                ?.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
                ?.take(5)
                ?: emptyList()
            val tags = (obj["tags"] as? List<*>)
                ?.mapNotNull { it?.toString()?.trim()?.trimStart('#')?.takeIf { s -> s.isNotEmpty() } }
                ?.distinct()
                ?.take(6)
                ?: emptyList()
            if (summary.isNotBlank() || keyPoints.isNotEmpty()) {
                return AiSummaryResult(
                    summary = summary.ifBlank { keyPoints.joinToString("；") },
                    keyPoints = keyPoints,
                    tags = tags
                )
            }
        }

        // Graceful fallback when a model returns plain Markdown/text instead of JSON
        val lines = rawContent.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val fallbackSummary = lines.take(3).joinToString(" ")
        return AiSummaryResult(
            summary = fallbackSummary.take(600),
            keyPoints = lines.drop(1).take(3),
            tags = emptyList()
        )
    }

    internal fun extractJsonObject(text: String): String? {
        var cleaned = text.trim()
        // Strip Markdown fenced code block ```json ... ``` or ``` ... ```
        val fenceStart = cleaned.indexOf("```")
        if (fenceStart >= 0) {
            val lineEnd = cleaned.indexOf('\n', fenceStart + 3)
            val fenceEnd = cleaned.lastIndexOf("```")
            if (lineEnd >= 0 && fenceEnd > lineEnd) {
                cleaned = cleaned.substring(lineEnd + 1, fenceEnd).trim()
            }
        }
        val firstBrace = cleaned.indexOf('{')
        val lastBrace = cleaned.lastIndexOf('}')
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            return cleaned.substring(firstBrace, lastBrace + 1)
        }
        return null
    }
}
