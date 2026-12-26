package com.infohub.app.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.TextView
import com.infohub.app.R
import com.infohub.app.data.ClipItem
import com.infohub.app.data.RadarItem
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SearchRowItem(
    val sourceLabel: String,
    val title: String,
    val snippet: String,
    val url: String,
    val meta: String,
    val isLocalClip: Boolean = false,
    val localClipId: Long = -1L,
    val feedCandidateUrl: String? = null
)

class RadarAdapter(
    private val context: Context,
    private val onQuickClip: (RadarItem) -> Unit
) : BaseAdapter() {

    private var items: List<RadarItem> = emptyList()
    private val sdf = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)

    fun submit(list: List<RadarItem>) {
        items = list
        notifyDataSetChanged()
    }

    override fun getCount(): Int = items.size
    override fun getItem(position: Int): RadarItem = items[position]
    override fun getItemId(position: Int): Long = items[position].id

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: LayoutInflater.from(context)
            .inflate(R.layout.item_radar_card, parent, false)
        val item = items[position]

        val tvSource = view.findViewById<TextView>(R.id.tvRadarSource)
        val tvCluster = view.findViewById<TextView>(R.id.tvRadarClusterBadge)
        val tvScore = view.findViewById<TextView>(R.id.tvRadarScore)
        val tvTitle = view.findViewById<TextView>(R.id.tvRadarTitle)
        val tvSummary = view.findViewById<TextView>(R.id.tvRadarSummary)
        val tvMeta = view.findViewById<TextView>(R.id.tvRadarMeta)
        val btnClip = view.findViewById<Button>(R.id.btnRadarQuickClip)

        tvSource.text = context.getString(R.string.radar_source_fmt, item.sourceName, item.groupName)
        if (item.clusterCount > 1) {
            tvCluster.visibility = View.VISIBLE
            tvCluster.text = context.getString(R.string.radar_cluster_fmt, item.clusterCount)
        } else {
            tvCluster.visibility = View.GONE
        }

        if (item.score > 0) {
            tvScore.visibility = View.VISIBLE
            tvScore.text = context.getString(R.string.radar_score_fmt, item.score)
        } else {
            tvScore.visibility = View.GONE
        }

        tvTitle.text = item.title
        tvTitle.alpha = if (item.isRead) 0.62f else 1.0f

        if (item.summary.isNotBlank()) {
            tvSummary.visibility = View.VISIBLE
            tvSummary.text = item.summary
        } else {
            tvSummary.visibility = View.GONE
        }

        val ts = if (item.publishedAt > 0L) item.publishedAt else item.fetchedAt
        val timeText = if (ts > 0L) sdf.format(Date(ts)) else ""
        tvMeta.text = if (item.matchedKeywords.isNotBlank()) {
            context.getString(R.string.radar_meta_kw_fmt, timeText, item.matchedKeywords)
        } else {
            timeText
        }

        btnClip.text = context.getString(
            if (item.isClipped) R.string.radar_item_clipped else R.string.radar_item_clip
        )
        btnClip.isEnabled = !item.isClipped
        btnClip.setOnClickListener { onQuickClip(item) }

        return view
    }
}

class ClipAdapter(private val context: Context) : BaseAdapter() {

    private var items: List<ClipItem> = emptyList()
    private val sdf = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)

    fun submit(list: List<ClipItem>) {
        items = list
        notifyDataSetChanged()
    }

    override fun getCount(): Int = items.size
    override fun getItem(position: Int): ClipItem = items[position]
    override fun getItemId(position: Int): Long = items[position].id

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: LayoutInflater.from(context)
            .inflate(R.layout.item_clip_card, parent, false)
        val item = items[position]

        val tvTitle = view.findViewById<TextView>(R.id.tvClipTitle)
        val tvStar = view.findViewById<TextView>(R.id.tvClipStarBadge)
        val tvPreview = view.findViewById<TextView>(R.id.tvClipPreview)
        val tvMeta = view.findViewById<TextView>(R.id.tvClipMeta)

        tvTitle.text = item.title
        tvTitle.alpha = if (item.isRead) 0.65f else 1.0f
        tvStar.visibility = if (item.isStarred) View.VISIBLE else View.GONE

        tvPreview.text = item.aiSummary.ifBlank {
            item.note.ifBlank { item.content.replace('\n', ' ').take(160) }
        }
        val stats = context.getString(R.string.clip_stats_fmt, item.wordCount, item.readingMinutes)
        val tagPart = if (item.tags.isNotBlank()) " · #${item.tags}" else ""
        val datePart = if (item.createdAt > 0L) " · ${sdf.format(Date(item.createdAt))}" else ""
        tvMeta.text = context.getString(R.string.clip_meta_full_fmt, stats, tagPart, datePart)

        return view
    }
}

class SearchAdapter(
    private val context: Context,
    private val onSaveClip: (SearchRowItem) -> Unit,
    private val onAddRadar: (SearchRowItem) -> Unit
) : BaseAdapter() {

    private var items: List<SearchRowItem> = emptyList()

    fun submit(list: List<SearchRowItem>) {
        items = list
        notifyDataSetChanged()
    }

    override fun getCount(): Int = items.size
    override fun getItem(position: Int): SearchRowItem = items[position]
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: LayoutInflater.from(context)
            .inflate(R.layout.item_search_card, parent, false)
        val item = items[position]

        val tvSource = view.findViewById<TextView>(R.id.tvSearchSource)
        val tvMeta = view.findViewById<TextView>(R.id.tvSearchMeta)
        val tvTitle = view.findViewById<TextView>(R.id.tvSearchTitle)
        val tvSnippet = view.findViewById<TextView>(R.id.tvSearchSnippet)
        val btnClip = view.findViewById<Button>(R.id.btnSearchToClip)
        val btnRadar = view.findViewById<Button>(R.id.btnSearchToRadar)

        tvSource.text = item.sourceLabel
        tvMeta.text = item.meta
        tvTitle.text = item.title
        tvSnippet.text = item.snippet

        val hasUrl = item.url.startsWith("http://") || item.url.startsWith("https://")
        btnClip.visibility = if (hasUrl && !item.isLocalClip) View.VISIBLE else View.GONE
        btnRadar.visibility = if (hasUrl && !item.isLocalClip) View.VISIBLE else View.GONE

        btnClip.setOnClickListener { onSaveClip(item) }
        btnRadar.setOnClickListener { onAddRadar(item) }
        return view
    }
}
