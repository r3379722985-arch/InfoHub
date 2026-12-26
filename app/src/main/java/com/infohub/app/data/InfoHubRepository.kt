package com.infohub.app.data

import com.infohub.app.core.AiSummaryResult
import com.infohub.app.core.BoundedInputStream
import com.infohub.app.core.BriefEntry
import com.infohub.app.core.CharsetSniffer
import com.infohub.app.core.CircuitBreaker
import com.infohub.app.core.CircuitOpenException
import com.infohub.app.core.CustomRuleParser
import com.infohub.app.core.DailyBriefGenerator
import com.infohub.app.core.FeedParser
import com.infohub.app.core.HighlightCodec
import com.infohub.app.core.KeywordRadar
import com.infohub.app.core.MiniJson
import com.infohub.app.core.NewsDeduplicator
import com.infohub.app.core.OpmlCodec
import com.infohub.app.core.OpmlOutline
import com.infohub.app.core.ReadabilityExtractor
import com.infohub.app.core.SSRFGuard
import com.infohub.app.core.ShareTextParser
import com.infohub.app.net.AiClient
import com.infohub.app.net.CancellationToken
import com.infohub.app.net.FederatedSearchEngine
import com.infohub.app.net.FederatedSearchReport
import com.infohub.app.net.SafeHttpClient
import com.infohub.app.net.WebhookPusher
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

data class SingleSourceRefreshResult(
    val sourceId: Long,
    val sourceName: String,
    val statusCode: Int,
    val latencyMs: Long,
    val notModified: Boolean,
    val newItems: Int,
    val skippedCircuit: Boolean = false,
    val error: String? = null,
    val insertedItems: List<RadarItem> = emptyList()
)

class InfoHubRepository(
    val db: InfoHubDbHelper,
    val settings: AppSettings,
    val keyStore: SecureKeyStore,
    val httpClient: SafeHttpClient,
    val circuitBreaker: CircuitBreaker,
    val searchEngine: FederatedSearchEngine,
    val webhookPusher: WebhookPusher,
    val aiClient: AiClient,
    val executor: ExecutorService
) {

    fun refreshAllEnabledSources(token: CancellationToken? = null): RefreshSummary {
        val sources = db.getAllSources().filter { it.enabled }
        if (sources.isEmpty()) {
            return RefreshSummary(0, 0, 0, 0, 0, 0)
        }
        val futures = ArrayList<Future<SingleSourceRefreshResult>>(sources.size)
        for (src in sources) {
            futures.add(executor.submit(Callable { refreshSingleSource(src.id, token) }))
        }

        var updated = 0
        var notMod = 0
        var newItems = 0
        var failed = 0
        var skipped = 0
        val highScoreNew = ArrayList<RadarItem>()

        for (f in futures) {
            try {
                val r = f.get()
                when {
                    r.skippedCircuit -> skipped++
                    r.error != null -> failed++
                    r.notModified -> notMod++
                    else -> {
                        updated++
                        newItems += r.newItems
                        highScoreNew.addAll(
                            r.insertedItems.filter { !it.blocked && it.score >= KeywordRadar.HIGH_SCORE_THRESHOLD }
                        )
                    }
                }
            } catch (_: Exception) {
                failed++
            }
        }

        if (newItems > 0) {
            runDeduplicationClustering()
        }

        return RefreshSummary(
            totalSources = sources.size,
            updatedCount = updated,
            notModifiedCount = notMod,
            newItemsCount = newItems,
            failedCount = failed,
            skippedCircuitCount = skipped,
            highScoreNewItems = highScoreNew.sortedByDescending { it.score }
        )
    }

    fun runDeduplicationClustering() {
        val now = System.currentTimeMillis()
        val candidates = db.getRecentDedupCandidates(
            cutoffMs = now - NewsDeduplicator.WINDOW_MS,
            limit = NewsDeduplicator.MAX_CANDIDATES
        )
        val assignments = NewsDeduplicator.cluster(candidates, now)
        db.applyClusterAssignmentsTransactional(assignments)
    }

    fun refreshSingleSource(sourceId: Long, token: CancellationToken? = null): SingleSourceRefreshResult {
        val source = db.getSourceById(sourceId)
            ?: return SingleSourceRefreshResult(sourceId, "", 0, 0, false, 0, error = "源不存在")

        val now = System.currentTimeMillis()
        val acquiredProbe = try {
            circuitBreaker.acquirePermission(sourceId)
        } catch (e: CircuitOpenException) {
            return SingleSourceRefreshResult(
                sourceId = sourceId,
                sourceName = source.name,
                statusCode = source.lastStatusCode,
                latencyMs = 0L,
                notModified = false,
                newItems = 0,
                skippedCircuit = true,
                error = e.message
            )
        }

        try {
            val maxBytes = when (source.type) {
                SourceType.WEBPAGE, SourceType.HTML_LIST -> BoundedInputStream.LIMIT_WEB_BYTES
                else -> BoundedInputStream.LIMIT_FEED_BYTES
            }
            val resp = httpClient.get(
                url = source.url,
                maxBytes = maxBytes,
                etag = source.etag.ifBlank { null },
                lastModified = source.lastModified.ifBlank { null },
                cancellationToken = token
            )

            if (resp.isNotModified) {
                circuitBreaker.recordSuccess(sourceId)
                db.updateSourceFetchSuccess(
                    sourceId = sourceId,
                    statusCode = resp.statusCode,
                    latencyMs = resp.latencyMs,
                    etag = resp.etag,
                    lastModified = resp.lastModified,
                    contentHash = null,
                    isNotModified = true,
                    checkedAtMs = now
                )
                return SingleSourceRefreshResult(
                    sourceId = sourceId,
                    sourceName = source.name,
                    statusCode = resp.statusCode,
                    latencyMs = resp.latencyMs,
                    notModified = true,
                    newItems = 0
                )
            }

            if (!resp.isSuccess) {
                val err = "HTTP ${resp.statusCode}"
                circuitBreaker.recordFailure(sourceId, err)
                db.updateSourceFetchError(sourceId, resp.statusCode, resp.latencyMs, err, now)
                return SingleSourceRefreshResult(
                    sourceId = sourceId,
                    sourceName = source.name,
                    statusCode = resp.statusCode,
                    latencyMs = resp.latencyMs,
                    notModified = false,
                    newItems = 0,
                    error = err
                )
            }

            val rules = db.getAllKeywordRules()
            val candidateItems = ArrayList<RadarItem>()
            var newHash: String? = null

            when (source.type) {
                SourceType.WEBPAGE -> {
                    val html = CharsetSniffer.decode(resp.body, resp.contentType)
                    val article = ReadabilityExtractor.extract(html, source.name)
                    val hash = ShareTextParser.sha256Hex(article.content)
                    newHash = hash
                    if (source.lastContentHash != hash) {
                        val eval = KeywordRadar.evaluate(article.title, article.content.take(500), rules)
                        val changeSummary = if (source.lastContentHash.isBlank()) {
                            "首次抓取正文（${article.wordCount}字）：${article.content.take(260)}"
                        } else {
                            "检测到网页正文变更（${article.wordCount}字）：${article.content.take(260)}"
                        }
                        candidateItems.add(
                            RadarItem(
                                id = 0L,
                                sourceId = source.id,
                                sourceName = source.name,
                                groupName = source.groupName,
                                guid = "hash:$hash",
                                title = "[网页变更] ${article.title}",
                                link = resp.finalUrl,
                                normalizedUrl = ShareTextParser.normalizeUrl(resp.finalUrl),
                                summary = changeSummary,
                                author = source.name,
                                publishedAt = now,
                                fetchedAt = now,
                                score = eval.score,
                                blocked = eval.blocked,
                                matchedKeywords = eval.matchedKeywords.joinToString(","),
                                isRead = false
                            )
                        )
                    }
                }
                SourceType.JSON_LIST -> {
                    val rule = CustomRuleParser.parseJsonRuleConfig(source.ruleConfig)
                    val parsedItems = CustomRuleParser.parseJsonList(resp.body, resp.finalUrl, rule, resp.contentType)
                    for (item in parsedItems) {
                        val eval = KeywordRadar.evaluate(item.title, item.summary, rules)
                        val normUrl = ShareTextParser.normalizeUrl(item.link)
                        candidateItems.add(
                            RadarItem(
                                id = 0L,
                                sourceId = source.id,
                                sourceName = source.name,
                                groupName = source.groupName,
                                guid = item.guid,
                                title = item.title,
                                link = item.link,
                                normalizedUrl = normUrl,
                                summary = item.summary,
                                author = source.name,
                                publishedAt = now,
                                fetchedAt = now,
                                score = eval.score,
                                blocked = eval.blocked,
                                matchedKeywords = eval.matchedKeywords.joinToString(","),
                                isRead = false
                            )
                        )
                    }
                }
                SourceType.HTML_LIST -> {
                    val rule = CustomRuleParser.parseHtmlRuleConfig(source.ruleConfig)
                    val parsedItems = CustomRuleParser.parseHtmlList(resp.body, resp.finalUrl, rule, resp.contentType)
                    for (item in parsedItems) {
                        val eval = KeywordRadar.evaluate(item.title, item.summary, rules)
                        val normUrl = ShareTextParser.normalizeUrl(item.link)
                        candidateItems.add(
                            RadarItem(
                                id = 0L,
                                sourceId = source.id,
                                sourceName = source.name,
                                groupName = source.groupName,
                                guid = item.guid,
                                title = item.title,
                                link = item.link,
                                normalizedUrl = normUrl,
                                summary = item.summary,
                                author = source.name,
                                publishedAt = now,
                                fetchedAt = now,
                                score = eval.score,
                                blocked = eval.blocked,
                                matchedKeywords = eval.matchedKeywords.joinToString(","),
                                isRead = false
                            )
                        )
                    }
                }
                SourceType.FEED -> {
                    val parsed = FeedParser.parse(resp.body, resp.finalUrl, resp.contentType)
                    for (item in parsed.items) {
                        val eval = KeywordRadar.evaluate(item.title, item.summary, rules)
                        val normUrl = if (item.link.isNotBlank()) ShareTextParser.normalizeUrl(item.link) else ""
                        candidateItems.add(
                            RadarItem(
                                id = 0L,
                                sourceId = source.id,
                                sourceName = source.name,
                                groupName = source.groupName,
                                guid = item.guid,
                                title = item.title,
                                link = item.link,
                                normalizedUrl = normUrl,
                                summary = item.summary,
                                author = item.author,
                                publishedAt = item.publishedAt,
                                fetchedAt = now,
                                score = eval.score,
                                blocked = eval.blocked,
                                matchedKeywords = eval.matchedKeywords.joinToString(","),
                                isRead = false
                            )
                        )
                    }
                }
            }

            val inserted = db.insertRadarItemsTransactional(candidateItems)
            circuitBreaker.recordSuccess(sourceId)
            db.updateSourceFetchSuccess(
                sourceId = sourceId,
                statusCode = resp.statusCode,
                latencyMs = resp.latencyMs,
                etag = resp.etag,
                lastModified = resp.lastModified,
                contentHash = newHash,
                isNotModified = false,
                checkedAtMs = now
            )

            if (inserted.isNotEmpty() && settings.webhookEnabled && settings.webhookUrl.isNotBlank()) {
                val highScore = inserted.filter { !it.blocked && it.score >= KeywordRadar.HIGH_SCORE_THRESHOLD }
                if (highScore.isNotEmpty()) {
                    val lines = highScore.take(5).joinToString("\n") {
                        "• [${it.score}分] ${it.title}\n  ${it.link}"
                    }
                    try {
                        webhookPusher.pushText(
                            webhookUrl = settings.webhookUrl,
                            type = settings.webhookType,
                            title = "拾讯雷达高分提醒（${source.name}）",
                            content = lines
                        )
                    } catch (_: Exception) {
                        // Webhook error must not break source refresh
                    }
                }
            }

            return SingleSourceRefreshResult(
                sourceId = sourceId,
                sourceName = source.name,
                statusCode = resp.statusCode,
                latencyMs = resp.latencyMs,
                notModified = false,
                newItems = inserted.size,
                insertedItems = inserted
            )
        } catch (e: Exception) {
            if (token?.isCancelled == true && acquiredProbe) {
                circuitBreaker.releaseAbortedProbe(sourceId)
            } else {
                val msg = e.message ?: "请求异常"
                circuitBreaker.recordFailure(sourceId, msg)
                db.updateSourceFetchError(sourceId, 0, 0L, msg, now)
            }
            return SingleSourceRefreshResult(
                sourceId = sourceId,
                sourceName = source.name,
                statusCode = 0,
                latencyMs = 0L,
                notModified = false,
                newItems = 0,
                error = e.message ?: "请求异常"
            )
        }
    }

    fun discoverAndAddSource(
        rawUrl: String,
        customName: String,
        groupName: String,
        type: SourceType,
        ruleConfig: String = ""
    ): Result<InfoSource> {
        return try {
            val cleanUrl = rawUrl.trim()
            val resp = httpClient.get(
                url = cleanUrl,
                maxBytes = BoundedInputStream.LIMIT_FEED_BYTES
            )
            if (!resp.isSuccess) {
                return Result.failure(IllegalStateException("无法访问该地址 (HTTP ${resp.statusCode})"))
            }

            var targetUrl = resp.finalUrl
            var siteUrl = resp.finalUrl
            var resolvedName = customName.trim()

            when (type) {
                SourceType.FEED -> {
                    val text = CharsetSniffer.decode(resp.body, resp.contentType).trim()
                    val looksHtml = text.startsWith("<!DOCTYPE", ignoreCase = true) ||
                        text.startsWith("<html", ignoreCase = true) ||
                        (resp.contentType?.contains("text/html", ignoreCase = true) == true &&
                            !text.startsWith("<rss", ignoreCase = true) &&
                            !text.startsWith("<feed", ignoreCase = true))

                    if (looksHtml) {
                        val discovered = ReadabilityExtractor.discoverFeedUrls(text, resp.finalUrl)
                        if (discovered.isNotEmpty()) {
                            targetUrl = discovered[0].url
                            if (resolvedName.isBlank()) {
                                resolvedName = discovered[0].title.ifBlank {
                                    ReadabilityExtractor.extract(text).title
                                }
                            }
                        } else {
                            return Result.failure(IllegalStateException("该网页未发现 RSS/Atom 订阅链接，可切换为网页监控或 HTML 规则"))
                        }
                    } else {
                        val parsed = FeedParser.parse(resp.body, resp.finalUrl, resp.contentType)
                        if (resolvedName.isBlank()) resolvedName = parsed.title
                        if (parsed.siteUrl.isNotBlank()) siteUrl = parsed.siteUrl
                    }
                }
                SourceType.WEBPAGE, SourceType.HTML_LIST -> {
                    val html = CharsetSniffer.decode(resp.body, resp.contentType)
                    if (resolvedName.isBlank()) {
                        resolvedName = ReadabilityExtractor.extract(html).title
                    }
                }
                SourceType.JSON_LIST -> {
                    if (resolvedName.isBlank()) resolvedName = targetUrl
                }
            }

            val insertedId = db.insertOrIgnoreSource(
                name = resolvedName.ifBlank { targetUrl },
                url = targetUrl,
                siteUrl = siteUrl,
                groupName = groupName.ifBlank { "默认分组" },
                type = type,
                ruleConfig = ruleConfig
            )
            val saved = if (insertedId > 0L) {
                db.getSourceById(insertedId)
            } else {
                db.getAllSources().firstOrNull { it.url == targetUrl }
            }
            if (saved != null) Result.success(saved) else Result.failure(IllegalStateException("保存订阅源失败"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ---- Clips Ingestion + Jina SSRF-verified Fallback + AI Summary ----

    fun enqueueSharedText(sharedText: String, sharedSubject: String? = null): Boolean {
        val parsed = ShareTextParser.parse(sharedText, sharedSubject)
        return db.enqueuePendingClip(
            dedupKey = parsed.dedupKey,
            rawTitle = parsed.title,
            normalizedUrl = parsed.normalizedUrl.orEmpty(),
            rawText = parsed.rawText,
            createdAt = System.currentTimeMillis()
        )
    }

    fun processPendingClipsQueue(token: CancellationToken? = null): Int {
        val pending = db.getPendingClips()
        if (pending.isEmpty()) return 0
        var processed = 0
        for (item in pending) {
            if (token?.isCancelled == true) break
            val now = System.currentTimeMillis()
            val clip = if (item.normalizedUrl.isNotBlank()) {
                fetchReadableClip(
                    url = item.normalizedUrl,
                    fallbackTitle = item.rawTitle,
                    dedupKey = item.dedupKey,
                    createdAt = item.createdAt,
                    token = token
                )
            } else {
                val (words, mins) = ReadabilityExtractor.computeReadingStats(item.rawText)
                ClipItem(
                    id = 0L,
                    dedupKey = item.dedupKey,
                    title = item.rawTitle.ifBlank { "速记" },
                    url = "",
                    content = item.rawText,
                    wordCount = words,
                    readingMinutes = mins,
                    tags = "速记",
                    note = "",
                    isStarred = false,
                    isRead = false,
                    createdAt = item.createdAt,
                    updatedAt = now
                )
            }
            db.upsertClipTransactional(clip)
            db.deletePendingClip(item.id)
            processed++
        }
        return processed
    }

    fun clipUrlDirectly(rawUrl: String, fallbackTitle: String = "", tags: String = ""): ClipItem {
        val normUrl = ShareTextParser.normalizeUrl(rawUrl)
        val now = System.currentTimeMillis()
        val clip = fetchReadableClip(
            url = normUrl,
            fallbackTitle = fallbackTitle,
            dedupKey = normUrl,
            createdAt = now,
            token = null,
            initialTags = tags
        )
        val id = db.upsertClipTransactional(clip)
        return clip.copy(id = id)
    }

    private fun fetchReadableClip(
        url: String,
        fallbackTitle: String,
        dedupKey: String,
        createdAt: Long,
        token: CancellationToken?,
        initialTags: String = ""
    ): ClipItem {
        val now = System.currentTimeMillis()
        var title = fallbackTitle.ifBlank { url }
        var content = ""
        var wordCount = 0
        var readingMinutes = 1
        var suspectedJsShell = false

        try {
            val resp = httpClient.get(
                url = url,
                maxBytes = BoundedInputStream.LIMIT_WEB_BYTES,
                cancellationToken = token
            )
            if (resp.isSuccess) {
                val html = CharsetSniffer.decode(resp.body, resp.contentType)
                suspectedJsShell = isSuspectedJsRenderedPage(html)
                val article = ReadabilityExtractor.extract(html, fallbackTitle)
                if (article.title.isNotBlank()) title = article.title
                content = article.content
                wordCount = article.wordCount
                readingMinutes = article.readingMinutes
            }
        } catch (_: Exception) {
            // Fall through to optional Jina fallback or minimal bookmark
        }

        // Optional r.jina.ai fallback (OFF by default): ONLY forwards public URLs verified by SSRFGuard!
        if ((content.length < 160 || suspectedJsShell) && settings.jinaFallbackEnabled) {
            try {
                // Strictly validate target URL as public before handing to external r.jina.ai proxy
                SSRFGuard.resolveAndValidate(url, allowPrivateLan = false)
                val jinaUrl = "https://r.jina.ai/$url"
                val jinaResp = httpClient.get(
                    url = jinaUrl,
                    maxBytes = BoundedInputStream.LIMIT_FEED_BYTES,
                    cancellationToken = token
                )
                if (jinaResp.isSuccess) {
                    val jinaText = CharsetSniffer.decode(jinaResp.body, jinaResp.contentType).trim()
                    if (jinaText.length > content.length) {
                        content = jinaText
                        val stats = ReadabilityExtractor.computeReadingStats(content)
                        wordCount = stats.first
                        readingMinutes = stats.second
                    }
                }
            } catch (_: Exception) {
                // Keep local extracted content
            }
        }

        if (content.isBlank()) {
            content = "原文链接：$url\n（正文抓取未返回文本，可点击「打开原文」查看）"
            val stats = ReadabilityExtractor.computeReadingStats(content)
            wordCount = stats.first
            readingMinutes = stats.second
        }

        return ClipItem(
            id = 0L,
            dedupKey = dedupKey,
            title = title,
            url = url,
            content = content,
            wordCount = wordCount,
            readingMinutes = readingMinutes,
            tags = initialTags,
            note = "",
            isStarred = false,
            isRead = false,
            createdAt = createdAt,
            updatedAt = now
        )
    }

    private fun isSuspectedJsRenderedPage(html: String): Boolean {
        val lower = html.take(8192).lowercase(Locale.ROOT)
        return lower.contains("enable javascript") ||
            lower.contains("id=\"__next\"") ||
            lower.contains("id=\"root\"></div>") ||
            lower.contains("id=\"app\"></div>")
    }

    fun summarizeClipWithAi(clipId: Long, token: CancellationToken? = null): AiSummaryResult {
        if (!settings.aiEnabled) {
            throw IllegalStateException("请先在「源与设置」中开启 AI 总结功能")
        }
        val apiKey = keyStore.loadApiKey()
        if (apiKey.isBlank()) {
            throw IllegalStateException("请先在「源与设置」中配置 AI API Key")
        }
        val clip = db.getClipById(clipId) ?: throw IllegalStateException("剪藏条目不存在")
        val result = aiClient.summarize(
            baseUrl = settings.aiBaseUrl,
            apiKey = apiKey,
            model = settings.aiModel,
            title = clip.title,
            content = clip.content,
            allowLanEndpoint = settings.aiAllowLan,
            cancellationToken = token
        )
        db.updateClipAiResultTransactional(
            clipId = clipId,
            aiSummary = result.summary,
            aiKeyPoints = result.keyPoints.joinToString("\n"),
            aiTags = result.tags.joinToString(","),
            updatedAt = System.currentTimeMillis()
        )
        return result
    }

    // ---- Federated Search ----

    fun searchRemote(query: String, token: CancellationToken? = null): FederatedSearchReport {
        val searx = settings.searxngUrl.ifBlank { null }
        return searchEngine.searchAll(query, searx, token)
    }

    // ---- Daily Top 10 Brief, OPML, Markdown & JSON Backup ----

    fun buildDailyBriefMarkdown(groupByTopic: Boolean = true): String {
        val topItems = db.queryTopRadarItems(limit = 10)
        val entries = topItems.map { item ->
            BriefEntry(
                title = item.title,
                sourceName = item.sourceName,
                groupName = item.groupName,
                link = item.link,
                score = item.score,
                matchedKeywords = item.matchedKeywords,
                clusterSize = item.clusterCount
            )
        }
        return DailyBriefGenerator.generateMarkdown(entries, maxItems = 10, groupByTopic = groupByTopic)
    }

    fun pushDailyBriefToWebhook(): Boolean {
        if (!settings.webhookEnabled || settings.webhookUrl.isBlank()) {
            throw IllegalStateException("请先在「源与设置」中开启并配置 Webhook 地址")
        }
        val md = buildDailyBriefMarkdown(groupByTopic = true)
        return webhookPusher.pushText(settings.webhookUrl, settings.webhookType, "", md)
    }

    fun importOpml(bytes: ByteArray): Int {
        val outlines = OpmlCodec.parse(bytes)
        var added = 0
        for (o in outlines) {
            val id = db.insertOrIgnoreSource(
                name = o.title,
                url = o.xmlUrl,
                siteUrl = o.htmlUrl,
                groupName = o.groupName,
                type = SourceType.FEED
            )
            if (id > 0L) added++
        }
        return added
    }

    fun exportOpml(): String {
        val outlines = db.getAllSources()
            .filter { it.type == SourceType.FEED }
            .map {
                OpmlOutline(
                    title = it.name,
                    xmlUrl = it.url,
                    htmlUrl = it.siteUrl,
                    groupName = it.groupName
                )
            }
        return OpmlCodec.export(outlines)
    }

    fun exportClipsMarkdown(): String {
        val clips = db.getAllClips()
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)
        val sb = StringBuilder()
        sb.append("# InfoHub 拾讯剪藏导出\n\n")
        for (c in clips) {
            sb.append("## ").append(c.title).append("\n\n")
            if (c.url.isNotBlank()) sb.append("- 原文：").append(c.url).append('\n')
            if (c.tags.isNotBlank()) sb.append("- 标签：").append(c.tags).append('\n')
            sb.append("- 时间：").append(sdf.format(Date(c.createdAt))).append(" · ")
                .append(c.wordCount).append("字 / 约").append(c.readingMinutes).append("分钟\n")
            if (c.aiSummary.isNotBlank()) {
                sb.append("\n### AI 摘要\n").append(c.aiSummary).append("\n")
            }
            if (c.note.isNotBlank()) {
                sb.append("\n> 批注：").append(c.note).append("\n")
            }
            val highlights = db.getHighlightsForClip(c.id)
            if (highlights.isNotEmpty()) {
                sb.append("\n### 划线摘录\n")
                for (h in highlights) {
                    if (h.quote.isNotBlank()) {
                        sb.append("- [").append(h.color.label).append("] ").append(h.quote).append('\n')
                    }
                }
            }
            sb.append("\n").append(c.content).append("\n\n")
        }
        return sb.toString()
    }

    fun exportFullBackupJson(): String {
        val sources = db.getAllSources().map { s ->
            mapOf(
                "name" to s.name,
                "url" to s.url,
                "siteUrl" to s.siteUrl,
                "groupName" to s.groupName,
                "type" to s.type.code,
                "enabled" to s.enabled,
                "ruleConfig" to s.ruleConfig
            )
        }
        val rules = db.getAllKeywordRules().map { r ->
            mapOf(
                "keyword" to r.keyword,
                "weight" to r.weight,
                "isBlock" to r.isBlock,
                "enabled" to r.enabled
            )
        }
        val clips = db.getAllClips().map { c ->
            val hlJson = HighlightCodec.serialize(db.getHighlightsForClip(c.id))
            mapOf(
                "dedupKey" to c.dedupKey,
                "title" to c.title,
                "url" to c.url,
                "content" to c.content,
                "wordCount" to c.wordCount,
                "readingMinutes" to c.readingMinutes,
                "tags" to c.tags,
                "note" to c.note,
                "isStarred" to c.isStarred,
                "isRead" to c.isRead,
                "createdAt" to c.createdAt,
                "updatedAt" to c.updatedAt,
                "aiSummary" to c.aiSummary,
                "aiKeyPoints" to c.aiKeyPoints,
                "aiTags" to c.aiTags,
                "highlightsJson" to hlJson
            )
        }
        val backup = mapOf(
            "schemaVersion" to 2,
            "app" to "InfoHub",
            "exportedAt" to System.currentTimeMillis(),
            "sources" to sources,
            "keywordRules" to rules,
            "clips" to clips
        )
        return MiniJson.stringify(backup)
    }

    fun restoreFullBackupJson(jsonText: String): Triple<Int, Int, Int> {
        val root = MiniJson.parseObject(jsonText)
        var srcCount = 0
        var ruleCount = 0
        var clipCount = 0

        val sources = root["sources"] as? List<*> ?: emptyList<Any>()
        for (entry in sources) {
            val obj = entry as? Map<*, *> ?: continue
            val url = (obj["url"] as? String)?.trim().orEmpty()
            if (url.isEmpty()) continue
            val id = db.insertOrIgnoreSource(
                name = (obj["name"] as? String).orEmpty(),
                url = url,
                siteUrl = (obj["siteUrl"] as? String).orEmpty(),
                groupName = (obj["groupName"] as? String).orEmpty(),
                type = SourceType.fromCode(obj["type"] as? String),
                ruleConfig = (obj["ruleConfig"] as? String).orEmpty()
            )
            if (id > 0L) srcCount++
        }

        val rules = root["keywordRules"] as? List<*> ?: emptyList<Any>()
        for (entry in rules) {
            val obj = entry as? Map<*, *> ?: continue
            val kw = (obj["keyword"] as? String)?.trim().orEmpty()
            if (kw.isEmpty()) continue
            db.upsertKeywordRule(
                keyword = kw,
                weight = (obj["weight"] as? Number)?.toInt() ?: 3,
                isBlock = (obj["isBlock"] as? Boolean) == true
            )
            ruleCount++
        }

        val clips = root["clips"] as? List<*> ?: emptyList<Any>()
        val now = System.currentTimeMillis()
        for (entry in clips) {
            val obj = entry as? Map<*, *> ?: continue
            val dedupKey = (obj["dedupKey"] as? String)?.trim().orEmpty()
            val title = (obj["title"] as? String)?.trim().orEmpty()
            if (dedupKey.isEmpty() || title.isEmpty()) continue
            val clipId = db.upsertClipTransactional(
                ClipItem(
                    id = 0L,
                    dedupKey = dedupKey,
                    title = title,
                    url = (obj["url"] as? String).orEmpty(),
                    content = (obj["content"] as? String).orEmpty(),
                    wordCount = (obj["wordCount"] as? Number)?.toInt() ?: 0,
                    readingMinutes = (obj["readingMinutes"] as? Number)?.toInt() ?: 1,
                    tags = (obj["tags"] as? String).orEmpty(),
                    note = (obj["note"] as? String).orEmpty(),
                    isStarred = (obj["isStarred"] as? Boolean) == true,
                    isRead = (obj["isRead"] as? Boolean) == true,
                    createdAt = (obj["createdAt"] as? Number)?.toLong() ?: now,
                    updatedAt = (obj["updatedAt"] as? Number)?.toLong() ?: now,
                    aiSummary = (obj["aiSummary"] as? String).orEmpty(),
                    aiKeyPoints = (obj["aiKeyPoints"] as? String).orEmpty(),
                    aiTags = (obj["aiTags"] as? String).orEmpty()
                )
            )
            val hlJson = (obj["highlightsJson"] as? String).orEmpty()
            if (hlJson.isNotBlank() && db.getHighlightsForClip(clipId).isEmpty()) {
                for (h in HighlightCodec.deserialize(hlJson, clipId)) {
                    db.insertHighlight(h)
                }
            }
            clipCount++
        }
        return Triple(srcCount, ruleCount, clipCount)
    }
}
