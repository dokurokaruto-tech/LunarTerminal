package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Color
import org.json.JSONObject

/**
 * KVプレフィックスキャッシュの鮮度（残り目安時間）・直前ターンからの経過秒数・
 * セッション累積ヒット率・プロバイダ別実測TTL観測を管理するモニター。
 */
internal object ChatKvCacheMonitor {

    private const val PREFS_NAME = "settings"
    private const val KEY_TTL_STATS = "kv_cache_ttl_stats_v1"
    private const val KEY_CUSTOM_TTL_SEC = "kv_cache_custom_ttl_sec_v1"

    /** OpenRouter / DeepSeek / Anthropic 系プレフィックスキャッシュの標準的な目安TTL（5分） */
    const val DEFAULT_TTL_SEC = 300

    data class ProviderTtlObservation(
        val providerKey: String,
        val maxHitSec: Int? = null,
        val minDropSec: Int? = null,
        val hitSamples: Int = 0,
        val dropSamples: Int = 0
    )

    data class Freshness(
        val elapsedSec: Int,
        val ttlSec: Int,
        val remainingSec: Int,
        val remainingFraction: Float,
        val emoji: String,
        val stageLabel: String,
        val colorInt: Int,
        val isExpired: Boolean
    )

    data class SessionKvSummary(
        val turnCount: Int,
        val totalPromptTokens: Long,
        val totalCachedTokens: Long,
        val cumulativeHitPct: Int,
        val totalCostUsd: Double,
        val lastAiNode: ChatNode?
    )

    fun normalizeProviderKey(provider: String?, modelName: String?): String {
        val p = provider?.trim().orEmpty()
        if (p.isNotEmpty()) return p
        val m = modelName?.trim().orEmpty()
        return if (m.isNotEmpty()) m.substringAfterLast('/') else "default"
    }

    fun getCustomTtlSec(context: Context): Int? {
        val v = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_CUSTOM_TTL_SEC, 0)
        return if (v >= 30) v else null
    }

    fun setCustomTtlSec(context: Context, ttlSec: Int?) {
        val editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        if (ttlSec == null || ttlSec < 30) {
            editor.remove(KEY_CUSTOM_TTL_SEC)
        } else {
            editor.putInt(KEY_CUSTOM_TTL_SEC, ttlSec.coerceIn(30, 1800))
        }
        editor.apply()
    }

    fun getObservation(context: Context, providerKey: String): ProviderTtlObservation {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_TTL_STATS, null)
        if (raw.isNullOrBlank()) return ProviderTtlObservation(providerKey)
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return ProviderTtlObservation(providerKey)
        val obj = root.optJSONObject(providerKey) ?: return ProviderTtlObservation(providerKey)
        return ProviderTtlObservation(
            providerKey = providerKey,
            maxHitSec = obj.optInt("maxHitSec", -1).takeIf { it >= 0 },
            minDropSec = obj.optInt("minDropSec", -1).takeIf { it >= 0 },
            hitSamples = obj.optInt("hitSamples", 0).coerceAtLeast(0),
            dropSamples = obj.optInt("dropSamples", 0).coerceAtLeast(0)
        )
    }

    /**
     * 同一モデルでの連続ターン完了時に「経過秒数とキャッシュヒット率」を観測し、
     * プロバイダ別の最長ヒット時間・最短キャッシュ切れ時間を自動学習する。
     */
    fun recordTurnObservation(
        context: Context,
        provider: String?,
        modelName: String?,
        elapsedSec: Int?,
        promptTokens: Int,
        cachedTokens: Int,
        sameModelAsPrev: Boolean
    ) {
        if (!sameModelAsPrev || elapsedSec == null || elapsedSec <= 0 || promptTokens <= 0) return
        val key = normalizeProviderKey(provider, modelName)
        val hitPct = ((cachedTokens.coerceAtLeast(0) * 100.0) / promptTokens).toInt().coerceIn(0, 100)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val root = runCatching {
            val raw = prefs.getString(KEY_TTL_STATS, null)
            if (raw.isNullOrBlank()) JSONObject() else JSONObject(raw)
        }.getOrDefault(JSONObject())
        val existing = root.optJSONObject(key) ?: JSONObject()
        var maxHit = existing.optInt("maxHitSec", -1).takeIf { it >= 0 }
        var minDrop = existing.optInt("minDropSec", -1).takeIf { it >= 0 }
        var hitSamples = existing.optInt("hitSamples", 0).coerceAtLeast(0)
        var dropSamples = existing.optInt("dropSamples", 0).coerceAtLeast(0)

        when {
            hitPct >= 35 -> {
                maxHit = if (maxHit == null) elapsedSec else maxOf(maxHit, elapsedSec)
                hitSamples++
            }
            hitPct <= 15 && elapsedSec >= 15 -> {
                minDrop = if (minDrop == null) elapsedSec else minOf(minDrop, elapsedSec)
                dropSamples++
            }
            else -> return
        }

        val updated = JSONObject().apply {
            if (maxHit != null) put("maxHitSec", maxHit)
            if (minDrop != null) put("minDropSec", minDrop)
            put("hitSamples", hitSamples)
            put("dropSamples", dropSamples)
        }
        root.put(key, updated)
        prefs.edit().putString(KEY_TTL_STATS, root.toString()).apply()
    }

    /**
     * ユーザー手動設定またはプロバイダ実測値から、現在のKVキャッシュ目安TTL（秒）を返す。
     */
    fun effectiveTtlSec(context: Context, providerKey: String): Pair<Int, Boolean> {
        getCustomTtlSec(context)?.let { return it to false }
        val obs = getObservation(context, providerKey)
        val maxHit = obs.maxHitSec
        val minDrop = obs.minDropSec
        val learned = when {
            maxHit != null && minDrop != null && minDrop > maxHit ->
                ((maxHit + minDrop) / 2).coerceIn(60, 600)
            minDrop != null ->
                (minDrop - 15).coerceIn(60, DEFAULT_TTL_SEC)
            maxHit != null && maxHit > DEFAULT_TTL_SEC ->
                (maxHit + 30).coerceAtMost(600)
            else -> null
        }
        return if (learned != null) learned to true else DEFAULT_TTL_SEC to false
    }

    fun computeFreshness(elapsedSec: Int, ttlSec: Int): Freshness {
        val safeTtl = ttlSec.coerceAtLeast(30)
        val safeElapsed = elapsedSec.coerceAtLeast(0)
        val rem = (safeTtl - safeElapsed).coerceAtLeast(0)
        val frac = (rem.toFloat() / safeTtl.toFloat()).coerceIn(0f, 1f)
        val ratio = safeElapsed.toFloat() / safeTtl.toFloat()
        return when {
            ratio < 0.45f -> Freshness(
                elapsedSec = safeElapsed,
                ttlSec = safeTtl,
                remainingSec = rem,
                remainingFraction = frac,
                emoji = "🟢",
                stageLabel = "KVアツアツ",
                colorInt = Color.parseColor("#4ADE80"),
                isExpired = false
            )
            ratio < 0.75f -> Freshness(
                elapsedSec = safeElapsed,
                ttlSec = safeTtl,
                remainingSec = rem,
                remainingFraction = frac,
                emoji = "🟡",
                stageLabel = "KV注意",
                colorInt = Color.parseColor("#FACC15"),
                isExpired = false
            )
            ratio < 1.0f -> Freshness(
                elapsedSec = safeElapsed,
                ttlSec = safeTtl,
                remainingSec = rem,
                remainingFraction = frac,
                emoji = "🟠",
                stageLabel = "まもなく消滅",
                colorInt = Color.parseColor("#FB923C"),
                isExpired = false
            )
            else -> Freshness(
                elapsedSec = safeElapsed,
                ttlSec = safeTtl,
                remainingSec = 0,
                remainingFraction = 0f,
                emoji = "🔴",
                stageLabel = "消滅目安超過",
                colorInt = Color.parseColor("#F87171"),
                isExpired = true
            )
        }
    }

    fun computeSessionSummary(nodes: List<ChatNode>): SessionKvSummary {
        var turns = 0
        var totalPrompt = 0L
        var totalCached = 0L
        var totalCost = 0.0
        var lastAi: ChatNode? = null
        for (n in nodes) {
            if (n.isUser) continue
            val p = n.promptTokens ?: 0
            if (p > 0) {
                turns++
                totalPrompt += p.toLong()
                totalCached += (n.cachedTokens ?: 0).coerceIn(0, p).toLong()
                totalCost += (n.usageCostUsd ?: 0.0).coerceAtLeast(0.0)
                lastAi = n
            } else if (n.completedAtMs != null) {
                lastAi = n
            }
        }
        val pct = if (totalPrompt > 0L) {
            ((totalCached * 100.0) / totalPrompt).toInt().coerceIn(0, 100)
        } else {
            0
        }
        return SessionKvSummary(
            turnCount = turns,
            totalPromptTokens = totalPrompt,
            totalCachedTokens = totalCached,
            cumulativeHitPct = pct,
            totalCostUsd = totalCost,
            lastAiNode = lastAi
        )
    }

    fun formatMmSs(sec: Int): String {
        val s = sec.coerceAtLeast(0)
        val m = s / 60
        val r = s % 60
        return String.format(java.util.Locale.US, "%d:%02d", m, r)
    }

    fun formatCompactElapsed(sec: Int): String {
        val s = sec.coerceAtLeast(0)
        return when {
            s < 60 -> "${s}s"
            s < 3600 -> "${s / 60}m${String.format(java.util.Locale.US, "%02d", s % 60)}s"
            else -> "${s / 3600}h${(s % 3600) / 60}m"
        }
    }
}
