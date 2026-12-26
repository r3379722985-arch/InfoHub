package com.infohub.app.data

import android.content.Context
import android.content.SharedPreferences
import com.infohub.app.net.WebhookType

class AppSettings(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    var jinaFallbackEnabled: Boolean
        get() = prefs.getBoolean(KEY_JINA_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_JINA_ENABLED, value).apply()

    var searxngUrl: String
        get() = prefs.getString(KEY_SEARXNG_URL, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SEARXNG_URL, value.trim()).apply()

    var webhookEnabled: Boolean
        get() = prefs.getBoolean(KEY_WEBHOOK_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_WEBHOOK_ENABLED, value).apply()

    var webhookType: WebhookType
        get() = WebhookType.fromName(prefs.getString(KEY_WEBHOOK_TYPE, WebhookType.FEISHU.name).orEmpty())
        set(value) = prefs.edit().putString(KEY_WEBHOOK_TYPE, value.name).apply()

    var webhookUrl: String
        get() = prefs.getString(KEY_WEBHOOK_URL, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_WEBHOOK_URL, value.trim()).apply()

    var readerFontSp: Float
        get() = prefs.getFloat(KEY_READER_FONT_SP, 16f).coerceIn(14f, 24f)
        set(value) = prefs.edit().putFloat(KEY_READER_FONT_SP, value.coerceIn(14f, 24f)).apply()

    var radarHighScoreOnly: Boolean
        get() = prefs.getBoolean(KEY_RADAR_HIGH_SCORE_ONLY, false)
        set(value) = prefs.edit().putBoolean(KEY_RADAR_HIGH_SCORE_ONLY, value).apply()

    var radarCollapseDuplicates: Boolean
        get() = prefs.getBoolean(KEY_RADAR_COLLAPSE_DUP, true)
        set(value) = prefs.edit().putBoolean(KEY_RADAR_COLLAPSE_DUP, value).apply()

    // Scheduled patrol interval in hours: 0 = OFF, 1, 3, 6
    var patrolIntervalHours: Int
        get() = prefs.getInt(KEY_PATROL_HOURS, 0)
        set(value) = prefs.edit().putInt(KEY_PATROL_HOURS, value).apply()

    // Optional OpenAI-compatible AI settings (OFF by default; API Key stored in SecureKeyStore)
    var aiEnabled: Boolean
        get() = prefs.getBoolean(KEY_AI_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_AI_ENABLED, value).apply()

    var aiBaseUrl: String
        get() = prefs.getString(KEY_AI_BASE_URL, "https://api.deepseek.com/v1").orEmpty()
        set(value) = prefs.edit().putString(KEY_AI_BASE_URL, value.trim()).apply()

    var aiModel: String
        get() = prefs.getString(KEY_AI_MODEL, "deepseek-chat").orEmpty()
        set(value) = prefs.edit().putString(KEY_AI_MODEL, value.trim()).apply()

    var aiAllowLan: Boolean
        get() = prefs.getBoolean(KEY_AI_ALLOW_LAN, false)
        set(value) = prefs.edit().putBoolean(KEY_AI_ALLOW_LAN, value).apply()

    companion object {
        private const val PREF_NAME = "infohub_settings"
        private const val KEY_JINA_ENABLED = "jina_fallback_enabled"
        private const val KEY_SEARXNG_URL = "searxng_url"
        private const val KEY_WEBHOOK_ENABLED = "webhook_enabled"
        private const val KEY_WEBHOOK_TYPE = "webhook_type"
        private const val KEY_WEBHOOK_URL = "webhook_url"
        private const val KEY_READER_FONT_SP = "reader_font_sp"
        private const val KEY_RADAR_HIGH_SCORE_ONLY = "radar_high_score_only"
        private const val KEY_RADAR_COLLAPSE_DUP = "radar_collapse_duplicates"
        private const val KEY_PATROL_HOURS = "patrol_interval_hours"
        private const val KEY_AI_ENABLED = "ai_enabled"
        private const val KEY_AI_BASE_URL = "ai_base_url"
        private const val KEY_AI_MODEL = "ai_model"
        private const val KEY_AI_ALLOW_LAN = "ai_allow_lan"
    }
}
