package com.zeroplay.app.data

import android.content.Context
import com.zeroplay.app.ZeroPlayApp
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight per-extension health & latency tracker.
 *
 * Tracks rolling response latency (EMA), success count, and consecutive
 * failure/timeout streaks so [ContentRepository] can sort fast, reliable
 * extensions to the front of server-search queues and demote broken ones.
 * Persists asynchronously to SharedPreferences so rankings survive restarts.
 */
object ProviderHealth {

    private const val PREFS = "zeroplay_provider_health"
    private const val KEY_JSON = "stats_v1"
    private const val MAX_ENTRIES = 256

    private data class Stat(
        val emaMs: Long = 2500L,
        val successes: Int = 0,
        val failStreak: Int = 0,
        val updatedAt: Long = System.currentTimeMillis(),
    )

    private val loaded = AtomicBoolean(false)
    private val saveScheduled = AtomicBoolean(false)
    private val stats = ConcurrentHashMap<String, Stat>()

    private fun ensureLoaded() {
        if (!loaded.compareAndSet(false, true)) return
        runCatching {
            val prefs = ZeroPlayApp.instance.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_JSON, null) ?: return
            val obj = JSONObject(raw)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val o = obj.optJSONObject(id) ?: continue
                stats[id] = Stat(
                    emaMs = o.optLong("e", 2500L).coerceIn(100L, 60_000L),
                    successes = o.optInt("s", 0).coerceAtLeast(0),
                    failStreak = o.optInt("f", 0).coerceAtLeast(0),
                    updatedAt = o.optLong("t", System.currentTimeMillis()),
                )
            }
        }
    }

    fun recordSuccess(providerId: String, latencyMs: Long) {
        if (providerId.isBlank()) return
        ensureLoaded()
        val clamped = latencyMs.coerceIn(100L, 60_000L)
        stats.compute(providerId) { _, prev ->
            val nextEma = if (prev == null) clamped else ((prev.emaMs * 7L + clamped * 3L) / 10L)
            Stat(
                emaMs = nextEma,
                successes = ((prev?.successes ?: 0) + 1).coerceAtMost(500),
                failStreak = 0,
                updatedAt = System.currentTimeMillis(),
            )
        }
        scheduleSave()
    }

    fun recordFailure(providerId: String, timedOut: Boolean) {
        if (providerId.isBlank()) return
        ensureLoaded()
        val penaltyMs = if (timedOut) 25_000L else 12_000L
        stats.compute(providerId) { _, prev ->
            val nextEma = if (prev == null) penaltyMs else ((prev.emaMs * 7L + penaltyMs * 3L) / 10L)
            Stat(
                emaMs = nextEma,
                successes = prev?.successes ?: 0,
                failStreak = ((prev?.failStreak ?: 0) + if (timedOut) 2 else 1).coerceAtMost(20),
                updatedAt = System.currentTimeMillis(),
            )
        }
        scheduleSave()
    }

    /**
     * Higher score = faster & more reliable.
     * Neutral score for unseen providers is 0 so unproven extensions stay ahead
     * of repeatedly failing ones, while fast proven ones rise above 0.
     */
    fun score(providerId: String): Int {
        ensureLoaded()
        val s = stats[providerId] ?: return 0
        val speedBonus = ((10_000L - s.emaMs).coerceIn(-15_000L, 10_000L) / 250L).toInt()
        val reliabilityBonus = minOf(s.successes, 20) * 2
        val failPenalty = s.failStreak * 25
        return speedBonus + reliabilityBonus - failPenalty
    }

    private fun scheduleSave() {
        if (!saveScheduled.compareAndSet(false, true)) return
        ZeroPlayApp.instance.appScope.launch {
            try {
                kotlinx.coroutines.delay(5_000L)
                val obj = JSONObject()
                val entries = stats.entries
                    .sortedByDescending { it.value.updatedAt }
                    .take(MAX_ENTRIES)
                for ((id, st) in entries) {
                    obj.put(
                        id,
                        JSONObject()
                            .put("e", st.emaMs)
                            .put("s", st.successes)
                            .put("f", st.failStreak)
                            .put("t", st.updatedAt),
                    )
                }
                ZeroPlayApp.instance
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_JSON, obj.toString())
                    .apply()
            } catch (_: Throwable) {
            } finally {
                saveScheduled.set(false)
            }
        }
    }
}
