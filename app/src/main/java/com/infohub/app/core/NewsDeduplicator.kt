package com.infohub.app.core

import java.util.Locale

data class DedupCandidate(
    val id: Long,
    val title: String,
    val sourceId: Long,
    val score: Int,
    val timestampMs: Long
)

data class ClusterAssignment(
    val itemId: Long,
    val clusterRootId: Long,
    val simHash: Long
)

/**
 * Local multi-source duplicate news clusterer:
 * - Bounded to recent items (<= 500 within 48h) to guarantee fast mobile execution.
 * - Normalizes titles by stripping 【快讯】/prefixes, media suffixes, and punctuation.
 * - Skips items with < 8 effective characters to prevent false merges.
 * - Computes 64-bit SimHash over CJK 2-grams + ASCII words and indexes into 4 x 16-bit
 *   pigeonhole buckets (eliminating O(N^2) pairwise scans).
 * - Requires dual threshold: Hamming distance <= 3 AND Jaccard >= 0.55,
 *   plus numeric/proper-noun anchor compatibility check.
 * - Non-destructive: assigns cluster_root_id without deleting original items.
 */
object NewsDeduplicator {

    const val MAX_CANDIDATES: Int = 500
    const val WINDOW_MS: Long = 48L * 60L * 60L * 1000L
    const val MIN_EFFECTIVE_CHARS: Int = 8
    const val MAX_HAMMING_DISTANCE: Int = 3
    const val MIN_JACCARD: Double = 0.55

    private val PREFIX_MARKERS = listOf(
        "快讯：", "快讯:", "突发：", "突发:", "重磅：", "重磅:",
        "独家：", "独家:", "早报：", "晚报：", "热点：",
        "breaking:", "update:", "news:", "report:"
    )

    private val SUFFIX_SEPARATORS = listOf(" - ", " | ", " _ ", " — ", " – ")

    fun normalizeTitle(rawTitle: String): String {
        var s = rawTitle.trim()
        if (s.isEmpty()) return ""

        // Strip leading bracketed tags like 【快讯】 / [重磅] / (独家)
        while (s.isNotEmpty()) {
            val trimmed = when {
                s.startsWith('【') -> {
                    val end = s.indexOf('】')
                    if (end in 1..12) s.substring(end + 1).trim() else null
                }
                s.startsWith('[') -> {
                    val end = s.indexOf(']')
                    if (end in 1..16) s.substring(end + 1).trim() else null
                }
                else -> null
            }
            if (trimmed != null) {
                s = trimmed
            } else {
                break
            }
        }

        // Strip common textual prefixes
        val lowerStart = s.lowercase(Locale.ROOT)
        for (prefix in PREFIX_MARKERS) {
            if (lowerStart.startsWith(prefix)) {
                s = s.substring(prefix.length).trim()
                break
            }
        }

        // Strip trailing media suffix (e.g., " - 少数派", " | TechCrunch") when short
        for (sep in SUFFIX_SEPARATORS) {
            val idx = s.lastIndexOf(sep)
            if (idx > 6 && (s.length - idx - sep.length) in 1..20) {
                s = s.substring(0, idx).trim()
                break
            }
        }
        return s
    }

    fun countEffectiveChars(normalizedTitle: String): Int {
        var count = 0
        for (ch in normalizedTitle) {
            if (CjkTokenizer.isCjkChar(ch) || ch.isLetterOrDigit()) {
                count++
            }
        }
        return count
    }

    fun tokenize(normalizedTitle: String): Set<String> {
        val raw = CjkTokenizer.tokenizeForFts(normalizedTitle)
        if (raw.isEmpty()) return emptySet()
        return raw.split(' ').filter { it.isNotEmpty() }.toHashSet()
    }

    fun computeSimHash(tokens: Set<String>): Long {
        if (tokens.isEmpty()) return 0L
        val weights = IntArray(64)
        for (token in tokens) {
            val h = fnv1a64(token)
            for (bit in 0 until 64) {
                if (((h ushr bit) and 1L) == 1L) {
                    weights[bit]++
                } else {
                    weights[bit]--
                }
            }
        }
        var fingerprint = 0L
        for (bit in 0 until 64) {
            if (weights[bit] > 0) {
                fingerprint = fingerprint or (1L shl bit)
            }
        }
        return fingerprint
    }

    fun hammingDistance(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    fun jaccard(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var intersection = 0
        val smaller = if (a.size <= b.size) a else b
        val larger = if (a.size <= b.size) b else a
        for (t in smaller) {
            if (t in larger) intersection++
        }
        val union = a.size + b.size - intersection
        return if (union <= 0) 0.0 else intersection.toDouble() / union.toDouble()
    }

    /**
     * Extracts numeric tokens (e.g., "15", "16", "2025", "3.1") to prevent merging
     * distinct version/edition stories like "iPhone 15" vs "iPhone 16".
     */
    internal fun extractNumericAnchors(text: String): Set<String> {
        val anchors = HashSet<String>()
        val sb = StringBuilder()
        for (ch in text) {
            if (ch.isDigit() || (ch == '.' && sb.isNotEmpty())) {
                sb.append(ch)
            } else {
                if (sb.isNotEmpty()) {
                    val cleaned = sb.toString().trimEnd('.')
                    if (cleaned.isNotEmpty()) anchors.add(cleaned)
                    sb.setLength(0)
                }
            }
        }
        if (sb.isNotEmpty()) {
            val cleaned = sb.toString().trimEnd('.')
            if (cleaned.isNotEmpty()) anchors.add(cleaned)
        }
        return anchors
    }

    /**
     * Extracts uppercase acronym/entity anchors (2+ uppercase ASCII letters like "GPT", "AMD", "AWS").
     */
    internal fun extractAcronymAnchors(text: String): Set<String> {
        val anchors = HashSet<String>()
        val sb = StringBuilder()
        for (ch in text) {
            if (ch in 'A'..'Z') {
                sb.append(ch)
            } else {
                if (sb.length >= 2) anchors.add(sb.toString())
                sb.setLength(0)
            }
        }
        if (sb.length >= 2) anchors.add(sb.toString())
        return anchors
    }

    fun anchorsCompatible(normA: String, normB: String): Boolean {
        val numsA = extractNumericAnchors(normA)
        val numsB = extractNumericAnchors(normB)
        if (numsA.isNotEmpty() && numsB.isNotEmpty()) {
            // Require numeric anchor subset compatibility so shared years (e.g. 2026) don't merge iPhone 16 vs 17
            if (!numsA.containsAll(numsB) && !numsB.containsAll(numsA)) return false
        }
        val acroA = extractAcronymAnchors(normA)
        val acroB = extractAcronymAnchors(normB)
        if (acroA.isNotEmpty() && acroB.isNotEmpty()) {
            if (acroA.none { it in acroB }) return false
        }
        return true
    }

    /**
     * Clusters recent candidates using 4x16-bit SimHash pigeonhole buckets + Jaccard + anchor verification.
     */
    fun cluster(candidates: List<DedupCandidate>, nowMs: Long = System.currentTimeMillis()): List<ClusterAssignment> {
        val cutoff = nowMs - WINDOW_MS
        val eligible = candidates
            .filter { it.timestampMs == 0L || it.timestampMs >= cutoff }
            .sortedWith(compareByDescending<DedupCandidate> { it.score }.thenBy { it.timestampMs }.thenBy { it.id })
            .take(MAX_CANDIDATES)

        if (eligible.isEmpty()) return emptyList()

        data class Prepared(
            val candidate: DedupCandidate,
            val norm: String,
            val tokens: Set<String>,
            val simHash: Long,
            val canMerge: Boolean
        )

        val prepared = eligible.map { c ->
            val norm = normalizeTitle(c.title)
            val effLen = countEffectiveChars(norm)
            val tokens = tokenize(norm)
            val hash = computeSimHash(tokens)
            Prepared(
                candidate = c,
                norm = norm,
                tokens = tokens,
                simHash = hash,
                canMerge = effLen >= MIN_EFFECTIVE_CHARS && tokens.size >= 2
            )
        }

        // 4 x 16-bit pigeonhole buckets (bandIndex -> bandValue -> list of root indices)
        val buckets = Array(4) { HashMap<Int, MutableList<Int>>() }
        val rootOf = LongArray(prepared.size) { prepared[it].candidate.id }

        for (i in prepared.indices) {
            val cur = prepared[i]
            if (!cur.canMerge) continue

            val seenRoots = HashSet<Int>()
            var matchedRootIdx = -1

            for (band in 0 until 4) {
                val key = ((cur.simHash ushr (band * 16)) and 0xFFFFL).toInt()
                val bucketList = buckets[band][key] ?: continue
                for (rootIdx in bucketList) {
                    if (!seenRoots.add(rootIdx)) continue
                    val root = prepared[rootIdx]
                    if (hammingDistance(cur.simHash, root.simHash) <= MAX_HAMMING_DISTANCE &&
                        jaccard(cur.tokens, root.tokens) >= MIN_JACCARD &&
                        anchorsCompatible(cur.norm, root.norm)
                    ) {
                        matchedRootIdx = rootIdx
                        break
                    }
                }
                if (matchedRootIdx >= 0) break
            }

            if (matchedRootIdx >= 0) {
                rootOf[i] = prepared[matchedRootIdx].candidate.id
            } else {
                rootOf[i] = cur.candidate.id
                for (band in 0 until 4) {
                    val key = ((cur.simHash ushr (band * 16)) and 0xFFFFL).toInt()
                    buckets[band].getOrPut(key) { ArrayList() }.add(i)
                }
            }
        }

        return prepared.indices.map { i ->
            ClusterAssignment(
                itemId = prepared[i].candidate.id,
                clusterRootId = rootOf[i],
                simHash = prepared[i].simHash
            )
        }
    }

    private fun fnv1a64(s: String): Long {
        var hash = -0x340d631b7bdddcdbL // 0xcbf29ce484222325L
        val prime = 0x100000001b3L
        for (ch in s) {
            hash = hash xor (ch.code.toLong() and 0xFFL)
            hash *= prime
            hash = hash xor ((ch.code.toLong() ushr 8) and 0xFFL)
            hash *= prime
        }
        return hash
    }
}
