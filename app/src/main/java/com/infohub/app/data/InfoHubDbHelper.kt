package com.infohub.app.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import com.infohub.app.core.CircuitRecord
import com.infohub.app.core.CircuitState
import com.infohub.app.core.CircuitStore
import com.infohub.app.core.CjkTokenizer
import com.infohub.app.core.ClusterAssignment
import com.infohub.app.core.CustomRuleParser
import com.infohub.app.core.DedupCandidate
import com.infohub.app.core.HighlightColor
import com.infohub.app.core.HtmlListRule
import com.infohub.app.core.JsonListRule
import com.infohub.app.core.KeywordRadar
import com.infohub.app.core.KeywordRule
import com.infohub.app.core.TextHighlight

/**
 * SQLite v2 database helper with lossless v1 -> v2 migration:
 * - Compatible with Android 8.0 SQLite 3.19 (no DROP/ALTER COLUMN; uses PRAGMA table_info + safe DEFAULT).
 * - Preserves all existing v1 user data; never drops tables.
 * - Rebuilds FTS search_index according to persisted meta.fts_engine (fts5/fts4/like) at end of migration.
 */
class InfoHubDbHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION),
    CircuitStore {

    @Volatile
    var ftsEngine: String = ENGINE_LIKE
        private set

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS meta (
                k TEXT PRIMARY KEY,
                v TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS sources (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                url TEXT NOT NULL UNIQUE,
                site_url TEXT NOT NULL DEFAULT '',
                group_name TEXT NOT NULL DEFAULT '默认分组',
                source_type TEXT NOT NULL DEFAULT 'FEED',
                enabled INTEGER NOT NULL DEFAULT 1,
                etag TEXT NOT NULL DEFAULT '',
                last_modified TEXT NOT NULL DEFAULT '',
                last_content_hash TEXT NOT NULL DEFAULT '',
                last_status_code INTEGER NOT NULL DEFAULT 0,
                last_latency_ms INTEGER NOT NULL DEFAULT 0,
                not_modified_count INTEGER NOT NULL DEFAULT 0,
                consecutive_failures INTEGER NOT NULL DEFAULT 0,
                circuit_state TEXT NOT NULL DEFAULT 'CLOSED',
                cooldown_until_wall_ms INTEGER NOT NULL DEFAULT 0,
                cooldown_until_elapsed_ms INTEGER NOT NULL DEFAULT 0,
                last_error TEXT NOT NULL DEFAULT '',
                last_checked_at INTEGER NOT NULL DEFAULT 0,
                rule_config TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS feed_items (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                source_id INTEGER NOT NULL,
                guid TEXT NOT NULL,
                title TEXT NOT NULL,
                link TEXT NOT NULL,
                normalized_url TEXT NOT NULL DEFAULT '',
                summary TEXT NOT NULL DEFAULT '',
                author TEXT NOT NULL DEFAULT '',
                published_at INTEGER NOT NULL DEFAULT 0,
                fetched_at INTEGER NOT NULL DEFAULT 0,
                score INTEGER NOT NULL DEFAULT 0,
                blocked INTEGER NOT NULL DEFAULT 0,
                matched_keywords TEXT NOT NULL DEFAULT '',
                is_read INTEGER NOT NULL DEFAULT 0,
                cluster_root_id INTEGER NOT NULL DEFAULT 0,
                simhash INTEGER NOT NULL DEFAULT 0,
                UNIQUE(source_id, guid),
                FOREIGN KEY(source_id) REFERENCES sources(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_feed_items_fetched ON feed_items(fetched_at DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_feed_items_norm_url ON feed_items(normalized_url)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_feed_items_cluster ON feed_items(cluster_root_id)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS clips (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                dedup_key TEXT NOT NULL UNIQUE,
                title TEXT NOT NULL,
                url TEXT NOT NULL DEFAULT '',
                content TEXT NOT NULL DEFAULT '',
                word_count INTEGER NOT NULL DEFAULT 0,
                reading_minutes INTEGER NOT NULL DEFAULT 1,
                tags TEXT NOT NULL DEFAULT '',
                note TEXT NOT NULL DEFAULT '',
                is_starred INTEGER NOT NULL DEFAULT 0,
                is_read INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL DEFAULT 0,
                ai_summary TEXT NOT NULL DEFAULT '',
                ai_key_points TEXT NOT NULL DEFAULT '',
                ai_tags TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_clips_created ON clips(created_at DESC)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS clip_highlights (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                clip_id INTEGER NOT NULL,
                start_offset INTEGER NOT NULL,
                end_offset INTEGER NOT NULL,
                color TEXT NOT NULL DEFAULT 'YELLOW',
                quote TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL DEFAULT 0,
                FOREIGN KEY(clip_id) REFERENCES clips(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_highlights_clip ON clip_highlights(clip_id)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS pending_clips (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                dedup_key TEXT NOT NULL UNIQUE,
                raw_title TEXT NOT NULL DEFAULT '',
                normalized_url TEXT NOT NULL DEFAULT '',
                raw_text TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS keyword_rules (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                keyword TEXT NOT NULL UNIQUE,
                weight INTEGER NOT NULL DEFAULT 3,
                is_block INTEGER NOT NULL DEFAULT 0,
                enabled INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent()
        )

        seedDefaultSources(db)
        seedV2RulePresetSources(db)
        seedDefaultKeywordRules(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            migrateV1ToV2(db)
        }
        if (oldVersion < 3) {
            migrateV2ToV3(db)
        }
    }

    private fun migrateV2ToV3(db: SQLiteDatabase) {
        db.beginTransaction()
        try {
            // Fix preset GitHub Search URL containing unescaped '>' (stars:>500 -> stars:%3E500)
            val fixedUrl = "https://api.github.com/search/repositories?q=language:kotlin+stars:%3E500&sort=updated&per_page=15"
            val hasFixedAlready = db.rawQuery(
                "SELECT 1 FROM sources WHERE url = ? LIMIT 1",
                arrayOf(fixedUrl)
            ).use { it.moveToFirst() }
            if (hasFixedAlready) {
                db.execSQL("DELETE FROM sources WHERE url LIKE '%stars:>500%'")
            } else {
                db.execSQL(
                    "UPDATE sources SET url = REPLACE(url, 'stars:>500', 'stars:%3E500') " +
                        "WHERE url LIKE '%stars:>500%'"
                )
            }

            // Reset historical failures & tripped circuits caused by Fake-IP 198.18.x.x / fc00:: or unescaped '>'
            db.execSQL(
                "UPDATE sources SET consecutive_failures = 0, circuit_state = 'CLOSED', " +
                    "cooldown_until_wall_ms = 0, cooldown_until_elapsed_ms = 0, last_error = '' " +
                    "WHERE last_error LIKE '%198.18.%' OR last_error LIKE '%198.19.%' " +
                    "OR last_error LIKE '%fc00:%' OR last_error LIKE '%stars:>500%' " +
                    "OR last_error LIKE '%无效的 URL%'"
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun migrateV1ToV2(db: SQLiteDatabase) {
        db.beginTransaction()
        try {
            // Safe SQLite 3.19 additive schema evolution (PRAGMA table_info check + non-null DEFAULT)
            addColumnIfMissing(db, "sources", "rule_config", "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing(db, "feed_items", "cluster_root_id", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(db, "feed_items", "simhash", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(db, "clips", "ai_summary", "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing(db, "clips", "ai_key_points", "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing(db, "clips", "ai_tags", "TEXT NOT NULL DEFAULT ''")

            db.execSQL("CREATE INDEX IF NOT EXISTS idx_feed_items_cluster ON feed_items(cluster_root_id)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS clip_highlights (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    clip_id INTEGER NOT NULL,
                    start_offset INTEGER NOT NULL,
                    end_offset INTEGER NOT NULL,
                    color TEXT NOT NULL DEFAULT 'YELLOW',
                    quote TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL DEFAULT 0,
                    FOREIGN KEY(clip_id) REFERENCES clips(id) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_highlights_clip ON clip_highlights(clip_id)")

            seedV2RulePresetSources(db)

            // Rebuild FTS index according to persisted meta.fts_engine so new clip AI columns are indexed
            val savedEngine = readMeta(db, META_FTS_ENGINE)
            if (savedEngine == ENGINE_FTS5 || savedEngine == ENGINE_FTS4) {
                ftsEngine = savedEngine
                rebuildSearchIndexInTx(db, savedEngine)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun addColumnIfMissing(db: SQLiteDatabase, table: String, column: String, definition: String) {
        var exists = false
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            val nameIdx = c.getColumnIndex("name")
            while (c.moveToNext()) {
                if (nameIdx >= 0 && c.getString(nameIdx) == column) {
                    exists = true
                    break
                }
            }
        }
        if (!exists) {
            db.execSQL("ALTER TABLE $table ADD COLUMN $column $definition")
        }
    }

    private fun rebuildSearchIndexInTx(db: SQLiteDatabase, engine: String) {
        db.execSQL("DROP TABLE IF EXISTS search_index")
        createSearchIndexTable(db, engine)

        db.rawQuery("SELECT id, title, summary, matched_keywords, author FROM feed_items", null).use { c ->
            while (c.moveToNext()) {
                upsertSearchIndexRow(
                    db = db,
                    itemType = TYPE_RADAR,
                    itemId = c.getLong(0),
                    title = c.getString(1).orEmpty(),
                    body = c.getString(2).orEmpty(),
                    tags = c.getString(3).orEmpty(),
                    note = c.getString(4).orEmpty()
                )
            }
        }
        db.rawQuery("SELECT id, title, content, tags, note, ai_summary, ai_tags FROM clips", null).use { c ->
            while (c.moveToNext()) {
                val mergedTags = mergeTagText(c.getString(3).orEmpty(), c.getString(6).orEmpty())
                val mergedNote = listOf(c.getString(4).orEmpty(), c.getString(5).orEmpty())
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
                upsertSearchIndexRow(
                    db = db,
                    itemType = TYPE_CLIP,
                    itemId = c.getLong(0),
                    title = c.getString(1).orEmpty(),
                    body = c.getString(2).orEmpty(),
                    tags = mergedTags,
                    note = mergedNote
                )
            }
        }
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (db.isReadOnly) return
        ensureFtsEngineInitialized(db)
    }

    private fun ensureFtsEngineInitialized(db: SQLiteDatabase) {
        db.beginTransaction()
        try {
            val saved = readMeta(db, META_FTS_ENGINE)
            val engine = if (saved != null) {
                saved
            } else {
                val detected = detectFtsEngine(db)
                writeMeta(db, META_FTS_ENGINE, detected)
                detected
            }
            if (engine == ENGINE_FTS5 || engine == ENGINE_FTS4) {
                createSearchIndexTable(db, engine)
            }
            ftsEngine = engine
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun createSearchIndexTable(db: SQLiteDatabase, engine: String) {
        if (engine == ENGINE_FTS5) {
            db.execSQL(
                """
                CREATE VIRTUAL TABLE IF NOT EXISTS search_index USING fts5(
                    item_type UNINDEXED,
                    item_id UNINDEXED,
                    title_grams,
                    body_grams,
                    tags_grams,
                    note_grams
                )
                """.trimIndent()
            )
        } else if (engine == ENGINE_FTS4) {
            db.execSQL(
                """
                CREATE VIRTUAL TABLE IF NOT EXISTS search_index USING fts4(
                    item_type,
                    item_id,
                    title_grams,
                    body_grams,
                    tags_grams,
                    note_grams,
                    notindexed=item_type,
                    notindexed=item_id
                )
                """.trimIndent()
            )
        }
    }

    private fun detectFtsEngine(db: SQLiteDatabase): String {
        if (tryProbeVirtualTable(db, "CREATE VIRTUAL TABLE IF NOT EXISTS _fts_probe USING fts5(x)")) {
            return ENGINE_FTS5
        }
        if (tryProbeVirtualTable(db, "CREATE VIRTUAL TABLE IF NOT EXISTS _fts_probe USING fts4(x)")) {
            return ENGINE_FTS4
        }
        return ENGINE_LIKE
    }

    private fun tryProbeVirtualTable(db: SQLiteDatabase, createSql: String): Boolean {
        return try {
            db.execSQL(createSql)
            db.execSQL("DROP TABLE IF EXISTS _fts_probe")
            true
        } catch (_: SQLiteException) {
            try {
                db.execSQL("DROP TABLE IF EXISTS _fts_probe")
            } catch (_: SQLiteException) {
                // ignore
            }
            false
        }
    }

    private fun readMeta(db: SQLiteDatabase, key: String): String? {
        db.rawQuery("SELECT v FROM meta WHERE k = ?", arrayOf(key)).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    private fun writeMeta(db: SQLiteDatabase, key: String, value: String) {
        val cv = ContentValues().apply {
            put("k", key)
            put("v", value)
        }
        db.insertWithOnConflict("meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun seedDefaultSources(db: SQLiteDatabase) {
        val defaults = listOf(
            arrayOf("阮一峰的网络日志", "https://www.ruanyifeng.com/blog/atom.xml", "https://www.ruanyifeng.com/blog/", "技术博客"),
            arrayOf("少数派", "https://sspai.com/feed", "https://sspai.com/", "效率与工具"),
            arrayOf("Hacker News Frontpage", "https://hnrss.org/frontpage", "https://news.ycombinator.com/", "极客前沿"),
            arrayOf("The GitHub Blog", "https://github.blog/feed/", "https://github.blog/", "开源动态"),
            arrayOf("V2EX 最热", "https://www.v2ex.com/index.xml", "https://www.v2ex.com/", "极客前沿")
        )
        for (src in defaults) {
            val cv = ContentValues().apply {
                put("name", src[0])
                put("url", src[1])
                put("site_url", src[2])
                put("group_name", src[3])
                put("source_type", SourceType.FEED.code)
                put("enabled", 1)
                put("rule_config", "")
            }
            db.insertWithOnConflict("sources", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    private fun seedV2RulePresetSources(db: SQLiteDatabase) {
        val jsonRule = CustomRuleParser.serializeJsonRuleConfig(
            JsonListRule(
                itemsPath = "items",
                titlePath = "full_name",
                linkPath = "html_url",
                summaryPath = "description"
            )
        )
        val cvJson = ContentValues().apply {
            put("name", "GitHub Kotlin 热门 (JSON规则)")
            put("url", "https://api.github.com/search/repositories?q=language:kotlin+stars:%3E500&sort=updated&per_page=15")
            put("site_url", "https://github.com/topics/kotlin")
            put("group_name", "开源动态")
            put("source_type", SourceType.JSON_LIST.code)
            put("enabled", 1)
            put("rule_config", jsonRule)
        }
        db.insertWithOnConflict("sources", null, cvJson, SQLiteDatabase.CONFLICT_IGNORE)

        val htmlRule = CustomRuleParser.serializeHtmlRuleConfig(
            HtmlListRule(hrefPrefix = "/blog/", minTitleLen = 10, maxItems = 20)
        )
        val cvHtml = ContentValues().apply {
            put("name", "Go 官方博客 (HTML规则)")
            put("url", "https://go.dev/blog/all")
            put("site_url", "https://go.dev/blog/")
            put("group_name", "技术博客")
            put("source_type", SourceType.HTML_LIST.code)
            put("enabled", 1)
            put("rule_config", htmlRule)
        }
        db.insertWithOnConflict("sources", null, cvHtml, SQLiteDatabase.CONFLICT_IGNORE)
    }

    private fun seedDefaultKeywordRules(db: SQLiteDatabase) {
        val rules = listOf(
            Triple("AI", 4, 0),
            Triple("Android", 4, 0),
            Triple("Kotlin", 4, 0),
            Triple("开源", 3, 0),
            Triple("安全", 3, 0),
            Triple("推广广告", -10, 1)
        )
        for ((kw, weight, block) in rules) {
            val cv = ContentValues().apply {
                put("keyword", kw)
                put("weight", weight)
                put("is_block", block)
                put("enabled", 1)
            }
            db.insertWithOnConflict("keyword_rules", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    // ---- CircuitStore implementation ----

    override fun load(sourceId: Long): CircuitRecord {
        val db = readableDatabase
        db.rawQuery(
            """
            SELECT circuit_state, consecutive_failures, cooldown_until_wall_ms,
                   cooldown_until_elapsed_ms, last_error
            FROM sources WHERE id = ?
            """.trimIndent(),
            arrayOf(sourceId.toString())
        ).use { c ->
            if (!c.moveToFirst()) return CircuitRecord(sourceId)
            val state = try {
                CircuitState.valueOf(c.getString(0))
            } catch (_: Exception) {
                CircuitState.CLOSED
            }
            return CircuitRecord(
                sourceId = sourceId,
                state = state,
                consecutiveFailures = c.getInt(1),
                cooldownUntilWallMs = c.getLong(2),
                cooldownUntilElapsedMs = c.getLong(3),
                lastError = c.getString(4).orEmpty()
            )
        }
    }

    override fun save(record: CircuitRecord) {
        val cv = ContentValues().apply {
            put("circuit_state", record.state.name)
            put("consecutive_failures", record.consecutiveFailures)
            put("cooldown_until_wall_ms", record.cooldownUntilWallMs)
            put("cooldown_until_elapsed_ms", record.cooldownUntilElapsedMs)
            put("last_error", record.lastError)
        }
        writableDatabase.update("sources", cv, "id = ?", arrayOf(record.sourceId.toString()))
    }

    // ---- Sources CRUD ----

    fun getAllSources(): List<InfoSource> {
        val list = ArrayList<InfoSource>()
        readableDatabase.rawQuery(
            "SELECT * FROM sources ORDER BY group_name ASC, name ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(cursorToSource(c))
            }
        }
        return list
    }

    fun getSourceById(sourceId: Long): InfoSource? {
        readableDatabase.rawQuery(
            "SELECT * FROM sources WHERE id = ?",
            arrayOf(sourceId.toString())
        ).use { c ->
            return if (c.moveToFirst()) cursorToSource(c) else null
        }
    }

    fun insertOrIgnoreSource(
        name: String,
        url: String,
        siteUrl: String,
        groupName: String,
        type: SourceType,
        ruleConfig: String = ""
    ): Long {
        val cv = ContentValues().apply {
            put("name", name.trim().ifBlank { url })
            put("url", url.trim())
            put("site_url", siteUrl.trim())
            put("group_name", groupName.trim().ifBlank { "默认分组" })
            put("source_type", type.code)
            put("enabled", 1)
            put("rule_config", ruleConfig)
        }
        return writableDatabase.insertWithOnConflict("sources", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun setSourceEnabled(sourceId: Long, enabled: Boolean) {
        val cv = ContentValues().apply { put("enabled", if (enabled) 1 else 0) }
        writableDatabase.update("sources", cv, "id = ?", arrayOf(sourceId.toString()))
    }

    fun deleteSource(sourceId: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (ftsEngine != ENGINE_LIKE) {
                db.rawQuery(
                    "SELECT id FROM feed_items WHERE source_id = ?",
                    arrayOf(sourceId.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        deleteSearchIndexRow(db, TYPE_RADAR, c.getLong(0))
                    }
                }
            }
            db.delete("sources", "id = ?", arrayOf(sourceId.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun updateSourceFetchSuccess(
        sourceId: Long,
        statusCode: Int,
        latencyMs: Long,
        etag: String?,
        lastModified: String?,
        contentHash: String?,
        isNotModified: Boolean,
        checkedAtMs: Long
    ) {
        val db = writableDatabase
        if (isNotModified) {
            db.execSQL(
                """
                UPDATE sources
                SET last_status_code = ?,
                    last_latency_ms = ?,
                    not_modified_count = not_modified_count + 1,
                    last_checked_at = ?,
                    last_error = ''
                WHERE id = ?
                """.trimIndent(),
                arrayOf(statusCode, latencyMs, checkedAtMs, sourceId)
            )
            return
        }
        val cv = ContentValues().apply {
            put("last_status_code", statusCode)
            put("last_latency_ms", latencyMs)
            if (!etag.isNullOrBlank()) put("etag", etag)
            if (!lastModified.isNullOrBlank()) put("last_modified", lastModified)
            if (!contentHash.isNullOrBlank()) put("last_content_hash", contentHash)
            put("last_checked_at", checkedAtMs)
            put("last_error", "")
        }
        db.update("sources", cv, "id = ?", arrayOf(sourceId.toString()))
    }

    fun updateSourceFetchError(sourceId: Long, statusCode: Int, latencyMs: Long, error: String, checkedAtMs: Long) {
        val cv = ContentValues().apply {
            put("last_status_code", statusCode)
            put("last_latency_ms", latencyMs)
            put("last_error", error.take(240))
            put("last_checked_at", checkedAtMs)
        }
        writableDatabase.update("sources", cv, "id = ?", arrayOf(sourceId.toString()))
    }

    // ---- Radar Items + Deduplication Clustering ----

    fun insertRadarItemsTransactional(items: List<RadarItem>): List<RadarItem> {
        if (items.isEmpty()) return emptyList()
        val db = writableDatabase
        val inserted = ArrayList<RadarItem>()
        db.beginTransaction()
        try {
            for (item in items) {
                val cv = ContentValues().apply {
                    put("source_id", item.sourceId)
                    put("guid", item.guid)
                    put("title", item.title)
                    put("link", item.link)
                    put("normalized_url", item.normalizedUrl)
                    put("summary", item.summary)
                    put("author", item.author)
                    put("published_at", item.publishedAt)
                    put("fetched_at", item.fetchedAt)
                    put("score", item.score)
                    put("blocked", if (item.blocked) 1 else 0)
                    put("matched_keywords", item.matchedKeywords)
                    put("is_read", if (item.isRead) 1 else 0)
                    put("cluster_root_id", 0L)
                    put("simhash", 0L)
                }
                val rowId = db.insertWithOnConflict("feed_items", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                if (rowId > 0L) {
                    inserted.add(item.copy(id = rowId))
                    upsertSearchIndexRow(
                        db = db,
                        itemType = TYPE_RADAR,
                        itemId = rowId,
                        title = item.title,
                        body = item.summary,
                        tags = item.matchedKeywords,
                        note = item.author
                    )
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return inserted
    }

    fun getRecentDedupCandidates(cutoffMs: Long, limit: Int): List<DedupCandidate> {
        val list = ArrayList<DedupCandidate>()
        readableDatabase.rawQuery(
            """
            SELECT id, title, source_id, score,
                   CASE WHEN published_at > 0 THEN published_at ELSE fetched_at END AS ts
            FROM feed_items
            WHERE blocked = 0 AND fetched_at >= ?
            ORDER BY ts DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(cutoffMs.toString(), limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    DedupCandidate(
                        id = c.getLong(0),
                        title = c.getString(1).orEmpty(),
                        sourceId = c.getLong(2),
                        score = c.getInt(3),
                        timestampMs = c.getLong(4)
                    )
                )
            }
        }
        return list
    }

    fun applyClusterAssignmentsTransactional(assignments: List<ClusterAssignment>) {
        if (assignments.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (a in assignments) {
                val cv = ContentValues().apply {
                    put("cluster_root_id", a.clusterRootId)
                    put("simhash", a.simHash)
                }
                db.update("feed_items", cv, "id = ?", arrayOf(a.itemId.toString()))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun queryRadarItems(
        highScoreOnly: Boolean = false,
        groupFilter: String? = null,
        collapseDuplicates: Boolean = true,
        limit: Int = 200
    ): List<RadarItem> {
        val clippedKeys = getAllClippedKeys()
        val clusterCounts = getClusterCounts()

        val args = ArrayList<String>()
        val where = StringBuilder("WHERE fi.blocked = 0")
        if (highScoreOnly) {
            where.append(" AND fi.score >= ?")
            args.add(KeywordRadar.HIGH_SCORE_THRESHOLD.toString())
        }
        if (!groupFilter.isNullOrBlank()) {
            where.append(" AND s.group_name = ?")
            args.add(groupFilter)
        }
        if (collapseDuplicates) {
            where.append(" AND (fi.cluster_root_id = 0 OR fi.cluster_root_id = fi.id)")
        }

        val sql = """
            SELECT fi.id, fi.source_id, s.name, s.group_name, fi.guid, fi.title, fi.link,
                   fi.normalized_url, fi.summary, fi.author, fi.published_at, fi.fetched_at,
                   fi.score, fi.blocked, fi.matched_keywords, fi.is_read, fi.cluster_root_id
            FROM feed_items fi
            INNER JOIN sources s ON fi.source_id = s.id
            $where
            ORDER BY CASE WHEN fi.published_at > 0 THEN fi.published_at ELSE fi.fetched_at END DESC
            LIMIT $limit
        """.trimIndent()

        val list = ArrayList<RadarItem>()
        readableDatabase.rawQuery(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val normUrl = c.getString(7).orEmpty()
                val rootId = c.getLong(16)
                val count = if (rootId == id) (clusterCounts[id] ?: 1) else 1
                list.add(
                    RadarItem(
                        id = id,
                        sourceId = c.getLong(1),
                        sourceName = c.getString(2).orEmpty(),
                        groupName = c.getString(3).orEmpty(),
                        guid = c.getString(4).orEmpty(),
                        title = c.getString(5).orEmpty(),
                        link = c.getString(6).orEmpty(),
                        normalizedUrl = normUrl,
                        summary = c.getString(8).orEmpty(),
                        author = c.getString(9).orEmpty(),
                        publishedAt = c.getLong(10),
                        fetchedAt = c.getLong(11),
                        score = c.getInt(12),
                        blocked = c.getInt(13) == 1,
                        matchedKeywords = c.getString(14).orEmpty(),
                        isRead = c.getInt(15) == 1,
                        isClipped = normUrl.isNotEmpty() && normUrl in clippedKeys,
                        clusterRootId = rootId,
                        clusterCount = count
                    )
                )
            }
        }
        return list
    }

    fun queryTopRadarItems(limit: Int): List<RadarItem> {
        val items = queryRadarItems(
            highScoreOnly = false,
            groupFilter = null,
            collapseDuplicates = true,
            limit = 100
        )
        return items
            .sortedWith(compareByDescending<RadarItem> { it.score }.thenByDescending { it.clusterCount }.thenByDescending { it.fetchedAt })
            .take(limit)
    }

    private fun getClusterCounts(): Map<Long, Int> {
        val counts = HashMap<Long, Int>()
        readableDatabase.rawQuery(
            "SELECT cluster_root_id, COUNT(*) FROM feed_items WHERE blocked = 0 AND cluster_root_id > 0 GROUP BY cluster_root_id",
            null
        ).use { c ->
            while (c.moveToNext()) {
                counts[c.getLong(0)] = c.getInt(1)
            }
        }
        return counts
    }

    fun markRadarItemRead(itemId: Long, isRead: Boolean = true) {
        val cv = ContentValues().apply { put("is_read", if (isRead) 1 else 0) }
        writableDatabase.update("feed_items", cv, "id = ?", arrayOf(itemId.toString()))
    }

    fun rescoreAllRadarItems(rules: List<KeywordRule>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.rawQuery("SELECT id, title, summary FROM feed_items", null).use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val title = c.getString(1).orEmpty()
                    val summary = c.getString(2).orEmpty()
                    val res = KeywordRadar.evaluate(title, summary, rules)
                    val cv = ContentValues().apply {
                        put("score", res.score)
                        put("blocked", if (res.blocked) 1 else 0)
                        put("matched_keywords", res.matchedKeywords.joinToString(","))
                    }
                    db.update("feed_items", cv, "id = ?", arrayOf(id.toString()))
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // ---- Pending Clips Queue ----

    fun enqueuePendingClip(
        dedupKey: String,
        rawTitle: String,
        normalizedUrl: String,
        rawText: String,
        createdAt: Long
    ): Boolean {
        val cv = ContentValues().apply {
            put("dedup_key", dedupKey)
            put("raw_title", rawTitle)
            put("normalized_url", normalizedUrl)
            put("raw_text", rawText)
            put("created_at", createdAt)
        }
        val rowId = writableDatabase.insertWithOnConflict(
            "pending_clips",
            null,
            cv,
            SQLiteDatabase.CONFLICT_IGNORE
        )
        return rowId > 0L
    }

    fun getPendingClips(): List<PendingClip> {
        val list = ArrayList<PendingClip>()
        readableDatabase.rawQuery(
            "SELECT id, dedup_key, raw_title, normalized_url, raw_text, created_at FROM pending_clips ORDER BY id ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    PendingClip(
                        id = c.getLong(0),
                        dedupKey = c.getString(1).orEmpty(),
                        rawTitle = c.getString(2).orEmpty(),
                        normalizedUrl = c.getString(3).orEmpty(),
                        rawText = c.getString(4).orEmpty(),
                        createdAt = c.getLong(5)
                    )
                )
            }
        }
        return list
    }

    fun deletePendingClip(pendingId: Long) {
        writableDatabase.delete("pending_clips", "id = ?", arrayOf(pendingId.toString()))
    }

    // ---- Clips + AI Summary + Highlights CRUD ----

    fun upsertClipTransactional(clip: ClipItem): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            var existingId = -1L
            db.rawQuery("SELECT id FROM clips WHERE dedup_key = ?", arrayOf(clip.dedupKey)).use { c ->
                if (c.moveToFirst()) existingId = c.getLong(0)
            }

            val cv = ContentValues().apply {
                put("dedup_key", clip.dedupKey)
                put("title", clip.title)
                put("url", clip.url)
                put("content", clip.content)
                put("word_count", clip.wordCount)
                put("reading_minutes", clip.readingMinutes)
                put("tags", clip.tags)
                put("note", clip.note)
                put("is_starred", if (clip.isStarred) 1 else 0)
                put("is_read", if (clip.isRead) 1 else 0)
                put("updated_at", clip.updatedAt)
                put("ai_summary", clip.aiSummary)
                put("ai_key_points", clip.aiKeyPoints)
                put("ai_tags", clip.aiTags)
            }

            val finalId = if (existingId > 0L) {
                db.update("clips", cv, "id = ?", arrayOf(existingId.toString()))
                existingId
            } else {
                cv.put("created_at", clip.createdAt)
                db.insertOrThrow("clips", null, cv)
            }

            upsertSearchIndexRow(
                db = db,
                itemType = TYPE_CLIP,
                itemId = finalId,
                title = clip.title,
                body = clip.content,
                tags = mergeTagText(clip.tags, clip.aiTags),
                note = listOf(clip.note, clip.aiSummary).filter { it.isNotBlank() }.joinToString(" ")
            )
            db.setTransactionSuccessful()
            return finalId
        } finally {
            db.endTransaction()
        }
    }

    fun updateClipMetaTransactional(
        clipId: Long,
        tags: String,
        note: String,
        isStarred: Boolean,
        isRead: Boolean,
        updatedAt: Long
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put("tags", tags.trim())
                put("note", note.trim())
                put("is_starred", if (isStarred) 1 else 0)
                put("is_read", if (isRead) 1 else 0)
                put("updated_at", updatedAt)
            }
            db.update("clips", cv, "id = ?", arrayOf(clipId.toString()))

            db.rawQuery("SELECT title, content, ai_summary, ai_tags FROM clips WHERE id = ?", arrayOf(clipId.toString())).use { c ->
                if (c.moveToFirst()) {
                    upsertSearchIndexRow(
                        db = db,
                        itemType = TYPE_CLIP,
                        itemId = clipId,
                        title = c.getString(0).orEmpty(),
                        body = c.getString(1).orEmpty(),
                        tags = mergeTagText(tags.trim(), c.getString(3).orEmpty()),
                        note = listOf(note.trim(), c.getString(2).orEmpty()).filter { it.isNotBlank() }.joinToString(" ")
                    )
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun updateClipAiResultTransactional(
        clipId: Long,
        aiSummary: String,
        aiKeyPoints: String,
        aiTags: String,
        updatedAt: Long
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            var currentTitle = ""
            var currentContent = ""
            var currentTags = ""
            var currentNote = ""
            db.rawQuery("SELECT title, content, tags, note FROM clips WHERE id = ?", arrayOf(clipId.toString())).use { c ->
                if (c.moveToFirst()) {
                    currentTitle = c.getString(0).orEmpty()
                    currentContent = c.getString(1).orEmpty()
                    currentTags = c.getString(2).orEmpty()
                    currentNote = c.getString(3).orEmpty()
                }
            }
            val mergedTags = mergeTagText(currentTags, aiTags)
            val cv = ContentValues().apply {
                put("ai_summary", aiSummary.trim())
                put("ai_key_points", aiKeyPoints.trim())
                put("ai_tags", aiTags.trim())
                put("tags", mergedTags)
                put("updated_at", updatedAt)
            }
            db.update("clips", cv, "id = ?", arrayOf(clipId.toString()))

            upsertSearchIndexRow(
                db = db,
                itemType = TYPE_CLIP,
                itemId = clipId,
                title = currentTitle,
                body = currentContent,
                tags = mergedTags,
                note = listOf(currentNote, aiSummary.trim()).filter { it.isNotBlank() }.joinToString(" ")
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun deleteClipTransactional(clipId: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("clips", "id = ?", arrayOf(clipId.toString()))
            deleteSearchIndexRow(db, TYPE_CLIP, clipId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun insertHighlight(highlight: TextHighlight): Long {
        val cv = ContentValues().apply {
            put("clip_id", highlight.clipId)
            put("start_offset", highlight.startOffset)
            put("end_offset", highlight.endOffset)
            put("color", highlight.color.name)
            put("quote", highlight.quote.take(400))
            put("created_at", if (highlight.createdAt > 0L) highlight.createdAt else System.currentTimeMillis())
        }
        return writableDatabase.insert("clip_highlights", null, cv)
    }

    fun getHighlightsForClip(clipId: Long): List<TextHighlight> {
        val list = ArrayList<TextHighlight>()
        readableDatabase.rawQuery(
            "SELECT id, clip_id, start_offset, end_offset, color, quote, created_at FROM clip_highlights WHERE clip_id = ? ORDER BY start_offset ASC",
            arrayOf(clipId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    TextHighlight(
                        id = c.getLong(0),
                        clipId = c.getLong(1),
                        startOffset = c.getInt(2),
                        endOffset = c.getInt(3),
                        color = HighlightColor.fromName(c.getString(4)),
                        quote = c.getString(5).orEmpty(),
                        createdAt = c.getLong(6)
                    )
                )
            }
        }
        return list
    }

    fun clearHighlightsForClip(clipId: Long) {
        writableDatabase.delete("clip_highlights", "clip_id = ?", arrayOf(clipId.toString()))
    }

    fun getAllClips(starredOnly: Boolean = false, unreadOnly: Boolean = false): List<ClipItem> {
        val where = StringBuilder("WHERE 1=1")
        if (starredOnly) where.append(" AND is_starred = 1")
        if (unreadOnly) where.append(" AND is_read = 0")
        val list = ArrayList<ClipItem>()
        readableDatabase.rawQuery(
            "SELECT * FROM clips $where ORDER BY created_at DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(cursorToClip(c))
            }
        }
        return list
    }

    fun getClipById(clipId: Long): ClipItem? {
        readableDatabase.rawQuery(
            "SELECT * FROM clips WHERE id = ?",
            arrayOf(clipId.toString())
        ).use { c ->
            return if (c.moveToFirst()) cursorToClip(c) else null
        }
    }

    private fun getAllClippedKeys(): Set<String> {
        val set = HashSet<String>()
        readableDatabase.rawQuery("SELECT dedup_key FROM clips", null).use { c ->
            while (c.moveToNext()) {
                set.add(c.getString(0).orEmpty())
            }
        }
        return set
    }

    // ---- Keyword Rules CRUD ----

    fun getAllKeywordRules(): List<KeywordRule> {
        val list = ArrayList<KeywordRule>()
        readableDatabase.rawQuery(
            "SELECT id, keyword, weight, is_block, enabled FROM keyword_rules ORDER BY is_block ASC, weight DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    KeywordRule(
                        id = c.getLong(0),
                        keyword = c.getString(1).orEmpty(),
                        weight = c.getInt(2),
                        isBlock = c.getInt(3) == 1,
                        enabled = c.getInt(4) == 1
                    )
                )
            }
        }
        return list
    }

    fun upsertKeywordRule(keyword: String, weight: Int, isBlock: Boolean) {
        val cv = ContentValues().apply {
            put("keyword", keyword.trim())
            put("weight", weight)
            put("is_block", if (isBlock) 1 else 0)
            put("enabled", 1)
        }
        writableDatabase.insertWithOnConflict("keyword_rules", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deleteKeywordRule(ruleId: Long) {
        writableDatabase.delete("keyword_rules", "id = ?", arrayOf(ruleId.toString()))
    }

    // ---- Local Search (FTS5 -> FTS4 -> LIKE ESCAPE) ----

    fun searchLocal(rawQuery: String, limit: Int = 60): List<LocalSearchHit> {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) return emptyList()

        val matchExpr = if (ftsEngine != ENGINE_LIKE) {
            CjkTokenizer.buildFtsMatchQuery(trimmed)
        } else {
            null
        }

        return if (matchExpr != null) {
            try {
                searchViaFts(matchExpr, limit)
            } catch (_: SQLiteException) {
                searchViaLike(trimmed, limit)
            }
        } else {
            searchViaLike(trimmed, limit)
        }
    }

    private fun searchViaFts(matchExpr: String, limit: Int): List<LocalSearchHit> {
        val db = readableDatabase
        val hits = ArrayList<LocalSearchHit>()
        val seen = HashSet<String>()
        db.rawQuery(
            "SELECT item_type, item_id FROM search_index WHERE search_index MATCH ? LIMIT ?",
            arrayOf(matchExpr, limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val type = c.getString(0).orEmpty()
                val id = c.getLong(1)
                if (!seen.add("$type:$id")) continue
                if (type == TYPE_CLIP) {
                    getClipById(id)?.let { clip ->
                        hits.add(
                            LocalSearchHit(
                                itemType = TYPE_CLIP,
                                itemId = clip.id,
                                title = clip.title,
                                snippet = clip.aiSummary.ifBlank { clip.note.ifBlank { clip.content.take(180) } },
                                url = clip.url,
                                meta = "剪藏 · ${clip.wordCount}字" + if (clip.tags.isNotBlank()) " · #${clip.tags}" else "",
                                timestamp = clip.createdAt
                            )
                        )
                    }
                } else if (type == TYPE_RADAR) {
                    loadRadarHitById(db, id)?.let { hits.add(it) }
                }
            }
        }
        return hits.sortedByDescending { it.timestamp }
    }

    private fun searchViaLike(rawQuery: String, limit: Int): List<LocalSearchHit> {
        val db = readableDatabase
        val pattern = CjkTokenizer.escapeLikePattern(rawQuery)
        val hits = ArrayList<LocalSearchHit>()

        db.rawQuery(
            """
            SELECT id, title, url, content, word_count, tags, note, ai_summary, created_at
            FROM clips
            WHERE title LIKE ? ESCAPE '\'
               OR content LIKE ? ESCAPE '\'
               OR tags LIKE ? ESCAPE '\'
               OR note LIKE ? ESCAPE '\'
               OR ai_summary LIKE ? ESCAPE '\'
            ORDER BY created_at DESC LIMIT ?
            """.trimIndent(),
            arrayOf(pattern, pattern, pattern, pattern, pattern, limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val tags = c.getString(5).orEmpty()
                val note = c.getString(6).orEmpty()
                val aiSummary = c.getString(7).orEmpty()
                val content = c.getString(3).orEmpty()
                hits.add(
                    LocalSearchHit(
                        itemType = TYPE_CLIP,
                        itemId = c.getLong(0),
                        title = c.getString(1).orEmpty(),
                        snippet = aiSummary.ifBlank { note.ifBlank { content.take(180) } },
                        url = c.getString(2).orEmpty(),
                        meta = "剪藏 · ${c.getInt(4)}字" + if (tags.isNotBlank()) " · #$tags" else "",
                        timestamp = c.getLong(8)
                    )
                )
            }
        }

        db.rawQuery(
            """
            SELECT fi.id, fi.title, fi.summary, fi.link, s.name, fi.score,
                   CASE WHEN fi.published_at > 0 THEN fi.published_at ELSE fi.fetched_at END AS ts
            FROM feed_items fi
            INNER JOIN sources s ON fi.source_id = s.id
            WHERE fi.blocked = 0 AND (
                fi.title LIKE ? ESCAPE '\'
                OR fi.summary LIKE ? ESCAPE '\'
                OR fi.matched_keywords LIKE ? ESCAPE '\'
            )
            ORDER BY ts DESC LIMIT ?
            """.trimIndent(),
            arrayOf(pattern, pattern, pattern, limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                hits.add(
                    LocalSearchHit(
                        itemType = TYPE_RADAR,
                        itemId = c.getLong(0),
                        title = c.getString(1).orEmpty(),
                        snippet = c.getString(2).orEmpty().take(180),
                        url = c.getString(3).orEmpty(),
                        meta = "雷达 · ${c.getString(4).orEmpty()} · ${c.getInt(5)}分",
                        timestamp = c.getLong(6)
                    )
                )
            }
        }
        return hits.sortedByDescending { it.timestamp }.take(limit)
    }

    private fun loadRadarHitById(db: SQLiteDatabase, id: Long): LocalSearchHit? {
        db.rawQuery(
            """
            SELECT fi.id, fi.title, fi.summary, fi.link, s.name, fi.score,
                   CASE WHEN fi.published_at > 0 THEN fi.published_at ELSE fi.fetched_at END AS ts
            FROM feed_items fi
            INNER JOIN sources s ON fi.source_id = s.id
            WHERE fi.id = ? AND fi.blocked = 0
            """.trimIndent(),
            arrayOf(id.toString())
        ).use { c ->
            if (!c.moveToFirst()) return null
            return LocalSearchHit(
                itemType = TYPE_RADAR,
                itemId = c.getLong(0),
                title = c.getString(1).orEmpty(),
                snippet = c.getString(2).orEmpty().take(180),
                url = c.getString(3).orEmpty(),
                meta = "雷达 · ${c.getString(4).orEmpty()} · ${c.getInt(5)}分",
                timestamp = c.getLong(6)
            )
        }
    }

    private fun upsertSearchIndexRow(
        db: SQLiteDatabase,
        itemType: String,
        itemId: Long,
        title: String,
        body: String,
        tags: String,
        note: String
    ) {
        if (ftsEngine == ENGINE_LIKE) return
        deleteSearchIndexRow(db, itemType, itemId)
        val cv = ContentValues().apply {
            put("item_type", itemType)
            put("item_id", itemId)
            put("title_grams", CjkTokenizer.tokenizeForFts(title))
            put("body_grams", CjkTokenizer.tokenizeForFts(body.take(8000)))
            put("tags_grams", CjkTokenizer.tokenizeForFts(tags))
            put("note_grams", CjkTokenizer.tokenizeForFts(note))
        }
        db.insert("search_index", null, cv)
    }

    private fun deleteSearchIndexRow(db: SQLiteDatabase, itemType: String, itemId: Long) {
        if (ftsEngine == ENGINE_LIKE) return
        db.delete("search_index", "item_type = ? AND item_id = ?", arrayOf(itemType, itemId.toString()))
    }

    private fun mergeTagText(existing: String, added: String): String {
        val parts = (existing.split(',', '，') + added.split(',', '，'))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        return parts.joinToString(",")
    }

    // ---- Cursor mappers ----

    private fun cursorToSource(c: Cursor): InfoSource {
        val state = try {
            CircuitState.valueOf(c.getString(c.getColumnIndexOrThrow("circuit_state")))
        } catch (_: Exception) {
            CircuitState.CLOSED
        }
        val ruleIdx = c.getColumnIndex("rule_config")
        return InfoSource(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
            name = c.getString(c.getColumnIndexOrThrow("name")).orEmpty(),
            url = c.getString(c.getColumnIndexOrThrow("url")).orEmpty(),
            siteUrl = c.getString(c.getColumnIndexOrThrow("site_url")).orEmpty(),
            groupName = c.getString(c.getColumnIndexOrThrow("group_name")).orEmpty(),
            type = SourceType.fromCode(c.getString(c.getColumnIndexOrThrow("source_type"))),
            enabled = c.getInt(c.getColumnIndexOrThrow("enabled")) == 1,
            etag = c.getString(c.getColumnIndexOrThrow("etag")).orEmpty(),
            lastModified = c.getString(c.getColumnIndexOrThrow("last_modified")).orEmpty(),
            lastContentHash = c.getString(c.getColumnIndexOrThrow("last_content_hash")).orEmpty(),
            lastStatusCode = c.getInt(c.getColumnIndexOrThrow("last_status_code")),
            lastLatencyMs = c.getLong(c.getColumnIndexOrThrow("last_latency_ms")),
            notModifiedCount = c.getInt(c.getColumnIndexOrThrow("not_modified_count")),
            consecutiveFailures = c.getInt(c.getColumnIndexOrThrow("consecutive_failures")),
            circuitState = state,
            cooldownUntilWallMs = c.getLong(c.getColumnIndexOrThrow("cooldown_until_wall_ms")),
            cooldownUntilElapsedMs = c.getLong(c.getColumnIndexOrThrow("cooldown_until_elapsed_ms")),
            lastError = c.getString(c.getColumnIndexOrThrow("last_error")).orEmpty(),
            lastCheckedAt = c.getLong(c.getColumnIndexOrThrow("last_checked_at")),
            ruleConfig = if (ruleIdx >= 0) c.getString(ruleIdx).orEmpty() else ""
        )
    }

    private fun cursorToClip(c: Cursor): ClipItem {
        val aiSumIdx = c.getColumnIndex("ai_summary")
        val aiKpIdx = c.getColumnIndex("ai_key_points")
        val aiTagIdx = c.getColumnIndex("ai_tags")
        return ClipItem(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
            dedupKey = c.getString(c.getColumnIndexOrThrow("dedup_key")).orEmpty(),
            title = c.getString(c.getColumnIndexOrThrow("title")).orEmpty(),
            url = c.getString(c.getColumnIndexOrThrow("url")).orEmpty(),
            content = c.getString(c.getColumnIndexOrThrow("content")).orEmpty(),
            wordCount = c.getInt(c.getColumnIndexOrThrow("word_count")),
            readingMinutes = c.getInt(c.getColumnIndexOrThrow("reading_minutes")),
            tags = c.getString(c.getColumnIndexOrThrow("tags")).orEmpty(),
            note = c.getString(c.getColumnIndexOrThrow("note")).orEmpty(),
            isStarred = c.getInt(c.getColumnIndexOrThrow("is_starred")) == 1,
            isRead = c.getInt(c.getColumnIndexOrThrow("is_read")) == 1,
            createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
            updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at")),
            aiSummary = if (aiSumIdx >= 0) c.getString(aiSumIdx).orEmpty() else "",
            aiKeyPoints = if (aiKpIdx >= 0) c.getString(aiKpIdx).orEmpty() else "",
            aiTags = if (aiTagIdx >= 0) c.getString(aiTagIdx).orEmpty() else ""
        )
    }

    companion object {
        private const val DB_NAME = "infohub.db"
        private const val DB_VERSION = 3
        private const val META_FTS_ENGINE = "fts_engine"

        const val ENGINE_FTS5 = "fts5"
        const val ENGINE_FTS4 = "fts4"
        const val ENGINE_LIKE = "like"

        const val TYPE_RADAR = "radar"
        const val TYPE_CLIP = "clip"
    }
}
