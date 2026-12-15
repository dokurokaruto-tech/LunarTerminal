package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * お気に入りの「神回」会話をスナップショット保存し、
 * API消費ゼロで演出・封印シール・擬似ストリーミングごと再体験するリプレイ管理クラス。
 */
internal object ChatReplayManager {

    private const val TAG = "ChatReplayManager"
    private const val DIR_NAME = "chat_replays"
    private const val FILE_NAME = "replays_v1.json"

    data class ReplayTurn(
        val userText: String,
        val aiText: String,
        val modelName: String? = null,
        val suggestionA: String? = null,
        val suggestionB: String? = null,
        val suggestionC: String? = null,
        val allowPachinkoSeal: Boolean? = null,
        val pachinkoRollJson: String? = null,
        val promptTokens: Int? = null,
        val cachedTokens: Int? = null,
        val cacheProvider: String? = null
    )

    data class ReplayEntry(
        val id: String = UUID.randomUUID().toString(),
        val title: String,
        val createdAtMs: Long = System.currentTimeMillis(),
        val characterTag: String = "",
        val routeBadge: String = "",
        val routeCategory: String = "NORMAL", // "A" | "B" | "C" | "NORMAL"
        val favorite: Boolean = false,
        val playCount: Int = 0,
        val turns: List<ReplayTurn> = emptyList()
    )

    private val lock = Any()

    fun serializeRollResult(res: PachinkoSGamePolicy.RollResult): String = JSONObject().apply {
        put("route", res.route.name)
        put("outcome", res.outcome.name)
        put("isHit", res.isHit)
        put("isCeiling", res.isCeiling)
        put("newLevel", res.newLevel)
        put("remainingTurns", res.remainingTurns)
        put("missStreak", res.missStreak)
        put("ceilingMissCount", res.ceilingMissCount)
        put("rarityLabel", res.rarityLabel)
        put("headline", res.headline)
        put("subline", res.subline)
        put("flavorLine", res.flavorLine)
    }.toString()

    fun deserializeRollResult(raw: String?): PachinkoSGamePolicy.RollResult? {
        if (raw.isNullOrBlank()) return null
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val route = runCatching {
            PachinkoSGamePolicy.Route.valueOf(obj.optString("route", PachinkoSGamePolicy.Route.SADISTIC.name))
        }.getOrDefault(PachinkoSGamePolicy.Route.SADISTIC)
        val outcome = runCatching {
            PachinkoSGamePolicy.Outcome.valueOf(obj.optString("outcome", PachinkoSGamePolicy.Outcome.MISS.name))
        }.getOrDefault(PachinkoSGamePolicy.Outcome.MISS)
        return PachinkoSGamePolicy.RollResult(
            route = route,
            outcome = outcome,
            isHit = obj.optBoolean("isHit", false),
            isCeiling = obj.optBoolean("isCeiling", false),
            newLevel = obj.optInt("newLevel", 0),
            remainingTurns = obj.optInt("remainingTurns", 0),
            missStreak = obj.optInt("missStreak", 0),
            ceilingMissCount = obj.optInt("ceilingMissCount", 5),
            rarityLabel = obj.optString("rarityLabel", "R"),
            headline = obj.optString("headline", ""),
            subline = obj.optString("subline", ""),
            flavorLine = obj.optString("flavorLine", ""),
            directiveForThisTurn = ""
        )
    }

    /**
     * 現在のアクティブ会話ノード列からワンタップで ReplayEntry を組み立てる。
     */
    fun buildEntryFromNodes(
        nodes: List<ChatNode>,
        characterTag: String,
        customTitle: String? = null
    ): ReplayEntry? {
        val turns = mutableListOf<ReplayTurn>()
        var pendingUserText: String? = null
        var bestRoute: PachinkoSGamePolicy.Route? = null
        var bestLevel = 0
        var hasAnySeal = false

        for (n in nodes) {
            if (n.isUser) {
                pendingUserText = n.text
            } else {
                val aiText = n.text.trim()
                if (aiText.isEmpty() || ChatPendingBubble.isPending(aiText) || aiText.startsWith("【エラー】")) {
                    continue
                }
                val roll = deserializeRollResult(n.pachinkoRollJson)
                if (roll != null && roll.isHit && roll.newLevel >= bestLevel) {
                    bestLevel = roll.newLevel
                    bestRoute = roll.route
                }
                if (n.allowPachinkoSeal == true) hasAnySeal = true
                turns.add(
                    ReplayTurn(
                        userText = pendingUserText.orEmpty(),
                        aiText = n.text,
                        modelName = n.modelName,
                        suggestionA = n.suggestionA,
                        suggestionB = n.suggestionB,
                        suggestionC = n.suggestionC,
                        allowPachinkoSeal = n.allowPachinkoSeal,
                        pachinkoRollJson = n.pachinkoRollJson,
                        promptTokens = n.promptTokens,
                        cachedTokens = n.cachedTokens,
                        cacheProvider = n.cacheProvider
                    )
                )
                pendingUserText = null
            }
        }
        if (turns.isEmpty()) return null

        val (category, badge) = when (bestRoute) {
            PachinkoSGamePolicy.Route.AFFECTIONATE -> "A" to "💖 甘々RUSH Lv.$bestLevel"
            PachinkoSGamePolicy.Route.POSSESSIVE -> "B" to "🔥 独占欲RUSH Lv.$bestLevel"
            PachinkoSGamePolicy.Route.SADISTIC -> "C" to "👑 S-RUSH Lv.$bestLevel"
            null -> if (hasAnySeal) "C" to "✨ 演出あり" else "NORMAL" to "💬 通常会話"
        }

        val cleanChar = characterTag.replace("⏳ ", "").trim()
        val autoTitle = buildString {
            if (cleanChar.isNotEmpty()) append(cleanChar) else append("お気に入り会話")
            append("｜")
            append(badge)
            append("（${turns.size}ターン）")
        }

        return ReplayEntry(
            title = customTitle?.trim()?.takeIf { it.isNotEmpty() } ?: autoTitle,
            characterTag = cleanChar,
            routeBadge = badge,
            routeCategory = category,
            favorite = false,
            playCount = 0,
            turns = turns
        )
    }

    fun loadAll(context: Context): List<ReplayEntry> {
        synchronized(lock) {
            val file = storageFile(context)
            val raw = AtomicFiles.readUtf8(file)
            if (raw.isNullOrBlank()) return emptyList()
            return parseEntries(raw)
        }
    }

    fun saveEntry(context: Context, entry: ReplayEntry): List<ReplayEntry> {
        synchronized(lock) {
            val list = loadAll(context).toMutableList()
            list.removeAll { it.id == entry.id }
            list.add(0, entry)
            persistLocked(context, list)
            return list
        }
    }

    fun toggleFavorite(context: Context, id: String): List<ReplayEntry> {
        synchronized(lock) {
            val list = loadAll(context).map {
                if (it.id == id) it.copy(favorite = !it.favorite) else it
            }
            persistLocked(context, list)
            return list
        }
    }

    fun renameEntry(context: Context, id: String, newTitle: String): List<ReplayEntry> {
        val trimmed = newTitle.trim()
        if (trimmed.isEmpty()) return loadAll(context)
        synchronized(lock) {
            val list = loadAll(context).map {
                if (it.id == id) it.copy(title = trimmed) else it
            }
            persistLocked(context, list)
            return list
        }
    }

    fun deleteEntry(context: Context, id: String): List<ReplayEntry> {
        synchronized(lock) {
            val list = loadAll(context).filterNot { it.id == id }
            persistLocked(context, list)
            return list
        }
    }

    fun incrementPlayCount(context: Context, id: String) {
        synchronized(lock) {
            val list = loadAll(context).map {
                if (it.id == id) it.copy(playCount = it.playCount + 1) else it
            }
            persistLocked(context, list)
        }
    }

    private fun storageFile(context: Context): File {
        val dir = File(context.filesDir, DIR_NAME).also { if (!it.exists()) it.mkdirs() }
        return File(dir, FILE_NAME)
    }

    private fun persistLocked(context: Context, list: List<ReplayEntry>) {
        try {
            val arr = JSONArray()
            for (e in list) {
                val obj = JSONObject().apply {
                    put("id", e.id)
                    put("title", e.title)
                    put("createdAtMs", e.createdAtMs)
                    put("characterTag", e.characterTag)
                    put("routeBadge", e.routeBadge)
                    put("routeCategory", e.routeCategory)
                    put("favorite", e.favorite)
                    put("playCount", e.playCount)
                    val turnsArr = JSONArray()
                    for (t in e.turns) {
                        turnsArr.put(JSONObject().apply {
                            put("userText", t.userText)
                            put("aiText", t.aiText)
                            t.modelName?.let { put("modelName", it) }
                            t.suggestionA?.let { put("suggestionA", it) }
                            t.suggestionB?.let { put("suggestionB", it) }
                            t.suggestionC?.let { put("suggestionC", it) }
                            t.allowPachinkoSeal?.let { put("allowPachinkoSeal", it) }
                            t.pachinkoRollJson?.let { put("pachinkoRollJson", it) }
                            t.promptTokens?.let { put("promptTokens", it) }
                            t.cachedTokens?.let { put("cachedTokens", it) }
                            t.cacheProvider?.let { put("cacheProvider", it) }
                        })
                    }
                    put("turns", turnsArr)
                }
                arr.put(obj)
            }
            AtomicFiles.writeUtf8(storageFile(context), arr.toString())
        } catch (ex: Exception) {
            Log.e(TAG, "Failed to save replays", ex)
        }
    }

    private fun parseEntries(raw: String): List<ReplayEntry> {
        return try {
            val arr = JSONArray(raw)
            val result = mutableListOf<ReplayEntry>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val turnsArr = obj.optJSONArray("turns") ?: JSONArray()
                val turns = mutableListOf<ReplayTurn>()
                for (j in 0 until turnsArr.length()) {
                    val tObj = turnsArr.optJSONObject(j) ?: continue
                    turns.add(
                        ReplayTurn(
                            userText = tObj.optString("userText", ""),
                            aiText = tObj.optString("aiText", ""),
                            modelName = if (tObj.isNull("modelName")) null else tObj.optString("modelName", null)?.takeIf { it.isNotBlank() },
                            suggestionA = if (tObj.isNull("suggestionA")) null else tObj.optString("suggestionA", null)?.takeIf { it.isNotBlank() },
                            suggestionB = if (tObj.isNull("suggestionB")) null else tObj.optString("suggestionB", null)?.takeIf { it.isNotBlank() },
                            suggestionC = if (tObj.isNull("suggestionC")) null else tObj.optString("suggestionC", null)?.takeIf { it.isNotBlank() },
                            allowPachinkoSeal = if (tObj.has("allowPachinkoSeal") && !tObj.isNull("allowPachinkoSeal")) tObj.optBoolean("allowPachinkoSeal") else null,
                            pachinkoRollJson = if (tObj.isNull("pachinkoRollJson")) null else tObj.optString("pachinkoRollJson", null)?.takeIf { it.isNotBlank() },
                            promptTokens = if (tObj.isNull("promptTokens")) null else tObj.optInt("promptTokens", -1).takeIf { it >= 0 },
                            cachedTokens = if (tObj.isNull("cachedTokens")) null else tObj.optInt("cachedTokens", -1).takeIf { it >= 0 },
                            cacheProvider = if (tObj.isNull("cacheProvider")) null else tObj.optString("cacheProvider", null)?.takeIf { it.isNotBlank() }
                        )
                    )
                }
                if (turns.isEmpty()) continue
                result.add(
                    ReplayEntry(
                        id = obj.optString("id", UUID.randomUUID().toString()),
                        title = obj.optString("title", "お気に入り会話"),
                        createdAtMs = obj.optLong("createdAtMs", 0L),
                        characterTag = obj.optString("characterTag", ""),
                        routeBadge = obj.optString("routeBadge", ""),
                        routeCategory = obj.optString("routeCategory", "NORMAL"),
                        favorite = obj.optBoolean("favorite", false),
                        playCount = obj.optInt("playCount", 0).coerceAtLeast(0),
                        turns = turns
                    )
                )
            }
            result
        } catch (ex: Exception) {
            Log.e(TAG, "Failed to parse replays", ex)
            emptyList()
        }
    }
}
