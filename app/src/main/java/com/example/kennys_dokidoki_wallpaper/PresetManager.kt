package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object PresetManager {
    private const val PREFS_NAME = "preset_prefs"
    private const val KEY_PRESETS = "presets"
    private const val KEY_CATEGORY_ORDER = "preset_category_order"
    private const val KEY_COLLAPSED_CATEGORIES = "preset_collapsed_categories"

    val presets = mutableListOf<Preset>()
    val categoryOrder = mutableListOf<String>()
    val collapsedCategories = mutableSetOf<String>()

    @Synchronized
    fun loadPresets(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        val newPresets = mutableListOf<Preset>()
        val json = prefs.getString(KEY_PRESETS, null)
        if (json != null) {
            try {
                val array = JSONArray(json)
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val promptStatesMap = mutableMapOf<String, Int>()
                    val statesJson = obj.getJSONObject("activePromptStates")
                    statesJson.keys().forEach { id ->
                        promptStatesMap[id] = statesJson.getInt(id)
                    }

                    val randomCats = mutableSetOf<String>()
                    val randomCatsArray = obj.getJSONArray("randomEnabledCategories")
                    for (j in 0 until randomCatsArray.length()) {
                        randomCats.add(randomCatsArray.getString(j))
                    }

                    val parsedCfg = if (obj.has("cfgScale") && !obj.isNull("cfgScale")) {
                        BuilderGenSettingPolicy.sanitizeCfgScale(obj.optDouble("cfgScale", BuilderGenSettingPolicy.DEFAULT_CFG_SCALE.toDouble()).toFloat())
                    } else null
                    val parsedSeed = if (obj.has("seedLock") && !obj.isNull("seedLock")) {
                        obj.optLong("seedLock", -1L).takeIf { it >= 0L }
                    } else null
                    val parsedBaseNeg = if (obj.has("baseNegativePrompt") && !obj.isNull("baseNegativePrompt")) {
                        obj.optString("baseNegativePrompt", "")
                    } else null

                    newPresets.add(Preset(
                        id = obj.getString("id"),
                        name = obj.getString("name"),
                        category = obj.getString("category"),
                        activePromptStates = promptStatesMap,
                        width = obj.getInt("width"),
                        height = obj.getInt("height"),
                        steps = obj.getInt("steps"),
                        batchCount = obj.getInt("batchCount"),
                        sampler = obj.getString("sampler"),
                        randomEnabledCategories = randomCats,
                        thumbnailUri = obj.optString("thumbnailUri", "").let {
                            if (it.isNotEmpty()) resolveThumbnailUri(context, Uri.parse(it)) else null
                        },
                        applyGenSettings = obj.optBoolean("applyGenSettings", true),
                        baseModelName = obj.optString("baseModelName", "").ifBlank { null },
                        cfgScale = parsedCfg,
                        seedLock = parsedSeed,
                        baseNegativePrompt = parsedBaseNeg
                    ))
                }
            } catch (e: Exception) {
                Log.e("PresetManager", "Failed to load presets", e)
            }
        }

        val newCategoryOrder = mutableListOf<String>()
        val catsJson = prefs.getString(KEY_CATEGORY_ORDER, null)
        if (catsJson != null) {
            try {
                val array = JSONArray(catsJson)
                for (i in 0 until array.length()) {
                    newCategoryOrder.add(array.getString(i))
                }
            } catch (e: Exception) { }
        }

        val newCollapsed = mutableSetOf<String>()
        val collapsedJson = prefs.getString(KEY_COLLAPSED_CATEGORIES, null)
        if (collapsedJson != null) {
            try {
                val array = JSONArray(collapsedJson)
                for (i in 0 until array.length()) {
                    newCollapsed.add(array.getString(i))
                }
            } catch (e: Exception) { }
        }

        for (preset in newPresets) {
            if (!newCategoryOrder.contains(preset.category)) newCategoryOrder.add(preset.category)
        }
        if (!newCategoryOrder.contains(PresetSavePolicy.QUICK_CATEGORY)) {
            newCategoryOrder.add(0, PresetSavePolicy.QUICK_CATEGORY)
        }
        if (newCategoryOrder.isEmpty()) newCategoryOrder.add("未分類")

        presets.clear()
        presets.addAll(newPresets)
        categoryOrder.clear()
        categoryOrder.addAll(newCategoryOrder)
        collapsedCategories.clear()
        collapsedCategories.addAll(newCollapsed)
        PromptBuilderCloudSync.onLocalPresetsLoaded(context)
    }

    @Synchronized
    fun savePresets(context: Context, explicitDeletedIds: Collection<String> = emptyList()) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val array = JSONArray()
        presets.forEach { preset ->
            val obj = JSONObject().apply {
                put("id", preset.id)
                put("name", preset.name)
                put("category", preset.category)
                val statesObj = JSONObject()
                preset.activePromptStates.forEach { (id, level) -> statesObj.put(id, level) }
                put("activePromptStates", statesObj)
                put("width", preset.width)
                put("height", preset.height)
                put("steps", preset.steps)
                put("batchCount", preset.batchCount)
                put("sampler", preset.sampler)
                val randomArray = JSONArray()
                preset.randomEnabledCategories.forEach { randomArray.put(it) }
                put("randomEnabledCategories", randomArray)
                put("thumbnailUri", preset.thumbnailUri?.toString() ?: "")
                put("applyGenSettings", preset.applyGenSettings)
                if (!preset.baseModelName.isNullOrBlank()) {
                    put("baseModelName", preset.baseModelName)
                }
                preset.cfgScale?.let { put("cfgScale", it.toDouble()) }
                preset.seedLock?.takeIf { it >= 0L }?.let { put("seedLock", it) }
                preset.baseNegativePrompt?.let { put("baseNegativePrompt", it) }
            }
            array.put(obj)
        }

        val catsArray = JSONArray()
        categoryOrder.forEach { catsArray.put(it) }

        val collapsedArray = JSONArray()
        collapsedCategories.forEach { collapsedArray.put(it) }

        prefs.edit()
            .putString(KEY_PRESETS, array.toString())
            .putString(KEY_CATEGORY_ORDER, catsArray.toString())
            .putString(KEY_COLLAPSED_CATEGORIES, collapsedArray.toString())
            .apply()
        CloudDirtyTracker.markDirty(context, SyncDomain.VISUAL, "presets")
        DriveBackupSync.scheduleAutoBackupIfEnabled(context)
        PromptBuilderCloudSync.schedulePushPresets(context, explicitDeletedIds = explicitDeletedIds)
    }

    @Synchronized
    fun addPreset(context: Context, preset: Preset) {
        presets.add(preset)
        if (!categoryOrder.contains(preset.category)) categoryOrder.add(preset.category)
        savePresets(context)
    }

    @Synchronized
    fun overwriteSelection(
        context: Context,
        preset: Preset,
        selectionLevels: Map<String, Int>,
        randomEnabledCategories: Set<String>
    ) {
        val (cards, random) = PresetSavePolicy.overwriteSelection(selectionLevels, randomEnabledCategories)
        preset.activePromptStates = cards
        preset.randomEnabledCategories = random
        savePresets(context)
    }

    @Synchronized
    fun deletePreset(context: Context, preset: Preset) {
        presets.remove(preset)
        savePresets(context, explicitDeletedIds = listOf(preset.id))
    }

    @Synchronized
    fun renameCategory(context: Context, oldName: String, newName: String) {
        val index = categoryOrder.indexOf(oldName)
        if (index != -1) {
            categoryOrder[index] = newName
        }
        presets.forEach {
            if (it.category == oldName) it.category = newName
        }
        if (collapsedCategories.contains(oldName)) {
            collapsedCategories.remove(oldName)
            collapsedCategories.add(newName)
        }
        savePresets(context)
    }

    @Synchronized
    fun deleteCategory(context: Context, category: String) {
        categoryOrder.remove(category)
        val removedIds = presets.filter { it.category == category }.map { it.id }
        presets.removeAll { it.category == category }
        collapsedCategories.remove(category)
        savePresets(context, explicitDeletedIds = removedIds)
    }

    @Synchronized
    fun addCategory(context: Context, category: String) {
        if (!categoryOrder.contains(category)) {
            categoryOrder.add(category)
            savePresets(context)
        }
    }

    @Synchronized
    fun saveCollapsedState(context: Context) {
        val collapsedArray = JSONArray()
        collapsedCategories.forEach { collapsedArray.put(it) }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_COLLAPSED_CATEGORIES, collapsedArray.toString())
            .apply()
    }

    @Synchronized
    fun toggleCollapsed(context: Context, category: String) {
        if (collapsedCategories.contains(category)) {
            collapsedCategories.remove(category)
        } else {
            collapsedCategories.add(category)
        }
        saveCollapsedState(context)
    }

    private fun resolveThumbnailUri(context: Context, uri: Uri?): Uri? {
        if (uri == null || uri.scheme != "file") return uri
        val rawPath = uri.path ?: return uri
        val direct = File(rawPath)
        if (direct.isFile) return uri
        val name = direct.name
        if (name.isBlank()) return uri
        val thumbsCandidate = File(PersistentStorageResolver.visualThumbsDir(context), name)
        if (thumbsCandidate.isFile) return Uri.fromFile(thumbsCandidate)
        val imagesCandidate = File(PersistentStorageResolver.visualImagesDir(context), name)
        if (imagesCandidate.isFile) return Uri.fromFile(imagesCandidate)
        return uri
    }

    /** ストレージ移住後にプリセットの file:// サムネイルパスを新しい保存先へ再解決して永続化する */
    @Synchronized
    fun relocateThumbnails(context: Context): Int {
        if (presets.isEmpty()) {
            loadPresets(context)
        }
        var updated = 0
        for (preset in presets) {
            val resolved = resolveThumbnailUri(context, preset.thumbnailUri)
            if (resolved != preset.thumbnailUri) {
                preset.thumbnailUri = resolved
                updated++
            }
        }
        if (updated > 0) {
            val array = JSONArray()
            presets.forEach { preset ->
                val obj = JSONObject().apply {
                    put("id", preset.id)
                    put("name", preset.name)
                    put("category", preset.category)
                    val statesObj = JSONObject()
                    preset.activePromptStates.forEach { (id, level) -> statesObj.put(id, level) }
                    put("activePromptStates", statesObj)
                    put("width", preset.width)
                    put("height", preset.height)
                    put("steps", preset.steps)
                    put("batchCount", preset.batchCount)
                    put("sampler", preset.sampler)
                    val randomArray = JSONArray()
                    preset.randomEnabledCategories.forEach { randomArray.put(it) }
                    put("randomEnabledCategories", randomArray)
                    put("thumbnailUri", preset.thumbnailUri?.toString() ?: "")
                    put("applyGenSettings", preset.applyGenSettings)
                    if (!preset.baseModelName.isNullOrBlank()) {
                        put("baseModelName", preset.baseModelName)
                    }
                    preset.cfgScale?.let { put("cfgScale", it.toDouble()) }
                    preset.seedLock?.takeIf { it >= 0L }?.let { put("seedLock", it) }
                    preset.baseNegativePrompt?.let { put("baseNegativePrompt", it) }
                }
                array.put(obj)
            }
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_PRESETS, array.toString())
                .apply()
        }
        return updated
    }
}
