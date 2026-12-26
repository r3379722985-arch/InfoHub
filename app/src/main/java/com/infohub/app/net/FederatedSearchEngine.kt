package com.infohub.app.net

import com.infohub.app.core.CharsetSniffer
import com.infohub.app.core.HtmlEntityDecoder
import com.infohub.app.core.MiniJson
import com.infohub.app.core.ReadabilityExtractor
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

data class FederatedResult(
    val sourceName: String,
    val title: String,
    val url: String,
    val snippet: String,
    val meta: String = "",
    val feedCandidateUrl: String? = null
)

data class FederatedSearchReport(
    val results: List<FederatedResult>,
    val sourceErrors: Map<String, String>
)

/**
 * Concurrent cross-source federated search engine:
 * HN Algolia + GitHub Repos + GitHub Releases + Wikipedia (ZH & EN) + optional SearXNG.
 * All requests go through SafeHttpClient (SSRFGuard + timeouts + bounded streams).
 */
class FederatedSearchEngine(
    private val httpClient: SafeHttpClient,
    private val executor: ExecutorService
) {

    fun searchAll(
        query: String,
        searxngBaseUrl: String? = null,
        cancellationToken: CancellationToken? = null
    ): FederatedSearchReport {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return FederatedSearchReport(emptyList(), emptyMap())

        val tasks = LinkedHashMap<String, Callable<List<FederatedResult>>>()
        tasks["HN Algolia"] = Callable { searchHnAlgolia(trimmed, cancellationToken) }
        tasks["GitHub Repos"] = Callable { searchGitHubReposAndReleases(trimmed, cancellationToken) }
        tasks["Wikipedia 中文"] = Callable { searchWikipedia(trimmed, "zh", "Wikipedia 中文", cancellationToken) }
        tasks["Wikipedia EN"] = Callable { searchWikipedia(trimmed, "en", "Wikipedia EN", cancellationToken) }
        if (!searxngBaseUrl.isNullOrBlank()) {
            tasks["SearXNG"] = Callable { searchSearxng(searxngBaseUrl.trim(), trimmed, cancellationToken) }
        }

        val futures = LinkedHashMap<String, Future<List<FederatedResult>>>()
        for ((name, task) in tasks) {
            futures[name] = executor.submit(task)
        }

        val allResults = ArrayList<FederatedResult>()
        val errors = LinkedHashMap<String, String>()
        for ((name, future) in futures) {
            try {
                allResults.addAll(future.get())
            } catch (e: Exception) {
                val msg = e.cause?.message ?: e.message ?: "请求失败"
                errors[name] = msg
            }
        }
        return FederatedSearchReport(results = allResults, sourceErrors = errors)
    }

    private fun searchHnAlgolia(query: String, token: CancellationToken?): List<FederatedResult> {
        val q = urlEncode(query)
        val url = "https://hn.algolia.com/api/v1/search?query=$q&tags=story&hitsPerPage=8"
        val resp = httpClient.get(url = url, maxBytes = 512L * 1024L, cancellationToken = token)
        if (!resp.isSuccess) throw IllegalStateException("HTTP ${resp.statusCode}")

        val root = MiniJson.parseObject(CharsetSniffer.decode(resp.body, resp.contentType))
        val hits = root["hits"] as? List<*> ?: return emptyList()
        val out = ArrayList<FederatedResult>(hits.size)
        for (item in hits) {
            val obj = item as? Map<*, *> ?: continue
            val title = (obj["title"] as? String)?.trim().orEmpty()
            val objectId = (obj["objectID"] as? String).orEmpty()
            val storyUrl = (obj["url"] as? String)?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: "https://news.ycombinator.com/item?id=$objectId"
            val points = (obj["points"] as? Number)?.toInt() ?: 0
            val comments = (obj["num_comments"] as? Number)?.toInt() ?: 0
            val author = (obj["author"] as? String).orEmpty()
            if (title.isNotBlank()) {
                out.add(
                    FederatedResult(
                        sourceName = "HN",
                        title = title,
                        url = storyUrl,
                        snippet = "作者: $author · 讨论: https://news.ycombinator.com/item?id=$objectId",
                        meta = "${points}分 · ${comments}评"
                    )
                )
            }
        }
        return out
    }

    private fun searchGitHubReposAndReleases(
        query: String,
        token: CancellationToken?
    ): List<FederatedResult> {
        val q = urlEncode(query)
        val url = "https://api.github.com/search/repositories?q=$q&sort=stars&per_page=6"
        val resp = httpClient.get(
            url = url,
            maxBytes = 1024L * 1024L,
            extraHeaders = mapOf("Accept" to "application/vnd.github+json"),
            cancellationToken = token
        )
        if (!resp.isSuccess) throw IllegalStateException("HTTP ${resp.statusCode}")

        val root = MiniJson.parseObject(CharsetSniffer.decode(resp.body, resp.contentType))
        val items = root["items"] as? List<*> ?: return emptyList()
        val out = ArrayList<FederatedResult>()
        val topRepos = ArrayList<String>()

        for (entry in items) {
            val obj = entry as? Map<*, *> ?: continue
            val fullName = (obj["full_name"] as? String).orEmpty()
            val htmlUrl = (obj["html_url"] as? String).orEmpty()
            val desc = (obj["description"] as? String).orEmpty().trim()
            val stars = (obj["stargazers_count"] as? Number)?.toInt() ?: 0
            val lang = (obj["language"] as? String).orEmpty()
            if (fullName.isNotBlank() && htmlUrl.isNotBlank()) {
                if (topRepos.size < 2) topRepos.add(fullName)
                out.add(
                    FederatedResult(
                        sourceName = "GitHub Repo",
                        title = fullName,
                        url = htmlUrl,
                        snippet = desc.ifBlank { "无仓库简介" },
                        meta = "★$stars" + if (lang.isNotBlank()) " · $lang" else "",
                        feedCandidateUrl = "https://github.com/$fullName/releases.atom"
                    )
                )
            }
        }

        // Fetch latest releases for top 2 matching repositories
        for (repo in topRepos) {
            if (token?.isCancelled == true) break
            try {
                val relUrl = "https://api.github.com/repos/$repo/releases/latest"
                val relResp = httpClient.get(
                    url = relUrl,
                    maxBytes = 256L * 1024L,
                    extraHeaders = mapOf("Accept" to "application/vnd.github+json"),
                    cancellationToken = token
                )
                if (relResp.isSuccess) {
                    val relObj = MiniJson.parseObject(CharsetSniffer.decode(relResp.body, relResp.contentType))
                    val tagName = (relObj["tag_name"] as? String).orEmpty()
                    val relName = (relObj["name"] as? String).orEmpty().ifBlank { tagName }
                    val relHtml = (relObj["html_url"] as? String).orEmpty()
                    val body = (relObj["body"] as? String).orEmpty().replace('\n', ' ').trim().take(200)
                    if (relHtml.isNotBlank()) {
                        out.add(
                            FederatedResult(
                                sourceName = "GitHub Release",
                                title = "$repo · $relName",
                                url = relHtml,
                                snippet = body.ifBlank { "最新版本 $tagName" },
                                meta = tagName,
                                feedCandidateUrl = "https://github.com/$repo/releases.atom"
                            )
                        )
                    }
                }
            } catch (_: Exception) {
                // Repo may have no releases; skip silently
            }
        }
        return out
    }

    private fun searchWikipedia(
        query: String,
        lang: String,
        sourceLabel: String,
        token: CancellationToken?
    ): List<FederatedResult> {
        val q = urlEncode(query)
        val url = "https://$lang.wikipedia.org/w/api.php?action=query&list=search&srsearch=$q&format=json&srlimit=6"
        val resp = httpClient.get(url = url, maxBytes = 512L * 1024L, cancellationToken = token)
        if (!resp.isSuccess) throw IllegalStateException("HTTP ${resp.statusCode}")

        val root = MiniJson.parseObject(CharsetSniffer.decode(resp.body, resp.contentType))
        val queryObj = root["query"] as? Map<*, *> ?: return emptyList()
        val searchList = queryObj["search"] as? List<*> ?: return emptyList()
        val out = ArrayList<FederatedResult>(searchList.size)

        for (entry in searchList) {
            val obj = entry as? Map<*, *> ?: continue
            val title = (obj["title"] as? String).orEmpty().trim()
            val rawSnippet = (obj["snippet"] as? String).orEmpty()
            val cleanSnippet = HtmlEntityDecoder.decode(
                ReadabilityExtractor.extract(rawSnippet).content.replace('\n', ' ')
            ).trim()
            if (title.isNotBlank()) {
                val pageUrl = "https://$lang.wikipedia.org/wiki/${urlEncode(title.replace(' ', '_'))}"
                out.add(
                    FederatedResult(
                        sourceName = sourceLabel,
                        title = title,
                        url = pageUrl,
                        snippet = cleanSnippet,
                        meta = lang.uppercase(Locale.ROOT)
                    )
                )
            }
        }
        return out
    }

    private fun searchSearxng(
        baseUrl: String,
        query: String,
        token: CancellationToken?
    ): List<FederatedResult> {
        val cleanBase = baseUrl.trimEnd('/')
        val q = urlEncode(query)
        val url = "$cleanBase/search?q=$q&format=json"
        val resp = httpClient.get(url = url, maxBytes = 1024L * 1024L, cancellationToken = token)
        if (!resp.isSuccess) throw IllegalStateException("HTTP ${resp.statusCode}")

        val root = MiniJson.parseObject(CharsetSniffer.decode(resp.body, resp.contentType))
        val results = root["results"] as? List<*> ?: return emptyList()
        val out = ArrayList<FederatedResult>()
        for (entry in results.take(8)) {
            val obj = entry as? Map<*, *> ?: continue
            val title = (obj["title"] as? String).orEmpty().trim()
            val link = (obj["url"] as? String).orEmpty().trim()
            val content = (obj["content"] as? String).orEmpty().trim().take(240)
            val engine = (obj["engine"] as? String).orEmpty()
            if (title.isNotBlank() && link.isNotBlank()) {
                out.add(
                    FederatedResult(
                        sourceName = "SearXNG",
                        title = title,
                        url = link,
                        snippet = content,
                        meta = engine
                    )
                )
            }
        }
        return out
    }

    private fun urlEncode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())
}
