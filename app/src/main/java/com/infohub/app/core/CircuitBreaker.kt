package com.infohub.app.core

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

enum class CircuitState {
    CLOSED,
    OPEN,
    HALF_OPEN
}

data class CircuitRecord(
    val sourceId: Long,
    val state: CircuitState = CircuitState.CLOSED,
    val consecutiveFailures: Int = 0,
    val cooldownUntilWallMs: Long = 0L,
    val cooldownUntilElapsedMs: Long = 0L,
    val lastError: String = ""
)

interface CircuitStore {
    fun load(sourceId: Long): CircuitRecord
    fun save(record: CircuitRecord)
}

interface BreakerClock {
    fun wallTimeMs(): Long
    fun elapsedRealtimeMs(): Long
}

class CircuitOpenException(
    val sourceId: Long,
    val remainingMs: Long,
    message: String = "源已熔断，请等待冷却或手动重置"
) : IOException(message)

/**
 * Persistent per-source circuit breaker:
 * - Segmented per-sourceId locking (no global lock contention).
 * - Trips OPEN after 3 consecutive failures with exponential backoff (5, 15, 45, 120, 240 min).
 * - Cooldown checks combine monotonic elapsedRealtime (clock-jump resistant) with wall-clock (reboot safe).
 * - HALF_OPEN strictly permits ONLY 1 in-flight probe at a time.
 */
class CircuitBreaker(
    private val store: CircuitStore,
    private val clock: BreakerClock
) {
    private val locks = ConcurrentHashMap<Long, Any>()
    private val inFlightProbes = ConcurrentHashMap.newKeySet<Long>()

    private fun lockFor(sourceId: Long): Any = locks.computeIfAbsent(sourceId) { Any() }

    /**
     * Checks whether a request for [sourceId] may proceed.
     * Throws [CircuitOpenException] if OPEN and still in cooldown, or if another HALF_OPEN probe is active.
     * Returns true if this call acquired the single HALF_OPEN probe slot.
     */
    fun acquirePermission(sourceId: Long): Boolean {
        synchronized(lockFor(sourceId)) {
            val rec = store.load(sourceId)
            val nowWall = clock.wallTimeMs()
            val nowElapsed = clock.elapsedRealtimeMs()

            when (rec.state) {
                CircuitState.CLOSED -> return false
                CircuitState.OPEN -> {
                    val remaining = remainingCooldownMs(rec, nowWall, nowElapsed)
                    if (remaining > 0L) {
                        throw CircuitOpenException(
                            sourceId = sourceId,
                            remainingMs = remaining,
                            message = "熔断冷却中（剩余 ${maxOf(1L, remaining / 60_000L)} 分钟）"
                        )
                    }
                    // Cooldown expired -> transition to HALF_OPEN with strictly 1 probe
                    if (!inFlightProbes.add(sourceId)) {
                        throw CircuitOpenException(
                            sourceId = sourceId,
                            remainingMs = 1_000L,
                            message = "半开探测已在进行中，跳过并发请求"
                        )
                    }
                    store.save(rec.copy(state = CircuitState.HALF_OPEN))
                    return true
                }
                CircuitState.HALF_OPEN -> {
                    if (!inFlightProbes.add(sourceId)) {
                        throw CircuitOpenException(
                            sourceId = sourceId,
                            remainingMs = 1_000L,
                            message = "半开探测已在进行中，仅允许 1 个探针"
                        )
                    }
                    return true
                }
            }
        }
    }

    fun recordSuccess(sourceId: Long) {
        synchronized(lockFor(sourceId)) {
            inFlightProbes.remove(sourceId)
            store.save(
                CircuitRecord(
                    sourceId = sourceId,
                    state = CircuitState.CLOSED,
                    consecutiveFailures = 0,
                    cooldownUntilWallMs = 0L,
                    cooldownUntilElapsedMs = 0L,
                    lastError = ""
                )
            )
        }
    }

    fun recordFailure(sourceId: Long, errorMessage: String) {
        synchronized(lockFor(sourceId)) {
            inFlightProbes.remove(sourceId)
            val rec = store.load(sourceId)
            val failures = rec.consecutiveFailures + 1
            val nowWall = clock.wallTimeMs()
            val nowElapsed = clock.elapsedRealtimeMs()

            if (rec.state == CircuitState.HALF_OPEN || failures >= FAILURE_THRESHOLD) {
                val backoffMs = computeBackoffMs(failures)
                store.save(
                    CircuitRecord(
                        sourceId = sourceId,
                        state = CircuitState.OPEN,
                        consecutiveFailures = failures,
                        cooldownUntilWallMs = nowWall + backoffMs,
                        cooldownUntilElapsedMs = nowElapsed + backoffMs,
                        lastError = errorMessage.take(240)
                    )
                )
            } else {
                store.save(
                    rec.copy(
                        state = CircuitState.CLOSED,
                        consecutiveFailures = failures,
                        lastError = errorMessage.take(240)
                    )
                )
            }
        }
    }

    fun releaseAbortedProbe(sourceId: Long) {
        synchronized(lockFor(sourceId)) {
            inFlightProbes.remove(sourceId)
        }
    }

    fun reset(sourceId: Long) {
        synchronized(lockFor(sourceId)) {
            inFlightProbes.remove(sourceId)
            store.save(
                CircuitRecord(
                    sourceId = sourceId,
                    state = CircuitState.CLOSED,
                    consecutiveFailures = 0,
                    cooldownUntilWallMs = 0L,
                    cooldownUntilElapsedMs = 0L,
                    lastError = ""
                )
            )
        }
    }

    fun getState(sourceId: Long): CircuitRecord {
        synchronized(lockFor(sourceId)) {
            return store.load(sourceId)
        }
    }

    internal fun remainingCooldownMs(rec: CircuitRecord, nowWall: Long, nowElapsed: Long): Long {
        if (rec.state != CircuitState.OPEN) return 0L
        // Compare against expected backoff for current failure streak:
        // If device rebooted, elapsedRealtime resets near 0, making monoRemaining > expectedBackoff.
        val expectedBackoff = computeBackoffMs(rec.consecutiveFailures)
        val monoRemaining = rec.cooldownUntilElapsedMs - nowElapsed
        val monotonicValid = rec.cooldownUntilElapsedMs > 0L && monoRemaining <= expectedBackoff
        return if (monotonicValid) {
            maxOf(0L, monoRemaining)
        } else {
            maxOf(0L, rec.cooldownUntilWallMs - nowWall)
        }
    }

    companion object {
        const val FAILURE_THRESHOLD: Int = 3
        const val BASE_BACKOFF_MS: Long = 5L * 60_000L // 5 min
        const val MAX_BACKOFF_MS: Long = 240L * 60_000L // 4 hours

        fun computeBackoffMs(consecutiveFailures: Int): Long {
            val exponent = maxOf(0, consecutiveFailures - FAILURE_THRESHOLD)
            var delay = BASE_BACKOFF_MS
            repeat(minOf(exponent, 5)) {
                delay = minOf(MAX_BACKOFF_MS, delay * 3L)
            }
            return minOf(MAX_BACKOFF_MS, delay)
        }
    }
}
