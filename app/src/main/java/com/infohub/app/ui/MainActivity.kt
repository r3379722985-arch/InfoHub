package com.infohub.app.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.infohub.app.InfoHubApp
import com.infohub.app.R
import com.infohub.app.core.BoundedInputStream
import com.infohub.app.core.CharsetSniffer
import com.infohub.app.core.CircuitState
import com.infohub.app.core.CustomRuleParser
import com.infohub.app.core.HtmlListRule
import com.infohub.app.core.JsonListRule
import com.infohub.app.core.KeywordRule
import com.infohub.app.data.InfoSource
import com.infohub.app.data.RadarItem
import com.infohub.app.data.SourceType
import com.infohub.app.net.CancellationToken
import com.infohub.app.net.WebhookType
import com.infohub.app.service.NotificationHelper
import com.infohub.app.service.RadarPatrolScheduler
import com.infohub.app.widget.InfoHubWidgetProvider
import java.nio.charset.StandardCharsets
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var app: InfoHubApp

    // Header & Bottom Nav
    private lateinit var tvHeaderTitle: TextView
    private lateinit var btnHeaderAction: Button
    private lateinit var navTabRadar: TextView
    private lateinit var navTabClips: TextView
    private lateinit var navTabSearch: TextView
    private lateinit var navTabSettings: TextView

    // Tab Containers
    private lateinit var tabRadar: View
    private lateinit var tabClips: View
    private lateinit var tabSearch: View
    private lateinit var tabSettings: View

    // Tab 1: Radar
    private lateinit var spinnerRadarGroup: Spinner
    private lateinit var cbHighScoreOnly: CheckBox
    private lateinit var cbCollapseDuplicates: CheckBox
    private lateinit var tvRadarStatus: TextView
    private lateinit var lvRadar: ListView
    private lateinit var tvRadarEmpty: TextView
    private lateinit var radarAdapter: RadarAdapter
    private var radarGroups: List<String> = emptyList()
    private var selectedGroup: String? = null
    private var radarRefreshToken: CancellationToken? = null

    // Tab 2: Clips
    private lateinit var cbClipsStarred: CheckBox
    private lateinit var cbClipsUnread: CheckBox
    private lateinit var lvClips: ListView
    private lateinit var tvClipsEmpty: TextView
    private lateinit var clipAdapter: ClipAdapter

    // Tab 3: Search
    private lateinit var etSearchQuery: EditText
    private lateinit var tvSearchStatus: TextView
    private lateinit var lvSearch: ListView
    private lateinit var tvSearchEmpty: TextView
    private lateinit var searchAdapter: SearchAdapter
    private var searchToken: CancellationToken? = null

    // Tab 4: Settings & Health
    private lateinit var llSourceHealthList: LinearLayout
    private lateinit var llKeywordRulesList: LinearLayout
    private lateinit var spinnerPatrolInterval: Spinner
    private lateinit var tvNotifStatus: TextView
    private lateinit var btnRequestNotifPerm: Button
    private lateinit var swAiEnabled: Switch
    private lateinit var etAiBaseUrl: EditText
    private lateinit var etAiModel: EditText
    private lateinit var etAiApiKey: EditText
    private lateinit var tvAiKeyStatus: TextView
    private lateinit var swAiAllowLan: Switch
    private lateinit var swJinaFallback: Switch
    private lateinit var etSearxngUrl: EditText
    private lateinit var swWebhookEnabled: Switch
    private lateinit var spinnerWebhookType: Spinner
    private lateinit var etWebhookUrl: EditText

    private val patrolHoursOptions = intArrayOf(0, 1, 3, 6)
    private var activeTab = TAB_RADAR

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        app = application as InfoHubApp

        bindViews()
        setupListeners()
        selectTab(TAB_RADAR)
        loadAllTabData()

        // Consume initial ACTION_SEND / ACTION_PROCESS_TEXT if launched from share sheet
        handleIncomingIntent(intent)
        // Drain any pending clips persisted before a prior process kill
        drainPendingClipsAsync()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Must update stored intent first to avoid stale extras on recreation
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshClipsList()
        refreshRadarList()
        refreshNotifStatusUi()
    }

    override fun onDestroy() {
        super.onDestroy()
        radarRefreshToken?.cancel()
        searchToken?.cancel()
    }

    private fun bindViews() {
        tvHeaderTitle = findViewById(R.id.tvHeaderTitle)
        btnHeaderAction = findViewById(R.id.btnHeaderAction)
        navTabRadar = findViewById(R.id.navTabRadar)
        navTabClips = findViewById(R.id.navTabClips)
        navTabSearch = findViewById(R.id.navTabSearch)
        navTabSettings = findViewById(R.id.navTabSettings)

        tabRadar = findViewById(R.id.tabContainerRadar)
        tabClips = findViewById(R.id.tabContainerClips)
        tabSearch = findViewById(R.id.tabContainerSearch)
        tabSettings = findViewById(R.id.tabContainerSettings)

        spinnerRadarGroup = findViewById(R.id.spinnerRadarGroup)
        cbHighScoreOnly = findViewById(R.id.cbHighScoreOnly)
        cbCollapseDuplicates = findViewById(R.id.cbCollapseDuplicates)
        tvRadarStatus = findViewById(R.id.tvRadarStatus)
        lvRadar = findViewById(R.id.lvRadar)
        tvRadarEmpty = findViewById(R.id.tvRadarEmpty)

        cbClipsStarred = findViewById(R.id.cbClipsStarred)
        cbClipsUnread = findViewById(R.id.cbClipsUnread)
        lvClips = findViewById(R.id.lvClips)
        tvClipsEmpty = findViewById(R.id.tvClipsEmpty)

        etSearchQuery = findViewById(R.id.etSearchQuery)
        tvSearchStatus = findViewById(R.id.tvSearchStatus)
        lvSearch = findViewById(R.id.lvSearch)
        tvSearchEmpty = findViewById(R.id.tvSearchEmpty)

        llSourceHealthList = findViewById(R.id.llSourceHealthList)
        llKeywordRulesList = findViewById(R.id.llKeywordRulesList)
        spinnerPatrolInterval = findViewById(R.id.spinnerPatrolInterval)
        tvNotifStatus = findViewById(R.id.tvNotifStatus)
        btnRequestNotifPerm = findViewById(R.id.btnRequestNotifPerm)
        swAiEnabled = findViewById(R.id.swAiEnabled)
        etAiBaseUrl = findViewById(R.id.etAiBaseUrl)
        etAiModel = findViewById(R.id.etAiModel)
        etAiApiKey = findViewById(R.id.etAiApiKey)
        tvAiKeyStatus = findViewById(R.id.tvAiKeyStatus)
        swAiAllowLan = findViewById(R.id.swAiAllowLan)
        swJinaFallback = findViewById(R.id.swJinaFallback)
        etSearxngUrl = findViewById(R.id.etSearxngUrl)
        swWebhookEnabled = findViewById(R.id.swWebhookEnabled)
        spinnerWebhookType = findViewById(R.id.spinnerWebhookType)
        etWebhookUrl = findViewById(R.id.etWebhookUrl)

        radarAdapter = RadarAdapter(this) { item -> quickClipRadarItem(item) }
        lvRadar.adapter = radarAdapter

        clipAdapter = ClipAdapter(this)
        lvClips.adapter = clipAdapter

        searchAdapter = SearchAdapter(
            context = this,
            onSaveClip = { hit -> clipUrlAsync(hit.url, hit.title, hit.sourceLabel) },
            onAddRadar = { hit ->
                val target = hit.feedCandidateUrl ?: hit.url
                showAddSourceDialog(prefillUrl = target, prefillName = hit.title)
            }
        )
        lvSearch.adapter = searchAdapter
    }

    private fun setupListeners() {
        navTabRadar.setOnClickListener { selectTab(TAB_RADAR) }
        navTabClips.setOnClickListener { selectTab(TAB_CLIPS) }
        navTabSearch.setOnClickListener { selectTab(TAB_SEARCH) }
        navTabSettings.setOnClickListener { selectTab(TAB_SETTINGS) }

        btnHeaderAction.setOnClickListener {
            if (radarRefreshToken != null) {
                radarRefreshToken?.cancel()
                radarRefreshToken = null
                btnHeaderAction.text = getString(R.string.btn_refresh_all)
                tvRadarStatus.visibility = View.GONE
            } else {
                startRefreshAllSources()
            }
        }

        // Tab 1: Radar
        cbHighScoreOnly.isChecked = app.settings.radarHighScoreOnly
        cbHighScoreOnly.setOnCheckedChangeListener { _, checked ->
            app.settings.radarHighScoreOnly = checked
            refreshRadarList()
        }
        cbCollapseDuplicates.isChecked = app.settings.radarCollapseDuplicates
        cbCollapseDuplicates.setOnCheckedChangeListener { _, checked ->
            app.settings.radarCollapseDuplicates = checked
            refreshRadarList()
        }
        findViewById<Button>(R.id.btnAddSourceQuick).setOnClickListener { showAddSourceDialog() }
        findViewById<Button>(R.id.btnCopyDigest).setOnClickListener { showDailyBriefDialog() }

        spinnerRadarGroup.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                selectedGroup = if (position <= 0) null else radarGroups.getOrNull(position)
                refreshRadarList()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                selectedGroup = null
            }
        }

        lvRadar.setOnItemClickListener { _, _, position, _ ->
            val item = radarAdapter.getItem(position)
            app.dbHelper.markRadarItemRead(item.id, true)
            refreshRadarList()
            if (item.link.startsWith("http://") || item.link.startsWith("https://")) {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.link)))
            }
        }

        // Tab 2: Clips
        findViewById<Button>(R.id.btnClipClipboard).setOnClickListener { clipFromClipboard() }
        findViewById<Button>(R.id.btnClipUrl).setOnClickListener { showClipUrlDialog() }
        findViewById<Button>(R.id.btnQuickNote).setOnClickListener { showQuickNoteDialog() }
        cbClipsStarred.setOnCheckedChangeListener { _, _ -> refreshClipsList() }
        cbClipsUnread.setOnCheckedChangeListener { _, _ -> refreshClipsList() }

        lvClips.setOnItemClickListener { _, _, position, _ ->
            val clip = clipAdapter.getItem(position)
            val detail = Intent(this, ClipDetailActivity::class.java)
            detail.putExtra(ClipDetailActivity.EXTRA_CLIP_ID, clip.id)
            startActivity(detail)
        }

        // Tab 3: Search
        findViewById<Button>(R.id.btnSearchLocal).setOnClickListener { runLocalSearch() }
        findViewById<Button>(R.id.btnSearchRemote).setOnClickListener { runRemoteSearch() }
        etSearchQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                runLocalSearch()
                true
            } else {
                false
            }
        }
        lvSearch.setOnItemClickListener { _, _, position, _ ->
            val row = searchAdapter.getItem(position)
            if (row.isLocalClip && row.localClipId > 0L) {
                val detail = Intent(this, ClipDetailActivity::class.java)
                detail.putExtra(ClipDetailActivity.EXTRA_CLIP_ID, row.localClipId)
                startActivity(detail)
            } else if (row.url.startsWith("http://") || row.url.startsWith("https://")) {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(row.url)))
            }
        }

        // Tab 4: Sources & Settings
        findViewById<Button>(R.id.btnSettingsAddSource).setOnClickListener { showAddSourceDialog() }
        findViewById<Button>(R.id.btnAddKeywordRule).setOnClickListener { showAddKeywordRuleDialog() }

        val patrolLabels = listOf(
            getString(R.string.patrol_off),
            getString(R.string.patrol_1h),
            getString(R.string.patrol_3h),
            getString(R.string.patrol_6h)
        )
        spinnerPatrolInterval.adapter =
            ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, patrolLabels)
        btnRequestNotifPerm.setOnClickListener { requestNotificationPermissionIfNeeded() }

        findViewById<Button>(R.id.btnImportOpml).setOnClickListener {
            launchOpenDocument(REQ_IMPORT_OPML, arrayOf("text/xml", "application/xml", "text/x-opml", "*/*"))
        }
        findViewById<Button>(R.id.btnExportOpml).setOnClickListener {
            launchCreateDocument(REQ_EXPORT_OPML, "text/xml", "infohub_feeds.opml")
        }
        findViewById<Button>(R.id.btnExportClipsMd).setOnClickListener {
            launchCreateDocument(REQ_EXPORT_MD, "text/markdown", "infohub_clips.md")
        }
        findViewById<Button>(R.id.btnBackupJson).setOnClickListener {
            launchCreateDocument(REQ_BACKUP_JSON, "application/json", "infohub_backup.json")
        }
        findViewById<Button>(R.id.btnRestoreJson).setOnClickListener {
            launchOpenDocument(REQ_RESTORE_JSON, arrayOf("application/json", "text/plain", "*/*"))
        }

        val webhookTypes = WebhookType.entries.map { it.label }
        spinnerWebhookType.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, webhookTypes)
        findViewById<Button>(R.id.btnSaveSettings).setOnClickListener { saveSettings() }
    }

    private fun selectTab(tab: Int) {
        activeTab = tab
        tabRadar.visibility = if (tab == TAB_RADAR) View.VISIBLE else View.GONE
        tabClips.visibility = if (tab == TAB_CLIPS) View.VISIBLE else View.GONE
        tabSearch.visibility = if (tab == TAB_SEARCH) View.VISIBLE else View.GONE
        tabSettings.visibility = if (tab == TAB_SETTINGS) View.VISIBLE else View.GONE
        btnHeaderAction.visibility = if (tab == TAB_RADAR) View.VISIBLE else View.GONE

        tvHeaderTitle.text = when (tab) {
            TAB_RADAR -> getString(R.string.app_name)
            TAB_CLIPS -> getString(R.string.tab_clips)
            TAB_SEARCH -> getString(R.string.tab_search)
            else -> getString(R.string.tab_settings)
        }

        val activeColor = getColor(R.color.accent_primary)
        val mutedColor = getColor(R.color.text_muted)
        navTabRadar.setTextColor(if (tab == TAB_RADAR) activeColor else mutedColor)
        navTabClips.setTextColor(if (tab == TAB_CLIPS) activeColor else mutedColor)
        navTabSearch.setTextColor(if (tab == TAB_SEARCH) activeColor else mutedColor)
        navTabSettings.setTextColor(if (tab == TAB_SETTINGS) activeColor else mutedColor)

        if (tab == TAB_SETTINGS) {
            refreshSettingsTab()
        } else if (tab == TAB_CLIPS) {
            refreshClipsList()
        } else if (tab == TAB_RADAR) {
            refreshRadarList()
        }
    }

    private fun loadAllTabData() {
        refreshRadarGroups()
        refreshRadarList()
        refreshClipsList()
        refreshSettingsTab()
    }

    // ---- Incoming ACTION_SEND & ACTION_PROCESS_TEXT (Idempotent + No Duplicate on Recreate) ----

    private fun handleIncomingIntent(incoming: Intent?) {
        if (incoming == null) return
        val action = incoming.action ?: return
        var textToClip: String? = null
        var subject: String? = null

        when (action) {
            Intent.ACTION_SEND -> {
                if (incoming.type?.startsWith("text/") == true) {
                    textToClip = incoming.getStringExtra(Intent.EXTRA_TEXT)
                    subject = incoming.getStringExtra(Intent.EXTRA_SUBJECT)
                    incoming.removeExtra(Intent.EXTRA_TEXT)
                    incoming.removeExtra(Intent.EXTRA_SUBJECT)
                }
            }
            Intent.ACTION_PROCESS_TEXT -> {
                val selected = incoming.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
                val isReadOnly = incoming.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
                if (!selected.isNullOrBlank()) {
                    textToClip = selected
                }
                incoming.removeExtra(Intent.EXTRA_PROCESS_TEXT)
                if (!isReadOnly) {
                    setResult(RESULT_CANCELED)
                }
            }
        }

        if (!textToClip.isNullOrBlank()) {
            selectTab(TAB_CLIPS)
            val enqueued = app.repository.enqueueSharedText(textToClip, subject)
            if (enqueued) {
                Toast.makeText(this, R.string.clip_queued_toast, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, R.string.clip_saved_toast, Toast.LENGTH_SHORT).show()
            }
            drainPendingClipsAsync()
        }
    }

    private fun drainPendingClipsAsync() {
        app.executor.execute {
            val count = app.repository.processPendingClipsQueue()
            if (count > 0) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        refreshClipsList()
                        refreshRadarList()
                        Toast.makeText(this, R.string.clip_saved_toast, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    // ---- Tab 1: Radar Operations ----

    private fun refreshRadarGroups() {
        val groups = app.dbHelper.getAllSources()
            .map { it.groupName.ifBlank { "默认分组" } }
            .distinct()
            .sorted()
        radarGroups = listOf(getString(R.string.filter_all_groups)) + groups
        spinnerRadarGroup.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, radarGroups)
    }

    private fun refreshRadarList() {
        val items = app.dbHelper.queryRadarItems(
            highScoreOnly = cbHighScoreOnly.isChecked,
            groupFilter = selectedGroup,
            collapseDuplicates = cbCollapseDuplicates.isChecked
        )
        radarAdapter.submit(items)
        tvRadarEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        lvRadar.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun startRefreshAllSources() {
        val token = CancellationToken()
        radarRefreshToken = token
        btnHeaderAction.text = getString(R.string.btn_cancel_task)
        tvRadarStatus.visibility = View.VISIBLE
        tvRadarStatus.text = getString(R.string.radar_refreshing)

        app.executor.execute {
            val summary = app.repository.refreshAllEnabledSources(token)
            InfoHubWidgetProvider.requestUpdate(applicationContext)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                radarRefreshToken = null
                btnHeaderAction.text = getString(R.string.btn_refresh_all)
                tvRadarStatus.text = getString(
                    R.string.radar_refresh_done,
                    summary.updatedCount,
                    summary.notModifiedCount,
                    summary.newItemsCount,
                    summary.failedCount,
                    summary.skippedCircuitCount
                )
                refreshRadarList()
                if (activeTab == TAB_SETTINGS) refreshSettingsTab()
            }
        }
    }

    private fun quickClipRadarItem(item: RadarItem) {
        if (item.link.isBlank()) return
        clipUrlAsync(item.link, item.title, item.matchedKeywords.ifBlank { item.groupName })
    }

    private fun showDailyBriefDialog() {
        val briefMarkdown = app.repository.buildDailyBriefMarkdown(groupByTopic = true)
        val tv = TextView(this).apply {
            text = briefMarkdown
            setTextColor(getColor(R.color.text_primary))
            textSize = 13f
            setTextIsSelectable(true)
            setPadding(36, 24, 36, 24)
        }
        val scroll = ScrollView(this).apply { addView(tv) }

        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_daily_brief_title)
            .setView(scroll)
            .setPositiveButton(R.string.btn_copy_brief) { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("InfoHub Daily Brief", briefMarkdown))
                Toast.makeText(this, R.string.digest_copied, Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton(R.string.btn_push_brief_webhook) { _, _ ->
                if (!app.settings.webhookEnabled || app.settings.webhookUrl.isBlank()) {
                    Toast.makeText(this, R.string.webhook_not_configured, Toast.LENGTH_SHORT).show()
                    return@setNeutralButton
                }
                app.executor.execute {
                    try {
                        val ok = app.repository.pushDailyBriefToWebhook()
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            val msg = if (ok) {
                                getString(R.string.brief_webhook_pushed)
                            } else {
                                getString(R.string.webhook_failed_toast, "HTTP 非 2xx")
                            }
                            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        }
                    } catch (e: Exception) {
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            Toast.makeText(
                                this,
                                getString(R.string.webhook_failed_toast, e.message ?: "网络异常"),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    // ---- Tab 2: Clips Operations ----

    private fun refreshClipsList() {
        val clips = app.dbHelper.getAllClips(
            starredOnly = cbClipsStarred.isChecked,
            unreadOnly = cbClipsUnread.isChecked
        )
        clipAdapter.submit(clips)
        tvClipsEmpty.visibility = if (clips.isEmpty()) View.VISIBLE else View.GONE
        lvClips.visibility = if (clips.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun clipFromClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        if (text.isNullOrBlank()) {
            Toast.makeText(this, R.string.clipboard_empty_toast, Toast.LENGTH_SHORT).show()
            return
        }
        app.repository.enqueueSharedText(text, null)
        Toast.makeText(this, R.string.clip_queued_toast, Toast.LENGTH_SHORT).show()
        drainPendingClipsAsync()
    }

    private fun clipUrlAsync(url: String, fallbackTitle: String = "", tags: String = "") {
        Toast.makeText(this, R.string.clip_queued_toast, Toast.LENGTH_SHORT).show()
        app.executor.execute {
            try {
                app.repository.clipUrlDirectly(url, fallbackTitle, tags)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        refreshClipsList()
                        refreshRadarList()
                        Toast.makeText(this, R.string.clip_saved_toast, Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(
                            this,
                            getString(R.string.op_error_fmt, e.message ?: "抓取失败"),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
    }

    // ---- Tab 3: Search Operations ----

    private fun runLocalSearch() {
        val q = etSearchQuery.text.toString().trim()
        if (q.isEmpty()) return
        val hits = app.dbHelper.searchLocal(q)
        val rows = hits.map { h ->
            SearchRowItem(
                sourceLabel = if (h.itemType == "clip") "本地剪藏" else "本地雷达",
                title = h.title,
                snippet = h.snippet,
                url = h.url,
                meta = h.meta,
                isLocalClip = h.itemType == "clip",
                localClipId = if (h.itemType == "clip") h.itemId else -1L
            )
        }
        searchAdapter.submit(rows)
        tvSearchStatus.visibility = View.VISIBLE
        tvSearchStatus.text = getString(R.string.search_local_status, app.dbHelper.ftsEngine.uppercase(Locale.ROOT), rows.size)
        tvSearchEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        lvSearch.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun runRemoteSearch() {
        val q = etSearchQuery.text.toString().trim()
        if (q.isEmpty()) return
        searchToken?.cancel()
        val token = CancellationToken()
        searchToken = token

        tvSearchStatus.visibility = View.VISIBLE
        tvSearchStatus.text = getString(R.string.search_remote_loading)

        app.executor.execute {
            val report = app.repository.searchRemote(q, token)
            val rows = report.results.map { r ->
                SearchRowItem(
                    sourceLabel = r.sourceName,
                    title = r.title,
                    snippet = r.snippet,
                    url = r.url,
                    meta = r.meta,
                    feedCandidateUrl = r.feedCandidateUrl
                )
            }
            val errSuffix = if (report.sourceErrors.isNotEmpty()) {
                "（部分源异常: ${report.sourceErrors.keys.joinToString("/")}）"
            } else {
                ""
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                searchAdapter.submit(rows)
                tvSearchStatus.text = getString(R.string.search_remote_status, rows.size, errSuffix)
                tvSearchEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
                lvSearch.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
            }
        }
    }

    // ---- Tab 4: Health Dashboard, Keyword Rules, Patrol, AI & Settings ----

    private fun refreshSettingsTab() {
        renderSourceHealthList(app.dbHelper.getAllSources())
        renderKeywordRulesList(app.dbHelper.getAllKeywordRules())

        val patrolIdx = patrolHoursOptions.indexOf(app.settings.patrolIntervalHours).coerceAtLeast(0)
        spinnerPatrolInterval.setSelection(patrolIdx)
        refreshNotifStatusUi()

        swAiEnabled.isChecked = app.settings.aiEnabled
        etAiBaseUrl.setText(app.settings.aiBaseUrl)
        etAiModel.setText(app.settings.aiModel)
        etAiApiKey.setText("")
        tvAiKeyStatus.text = getString(
            if (app.keyStore.hasApiKey()) R.string.ai_key_saved else R.string.ai_key_empty
        )
        swAiAllowLan.isChecked = app.settings.aiAllowLan

        swJinaFallback.isChecked = app.settings.jinaFallbackEnabled
        etSearxngUrl.setText(app.settings.searxngUrl)
        swWebhookEnabled.isChecked = app.settings.webhookEnabled
        spinnerWebhookType.setSelection(app.settings.webhookType.ordinal)
        etWebhookUrl.setText(app.settings.webhookUrl)
    }

    private fun refreshNotifStatusUi() {
        val granted = NotificationHelper.canPostNotifications(this)
        tvNotifStatus.text = getString(
            if (granted) R.string.notif_status_granted else R.string.notif_status_denied
        )
        btnRequestNotifPerm.visibility = if (granted) View.GONE else View.VISIBLE
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_POST_NOTIFICATIONS)
                return
            }
        }
        refreshNotifStatusUi()
        Toast.makeText(this, R.string.notif_perm_granted_toast, Toast.LENGTH_SHORT).show()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_POST_NOTIFICATIONS) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            refreshNotifStatusUi()
            Toast.makeText(
                this,
                if (granted) R.string.notif_perm_granted_toast else R.string.notif_perm_denied_toast,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun renderSourceHealthList(sources: List<InfoSource>) {
        llSourceHealthList.removeAllViews()
        val inflater = LayoutInflater.from(this)
        for (src in sources) {
            val card = inflater.inflate(R.layout.item_source_health, llSourceHealthList, false)
            val tvName = card.findViewById<TextView>(R.id.tvHealthName)
            val swEnabled = card.findViewById<Switch>(R.id.swSourceEnabled)
            val tvMetrics = card.findViewById<TextView>(R.id.tvHealthMetrics)
            val tvError = card.findViewById<TextView>(R.id.tvHealthError)
            val btnProbe = card.findViewById<Button>(R.id.btnHealthProbe)
            val btnReset = card.findViewById<Button>(R.id.btnHealthReset)
            val btnDelete = card.findViewById<Button>(R.id.btnHealthDelete)

            tvName.text = getString(R.string.health_name_fmt, src.name, src.groupName, src.type.label)
            swEnabled.isChecked = src.enabled
            swEnabled.setOnCheckedChangeListener { _, checked ->
                app.dbHelper.setSourceEnabled(src.id, checked)
            }

            val statusText = if (src.lastStatusCode > 0) src.lastStatusCode.toString() else "--"
            val (circuitLabel, statusColorRes) = when (src.circuitState) {
                CircuitState.CLOSED -> getString(R.string.circuit_closed) to R.color.status_ok
                CircuitState.OPEN -> getString(R.string.circuit_open) to R.color.status_error
                CircuitState.HALF_OPEN -> getString(R.string.circuit_half_open) to R.color.status_warn
            }
            tvMetrics.text = getString(
                R.string.health_line_fmt,
                statusText,
                src.lastLatencyMs,
                src.notModifiedCount,
                src.consecutiveFailures,
                circuitLabel
            )
            tvMetrics.setTextColor(getColor(statusColorRes))

            if (src.lastError.isNotBlank()) {
                tvError.visibility = View.VISIBLE
                tvError.text = src.lastError
            } else {
                tvError.visibility = View.GONE
            }

            btnProbe.setOnClickListener {
                app.executor.execute {
                    val res = app.repository.refreshSingleSource(src.id)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        val msg = if (res.error != null) {
                            getString(R.string.op_error_fmt, res.error)
                        } else {
                            getString(
                                R.string.op_success_fmt,
                                "${src.name}: HTTP ${res.statusCode} · ${res.latencyMs}ms · 新增 ${res.newItems} 条"
                            )
                        }
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        refreshSettingsTab()
                        refreshRadarList()
                    }
                }
            }

            btnReset.setOnClickListener {
                app.repository.circuitBreaker.reset(src.id)
                refreshSettingsTab()
                Toast.makeText(this, getString(R.string.op_success_fmt, "已重置熔断状态"), Toast.LENGTH_SHORT).show()
            }

            btnDelete.setOnClickListener {
                app.dbHelper.deleteSource(src.id)
                refreshRadarGroups()
                refreshSettingsTab()
                refreshRadarList()
            }

            llSourceHealthList.addView(card)
        }
    }

    private fun renderKeywordRulesList(rules: List<KeywordRule>) {
        llKeywordRulesList.removeAllViews()
        for (rule in rules) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding(24, 14, 14, 14)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = 12
                layoutParams = lp
            }
            val tv = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                val prefix = if (rule.isBlock) "[屏蔽] " else if (rule.weight > 0) "[+${rule.weight}] " else "[${rule.weight}] "
                text = getString(R.string.rule_item_fmt, prefix, rule.keyword)
                setTextColor(
                    getColor(
                        if (rule.isBlock) R.color.status_error
                        else if (rule.weight > 0) R.color.accent_high
                        else R.color.text_secondary
                    )
                )
                textSize = 14f
            }
            val btnDel = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                text = getString(R.string.btn_delete)
                setTextColor(getColor(R.color.status_error))
                textSize = 12f
                setOnClickListener {
                    app.dbHelper.deleteKeywordRule(rule.id)
                    app.dbHelper.rescoreAllRadarItems(app.dbHelper.getAllKeywordRules())
                    refreshSettingsTab()
                    refreshRadarList()
                }
            }
            row.addView(tv)
            row.addView(btnDel)
            llKeywordRulesList.addView(row)
        }
    }

    private fun saveSettings() {
        val patrolIdx = spinnerPatrolInterval.selectedItemPosition.coerceIn(0, patrolHoursOptions.size - 1)
        val patrolHours = patrolHoursOptions[patrolIdx]
        app.settings.patrolIntervalHours = patrolHours
        RadarPatrolScheduler.syncSchedule(this, patrolHours)

        app.settings.aiEnabled = swAiEnabled.isChecked
        app.settings.aiBaseUrl = etAiBaseUrl.text.toString().trim()
        app.settings.aiModel = etAiModel.text.toString().trim()
        app.settings.aiAllowLan = swAiAllowLan.isChecked
        val keyInput = etAiApiKey.text.toString().trim()
        if (keyInput.equals("CLEAR", ignoreCase = true)) {
            app.keyStore.saveApiKey("")
            etAiApiKey.setText("")
        } else if (keyInput.isNotEmpty()) {
            app.keyStore.saveApiKey(keyInput)
            etAiApiKey.setText("")
        }
        tvAiKeyStatus.text = getString(
            if (app.keyStore.hasApiKey()) R.string.ai_key_saved else R.string.ai_key_empty
        )

        app.settings.jinaFallbackEnabled = swJinaFallback.isChecked
        app.settings.searxngUrl = etSearxngUrl.text.toString().trim()
        app.settings.webhookEnabled = swWebhookEnabled.isChecked
        val idx = spinnerWebhookType.selectedItemPosition.coerceIn(0, WebhookType.entries.size - 1)
        app.settings.webhookType = WebhookType.entries[idx]
        app.settings.webhookUrl = etWebhookUrl.text.toString().trim()
        Toast.makeText(this, R.string.settings_saved_toast, Toast.LENGTH_SHORT).show()
    }

    // ---- Dialogs ----

    private fun showAddSourceDialog(prefillUrl: String = "", prefillName: String = "") {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 12)
        }
        val etUrl = EditText(this).apply {
            hint = getString(R.string.hint_source_url)
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setText(prefillUrl)
        }
        val etName = EditText(this).apply {
            hint = getString(R.string.hint_source_name)
            setText(prefillName)
        }
        val etGroup = EditText(this).apply {
            hint = getString(R.string.hint_source_group)
        }
        val spinnerType = Spinner(this).apply {
            val labels = SourceType.entries.map { it.label }
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, labels)
        }

        // JSON_LIST rule fields
        val jsonBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val etItemsPath = EditText(this).apply { hint = getString(R.string.hint_rule_items_path) }
        val etTitlePath = EditText(this).apply { hint = getString(R.string.hint_rule_title_path) }
        val etLinkPath = EditText(this).apply { hint = getString(R.string.hint_rule_link_path) }
        val etSummaryPath = EditText(this).apply { hint = getString(R.string.hint_rule_summary_path) }
        jsonBox.addView(etItemsPath)
        jsonBox.addView(etTitlePath)
        jsonBox.addView(etLinkPath)
        jsonBox.addView(etSummaryPath)

        // HTML_LIST rule fields
        val htmlBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val etHrefPrefix = EditText(this).apply { hint = getString(R.string.hint_rule_href_prefix) }
        val etMinTitleLen = EditText(this).apply {
            hint = getString(R.string.hint_rule_min_title_len)
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        htmlBox.addView(etHrefPrefix)
        htmlBox.addView(etMinTitleLen)

        spinnerType.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val selected = SourceType.entries.getOrNull(position) ?: SourceType.FEED
                jsonBox.visibility = if (selected == SourceType.JSON_LIST) View.VISIBLE else View.GONE
                htmlBox.visibility = if (selected == SourceType.HTML_LIST) View.VISIBLE else View.GONE
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                jsonBox.visibility = View.GONE
                htmlBox.visibility = View.GONE
            }
        }

        box.addView(etUrl)
        box.addView(etName)
        box.addView(etGroup)
        box.addView(spinnerType)
        box.addView(jsonBox)
        box.addView(htmlBox)

        val scroll = ScrollView(this).apply { addView(box) }

        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_add_source_title)
            .setView(scroll)
            .setPositiveButton(R.string.btn_confirm) { _, _ ->
                val url = etUrl.text.toString().trim()
                if (url.isEmpty()) return@setPositiveButton
                val name = etName.text.toString().trim()
                val group = etGroup.text.toString().trim().ifBlank { "技术博客" }
                val type = SourceType.entries.getOrNull(spinnerType.selectedItemPosition) ?: SourceType.FEED
                val ruleConfig = when (type) {
                    SourceType.JSON_LIST -> CustomRuleParser.serializeJsonRuleConfig(
                        JsonListRule(
                            itemsPath = etItemsPath.text.toString().trim(),
                            titlePath = etTitlePath.text.toString().trim().ifBlank { "title" },
                            linkPath = etLinkPath.text.toString().trim().ifBlank { "url" },
                            summaryPath = etSummaryPath.text.toString().trim()
                        )
                    )
                    SourceType.HTML_LIST -> CustomRuleParser.serializeHtmlRuleConfig(
                        HtmlListRule(
                            hrefPrefix = etHrefPrefix.text.toString().trim(),
                            minTitleLen = etMinTitleLen.text.toString().trim().toIntOrNull()?.coerceIn(2, 100) ?: 8
                        )
                    )
                    else -> ""
                }
                app.executor.execute {
                    val result = app.repository.discoverAndAddSource(url, name, group, type, ruleConfig)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        result.onSuccess { src ->
                            refreshRadarGroups()
                            refreshSettingsTab()
                            Toast.makeText(
                                this,
                                getString(R.string.op_success_fmt, "已添加：${src.name}"),
                                Toast.LENGTH_SHORT
                            ).show()
                        }.onFailure { err ->
                            Toast.makeText(
                                this,
                                getString(R.string.op_error_fmt, err.message ?: "添加失败"),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showClipUrlDialog() {
        val et = EditText(this).apply {
            hint = getString(R.string.hint_clip_url)
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        val box = LinearLayout(this).apply {
            setPadding(40, 24, 40, 12)
            addView(et, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_clip_url_title)
            .setView(box)
            .setPositiveButton(R.string.btn_confirm) { _, _ ->
                val url = et.text.toString().trim()
                if (url.isNotEmpty()) clipUrlAsync(url)
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showQuickNoteDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 12)
        }
        val etTitle = EditText(this).apply { hint = getString(R.string.hint_note_title) }
        val etBody = EditText(this).apply {
            hint = getString(R.string.hint_note_body)
            minLines = 4
        }
        box.addView(etTitle)
        box.addView(etBody)

        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_quick_note_title)
            .setView(box)
            .setPositiveButton(R.string.btn_confirm) { _, _ ->
                val body = etBody.text.toString().trim()
                if (body.isEmpty()) return@setPositiveButton
                val title = etTitle.text.toString().trim().ifBlank { null }
                app.repository.enqueueSharedText(body, title)
                drainPendingClipsAsync()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showAddKeywordRuleDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 12)
        }
        val etKw = EditText(this).apply { hint = getString(R.string.hint_rule_keyword) }
        val etWeight = EditText(this).apply {
            hint = getString(R.string.hint_rule_weight)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
            setText(R.string.default_rule_weight)
        }
        val cbBlock = CheckBox(this).apply { text = getString(R.string.check_rule_block) }
        box.addView(etKw)
        box.addView(etWeight)
        box.addView(cbBlock)

        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_add_rule_title)
            .setView(box)
            .setPositiveButton(R.string.btn_confirm) { _, _ ->
                val kw = etKw.text.toString().trim()
                if (kw.isEmpty()) return@setPositiveButton
                val weight = etWeight.text.toString().trim().toIntOrNull() ?: 3
                val isBlock = cbBlock.isChecked
                app.dbHelper.upsertKeywordRule(kw, if (isBlock && weight > 0) -weight else weight, isBlock)
                app.dbHelper.rescoreAllRadarItems(app.dbHelper.getAllKeywordRules())
                refreshSettingsTab()
                refreshRadarList()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    // ---- Storage Access Framework (SAF) Import/Export ----

    private fun launchOpenDocument(requestCode: Int, mimeTypes: Array<String>) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes)
        }
        startActivityForResult(i, requestCode)
    }

    private fun launchCreateDocument(requestCode: Int, mimeType: String, fileName: String) {
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mimeType
            putExtra(Intent.EXTRA_TITLE, fileName)
        }
        startActivityForResult(i, requestCode)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return

        app.executor.execute {
            try {
                val message = when (requestCode) {
                    REQ_IMPORT_OPML -> {
                        val bytes = contentResolver.openInputStream(uri)?.use {
                            BoundedInputStream.readAllBytesBounded(it, BoundedInputStream.LIMIT_OPML_BYTES)
                        } ?: ByteArray(0)
                        val count = app.repository.importOpml(bytes)
                        "成功导入 $count 个订阅源"
                    }
                    REQ_EXPORT_OPML -> {
                        val xml = app.repository.exportOpml()
                        writeTextToUri(uri, xml)
                        "已导出 OPML 订阅清单"
                    }
                    REQ_EXPORT_MD -> {
                        val md = app.repository.exportClipsMarkdown()
                        writeTextToUri(uri, md)
                        "已导出剪藏 Markdown 文档"
                    }
                    REQ_BACKUP_JSON -> {
                        val json = app.repository.exportFullBackupJson()
                        writeTextToUri(uri, json)
                        "已导出全量 JSON 备份"
                    }
                    REQ_RESTORE_JSON -> {
                        val bytes = contentResolver.openInputStream(uri)?.use {
                            BoundedInputStream.readAllBytesBounded(it, BoundedInputStream.LIMIT_OPML_BYTES)
                        } ?: ByteArray(0)
                        val (s, r, c) = app.repository.restoreFullBackupJson(CharsetSniffer.decode(bytes))
                        "恢复完成：新增 $s 源 · $r 规则 · $c 剪藏"
                    }
                    else -> ""
                }
                if (message.isNotEmpty()) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        loadAllTabData()
                        Toast.makeText(this, getString(R.string.op_success_fmt, message), Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(
                        this,
                        getString(R.string.op_error_fmt, e.message ?: "读写失败"),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun writeTextToUri(uri: Uri, content: String) {
        contentResolver.openOutputStream(uri)?.use { os ->
            os.write(content.toByteArray(StandardCharsets.UTF_8))
            os.flush()
        } ?: throw IllegalStateException("无法打开输出文件")
    }

    companion object {
        private const val TAB_RADAR = 0
        private const val TAB_CLIPS = 1
        private const val TAB_SEARCH = 2
        private const val TAB_SETTINGS = 3

        private const val REQ_IMPORT_OPML = 1001
        private const val REQ_EXPORT_OPML = 1002
        private const val REQ_EXPORT_MD = 1003
        private const val REQ_BACKUP_JSON = 1004
        private const val REQ_RESTORE_JSON = 1005
        private const val REQ_POST_NOTIFICATIONS = 2001
    }
}
