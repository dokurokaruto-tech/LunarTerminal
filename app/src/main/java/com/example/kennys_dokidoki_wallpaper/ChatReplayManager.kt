package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * お気に入り会話（「神回リプレイ」）の保存・読み込み・お気に入り管理・
 * 複数分岐ツリーの継承・合流（マージ）を担当するマネージャ。
 */
internal object ChatReplayManager {

    private const val TAG = "ChatReplayManager"
    private const val DIR_NAME = "chat_replays"
    private const val FILE_NAME = "replays_v1.json"
    private const val BRANCH_LINK_PREFS = "replay_branch_links"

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
        val cacheProvider: String? = null,
        val userNodeId: String? = null,
        val aiNodeId: String? = null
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
        val turns: List<ReplayTurn> = emptyList(),
        /** 全分岐を保持した ChatTree のシリアライズJSON（旧バージョン保存分は null） */
        val treeJson: String? = null,
        val branchCount: Int = 1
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
        put("directiveForThisTurn", res.directiveForThisTurn)
    }.toString()

    fun deserializeRollResult(raw: String?): PachinkoSGamePolicy.RollResult? {
        if (raw.isNullOrBlank()) return null
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val route = runCatching {
            PachinkoSGamePolicy.Route.valueOf(obj.optString("route", "SADISTIC"))
        }.getOrNull() ?: return null
        val outcome = runCatching {
            PachinkoSGamePolicy.Outcome.valueOf(obj.optString("outcome", "MISS"))
        }.getOrNull() ?: return null
        return PachinkoSGamePolicy.RollResult(
            route = route,
            outcome = outcome,
            isHit = obj.optBoolean("isHit", false),
            isCeiling = obj.optBoolean("isCeiling", false),
            newLevel = obj.optInt("newLevel", 0),
            remainingTurns = obj.optInt("remainingTurns", 0),
            missStreak = obj.optInt("missStreak", 0),
            ceilingMissCount = obj.optInt("ceilingMissCount", 0),
            rarityLabel = obj.optString("rarityLabel", ""),
            headline = obj.optString("headline", ""),
            subline = obj.optString("subline", ""),
            flavorLine = obj.optString("flavorLine", ""),
            directiveForThisTurn = obj.optString("directiveForThisTurn", "")
        )
    }

    /**
     * 分岐を含む会話ツリー全体を丸ごと保持した ReplayEntry を生成する。
     */
    fun buildEntryFromTree(
        tree: ChatTree,
        characterTag: String,
        customTitle: String? = null
    ): ReplayEntry? {
        val cleaned = cloneValidTree(tree)
        if (cleaned.nodes.isEmpty()) return null

        val activeNodes = extractPathToNode(cleaned, cleaned.currentNodeId)
        val turns = buildTurnsFromLinearNodes(activeNodes)
        if (turns.isEmpty()) return null

        val (category, badge) = detectBestRouteBadge(cleaned.nodes.values)
        val branchCount = countLeafBranches(cleaned)
        val cleanChar = characterTag.replace("⏳ ", "").replace("🌿 ", "").trim()
        val autoTitle = buildString {
            if (cleanChar.isNotEmpty()) append(cleanChar) else append("お気に入り会話")
            append("｜")
            append(badge)
            if (branchCount > 1) {
                append("・🌱${branchCount}分岐")
            } else {
                append("（${turns.size}ターン）")
            }
        }

        return ReplayEntry(
            title = customTitle?.trim()?.takeIf { it.isNotEmpty() } ?: autoTitle,
            characterTag = cleanChar,
            routeBadge = badge,
            routeCategory = category,
            favorite = false,
            playCount = 0,
            turns = turns,
            treeJson = ChatSessionManager.serializeTree(cleaned),
            branchCount = branchCount
        )
    }

    /**
     * 後方互換：ノード列から ReplayEntry を組み立てる。
     */
    fun buildEntryFromNodes(
        nodes: List<ChatNode>,
        characterTag: String,
        customTitle: String? = null
    ): ReplayEntry? {
        val map = linkedMapOf<String, ChatNode>()
        var prevId: String? = null
        for (n in nodes) {
            val copy = n.copy(
                parentId = prevId,
                childrenIds = mutableListOf(),
                lastActiveChildId = null
            )
            map[copy.id] = copy
            if (prevId != null) {
                map[prevId]?.childrenIds?.add(copy.id)
                map[prevId]?.lastActiveChildId = copy.id
            }
            prevId = copy.id
        }
        return buildEntryFromTree(ChatTree(map, prevId), characterTag, customTitle)
    }

    /**
     * ReplayEntry から完全な ChatTree（全分岐込み）を復元する。
     * 旧形式（treeJson なし）のリプレイも自動で ChatTree に変換する。
     */
    fun resolveFullTree(entry: ReplayEntry): ChatTree {
        if (!entry.treeJson.isNullOrBlank()) {
            val parsed = runCatching { ChatSessionManager.deserializeTree(entry.treeJson) }.getOrNull()
            if (parsed != null && parsed.nodes.isNotEmpty()) {
                return parsed
            }
        }
        val nodes = linkedMapOf<String, ChatNode>()
        var prevId: String? = null
        for (t in entry.turns) {
            if (t.userText.isNotBlank()) {
                val uid = t.userNodeId ?: UUID.randomUUID().toString()
                val uNode = ChatNode(
                    id = uid,
                    text = t.userText,
                    isUser = true,
                    parentId = prevId
                )
                nodes[uid] = uNode
                if (prevId != null) {
                    nodes[prevId]?.childrenIds?.add(uid)
                    nodes[prevId]?.lastActiveChildId = uid
                }
                prevId = uid
            }
            val aid = t.aiNodeId ?: UUID.randomUUID().toString()
            val aNode = ChatNode(
                id = aid,
                text = t.aiText,
                isUser = false,
                parentId = prevId,
                modelName = t.modelName,
                suggestionA = t.suggestionA,
                suggestionB = t.suggestionB,
                suggestionC = t.suggestionC,
                allowPachinkoSeal = t.allowPachinkoSeal,
                pachinkoRollJson = t.pachinkoRollJson,
                promptTokens = t.promptTokens,
                cachedTokens = t.cachedTokens,
                cacheProvider = t.cacheProvider
            )
            nodes[aid] = aNode
            if (prevId != null) {
                nodes[prevId]?.childrenIds?.add(aid)
                nodes[prevId]?.lastActiveChildId = aid
            }
            prevId = aid
        }
        return ChatTree(nodes, prevId)
    }

    /**
     * ツリー内の指定ノードを通るルート全体（ルート -> targetNodeId -> その先の末端）の
     * リプレイターン列と、targetNodeId が何ターン目（1-based index）かを返す。
     */
    fun buildBranchTurnsPassingThrough(
        fullTree: ChatTree,
        anchorNodeId: String?
    ): Pair<List<ReplayTurn>, Int> {
        if (fullTree.nodes.isEmpty()) return emptyList<ReplayTurn>() to 0

        val pathUp = extractPathToNode(fullTree, anchorNodeId ?: fullTree.currentNodeId)
        val anchorId = pathUp.lastOrNull()?.id

        // anchor から下方向へ lastActiveChildId（なければ先頭の子）を辿って末端まで伸ばす
        val fullPath = pathUp.toMutableList()
        var cursor = pathUp.lastOrNull()
        val seen = fullPath.map { it.id }.toMutableSet()
        while (cursor != null) {
            val nextId = cursor.lastActiveChildId?.takeIf { fullTree.nodes.containsKey(it) && it !in seen }
                ?: cursor.childrenIds.firstOrNull { fullTree.nodes.containsKey(it) && it !in seen }
                ?: break
            val nextNode = fullTree.nodes[nextId] ?: break
            fullPath.add(nextNode)
            seen.add(nextId)
            cursor = nextNode
        }

        val turns = buildTurnsFromLinearNodes(fullPath)
        val anchorTurnCount = if (anchorId == null) {
            0
        } else {
            val idx = turns.indexOfLast { it.aiNodeId == anchorId || it.userNodeId == anchorId }
            if (idx >= 0) idx + 1 else 0
        }
        return turns to anchorTurnCount
    }

    /**
     * 既存の神回リプレイに、分岐先チャットで新しく伸びた枝を合流（マージ）して保存する。
     */
    fun mergeTreeIntoEntry(
        context: Context,
        entryId: String,
        branchedTree: ChatTree
    ): ReplayEntry? {
        synchronized(lock) {
            val list = loadAll(context).toMutableList()
            val idx = list.indexOfFirst { it.id == entryId }
            if (idx < 0) return null
            val existing = list[idx]
            val baseTree = resolveFullTree(existing)
            val incoming = cloneValidTree(branchedTree)

            for ((id, node) in incoming.nodes) {
                val existingNode = baseTree.nodes[id]
                if (existingNode == null) {
                    val copied = node.copy(childrenIds = node.childrenIds.toMutableList())
                    baseTree.nodes[id] = copied
                    val pId = copied.parentId
                    if (pId != null) {
                        val parent = baseTree.nodes[pId]
                        if (parent != null && id !in parent.childrenIds) {
                            parent.childrenIds.add(id)
                        }
                    }
                } else {
                    for (cid in node.childrenIds) {
                        if (cid !in existingNode.childrenIds && (incoming.nodes.containsKey(cid) || baseTree.nodes.containsKey(cid))) {
                            existingNode.childrenIds.add(cid)
                        }
                    }
                    if (node.lastActiveChildId != null) {
                        existingNode.lastActiveChildId = node.lastActiveChildId
                    }
                }
            }
            if (incoming.currentNodeId != null && baseTree.nodes.containsKey(incoming.currentNodeId)) {
                baseTree.currentNodeId = incoming.currentNodeId
            }

            val branchCount = countLeafBranches(baseTree)
            val (category, badge) = detectBestRouteBadge(baseTree.nodes.values)
            val activeTurns = buildTurnsFromLinearNodes(extractPathToNode(baseTree, baseTree.currentNodeId))
            val updated = existing.copy(
                routeCategory = category,
                routeBadge = badge,
                turns = activeTurns.ifEmpty { existing.turns },
                treeJson = ChatSessionManager.serializeTree(baseTree),
                branchCount = branchCount
            )
            list[idx] = updated
            persistLocked(context, list)
            return updated
        }
    }

    fun linkBranchedSession(context: Context, sessionId: String, sourceReplayId: String) {
        context.getSharedPreferences(BRANCH_LINK_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(sessionId, sourceReplayId)
            .apply()
    }

    fun getLinkedReplayId(context: Context, sessionId: String?): String? {
        if (sessionId.isNullOrBlank()) return null
        return context.getSharedPreferences(BRANCH_LINK_PREFS, Context.MODE_PRIVATE)
            .getString(sessionId, null)
    }

    fun cloneValidTree(source: ChatTree): ChatTree {
        val validIds = source.nodes.values
            .filter { n ->
                if (n.isUser) {
                    n.text.isNotBlank()
                } else {
                    val t = n.text.trim()
                    t.isNotEmpty() && !ChatPendingBubble.isPending(t) && !t.startsWith("【エラー】")
                }
            }
            .map { it.id }
            .toSet()

        val copiedNodes = linkedMapOf<String, ChatNode>()
        for ((id, n) in source.nodes) {
            if (id !in validIds) continue
            val validChildren = n.childrenIds.filter { it in validIds }.toMutableList()
            copiedNodes[id] = n.copy(
                parentId = n.parentId?.takeIf { it in validIds },
                childrenIds = validChildren,
                lastActiveChildId = n.lastActiveChildId?.takeIf { it in validIds } ?: validChildren.lastOrNull()
            )
        }
        val cur = source.currentNodeId?.takeIf { it in copiedNodes }
            ?: copiedNodes.keys.lastOrNull()
        return ChatTree(copiedNodes, cur)
    }

    fun countLeafBranches(tree: ChatTree): Int {
        if (tree.nodes.isEmpty()) return 0
        val leaves = tree.nodes.values.count { n ->
            n.childrenIds.none { tree.nodes.containsKey(it) }
        }
        return leaves.coerceAtLeast(1)
    }

    private fun extractPathToNode(tree: ChatTree, targetNodeId: String?): List<ChatNode> {
        val path = mutableListOf<ChatNode>()
        var trace = targetNodeId?.takeIf { tree.nodes.containsKey(it) } ?: tree.currentNodeId
        val visited = mutableSetOf<String>()
        while (trace != null && trace !in visited) {
            val node = tree.nodes[trace] ?: break
            visited.add(trace)
            path.add(0, node)
            trace = node.parentId
        }
        return path
    }

    private fun buildTurnsFromLinearNodes(nodes: List<ChatNode>): List<ReplayTurn> {
        val turns = mutableListOf<ReplayTurn>()
        var pendingUser: ChatNode? = null
        for (n in nodes) {
            if (n.isUser) {
                pendingUser = n
            } else {
                val aiText = n.text.trim()
                if (aiText.isEmpty() || ChatPendingBubble.isPending(aiText) || aiText.startsWith("【エラー】")) {
                    continue
                }
                turns.add(
                    ReplayTurn(
                        userText = pendingUser?.text.orEmpty(),
                        aiText = n.text,
                        modelName = n.modelName,
                        suggestionA = n.suggestionA,
                        suggestionB = n.suggestionB,
                        suggestionC = n.suggestionC,
                        allowPachinkoSeal = n.allowPachinkoSeal,
                        pachinkoRollJson = n.pachinkoRollJson,
                        promptTokens = n.promptTokens,
                        cachedTokens = n.cachedTokens,
                        cacheProvider = n.cacheProvider,
                        userNodeId = pendingUser?.id,
                        aiNodeId = n.id
                    )
                )
                pendingUser = null
            }
        }
        return turns
    }

    private fun detectBestRouteBadge(nodes: Collection<ChatNode>): Pair<String, String> {
        var bestRoute: PachinkoSGamePolicy.Route? = null
        var bestLevel = 0
        var hasAnySeal = false
        for (n in nodes) {
            if (n.isUser) continue
            val roll = deserializeRollResult(n.pachinkoRollJson)
            if (roll != null && roll.isHit && roll.newLevel >= bestLevel) {
                bestLevel = roll.newLevel
                bestRoute = roll.route
            }
            if (n.allowPachinkoSeal == true) hasAnySeal = true
        }
        return when (bestRoute) {
            PachinkoSGamePolicy.Route.AFFECTIONATE -> "A" to "💖 甘々RUSH Lv.$bestLevel"
            PachinkoSGamePolicy.Route.POSSESSIVE -> "B" to "🔥 独占欲RUSH Lv.$bestLevel"
            PachinkoSGamePolicy.Route.SADISTIC -> "C" to "👑 S-RUSH Lv.$bestLevel"
            null -> if (hasAnySeal) "C" to "✨ 演出あり" else "NORMAL" to "💬 通常会話"
        }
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
                    put("branchCount", e.branchCount)
                    if (!e.treeJson.isNullOrBlank()) put("treeJson", e.treeJson)
                    val turnsArr = JSONArray()
                    for (t in e.turns) {
                        turnsArr.put(
                            JSONObject().apply {
                                put("userText", t.userText)
                                put("aiText", t.aiText)
                                if (t.modelName != null) put("modelName", t.modelName)
                                if (t.suggestionA != null) put("suggestionA", t.suggestionA)
                                if (t.suggestionB != null) put("suggestionB", t.suggestionB)
                                if (t.suggestionC != null) put("suggestionC", t.suggestionC)
                                if (t.allowPachinkoSeal != null) put("allowPachinkoSeal", t.allowPachinkoSeal)
                                if (t.pachinkoRollJson != null) put("pachinkoRollJson", t.pachinkoRollJson)
                                if (t.promptTokens != null) put("promptTokens", t.promptTokens)
                                if (t.cachedTokens != null) put("cachedTokens", t.cachedTokens)
                                if (t.cacheProvider != null) put("cacheProvider", t.cacheProvider)
                                if (t.userNodeId != null) put("userNodeId", t.userNodeId)
                                if (t.aiNodeId != null) put("aiNodeId", t.aiNodeId)
                            }
                        )
                    }
                    put("turns", turnsArr)
                }
                arr.put(obj)
            }
            AtomicFiles.writeUtf8(storageFile(context), arr.toString())
        } catch (e: Exception) {
            Log.e(TAG, "Failed to persist replays", e)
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
                            modelName = tObj.optString("modelName", "").takeIf { it.isNotEmpty() && !tObj.isNull("modelName") },
                            suggestionA = tObj.optString("suggestionA", "").takeIf { it.isNotEmpty() && !tObj.isNull("suggestionA") },
                            suggestionB = tObj.optString("suggestionB", "").takeIf { it.isNotEmpty() && !tObj.isNull("suggestionB") },
                            suggestionC = tObj.optString("suggestionC", "").takeIf { it.isNotEmpty() && !tObj.isNull("suggestionC") },
                            allowPachinkoSeal = if (tObj.has("allowPachinkoSeal") && !tObj.isNull("allowPachinkoSeal")) tObj.optBoolean("allowPachinkoSeal") else null,
                            pachinkoRollJson = tObj.optString("pachinkoRollJson", "").takeIf { it.isNotEmpty() && !tObj.isNull("pachinkoRollJson") },
                            promptTokens = if (tObj.has("promptTokens") && !tObj.isNull("promptTokens")) tObj.optInt("promptTokens") else null,
                            cachedTokens = if (tObj.has("cachedTokens") && !tObj.isNull("cachedTokens")) tObj.optInt("cachedTokens") else null,
                            cacheProvider = tObj.optString("cacheProvider", "").takeIf { it.isNotEmpty() && !tObj.isNull("cacheProvider") },
                            userNodeId = tObj.optString("userNodeId", "").takeIf { it.isNotEmpty() && !tObj.isNull("userNodeId") },
                            aiNodeId = tObj.optString("aiNodeId", "").takeIf { it.isNotEmpty() && !tObj.isNull("aiNodeId") }
                        )
                    )
                }
                val treeJson = obj.optString("treeJson", "").takeIf { it.isNotEmpty() && !obj.isNull("treeJson") }
                result.add(
                    ReplayEntry(
                        id = obj.optString("id", UUID.randomUUID().toString()),
                        title = obj.optString("title", "お気に入り会話"),
                        createdAtMs = obj.optLong("createdAtMs", System.currentTimeMillis()),
                        characterTag = obj.optString("characterTag", ""),
                        routeBadge = obj.optString("routeBadge", "💬 通常会話"),
                        routeCategory = obj.optString("routeCategory", "NORMAL"),
                        favorite = obj.optBoolean("favorite", false),
                        playCount = obj.optInt("playCount", 0),
                        turns = turns,
                        treeJson = treeJson,
                        branchCount = obj.optInt("branchCount", 1).coerceAtLeast(1)
                    )
                )
            }
            result
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse replays", e)
            emptyList()
        }
    }
}
