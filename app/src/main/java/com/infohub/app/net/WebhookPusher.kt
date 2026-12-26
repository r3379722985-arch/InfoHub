package com.infohub.app.net

import com.infohub.app.core.MiniJson

enum class WebhookType(val label: String) {
    FEISHU("飞书"),
    DINGTALK("钉钉"),
    WECOM("企业微信");

    companion object {
        fun fromName(name: String): WebhookType =
            entries.firstOrNull { it.name == name } ?: FEISHU
    }
}

/**
 * Optional Feishu / DingTalk / WeCom Webhook pusher (disabled by default in settings).
 * All requests go through SafeHttpClient with SSRFGuard validation.
 */
class WebhookPusher(private val httpClient: SafeHttpClient) {

    fun pushText(webhookUrl: String, type: WebhookType, title: String, content: String): Boolean {
        val textBody = if (title.isNotBlank()) "$title\n$content" else content
        val payload: Map<String, Any> = when (type) {
            WebhookType.FEISHU -> mapOf(
                "msg_type" to "text",
                "content" to mapOf("text" to textBody)
            )
            WebhookType.DINGTALK, WebhookType.WECOM -> mapOf(
                "msgtype" to "text",
                "text" to mapOf("content" to textBody)
            )
        }
        val json = MiniJson.stringify(payload)
        val resp = httpClient.postJson(url = webhookUrl.trim(), jsonBody = json)
        return resp.isSuccess
    }
}
