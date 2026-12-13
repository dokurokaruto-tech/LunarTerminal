package com.example.kennys_dokidoki_wallpaper

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * お気に入り登録された OpenRouter モデル＋プロバイダーの組み合わせ。
 * providerTag が null の場合は「自動（OpenRouter おまかせ）」を表す。
 */
internal data class FavoriteModelEntry(
    val modelId: String,
    val providerTag: String? = null,
    val providerName: String? = null,
    val memo: String? = null,
    val extraFields: Map<String, Any?> = emptyMap()
) {
    val normalizedModelId: String get() = modelId.trim()
    val normalizedTag: String? get() = providerTag?.trim()?.takeIf { it.isNotEmpty() }
    val normalizedProviderName: String? get() = providerName?.trim()?.takeIf { it.isNotEmpty() }
    val normalizedMemo: String? get() = memo?.trim()?.takeIf { it.isNotEmpty() }
    val key: String get() = keyOf(normalizedModelId, normalizedTag)

    companion object {
        fun keyOf(modelId: String, providerTag: String?): String {
            val id = modelId.trim()
            val tag = providerTag?.trim()?.takeIf { it.isNotEmpty() }
            return if (tag == null) id else "$id|$tag"
        }
    }
}

/**
 * OpenRouter モデル（＋プロバイダー）のお気に入り登録。
 * - SYNC_KEY ("openrouter_favorite_entries_v2") に JSON 配列文字列として保存し、
 *   ChatRealtimeCloudSync を通じて Google Drive (chat_config_latest.json) とリアルタイム同期する。
 * - 旧キー LEGACY_KEY ("openrouter_favorite_models") も自動移行＆ミラー更新し、
 *   JevModelPicker 等のモデルID単体参照との後方互換性を維持する。
 */
internal object ModelFavorites {
    private const val LEGACY_KEY = "openrouter_favorite_models"
    const val SYNC_KEY = "openrouter_favorite_entries_v2"
    private val KNOWN_ENTRY_KEYS = setOf("modelId", "providerTag", "providerName", "memo")

    fun loadEntries(prefs: SharedPreferences): List<FavoriteModelEntry> {
        if (prefs.contains(SYNC_KEY)) {
            return parseJson(prefs.getString(SYNC_KEY, null))
        }
        val legacy = prefs.getStringSet(LEGACY_KEY, emptySet()).orEmpty()
        return legacy
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .map { FavoriteModelEntry(modelId = it, providerTag = null, providerName = null) }
    }

    fun saveEntries(prefs: SharedPreferences, entries: List<FavoriteModelEntry>): List<FavoriteModelEntry> {
        val cleaned = normalizeEntries(entries)
        val json = serializeJson(cleaned)
        val legacySet = cleaned.mapTo(LinkedHashSet()) { it.normalizedModelId }
        prefs.edit()
            .putString(SYNC_KEY, json)
            .putStringSet(LEGACY_KEY, legacySet)
            .apply()
        return cleaned
    }

    /** リモート同期で SYNC_KEY が更新された際に旧キーも追従させる。 */
    fun syncLegacyKeyFromSynced(prefs: SharedPreferences) {
        if (!prefs.contains(SYNC_KEY)) return
        val entries = parseJson(prefs.getString(SYNC_KEY, null))
        val legacySet = entries.mapTo(LinkedHashSet()) { it.normalizedModelId }
        prefs.edit().putStringSet(LEGACY_KEY, legacySet).apply()
    }

    /** モデル＋プロバイダー単位でお気に入りを登録/解除し、最新リストを返す。 */
    fun toggleEntry(
        prefs: SharedPreferences,
        modelId: String,
        providerTag: String?,
        providerName: String? = null,
        memo: String? = null
    ): List<FavoriteModelEntry> {
        val id = modelId.trim()
        if (id.isEmpty()) return loadEntries(prefs)
        val targetKey = FavoriteModelEntry.keyOf(id, providerTag)
        val current = loadEntries(prefs).toMutableList()
        val existingIdx = current.indexOfFirst { it.key == targetKey }
        if (existingIdx >= 0) {
            current.removeAt(existingIdx)
        } else {
            current.add(
                FavoriteModelEntry(
                    modelId = id,
                    providerTag = providerTag?.trim()?.takeIf { it.isNotEmpty() },
                    providerName = providerName?.trim()?.takeIf { it.isNotEmpty() },
                    memo = memo?.trim()?.takeIf { it.isNotEmpty() }
                )
            )
        }
        return saveEntries(prefs, current)
    }

    /** 指定モデルのお気に入りエントリをすべて解除する。 */
    fun removeAllForModel(prefs: SharedPreferences, modelId: String): List<FavoriteModelEntry> {
        val id = modelId.trim()
        val next = loadEntries(prefs).filterNot { it.normalizedModelId == id }
        return saveEntries(prefs, next)
    }

    fun isFavorited(entries: List<FavoriteModelEntry>, modelId: String, providerTag: String?): Boolean {
        val key = FavoriteModelEntry.keyOf(modelId, providerTag)
        return entries.any { it.key == key }
    }

    fun favoriteTagsForModel(entries: List<FavoriteModelEntry>, modelId: String): Set<String> {
        val id = modelId.trim()
        return entries
            .filter { it.normalizedModelId == id }
            .mapNotNull { it.normalizedTag }
            .toSet()
    }

    fun favoriteModelIds(entries: List<FavoriteModelEntry>): Set<String> =
        entries.mapTo(LinkedHashSet()) { it.normalizedModelId }

    fun favoriteKeys(entries: List<FavoriteModelEntry>): Set<String> =
        entries.mapTo(LinkedHashSet()) { it.key }

    /** 後方互換API: お気に入り登録済みのモデルID集合を返す（JevModelPicker 等が利用）。 */
    fun load(prefs: SharedPreferences): Set<String> = favoriteModelIds(loadEntries(prefs))

    /** 後方互換API: モデルID単位で星クリックによる登録/解除を切り替え、最新Setを返す。 */
    fun toggle(prefs: SharedPreferences, modelId: String): Set<String> {
        val id = modelId.trim()
        if (id.isEmpty()) return load(prefs)
        val current = loadEntries(prefs)
        val next = if (current.any { it.normalizedModelId == id }) {
            current.filterNot { it.normalizedModelId == id }
        } else {
            current + FavoriteModelEntry(modelId = id, providerTag = null, providerName = null)
        }
        return favoriteModelIds(saveEntries(prefs, next))
    }

    fun parseJson(raw: String?): List<FavoriteModelEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<FavoriteModelEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val elem = arr.opt(i) ?: continue
            when (elem) {
                is JSONObject -> {
                    val modelId = elem.optString("modelId", "").trim()
                    if (modelId.isEmpty()) continue
                    val tag = if (elem.isNull("providerTag")) null
                    else elem.optString("providerTag", "").trim().takeIf { it.isNotEmpty() }
                    val name = if (elem.isNull("providerName")) null
                    else elem.optString("providerName", "").trim().takeIf { it.isNotEmpty() }
                    val memo = if (elem.isNull("memo")) null
                    else elem.optString("memo", "").trim().takeIf { it.isNotEmpty() }
                    val extras = LinkedHashMap<String, Any?>()
                    val iter = elem.keys()
                    while (iter.hasNext()) {
                        val k = iter.next()
                        if (k !in KNOWN_ENTRY_KEYS) {
                            extras[k] = elem.opt(k)
                        }
                    }
                    out.add(
                        FavoriteModelEntry(
                            modelId = modelId,
                            providerTag = tag,
                            providerName = name,
                            memo = memo,
                            extraFields = extras
                        )
                    )
                }
                is String -> {
                    val modelId = elem.trim()
                    if (modelId.isNotEmpty()) {
                        out.add(FavoriteModelEntry(modelId = modelId, providerTag = null, providerName = null))
                    }
                }
            }
        }
        return normalizeEntries(out)
    }

    fun serializeJson(entries: List<FavoriteModelEntry>): String {
        val arr = JSONArray()
        for (entry in normalizeEntries(entries)) {
            arr.put(
                JSONObject().apply {
                    put("modelId", entry.normalizedModelId)
                    if (entry.normalizedTag != null) {
                        put("providerTag", entry.normalizedTag)
                    } else {
                        put("providerTag", JSONObject.NULL)
                    }
                    if (entry.normalizedProviderName != null) {
                        put("providerName", entry.normalizedProviderName)
                    } else {
                        put("providerName", JSONObject.NULL)
                    }
                    if (entry.normalizedMemo != null) {
                        put("memo", entry.normalizedMemo)
                    }
                    for ((k, v) in entry.extraFields) {
                        if (k !in KNOWN_ENTRY_KEYS && v != null) {
                            put(k, v)
                        }
                    }
                }
            )
        }
        return arr.toString()
    }

    private fun normalizeEntries(entries: List<FavoriteModelEntry>): List<FavoriteModelEntry> {
        val seen = LinkedHashSet<String>()
        val result = ArrayList<FavoriteModelEntry>(entries.size)
        for (entry in entries) {
            val id = entry.normalizedModelId
            if (id.isEmpty()) continue
            val normalized = FavoriteModelEntry(
                modelId = id,
                providerTag = entry.normalizedTag,
                providerName = entry.normalizedProviderName,
                memo = entry.normalizedMemo,
                extraFields = entry.extraFields
            )
            if (seen.add(normalized.key)) {
                result.add(normalized)
            }
        }
        return result
    }
}

/** モデル一覧のフィルタチップの状態。「すべて」「無料」「お気に入り」。 */
internal enum class ModelListFilter {
    ALL, FREE, FAVORITE
}
