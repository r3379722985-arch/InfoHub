package com.infohub.app.net

import com.infohub.app.core.AiSummaryCodec
import com.infohub.app.core.AiSummaryResult
import com.infohub.app.core.CharsetSniffer
import com.infohub.app.core.SSRFBlockedException
import java.io.IOException
import java.util.Locale

/**
 * OpenAI-compatible AI summary client:
 * - Dedicated timeouts: connect 10s / read 45s, response body capped at 512KB.
 * - Enforces HTTPS + SSRF guard by default; optional LAN/local toggle still blocks 169.254.169.254.
 * - Supports immediate socket disconnect on page exit via CancellationToken.
 * - Never includes API keys or Authorization headers in error messages or logs.
 */
class AiClient(private val httpClient: SafeHttpClient) {

    fun summarize(
        baseUrl: String,
        apiKey: String,
        model: String,
        title: String,
        content: String,
        allowLanEndpoint: Boolean,
        cancellationToken: CancellationToken? = null
    ): AiSummaryResult {
        val endpoint = AiSummaryCodec.buildEndpointUrl(baseUrl)
        val lower = endpoint.lowercase(Locale.ROOT)
        if (!allowLanEndpoint && !lower.startsWith("https://")) {
            throw SSRFBlockedException("默认要求 HTTPS 端点；如需本地端点请先开启「允许局域网/本机 AI 端点」")
        }
        if (apiKey.isBlank()) {
            throw IllegalStateException("未配置 AI API Key")
        }
        val effectiveModel = model.trim().ifBlank { "deepseek-chat" }
        val requestJson = AiSummaryCodec.buildChatCompletionsRequest(effectiveModel, title, content)

        val resp = try {
            httpClient.postJson(
                url = endpoint,
                jsonBody = requestJson,
                maxBytes = AI_MAX_RESPONSE_BYTES,
                extraHeaders = mapOf("Authorization" to "Bearer ${apiKey.trim()}"),
                cancellationToken = cancellationToken,
                connectTimeoutMs = AI_CONNECT_TIMEOUT_MS,
                readTimeoutMs = AI_READ_TIMEOUT_MS,
                allowPrivateLan = allowLanEndpoint
            )
        } catch (e: SSRFBlockedException) {
            throw e
        } catch (e: IOException) {
            throw IOException(sanitizeError(e.message, apiKey))
        }

        if (!resp.isSuccess) {
            throw IOException("AI 服务返回 HTTP ${resp.statusCode}")
        }
        val bodyText = CharsetSniffer.decode(resp.body, resp.contentType)
        return AiSummaryCodec.parseChatCompletionsResponse(bodyText)
    }

    private fun sanitizeError(raw: String?, secret: String): String {
        val msg = raw ?: "AI 请求失败"
        return if (secret.isNotBlank() && msg.contains(secret)) {
            "AI 请求异常（敏感信息已脱敏）"
        } else {
            msg
        }
    }

    companion object {
        const val AI_CONNECT_TIMEOUT_MS: Int = 10_000
        const val AI_READ_TIMEOUT_MS: Int = 45_000
        const val AI_MAX_RESPONSE_BYTES: Long = 512L * 1024L
    }
}
