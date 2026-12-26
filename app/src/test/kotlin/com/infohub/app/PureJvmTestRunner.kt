package com.infohub.app

import com.infohub.app.core.AiSummaryCodec
import com.infohub.app.core.BoundedInputStream
import com.infohub.app.core.BreakerClock
import com.infohub.app.core.BriefEntry
import com.infohub.app.core.CharsetSniffer
import com.infohub.app.core.CircuitBreaker
import com.infohub.app.core.CircuitOpenException
import com.infohub.app.core.CircuitRecord
import com.infohub.app.core.CircuitState
import com.infohub.app.core.CircuitStore
import com.infohub.app.core.CjkTokenizer
import com.infohub.app.core.CustomRuleParser
import com.infohub.app.core.DailyBriefGenerator
import com.infohub.app.core.DedupCandidate
import com.infohub.app.core.DnsResolver
import com.infohub.app.core.FeedParser
import com.infohub.app.core.HighlightCodec
import com.infohub.app.core.HighlightColor
import com.infohub.app.core.HtmlEntityDecoder
import com.infohub.app.core.HtmlListRule
import com.infohub.app.core.JsonListRule
import com.infohub.app.core.KeywordRadar
import com.infohub.app.core.KeywordRule
import com.infohub.app.core.NewsDeduplicator
import com.infohub.app.core.OpmlCodec
import com.infohub.app.core.OpmlOutline
import com.infohub.app.core.ReadabilityExtractor
import com.infohub.app.core.SSRFBlockedException
import com.infohub.app.core.SSRFGuard
import com.infohub.app.core.ShareTextParser
import com.infohub.app.core.SizeLimitExceededException
import com.infohub.app.core.TextHighlight
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.util.Calendar

/**
 * Pure JVM unit test suite (zero external dependencies).
 * Run with: ./gradlew runPureUnitTests
 */
fun main() {
    var passed = 0
    fun runTest(name: String, block: () -> Unit) {
        block()
        passed++
        println("[PASS] $name")
    }

    runTest("SSRFGuard: public vs private/CGNAT/metadata/mapped-IPv6/scheme/multi-DNS/allowPrivateLan") {
        testSSRFGuard()
    }
    runTest("CircuitBreaker: threshold, backoff, monotonic+wall cooldown, half-open 1-probe, reset, reboot") {
        testCircuitBreaker()
    }
    runTest("FeedParser: RSS 2.0 + CDATA/BOM, Atom 1.0 + XXE, JSON Feed 1.1, size limit") {
        testFeedParser()
    }
    runTest("ReadabilityExtractor: boilerplate strip, entity decode, stats, feed discovery") {
        testReadabilityExtractor()
    }
    runTest("KeywordRadar: positive score, negative block, disabled rule") {
        testKeywordRadar()
    }
    runTest("OpmlCodec: case-insensitive xmlUrl import & round-trip export") {
        testOpmlCodec()
    }
    runTest("ShareTextParser & CjkTokenizer: URL normalization, SHA-256 dedup, 2-gram + LIKE fallback") {
        testShareAndTokenizer()
    }
    runTest("DeduplicatorTest: SimHash+Jaccard clustering, prefix strip, short-title skip, anchor mismatch") {
        testDeduplicator()
    }
    runTest("DailyBriefGeneratorTest: topic-grouped Top 10 Markdown, cluster count, empty fallback") {
        testDailyBriefGenerator()
    }
    runTest("CustomRuleParserTest: JSON_LIST dot-path & HTML_LIST linear scanner + relative links + ReDoS safety") {
        testCustomRuleParser()
    }
    runTest("AiSummaryParserTest: raw JSON, fenced Markdown JSON, prose-wrapped JSON, endpoint URL") {
        testAiSummaryParser()
    }
    runTest("HighlightCodecTest: bounds clamping, sanitize, JSON round-trip") {
        testHighlightCodec()
    }

runTest("KeywordRadar word boundary matching") { testKeywordRadarWordBoundaries() }
runTest("KeywordRadar duplicate rule deduplication") { testKeywordRadarDuplicateRuleDeduplication() }
runTest("FeedParser timestamp formats and regressions") { testFeedParserTimestampFormats() }

    println("ALL $passed PURE-JVM TEST SUITES PASSED.")
}

private fun assertTrue(cond: Boolean, msg: String) {
    if (!cond) throw AssertionError(msg)
}

private fun assertEquals(expected: Any?, actual: Any?, msg: String) {
    if (expected != actual) throw AssertionError("$msg: expected=<$expected>, actual=<$actual>")
}

private fun assertThrows(expectedClass: Class<out Throwable>, msg: String, block: () -> Unit) {
    try {
        block()
    } catch (t: Throwable) {
        if (expectedClass.isInstance(t)) return
        throw AssertionError("$msg: expected ${expectedClass.simpleName}, got ${t::class.java.simpleName}: ${t.message}")
    }
    throw AssertionError("$msg: expected ${expectedClass.simpleName} to be thrown")
}

private fun testSSRFGuard() {
    val mockDns = object : DnsResolver {
        override fun resolveAll(host: String): Array<InetAddress> = when (host) {
            "public.example.com" -> arrayOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
            "mixed.example.com" -> arrayOf(
                InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)),
                InetAddress.getByAddress(byteArrayOf(10, 0, 0, 5))
            )
            "lan.local" -> arrayOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 20)))
            "cgnat.example.com" -> arrayOf(InetAddress.getByAddress(byteArrayOf(100, 64, 0, 1)))
            "meta.example.com" -> arrayOf(InetAddress.getByAddress(byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte())))
            "ula.example.com" -> arrayOf(InetAddress.getByName("fd00::1"))
            "ll6.example.com" -> arrayOf(InetAddress.getByName("fe80::1"))
            "fakeip.example.com", "198.18.9.221" -> arrayOf(InetAddress.getByAddress(byteArrayOf(198.toByte(), 18, 9, 221.toByte())))
            "fakeip6.example.com", "[fc00::1]", "fc00::1" -> arrayOf(InetAddress.getByName("fc00::1"))
            "fakeip6-edge.example.com" -> arrayOf(InetAddress.getByName("fc00:3fff::1"))
            "ula-fc00-4000.example.com" -> arrayOf(InetAddress.getByName("fc00:4000::1"))
            "ula-fc01.example.com" -> arrayOf(InetAddress.getByName("fc01::1"))
            "priv192.example.com", "192.168.1.1" -> arrayOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 1)))
            "169.254.169.254" -> arrayOf(InetAddress.getByAddress(byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte())))
            "127.0.0.1" -> arrayOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
            else -> arrayOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        }
    }

    val ok = SSRFGuard.resolveAndValidate("https://public.example.com/feed.xml", mockDns)
    assertEquals("public.example.com", ok.host, "Public host should pass")
    assertEquals(443, ok.port, "HTTPS default port")

    // Trailing-dot domain must normalize cleanly without breaking SNIHostName
    val trailingDot = SSRFGuard.resolveAndValidate("https://public.example.com./feed.xml", mockDns)
    assertEquals("public.example.com", trailingDot.host, "Trailing dot should be stripped from host")
    assertThrows(SSRFBlockedException::class.java, "Pure dot host must be blocked") {
        SSRFGuard.resolveAndValidate("https://.../feed.xml", mockDns)
    }

    assertThrows(SSRFBlockedException::class.java, "Block file://") {
        SSRFGuard.resolveAndValidate("file:///etc/passwd", mockDns)
    }
    assertThrows(SSRFBlockedException::class.java, "Block localhost") {
        SSRFGuard.resolveAndValidate("https://localhost/admin", mockDns)
    }
    assertThrows(SSRFBlockedException::class.java, "Block multi-record DNS with private IP") {
        SSRFGuard.resolveAndValidate("https://mixed.example.com/", mockDns)
    }
    assertThrows(SSRFBlockedException::class.java, "Block CGNAT 100.64/10") {
        SSRFGuard.resolveAndValidate("https://cgnat.example.com/", mockDns)
    }
    assertThrows(SSRFBlockedException::class.java, "Block metadata 169.254.169.254") {
        SSRFGuard.resolveAndValidate("http://meta.example.com/latest/meta-data/", mockDns)
    }
    assertThrows(SSRFBlockedException::class.java, "Block IPv6 ULA fd00::/8") {
        SSRFGuard.resolveAndValidate("https://ula.example.com/", mockDns)
    }
    assertThrows(SSRFBlockedException::class.java, "Block IPv6 link-local fe80::/10") {
        SSRFGuard.resolveAndValidate("https://ll6.example.com/", mockDns)
    }

    // Proxy/VPN Fake-IP TUN compatibility: public domain -> 198.18/15 or fc00::/18 ALLOWED; literal IP BLOCKED
    val fakeIpDomain = SSRFGuard.resolveAndValidate("https://fakeip.example.com/feed.xml", mockDns)
    assertEquals("fakeip.example.com", fakeIpDomain.host, "Public domain resolving to 198.18.9.221 should pass")
    val fakeIp6Domain = SSRFGuard.resolveAndValidate("https://fakeip6.example.com/feed.xml", mockDns)
    assertEquals("fakeip6.example.com", fakeIp6Domain.host, "Public domain resolving to fc00::1 should pass")
    val fakeIp6Edge = SSRFGuard.resolveAndValidate("https://fakeip6-edge.example.com/feed.xml", mockDns)
    assertEquals("fakeip6-edge.example.com", fakeIp6Edge.host, "Public domain resolving to fc00:3fff::1 (top of /18) should pass")
    assertThrows(SSRFBlockedException::class.java, "fc00:4000::1 is outside fc00::/18 and must be blocked") {
        SSRFGuard.resolveAndValidate("https://ula-fc00-4000.example.com/feed.xml", mockDns)
    }
    assertThrows(SSRFBlockedException::class.java, "fc01::1 is outside fc00::/18 and must be blocked") {
        SSRFGuard.resolveAndValidate("https://ula-fc01.example.com/feed.xml", mockDns)
    }
    assertThrows(SSRFBlockedException::class.java, "Literal 198.18.9.221 must still be blocked") {
        SSRFGuard.resolveAndValidate("http://198.18.9.221/admin", mockDns)
    }
    assertThrows(SSRFBlockedException::class.java, "Literal [fc00::1] must still be blocked") {
        SSRFGuard.resolveAndValidate("http://[fc00::1]/admin", mockDns)
    }
    assertThrows(SSRFBlockedException::class.java, "Real private IP 192.168.1.1 must remain blocked") {
        SSRFGuard.resolveAndValidate("https://priv192.example.com/", mockDns)
    }
    assertThrows(SSRFBlockedException::class.java, "Literal 169.254.169.254 must remain blocked") {
        SSRFGuard.resolveAndValidate("http://169.254.169.254/latest/meta-data/", mockDns)
    }
    assertThrows(SSRFBlockedException::class.java, "Literal 127.0.0.1 must remain blocked") {
        SSRFGuard.resolveAndValidate("http://127.0.0.1:8080/", mockDns)
    }

    // URL with unescaped '>' (e.g. GitHub Search stars:>500) must normalize safely before URI()
    val unescapedUrl = SSRFGuard.resolveAndValidate(
        "https://public.example.com/search/repositories?q=language:kotlin+stars:>500&sort=updated",
        mockDns
    )
    assertEquals("public.example.com", unescapedUrl.host, "Unescaped '>' URL should validate")
    assertTrue(unescapedUrl.uri.rawQuery.contains("stars:%3E500"), "Unescaped '>' should be percent-encoded to %3E")

    // Opt-in allowPrivateLan permits LAN/localhost for local AI relay, but STILL hard-blocks cloud metadata & link-local
    val lanOk = SSRFGuard.resolveAndValidate("https://lan.local/v1/chat/completions", mockDns, allowPrivateLan = true)
    assertEquals("lan.local", lanOk.host, "LAN host allowed when allowPrivateLan=true")
    assertThrows(SSRFBlockedException::class.java, "Metadata 169.254.169.254 must STILL be blocked with allowPrivateLan=true") {
        SSRFGuard.resolveAndValidate("http://meta.example.com/latest/meta-data/", mockDns, allowPrivateLan = true)
    }
    assertThrows(SSRFBlockedException::class.java, "IPv6 link-local must STILL be blocked with allowPrivateLan=true") {
        SSRFGuard.resolveAndValidate("https://ll6.example.com/", mockDns, allowPrivateLan = true)
    }

    // Raw 16-byte IPv4-mapped IPv6 ::ffff:127.0.0.1 and ::ffff:169.254.169.254
    val mappedLoopback = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 127, 0, 0, 1)
    val mappedMeta = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 169.toByte(), 254.toByte(), 169.toByte(), 254.toByte())
    val mappedPublic = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 93, 184.toByte(), 216.toByte(), 34)
    assertTrue(SSRFGuard.isBlockedIpBytes(mappedLoopback), "IPv4-mapped loopback must be blocked")
    assertTrue(SSRFGuard.isBlockedIpBytes(mappedMeta), "IPv4-mapped metadata must be blocked")
    assertTrue(SSRFGuard.isBlockedIpBytes(mappedMeta, allowPrivateLan = true), "IPv4-mapped metadata blocked even with allowPrivateLan")
    assertTrue(!SSRFGuard.isBlockedIpBytes(mappedPublic), "IPv4-mapped public IP should be allowed")
    assertTrue(SSRFGuard.isBlockedIpBytes(byteArrayOf(0, 0, 0, 0)), "0.0.0.0 must be blocked")
    assertTrue(SSRFGuard.isBlockedIpBytes(byteArrayOf(224.toByte(), 0, 0, 1)), "Multicast must be blocked")
}

private fun testCircuitBreaker() {
    val map = HashMap<Long, CircuitRecord>()
    val store = object : CircuitStore {
        override fun load(sourceId: Long): CircuitRecord = map[sourceId] ?: CircuitRecord(sourceId)
        override fun save(record: CircuitRecord) {
            map[record.sourceId] = record
        }
    }
    var wall = 1_700_000_000_000L
    var elapsed = 10_000L
    val clock = object : BreakerClock {
        override fun wallTimeMs(): Long = wall
        override fun elapsedRealtimeMs(): Long = elapsed
    }

    val cb = CircuitBreaker(store, clock)
    val srcId = 42L

    cb.recordFailure(srcId, "timeout 1")
    cb.recordFailure(srcId, "timeout 2")
    assertEquals(CircuitState.CLOSED, cb.getState(srcId).state, "2 failures remain CLOSED")

    cb.recordFailure(srcId, "timeout 3")
    assertEquals(CircuitState.OPEN, cb.getState(srcId).state, "3rd failure trips OPEN")

    wall += 600_000L
    assertThrows(CircuitOpenException::class.java, "Wall-clock jump must not bypass monotonic cooldown") {
        cb.acquirePermission(srcId)
    }

    elapsed += 300_001L
    val isProbe = cb.acquirePermission(srcId)
    assertTrue(isProbe, "First caller after cooldown acquires HALF_OPEN probe")
    assertEquals(CircuitState.HALF_OPEN, cb.getState(srcId).state, "State transitions to HALF_OPEN")

    assertThrows(CircuitOpenException::class.java, "Second concurrent HALF_OPEN probe must be rejected") {
        cb.acquirePermission(srcId)
    }

    cb.recordFailure(srcId, "probe failed")
    assertEquals(CircuitState.OPEN, cb.getState(srcId).state, "Failed probe re-opens circuit")
    assertEquals(15L * 60_000L, CircuitBreaker.computeBackoffMs(4), "4th failure backoff is 15 min")

    cb.reset(srcId)
    assertEquals(CircuitState.CLOSED, cb.getState(srcId).state, "Reset returns to CLOSED")
    assertEquals(0, cb.getState(srcId).consecutiveFailures, "Reset clears failure count")

    // Reboot boundary regression
    val rebootSrc = 99L
    elapsed = 10_000_000L
    wall = 1_700_001_000_000L
    cb.recordFailure(rebootSrc, "err 1")
    cb.recordFailure(rebootSrc, "err 2")
    cb.recordFailure(rebootSrc, "err 3")
    assertEquals(CircuitState.OPEN, cb.getState(rebootSrc).state, "Reboot test source tripped OPEN")

    elapsed = 5_000L
    wall += 120_000L
    assertThrows(CircuitOpenException::class.java, "After reboot with 2 min elapsed on wall clock, still OPEN") {
        cb.acquirePermission(rebootSrc)
    }

    wall += 240_000L
    val probeAfterReboot = cb.acquirePermission(rebootSrc)
    assertTrue(probeAfterReboot, "After reboot and wall-clock expiry, must enter HALF_OPEN probe")
    assertEquals(CircuitState.HALF_OPEN, cb.getState(rebootSrc).state, "Post-reboot state is HALF_OPEN")
}

private fun testFeedParser() {
    val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
    val rssXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0"><channel>
          <title>拾讯测试源</title>
          <link>https://example.com/</link>
          <item>
            <title><![CDATA[Kotlin & Android 实战]]></title>
            <link>/posts/kotlin-1</link>
            <description><![CDATA[<p>纯原生&mdash;零依赖</p>]]></description>
            <pubDate>Tue, 24 Dec 2024 08:00:00 GMT</pubDate>
          </item>
        </channel></rss>
    """.trimIndent()
    val rssParsed = FeedParser.parse(bom + rssXml.toByteArray(StandardCharsets.UTF_8), "https://example.com/rss.xml")
    assertEquals("拾讯测试源", rssParsed.title, "RSS title parsed with BOM stripped")
    assertEquals(1, rssParsed.items.size, "RSS item count")
    assertEquals("https://example.com/posts/kotlin-1", rssParsed.items[0].link, "Relative RSS link resolved")
    assertTrue(rssParsed.items[0].summary.contains("纯原生—零依赖"), "CDATA + entity decoded")

    val atomWithXxe = """
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE feed [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
        <feed xmlns="http://www.w3.org/2005/Atom">
          <title>Atom 源</title>
          <entry>
            <id>tag:example.com,2024:1</id>
            <title>安全测试 &xxe;</title>
            <link rel="alternate" href="/articles/2" />
            <summary>摘要内容</summary>
            <updated>2024-12-24T08:00:00Z</updated>
          </entry>
        </feed>
    """.trimIndent()
    val atomParsed = FeedParser.parse(atomWithXxe.toByteArray(StandardCharsets.UTF_8), "https://example.com/atom.xml")
    assertEquals(1, atomParsed.items.size, "Atom entry parsed")
    assertEquals("https://example.com/articles/2", atomParsed.items[0].link, "Atom relative link resolved")
    assertTrue(!atomParsed.items[0].title.contains("root:"), "XXE must never expand")

    val jsonFeed = """
        {
          "version": "https://jsonfeed.org/version/1.1",
          "title": "JSON 测试源",
          "home_page_url": "https://json.example.com/",
          "items": [
            {"id": "j1", "title": "JSON 条目", "url": "/item/1", "summary": "测试摘要", "date_published": "2024-12-24T09:00:00Z"}
          ]
        }
    """.trimIndent()
    val jsonParsed = FeedParser.parse(jsonFeed.toByteArray(StandardCharsets.UTF_8), "https://json.example.com/feed.json")
    assertEquals("JSON 测试源", jsonParsed.title, "JSON Feed title")
    assertEquals("https://json.example.com/item/1", jsonParsed.items[0].link, "JSON Feed relative link")

    assertThrows(SizeLimitExceededException::class.java, "Feed > 2MB must fail") {
        val huge = ByteArray((BoundedInputStream.LIMIT_FEED_BYTES + 16).toInt())
        FeedParser.parse(huge, "https://example.com/big.xml")
    }
}

private fun testReadabilityExtractor() {
    val html = """
        <html>
          <head>
            <title>拾讯文章 &amp; 测试</title>
            <link rel="alternate" type="application/rss+xml" title="主订阅" href="/feed.xml" />
            <style>.hidden{display:none}</style>
          </head>
          <body>
            <nav>首页 分类 关于</nav>
            <article>
              <h1>拾讯架构说明</h1>
              <p>这是一篇用于测试正文提取的示例文章&#xff0c;包含中文与 Kotlin 代码。</p>
              <script>alert('xss')</script>
              <p>第二段内容确保超过最小长度阈值，验证段落拼接与阅读时长估算。</p>
            </article>
            <footer>版权所有</footer>
          </body>
        </html>
    """.trimIndent()

    val article = ReadabilityExtractor.extract(html)
    assertEquals("拾讯文章 & 测试", article.title, "Title decoded")
    assertTrue(!article.content.contains("alert"), "Script stripped")
    assertTrue(!article.content.contains("首页 分类"), "Nav stripped")
    assertTrue(!article.content.contains("版权所有"), "Footer stripped")
    assertTrue(article.content.contains("，包含中文与 Kotlin"), "Hex entity decoded")
    assertTrue(article.wordCount > 20, "Word count computed")
    assertTrue(article.readingMinutes >= 1, "Reading minutes >= 1")

    val feeds = ReadabilityExtractor.discoverFeedUrls(html, "https://blog.example.com/post/1")
    assertEquals(1, feeds.size, "Discovered 1 alternate feed")
    assertEquals("https://blog.example.com/feed.xml", feeds[0].url, "Discovered feed URL resolved")
    assertEquals("A & B — 中文", HtmlEntityDecoder.decode("A &amp; B &mdash; &#20013;&#x6587;"), "Entity decoder")
    assertEquals("abc", CharsetSniffer.stripBom("\uFEFFabc"), "BOM stripped")
}

private fun testKeywordRadar() {
    val rules = listOf(
        KeywordRule(1, "Kotlin", 4, isBlock = false, enabled = true),
        KeywordRule(2, "安全", 3, isBlock = false, enabled = true),
        KeywordRule(3, "广告", -10, isBlock = true, enabled = true),
        KeywordRule(4, "禁用词", 99, isBlock = false, enabled = false)
    )
    val high = KeywordRadar.evaluate("Kotlin 1.9 安全实践", "包含禁用词但规则已关闭", rules)
    assertEquals(7, high.score, "Positive weights summed")
    assertTrue(!high.blocked, "Not blocked")
    assertEquals(listOf("Kotlin", "安全"), high.matchedKeywords, "Matched keywords")

    val blocked = KeywordRadar.evaluate("推广广告：限时特惠", "Kotlin", rules)
    assertTrue(blocked.blocked, "Negative block rule sets blocked=true")
}

private fun testOpmlCodec() {
    val opml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <opml version="2.0">
          <body>
            <outline text="技术">
              <outline text="阮一峰" xmlurl="https://www.ruanyifeng.com/blog/atom.xml" htmlUrl="https://www.ruanyifeng.com/blog/"/>
              <outline title="GitHub Blog" XMLURL="https://github.blog/feed/"/>
            </outline>
          </body>
        </opml>
    """.trimIndent()
    val parsed = OpmlCodec.parse(opml.toByteArray(StandardCharsets.UTF_8))
    assertEquals(2, parsed.size, "Case-insensitive xmlUrl/XMLURL parsed")
    assertEquals("技术", parsed[0].groupName, "Nested group preserved")

    val exported = OpmlCodec.export(
        listOf(OpmlOutline("少数派", "https://sspai.com/feed", "https://sspai.com/", "效率"))
    )
    val reParsed = OpmlCodec.parse(exported.toByteArray(StandardCharsets.UTF_8))
    assertEquals(1, reParsed.size, "OPML export round-trip")
    assertEquals("https://sspai.com/feed", reParsed[0].xmlUrl, "OPML xmlUrl round-trip")
    assertEquals("效率", reParsed[0].groupName, "OPML group round-trip")
}

private fun testShareAndTokenizer() {
    val share = ShareTextParser.parse(
        "推荐文章：Android 原生架构 https://example.com/post/?id=42&utm_source=wechat&spm=1001&fbclid=xyz#sec1"
    )
    assertEquals("https://example.com/post?id=42", share.normalizedUrl, "Tracking params stripped, id=42 preserved")
    assertEquals("推荐文章：Android 原生架构", share.title, "Title extracted from mixed share text")
    assertEquals(share.normalizedUrl, share.dedupKey, "Dedup key uses normalized URL")

    val note1 = ShareTextParser.parse("纯文本速记内容")
    val note2 = ShareTextParser.parse("纯文本速记内容")
    assertTrue(note1.normalizedUrl == null, "Plain text has no URL")
    assertTrue(note1.dedupKey.startsWith("text:"), "Plain text dedup key prefixed")
    assertEquals(note1.dedupKey, note2.dedupKey, "Deterministic SHA-256 dedup key")

    assertEquals("拾讯 讯雷 雷达 kotlin", CjkTokenizer.tokenizeForFts("拾讯雷达 Kotlin"), "CJK 2-gram + ASCII")
    assertEquals("\"拾讯\" AND \"讯雷\" AND \"雷达\"", CjkTokenizer.buildFtsMatchQuery("拾讯雷达"), "FTS query")
    assertEquals(null, CjkTokenizer.buildFtsMatchQuery("讯"), "Single CJK char falls back to LIKE")
    assertEquals("%100\\%\\_\\\\test%", CjkTokenizer.escapeLikePattern("100%_\\test"), "LIKE pattern escaped")
}

private fun testDeduplicator() {
    val now = 1_750_000_000_000L
    // Title normalization strips 【快讯】 prefix and media suffix
    val norm = NewsDeduplicator.normalizeTitle("【快讯】Google 发布 Android 16 开发者预览版 - 少数派")
    assertEquals("Google 发布 Android 16 开发者预览版", norm, "Prefix and media suffix stripped")

    val candidates = listOf(
        DedupCandidate(1L, "【快讯】Google 发布 Android 16 开发者预览版 - 少数派", 10L, score = 8, timestampMs = now),
        DedupCandidate(2L, "Google 发布 Android 16 开发者预览版 | 机器之心", 20L, score = 5, timestampMs = now - 60_000L),
        // Different numeric version anchor (Android 15 vs Android 16) must NOT collapse together
        DedupCandidate(3L, "Google 发布 Android 15 开发者预览版", 30L, score = 6, timestampMs = now - 120_000L),
        // Very short title (< 8 effective chars) must not collapse
        DedupCandidate(4L, "周报更新", 40L, score = 2, timestampMs = now - 180_000L),
        DedupCandidate(5L, "周报更新", 50L, score = 2, timestampMs = now - 240_000L),
        // Shared year (2026) with different model numbers (iPhone 16 vs 17) must NOT merge
        DedupCandidate(6L, "2026年 苹果正式发布全新旗舰手机 iPhone 16 Pro 系列", 60L, score = 7, timestampMs = now - 300_000L),
        DedupCandidate(7L, "2026年 苹果正式发布全新旗舰手机 iPhone 17 Pro 系列", 70L, score = 7, timestampMs = now - 360_000L)
    )

    val assignments = NewsDeduplicator.cluster(candidates, nowMs = now)
    val byId = assignments.associateBy { it.itemId }

    assertEquals(1L, byId[1L]?.clusterRootId, "Higher-score item is cluster root")
    assertEquals(1L, byId[2L]?.clusterRootId, "Duplicate report from another source collapses under root 1")
    assertEquals(3L, byId[3L]?.clusterRootId, "Numeric anchor mismatch (15 vs 16) stays separate")
    assertEquals(4L, byId[4L]?.clusterRootId, "Short title < 8 chars stays unclustered")
    assertEquals(5L, byId[5L]?.clusterRootId, "Short title < 8 chars stays unclustered")
    assertEquals(6L, byId[6L]?.clusterRootId, "Shared year + iPhone 16 stays separate")
    assertEquals(7L, byId[7L]?.clusterRootId, "Shared year + iPhone 17 must NOT merge into iPhone 16")
}

private fun testDailyBriefGenerator() {
    val entries = listOf(
        BriefEntry(
            title = "Kotlin 2.0 编译器提速分析",
            sourceName = "GitHub Blog",
            groupName = "工程",
            link = "https://example.com/1",
            score = 9,
            matchedKeywords = "Kotlin,编译器",
            clusterSize = 3
        ),
        BriefEntry(
            title = "SQLite FTS5 全文检索调优",
            sourceName = "阮一峰",
            groupName = "技术博客",
            link = "https://example.com/2",
            score = 6,
            matchedKeywords = "SQLite",
            clusterSize = 1
        )
    )
    val fixedDateMs = Calendar.getInstance().apply {
        set(2026, Calendar.DECEMBER, 24, 12, 0, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    val md = DailyBriefGenerator.generateMarkdown(entries, dateMs = fixedDateMs, maxItems = 10, groupByTopic = true)
    assertTrue(md.contains("# 拾讯今日 Top 10 简报 (2026-12-24)"), "Header includes date")
    assertTrue(md.contains("## 工程"), "Topic heading rendered")
    assertTrue(md.contains("3个源同时报道"), "Cluster count badge rendered")
    assertTrue(md.contains("**Kotlin 2.0 编译器提速分析**"), "Bold title rendered")
    assertTrue(md.contains("   https://example.com/1"), "Indented link rendered")

    val emptyMd = DailyBriefGenerator.generateMarkdown(emptyList(), dateMs = fixedDateMs)
    assertTrue(emptyMd.contains("暂无"), "Empty brief fallback rendered")
}

private fun testCustomRuleParser() {
    val json = """
        {
          "data": {
            "items": [
              {
                "meta": {"title": "Kotlin Native 新进展"},
                "url": "/posts/kotlin-native",
                "desc": "原生编译性能提升"
              },
              {
                "meta": {"title": "Android 安全实践"},
                "url": "https://sec.example.com/a1",
                "desc": "SSRF 防护详解"
              }
            ]
          }
        }
    """.trimIndent()
    val jsonRule = JsonListRule(
        itemsPath = "data.items",
        titlePath = "meta.title",
        linkPath = "url",
        summaryPath = "desc"
    )
    val jsonConfig = CustomRuleParser.serializeJsonRuleConfig(jsonRule)
    val parsedRule = CustomRuleParser.parseJsonRuleConfig(jsonConfig)
    assertEquals("data.items", parsedRule.itemsPath, "JsonListRule config round-trip")

    val jsonItems = CustomRuleParser.parseJsonList(
        json.toByteArray(StandardCharsets.UTF_8),
        "https://blog.example.com/api/list",
        parsedRule
    )
    assertEquals(2, jsonItems.size, "Parsed 2 JSON_LIST items")
    assertEquals("Kotlin Native 新进展", jsonItems[0].title, "Nested titlePath extracted")
    assertEquals("https://blog.example.com/posts/kotlin-native", jsonItems[0].link, "Relative JSON link resolved")
    assertEquals("原生编译性能提升", jsonItems[0].summary, "JSON summary extracted")

    val html = """
        <html><body>
          <a href="/blog/go-1-24"><img src="/thumb.png"/></a>
          <a href="/blog/go-1-24">Go 1.24 正式发布与性能基准测试</a>
          <a href="/blog/short">短标题</a>
          <a href="/about/team">关于我们团队详细介绍页面</a>
          <a href="javascript:void(0)">忽略脚本链接条目文本</a>
        </body></html>
    """.trimIndent()
    val htmlRule = HtmlListRule(hrefPrefix = "/blog/", minTitleLen = 8, maxItems = 20)
    val htmlConfig = CustomRuleParser.serializeHtmlRuleConfig(htmlRule)
    val parsedHtmlRule = CustomRuleParser.parseHtmlRuleConfig(htmlConfig)
    val htmlItems = CustomRuleParser.parseHtmlList(
        html.toByteArray(StandardCharsets.UTF_8),
        "https://go.dev/blog/all",
        parsedHtmlRule
    )
    assertEquals(1, htmlItems.size, "Thumbnail <a> must not shadow real title <a>; filtered by hrefPrefix & minTitleLen")
    assertEquals("https://go.dev/blog/go-1-24", htmlItems[0].link, "Relative HTML href resolved")
    assertEquals("Go 1.24 正式发布与性能基准测试", htmlItems[0].title, "HTML anchor text extracted after thumbnail <a>")

    // ReDoS safety: pathological malformed tags must complete linearly without hanging
    val evilHtml = "<a ".repeat(20_000) + "href=\"/blog/ok\">线性扫描防回溯测试条目</a>"
    val t0 = System.currentTimeMillis()
    val safeItems = CustomRuleParser.parseHtmlList(
        evilHtml.toByteArray(StandardCharsets.UTF_8),
        "https://go.dev/",
        htmlRule
    )
    val elapsedMs = System.currentTimeMillis() - t0
    assertTrue(elapsedMs < 2000L, "Linear HTML scanner must not suffer ReDoS")
    assertTrue(safeItems.size <= 1, "Malformed input handled cleanly")
}

private fun testAiSummaryParser() {
    assertEquals(
        "https://api.deepseek.com/v1/chat/completions",
        AiSummaryCodec.buildEndpointUrl("https://api.deepseek.com/v1/"),
        "Endpoint URL normalized"
    )
    assertEquals(
        "https://api.example.com/v1/chat/completions",
        AiSummaryCodec.buildEndpointUrl("https://api.example.com/v1/chat/completions"),
        "Full endpoint URL preserved"
    )

    val reqBody = AiSummaryCodec.buildChatCompletionsRequest("deepseek-chat", "测试标题", "测试正文")
    assertTrue(reqBody.contains("\"model\":\"deepseek-chat\""), "Request JSON contains model")

    val fencedContent = """
        好的，以下是提炼结果：
        ```json
        {
          "summary": "本文介绍了纯原生 Android 架构。强调零三方依赖与安全防护。适合本地离线阅读。",
          "keyPoints": ["连接层 SSRF 防护", "持久化熔断器", "SQLite FTS 全文检索"],
          "tags": ["Android", "Kotlin", "安全"]
        }
        ```
    """.trimIndent()
    val parsedFenced = AiSummaryCodec.parseModelContent(fencedContent)
    assertTrue(parsedFenced.summary.contains("纯原生 Android"), "Fenced JSON summary parsed")
    assertEquals(3, parsedFenced.keyPoints.size, "3 keyPoints parsed")
    assertEquals(listOf("Android", "Kotlin", "安全"), parsedFenced.tags, "Tags parsed")

    val openAiEnvelope = """
        {
          "choices": [
            {
              "message": {
                "content": "{\"summary\":\"简洁摘要\",\"keyPoints\":[\"要点一\",\"要点二\"],\"tags\":[\"AI\",\"技术\"]}"
              }
            }
          ]
        }
    """.trimIndent()
    val parsedEnvelope = AiSummaryCodec.parseChatCompletionsResponse(openAiEnvelope)
    assertEquals("简洁摘要", parsedEnvelope.summary, "OpenAI response envelope parsed")
    assertEquals(2, parsedEnvelope.keyPoints.size, "Envelope keyPoints parsed")
}

private fun testHighlightCodec() {
    val textLen = 50
    val clamped = HighlightCodec.clampRange(60, 10, textLen)
    assertEquals(10 to 50, clamped, "Reversed & out-of-bounds range clamped cleanly")
    assertEquals(null, HighlightCodec.clampRange(15, 15, textLen), "Empty range rejected")

    val list = listOf(
        TextHighlight(id = 1L, clipId = 7L, startOffset = 5, endOffset = 20, color = HighlightColor.YELLOW, quote = "第一段摘录"),
        TextHighlight(id = 2L, clipId = 7L, startOffset = 30, endOffset = 999, color = HighlightColor.BLUE, quote = "越界摘录")
    )
    val sanitized = HighlightCodec.sanitizeForText(list, textLen)
    assertEquals(2, sanitized.size, "Valid highlights kept")
    assertEquals(50, sanitized[1].endOffset, "Out-of-bounds endOffset clamped to textLen")

    val json = HighlightCodec.serialize(sanitized)
    val restored = HighlightCodec.deserialize(json, clipId = 7L)
    assertEquals(2, restored.size, "Highlight JSON round-trip count")
    assertEquals(HighlightColor.BLUE, restored[1].color, "HighlightColor preserved")
    assertEquals("第一段摘录", restored[0].quote, "Highlight quote preserved")
}

private fun testKeywordRadarWordBoundaries() {
    val aiRules = listOf(KeywordRule(1, "AI", 4))

    val falsePositiveTitles = listOf(
        "The captain said chair",
        "Details inside",
        "Thai food",
        "rain",
        "email",
        "AIGC",
        "OpenAI 发布新模型"
    )
    for (title in falsePositiveTitles) {
        val res = KeywordRadar.evaluate(title, "", aiRules)
        assertEquals(0, res.score, "AI should not match inside '$title'")
        assertEquals(false, res.blocked, "blocked should be false for '$title'")
        assertEquals(emptyList<String>(), res.matchedKeywords, "matchedKeywords should be empty for '$title'")
    }

    val truePositiveTitles = listOf(
        "AI news",
        "New AI!",
        "(AI)",
        "AI-powered",
        "said AI.",
        "人工智能 AI 发展",
        "OpenAI 与 AI"
    )
    for (title in truePositiveTitles) {
        val res = KeywordRadar.evaluate(title, "", aiRules)
        assertEquals(4, res.score, "AI should match '$title'")
        assertEquals(false, res.blocked, "blocked should be false for '$title'")
        assertEquals(listOf("AI"), res.matchedKeywords, "matchedKeywords should contain AI for '$title'")
    }

    val summaryMiss = KeywordRadar.evaluate("普通标题", "Details inside", aiRules)
    assertEquals(0, summaryMiss.score, "AI should not match summary 'Details inside'")
    assertEquals(emptyList<String>(), summaryMiss.matchedKeywords, "matchedKeywords should be empty on summary miss")

    val summaryHit = KeywordRadar.evaluate("普通标题", "关于 AI 的讨论", aiRules)
    assertEquals(4, summaryHit.score, "AI should match summary '关于 AI 的讨论'")
    assertEquals(listOf("AI"), summaryHit.matchedKeywords, "matchedKeywords should contain AI on summary hit")

    // 符号尾缀与连字符英文关键词（C++、C#、GPT-4o）
    val techRules = listOf(
        KeywordRule(1, "C++", 3),
        KeywordRule(2, "C#", 2),
        KeywordRule(3, "GPT-4o", 4)
    )
    val techHit = KeywordRadar.evaluate("学习C++与C#并调用GPT-4o-mini", "", techRules)
    assertEquals(9, techHit.score, "C++, C#, GPT-4o should all match with valid boundaries")
    assertEquals(listOf("C++", "C#", "GPT-4o"), techHit.matchedKeywords, "tech matchedKeywords mismatch")

    val techMiss = KeywordRadar.evaluate("abc++ abc# myGPT-4o GPT-4o2", "", techRules)
    assertEquals(0, techMiss.score, "C++, C#, GPT-4o should not match inside alphanumeric words")
    assertEquals(emptyList<String>(), techMiss.matchedKeywords, "tech miss should have empty matchedKeywords")

    // 中文关键词保持子串匹配
    val zhRules = listOf(KeywordRule(1, "苹果", 4))
    val zhHit1 = KeywordRadar.evaluate("苹果发布新机", "", zhRules)
    assertEquals(4, zhHit1.score, "Chinese keyword should match prefix substring")
    assertEquals(false, zhHit1.blocked, "Chinese keyword blocked should be false")
    assertEquals(listOf("苹果"), zhHit1.matchedKeywords, "Chinese keyword matchedKeywords mismatch")

    val zhHit2 = KeywordRadar.evaluate("吃苹果", "", zhRules)
    assertEquals(4, zhHit2.score, "Chinese keyword should match suffix substring")
    assertEquals(listOf("苹果"), zhHit2.matchedKeywords, "Chinese keyword suffix matchedKeywords mismatch")
}

private fun testKeywordRadarDuplicateRuleDeduplication() {
    val rules1 = listOf(
        KeywordRule(1, "AI", 4),
        KeywordRule(2, "ai", 3),
        KeywordRule(3, "OpenAI", 2)
    )

    val r1 = KeywordRadar.evaluate("OpenAI 发布新模型", "", rules1)
    assertEquals(2, r1.score, "Only OpenAI should score on 'OpenAI 发布新模型'")
    assertEquals(false, r1.blocked, "r1 blocked should be false")
    assertEquals(listOf("OpenAI"), r1.matchedKeywords, "r1 matchedKeywords should only contain OpenAI")

    val r2 = KeywordRadar.evaluate("AI 与 OpenAI", "", rules1)
    assertEquals(6, r2.score, "AI(deduped to 4) + OpenAI(2) should equal 6")
    assertEquals(false, r2.blocked, "r2 blocked should be false")
    assertEquals(listOf("AI", "OpenAI"), r2.matchedKeywords, "r2 matchedKeywords should preserve first casing")

    val rules2 = listOf(
        KeywordRule(1, "AI", 4),
        KeywordRule(2, "ai", 3)
    )
    val r3 = KeywordRadar.evaluate("AI news", "", rules2)
    assertEquals(4, r3.score, "Duplicate AI/ai should only score once with max abs weight 4")
    assertEquals(false, r3.blocked, "r3 blocked should be false")
    assertEquals(listOf("AI"), r3.matchedKeywords, "r3 matchedKeywords should contain AI once")

    // 按绝对值最大权重规则：|-5| > |4| -> 有效权重 -5，保留屏蔽标记，且仅 weight > 0 进入 matchedKeywords
    val rulesBlockStronger = listOf(
        KeywordRule(1, "AI", 4),
        KeywordRule(2, "ai", -5, isBlock = true)
    )
    val r4 = KeywordRadar.evaluate("AI news", "", rulesBlockStronger)
    assertEquals(-5, r4.score, "Stronger abs weight -5 should win over 4")
    assertEquals(true, r4.blocked, "isBlock=true must not be lost during deduplication")
    assertEquals(emptyList<String>(), r4.matchedKeywords, "negative effective weight should not enter matchedKeywords")

    // 绝对值相同时取先出现权重，同时保留屏蔽标记
    val rulesBlockTie = listOf(
        KeywordRule(1, "AI", 4),
        KeywordRule(2, "ai", -4, isBlock = true)
    )
    val r5 = KeywordRadar.evaluate("AI news", "", rulesBlockTie)
    assertEquals(4, r5.score, "Tie on abs weight should keep first weight 4")
    assertEquals(true, r5.blocked, "isBlock=true must be preserved on abs weight tie")
    assertEquals(listOf("AI"), r5.matchedKeywords, "positive first weight on tie should enter matchedKeywords")

    // disabled 与空白规则不参与去重分组
    val rulesDisabledFirst = listOf(
        KeywordRule(1, "ai", 99, isBlock = true, enabled = false),
        KeywordRule(2, "   ", 10),
        KeywordRule(3, "AI", 4)
    )
    val r6 = KeywordRadar.evaluate("AI news", "", rulesDisabledFirst)
    assertEquals(4, r6.score, "Disabled and blank rules must not affect deduplication")
    assertEquals(false, r6.blocked, "Disabled block rule must not block")
    assertEquals(listOf("AI"), r6.matchedKeywords, "Enabled AI rule should still match")
}

private fun testFeedParserTimestampFormats() {
    // 6 种新增修复格式
    assertEquals(1798279200000L, FeedParser.parseTimestamp("Sat, 26 Dec 2026 10:00:00"), "RFC822 without zone -> UTC")
    assertEquals(1798300800000L, FeedParser.parseTimestamp("Sat, 26 Dec 2026 10:00:00 CST"), "RFC822 CST -> UTC-6")
    assertEquals(1798250400000L, FeedParser.parseTimestamp("Sat, 26 Dec 2026 02:00:00 UT"), "RFC822 UT -> UTC")
    assertEquals(1798250400000L, FeedParser.parseTimestamp("Sat, 26 Dec 2026 10:00:00 +08:00"), "RFC822 colon offset +08:00")
    assertEquals(1798279200000L, FeedParser.parseTimestamp("2026-12-26 10:00:00"), "Space-separated datetime without zone -> UTC")
    assertEquals(1798243200000L, FeedParser.parseTimestamp("2026-12-26"), "Date only -> UTC midnight")

    // 固定偏移时区缩写（含夏季日期，验证无 DST 漂移且 BST = +01:00）
    assertEquals(1782576000000L, FeedParser.parseTimestamp("2026-06-27 10:00:00 CST"), "Summer CST must stay fixed UTC-6")
    assertEquals(1782583200000L, FeedParser.parseTimestamp("Sat, 27 Jun 2026 10:00:00 PST"), "Summer PST must stay fixed UTC-8")
    assertEquals(1782550800000L, FeedParser.parseTimestamp("Sat, 27 Jun 2026 10:00:00 BST"), "BST must be UTC+1 (not Asia/Dhaka)")
    assertEquals(1782572400000L, FeedParser.parseTimestamp("Sat, 27 Jun 2026 10:00:00 EST"), "EST must be fixed UTC-5")
    assertEquals(1782568800000L, FeedParser.parseTimestamp("Sat, 27 Jun 2026 10:00:00 EDT"), "EDT must be fixed UTC-4")
    assertEquals(1782572400000L, FeedParser.parseTimestamp("Sat, 27 Jun 2026 10:00:00 CDT"), "CDT must be fixed UTC-5")
    assertEquals(1782579600000L, FeedParser.parseTimestamp("Sat, 27 Jun 2026 10:00:00 MST"), "MST must be fixed UTC-7")
    assertEquals(1782576000000L, FeedParser.parseTimestamp("Sat, 27 Jun 2026 10:00:00 MDT"), "MDT must be fixed UTC-6")
    assertEquals(1782579600000L, FeedParser.parseTimestamp("Sat, 27 Jun 2026 10:00:00 PDT"), "PDT must be fixed UTC-7")
    assertEquals(1782550800000L, FeedParser.parseTimestamp("Sat, 27 Jun 2026 10:00:00 CET"), "CET must be fixed UTC+1")
    assertEquals(1782547200000L, FeedParser.parseTimestamp("Sat, 27 Jun 2026 10:00:00 CEST"), "CEST must be fixed UTC+2")
    assertEquals(1782522000000L, FeedParser.parseTimestamp("Sat, 27 Jun 2026 10:00:00 JST"), "JST must be fixed UTC+9")

    // 常见变体（完整星期名 / ISO 无时区 / 带毫秒 / 前后空白）
    assertEquals(1798250400000L, FeedParser.parseTimestamp("Saturday, 26 Dec 2026 02:00:00 GMT"), "Full weekday name RFC822")
    assertEquals(1798279200000L, FeedParser.parseTimestamp("2026-12-26T10:00:00"), "ISO datetime without zone -> UTC")
    assertEquals(1798250400123L, FeedParser.parseTimestamp("2026-12-26T10:00:00.123+08:00"), "ISO datetime with millis and offset")
    assertEquals(1798279200123L, FeedParser.parseTimestamp("2026-12-26 10:00:00.123"), "Space-separated datetime with millis")
    assertEquals(1798250400000L, FeedParser.parseTimestamp("  Sat, 26 Dec 2026 10:00:00 +08:00  "), "Trimmed whitespace around timestamp")

    // 回归用例
    assertEquals(1798250400000L, FeedParser.parseTimestamp("Sat, 26 Dec 2026 02:00:00 GMT"), "RFC1123 GMT regression")
    assertEquals(1798250400000L, FeedParser.parseTimestamp("Sat, 26 Dec 2026 10:00:00 +0800"), "RFC1123 +0800 regression")
    assertEquals(1798250400000L, FeedParser.parseTimestamp("2026-12-26T02:00:00Z"), "ISO Z regression")
    assertEquals(1798250400000L, FeedParser.parseTimestamp("2026-12-26T10:00:00+08:00"), "ISO +08:00 regression")
    assertEquals(1798250400123L, FeedParser.parseTimestamp("2026-12-26T02:00:00.123Z"), "ISO millis Z regression")
    assertEquals(1798250400000L, FeedParser.parseTimestamp("26 Dec 2026 02:00:00 GMT"), "RFC1123 without weekday regression")

    // 非法 / 空白输入（必须返回 0 且不抛异常、不宽松滚动）
    assertEquals(0L, FeedParser.parseTimestamp(null), "null input should return 0")
    assertEquals(0L, FeedParser.parseTimestamp(""), "empty input should return 0")
    assertEquals(0L, FeedParser.parseTimestamp("   "), "blank input should return 0")
    assertEquals(0L, FeedParser.parseTimestamp("garbage"), "garbage input should return 0")
    assertEquals(0L, FeedParser.parseTimestamp("2026-13-45"), "invalid month/day should return 0")
    assertEquals(0L, FeedParser.parseTimestamp("2026-02-30"), "Feb 30 must not roll over")
    assertEquals(0L, FeedParser.parseTimestamp("2026-12-26 10:00.123"), "fraction without seconds should return 0")
    assertEquals(0L, FeedParser.parseTimestamp("Sat, 99 Xxx 2026 10:00:00"), "invalid RFC date should return 0")
    assertEquals(0L, FeedParser.parseTimestamp("Sat, 26 Dec 2026 10:00:00 NOTAZONE"), "unknown timezone should return 0")
}
