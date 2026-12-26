package com.infohub.app.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.util.TypedValue
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.infohub.app.InfoHubApp
import com.infohub.app.R
import com.infohub.app.core.HighlightCodec
import com.infohub.app.core.HighlightColor
import com.infohub.app.core.TextHighlight
import com.infohub.app.data.ClipItem
import com.infohub.app.net.CancellationToken
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ClipDetailActivity : Activity() {

    private lateinit var app: InfoHubApp
    private var clipId: Long = -1L
    private var currentClip: ClipItem? = null
    private var currentHighlights: List<TextHighlight> = emptyList()
    private var aiToken: CancellationToken? = null

    private lateinit var tvTitle: TextView
    private lateinit var tvMeta: TextView
    private lateinit var tvBody: TextView
    private lateinit var etTags: EditText
    private lateinit var etNote: EditText
    private lateinit var btnStar: Button
    private lateinit var btnOpenOrigin: Button
    private lateinit var btnAiSummarize: Button
    private lateinit var llAiSummaryCard: LinearLayout
    private lateinit var tvAiSummary: TextView
    private lateinit var tvAiKeyPoints: TextView
    private lateinit var tvAiTags: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_clip_detail)
        app = application as InfoHubApp

        clipId = intent.getLongExtra(EXTRA_CLIP_ID, -1L)
        if (clipId <= 0L) {
            finish()
            return
        }

        tvTitle = findViewById(R.id.tvDetailTitle)
        tvMeta = findViewById(R.id.tvDetailMeta)
        tvBody = findViewById(R.id.tvDetailBody)
        etTags = findViewById(R.id.etDetailTags)
        etNote = findViewById(R.id.etDetailNote)
        btnStar = findViewById(R.id.btnDetailStar)
        btnOpenOrigin = findViewById(R.id.btnDetailOpenOrigin)
        btnAiSummarize = findViewById(R.id.btnDetailAiSummarize)
        llAiSummaryCard = findViewById(R.id.llAiSummaryCard)
        tvAiSummary = findViewById(R.id.tvAiSummary)
        tvAiKeyPoints = findViewById(R.id.tvAiKeyPoints)
        tvAiTags = findViewById(R.id.tvAiTags)

        findViewById<Button>(R.id.btnDetailBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnFontMinus).setOnClickListener { adjustFont(-2f) }
        findViewById<Button>(R.id.btnFontPlus).setOnClickListener { adjustFont(2f) }
        btnStar.setOnClickListener { toggleStar() }
        findViewById<Button>(R.id.btnDetailCopyMd).setOnClickListener { copyMarkdown() }
        btnOpenOrigin.setOnClickListener { openOrigin() }
        btnAiSummarize.setOnClickListener { runAiSummarize() }
        findViewById<Button>(R.id.btnHighlightYellow).setOnClickListener { addHighlight(HighlightColor.YELLOW) }
        findViewById<Button>(R.id.btnHighlightGreen).setOnClickListener { addHighlight(HighlightColor.GREEN) }
        findViewById<Button>(R.id.btnHighlightBlue).setOnClickListener { addHighlight(HighlightColor.BLUE) }
        findViewById<Button>(R.id.btnHighlightPink).setOnClickListener { addHighlight(HighlightColor.PINK) }
        findViewById<Button>(R.id.btnHighlightClear).setOnClickListener { clearHighlights() }
        findViewById<Button>(R.id.btnDetailSaveMeta).setOnClickListener { saveMeta() }
        findViewById<Button>(R.id.btnDetailWebhook).setOnClickListener { pushToWebhook() }
        findViewById<Button>(R.id.btnDetailDelete).setOnClickListener { deleteClip() }

        applyFontSize(app.settings.readerFontSp)
        loadClip()
    }

    override fun onDestroy() {
        super.onDestroy()
        aiToken?.cancel()
    }

    private fun loadClip() {
        val loaded = app.dbHelper.getClipById(clipId)
        if (loaded == null) {
            finish()
            return
        }
        val activeClip = if (!loaded.isRead) {
            app.dbHelper.updateClipMetaTransactional(
                clipId = loaded.id,
                tags = loaded.tags,
                note = loaded.note,
                isStarred = loaded.isStarred,
                isRead = true,
                updatedAt = System.currentTimeMillis()
            )
            loaded.copy(isRead = true)
        } else {
            loaded
        }
        currentClip = activeClip
        currentHighlights = app.dbHelper.getHighlightsForClip(activeClip.id)
        renderClip(activeClip)
    }

    private fun renderClip(clip: ClipItem) {
        tvTitle.text = clip.title
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
        val stats = getString(R.string.clip_stats_fmt, clip.wordCount, clip.readingMinutes)
        val urlLine = if (clip.url.isNotBlank()) "\n${clip.url}" else ""
        tvMeta.text = getString(R.string.detail_meta_fmt, sdf.format(Date(clip.createdAt)), stats, urlLine)
        renderBodyWithHighlights(clip.content, currentHighlights)
        renderAiCard(clip)
        etTags.setText(clip.tags)
        etNote.setText(clip.note)
        btnStar.text = getString(if (clip.isStarred) R.string.star_on else R.string.star_off)
        val hasHttpUrl = clip.url.startsWith("http://") || clip.url.startsWith("https://")
        btnOpenOrigin.visibility = if (hasHttpUrl) View.VISIBLE else View.GONE
    }

    private fun renderBodyWithHighlights(content: String, highlights: List<TextHighlight>) {
        if (highlights.isEmpty() || content.isEmpty()) {
            tvBody.text = content
            return
        }
        val spannable = SpannableString(content)
        val safe = HighlightCodec.sanitizeForText(highlights, content.length)
        for (hl in safe) {
            spannable.setSpan(
                BackgroundColorSpan(hl.color.argb),
                hl.startOffset,
                hl.endOffset,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        tvBody.text = spannable
    }

    private fun renderAiCard(clip: ClipItem) {
        if (clip.aiSummary.isBlank() && clip.aiKeyPoints.isBlank()) {
            llAiSummaryCard.visibility = View.GONE
            return
        }
        llAiSummaryCard.visibility = View.VISIBLE
        tvAiSummary.text = clip.aiSummary
        tvAiKeyPoints.text = clip.aiKeyPoints
        if (clip.aiTags.isNotBlank()) {
            tvAiTags.visibility = View.VISIBLE
            tvAiTags.text = getString(R.string.ai_tags_fmt, clip.aiTags)
        } else {
            tvAiTags.visibility = View.GONE
        }
    }

    private fun addHighlight(color: HighlightColor) {
        val clip = currentClip ?: return
        val text = clip.content
        if (text.isEmpty()) return

        val selStart = tvBody.selectionStart
        val selEnd = tvBody.selectionEnd
        val range = if (selStart >= 0 && selEnd >= 0 && selStart != selEnd) {
            HighlightCodec.clampRange(selStart, selEnd, text.length)
        } else {
            val firstBreak = text.indexOf('\n').let { if (it > 0) it else text.length }
            HighlightCodec.clampRange(0, minOf(firstBreak, 120), text.length)
        } ?: return

        val quote = text.substring(range.first, range.second).trim()
        val hl = TextHighlight(
            clipId = clip.id,
            startOffset = range.first,
            endOffset = range.second,
            color = color,
            quote = quote,
            createdAt = System.currentTimeMillis()
        )
        app.dbHelper.insertHighlight(hl)
        currentHighlights = app.dbHelper.getHighlightsForClip(clip.id)
        renderBodyWithHighlights(text, currentHighlights)
        Toast.makeText(this, R.string.hl_added_toast, Toast.LENGTH_SHORT).show()
    }

    private fun clearHighlights() {
        val clip = currentClip ?: return
        app.dbHelper.clearHighlightsForClip(clip.id)
        currentHighlights = emptyList()
        renderBodyWithHighlights(clip.content, emptyList())
        Toast.makeText(this, R.string.hl_cleared_toast, Toast.LENGTH_SHORT).show()
    }

    private fun runAiSummarize() {
        val clip = currentClip ?: return
        aiToken?.cancel()
        val token = CancellationToken()
        aiToken = token
        btnAiSummarize.isEnabled = false
        Toast.makeText(this, R.string.ai_summarizing_toast, Toast.LENGTH_SHORT).show()

        app.executor.execute {
            try {
                app.repository.summarizeClipWithAi(clip.id, token)
                val refreshed = app.dbHelper.getClipById(clip.id)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    btnAiSummarize.isEnabled = true
                    if (refreshed != null) {
                        currentClip = refreshed
                        renderClip(refreshed)
                    }
                    Toast.makeText(this, R.string.ai_summary_done_toast, Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    btnAiSummarize.isEnabled = true
                    Toast.makeText(
                        this,
                        getString(R.string.op_error_fmt, e.message ?: "AI 请求失败"),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun adjustFont(delta: Float) {
        val next = (app.settings.readerFontSp + delta).coerceIn(14f, 24f)
        app.settings.readerFontSp = next
        applyFontSize(next)
    }

    private fun applyFontSize(sizeSp: Float) {
        tvBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    }

    private fun toggleStar() {
        val clip = currentClip ?: return
        val nextStar = !clip.isStarred
        app.dbHelper.updateClipMetaTransactional(
            clipId = clip.id,
            tags = etTags.text.toString(),
            note = etNote.text.toString(),
            isStarred = nextStar,
            isRead = true,
            updatedAt = System.currentTimeMillis()
        )
        currentClip = clip.copy(isStarred = nextStar)
        btnStar.text = getString(if (nextStar) R.string.star_on else R.string.star_off)
    }

    private fun saveMeta() {
        val clip = currentClip ?: return
        val newTags = etTags.text.toString().trim()
        val newNote = etNote.text.toString().trim()
        app.dbHelper.updateClipMetaTransactional(
            clipId = clip.id,
            tags = newTags,
            note = newNote,
            isStarred = clip.isStarred,
            isRead = true,
            updatedAt = System.currentTimeMillis()
        )
        currentClip = clip.copy(tags = newTags, note = newNote)
        Toast.makeText(this, R.string.meta_saved_toast, Toast.LENGTH_SHORT).show()
    }

    private fun copyMarkdown() {
        val clip = currentClip ?: return
        val sb = StringBuilder()
        sb.append("# ").append(clip.title).append("\n\n")
        if (clip.url.isNotBlank()) sb.append("- 原文：").append(clip.url).append('\n')
        val tags = etTags.text.toString().trim()
        if (tags.isNotBlank()) sb.append("- 标签：").append(tags).append('\n')
        val note = etNote.text.toString().trim()
        if (note.isNotBlank()) sb.append("\n> 批注：").append(note).append('\n')
        if (clip.aiSummary.isNotBlank()) {
            sb.append("\n## AI 摘要\n\n").append(clip.aiSummary).append('\n')
            if (clip.aiKeyPoints.isNotBlank()) {
                sb.append('\n').append(clip.aiKeyPoints).append('\n')
            }
        }
        if (currentHighlights.isNotEmpty()) {
            sb.append("\n## 高亮摘录\n\n")
            for (hl in currentHighlights) {
                if (hl.quote.isNotBlank()) {
                    sb.append("- [").append(hl.color.label).append("] ").append(hl.quote).append('\n')
                }
            }
        }
        sb.append("\n").append(clip.content)

        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(clip.title, sb.toString()))
        Toast.makeText(this, R.string.md_copied_toast, Toast.LENGTH_SHORT).show()
    }

    private fun openOrigin() {
        val url = currentClip?.url.orEmpty()
        if (url.startsWith("http://") || url.startsWith("https://")) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
    }

    private fun pushToWebhook() {
        val clip = currentClip ?: return
        if (!app.settings.webhookEnabled || app.settings.webhookUrl.isBlank()) {
            Toast.makeText(this, R.string.webhook_not_configured, Toast.LENGTH_SHORT).show()
            return
        }
        val url = app.settings.webhookUrl
        val type = app.settings.webhookType
        val summary = buildString {
            if (clip.url.isNotBlank()) append(clip.url).append("\n")
            if (clip.aiSummary.isNotBlank()) append("AI摘要：").append(clip.aiSummary).append("\n")
            val note = etNote.text.toString().trim()
            if (note.isNotBlank()) append("批注：").append(note).append("\n")
            append(clip.content.take(400))
        }
        app.executor.execute {
            try {
                val ok = app.repository.webhookPusher.pushText(url, type, clip.title, summary)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val msg = if (ok) {
                            getString(R.string.webhook_pushed_toast)
                        } else {
                            getString(R.string.webhook_failed_toast, "HTTP 非 2xx")
                        }
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(
                            this,
                            getString(R.string.webhook_failed_toast, e.message ?: "网络异常"),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
    }

    private fun deleteClip() {
        app.dbHelper.deleteClipTransactional(clipId)
        finish()
    }

    companion object {
        const val EXTRA_CLIP_ID = "clip_id"
    }
}
