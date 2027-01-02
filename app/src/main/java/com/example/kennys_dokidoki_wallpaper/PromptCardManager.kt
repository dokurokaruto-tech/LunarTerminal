package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object PromptCardManager {
    private const val PREFS_NAME = "prompt_card_prefs"
    private const val KEY_CARDS = "prompt_cards"
    private const val KEY_CATEGORIES = "prompt_categories"
    private const val KEY_RANDOM_CATEGORIES = "prompt_random_categories"
    private const val KEY_SELECTION_LEVELS = "prompt_selection_levels"
    private const val KEY_COLLAPSED_CATEGORIES = "prompt_collapsed_categories"
    private const val KEY_RANDOMIZER_INCLUDED_IDS = "prompt_randomizer_included_ids"
    private const val KEY_CARD_COLOR_CONFIGS = "prompt_card_color_configs"
    private const val KEY_CARD_WEIGHT_OVERRIDES = "prompt_card_weight_overrides"

    val promptCards = mutableListOf<PromptCard>()
    val categoryOrder = mutableListOf<String>()
    val randomEnabledCategories = mutableSetOf<String>()
    val selectionLevels = mutableMapOf<String, Int>()
    val collapsedCategories = mutableSetOf<String>()
    val randomizerIncludedIds = mutableSetOf<String>()
    val cardColorConfigs = mutableMapOf<String, CardColorPolicy.ColorConfig>()
    val cardWeightOverrides = mutableMapOf<String, Double>()

    @Synchronized
    fun loadCards(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        // Parse into local collections first so concurrent readers never observe
        // a partially-cleared or mid-mutation state.
        val newCards = mutableListOf<PromptCard>()
        val cardsJson = prefs.getString(KEY_CARDS, null)
        if (cardsJson != null) {
            try {
                val array = JSONArray(cardsJson)
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    if (id.isEmpty()) continue
                    val card = PromptCard(
                        id = id,
                        label = obj.optString("label"),
                        mainPrompt = obj.optString("mainPrompt"),
                        negativePrompt = obj.optString("negativePrompt"),
                        thumbnailUri = obj.optString("thumbnailUri").let {
                            if (it.isNotEmpty()) resolveThumbnailUri(context, Uri.parse(it)) else null
                        },
                        category = obj.optString("category", "未分類").ifEmpty { "未分類" },
                        useIndividualRandomizer = obj.optBoolean("useIndividualRandomizer", false),
                        randomizerProbability = obj.optInt("randomizerProbability", 50)
                    )
                    val tagsArray = obj.optJSONArray("appliedTags")
                    if (tagsArray != null) {
                        for (j in 0 until tagsArray.length()) {
                            val tag = tagsArray.optString(j)
                            if (tag.isNotEmpty()) card.appliedTags.add(tag)
                        }
                    }
                    newCards.add(card)
                }
            } catch (e: Exception) {
                Log.e("PromptCardManager", "Failed to load prompt cards", e)
            }
        }

        val newCategoryOrder = mutableListOf<String>()
        val catsJson = prefs.getString(KEY_CATEGORIES, null)
        if (catsJson != null) {
            runCatching {
                val array = JSONArray(catsJson)
                for (i in 0 until array.length()) {
                    newCategoryOrder.add(array.getString(i))
                }
            }
        }

        val newRandomEnabled = mutableSetOf<String>()
        val randomCatsJson = prefs.getString(KEY_RANDOM_CATEGORIES, null)
        if (randomCatsJson != null) {
            runCatching {
                val array = JSONArray(randomCatsJson)
                for (i in 0 until array.length()) {
                    newRandomEnabled.add(array.getString(i))
                }
            }
        }

        val newSelectionLevels = mutableMapOf<String, Int>()
        val levelsJson = prefs.getString(KEY_SELECTION_LEVELS, null)
        if (levelsJson != null) {
            runCatching {
                val obj = JSONObject(levelsJson)
                obj.keys().forEach { id ->
                    val lv = obj.optInt(id, 0)
                    if (lv > 0) newSelectionLevels[id] = lv
                }
            }
        }

        val newCollapsed = mutableSetOf<String>()
        val collapsedJson = prefs.getString(KEY_COLLAPSED_CATEGORIES, null)
        if (collapsedJson != null) {
            runCatching {
                val array = JSONArray(collapsedJson)
                for (i in 0 until array.length()) {
                    newCollapsed.add(array.getString(i))
                }
            }
        }

        val newRandomizerIncluded = mutableSetOf<String>()
        val randomizerIncludedJson = prefs.getString(KEY_RANDOMIZER_INCLUDED_IDS, null)
        if (randomizerIncludedJson != null) {
            runCatching {
                val array = JSONArray(randomizerIncludedJson)
                for (i in 0 until array.length()) {
                    newRandomizerIncluded.add(array.getString(i))
                }
            }
        }

        val newCardColorConfigs = mutableMapOf<String, CardColorPolicy.ColorConfig>()
        val colorConfigsJson = prefs.getString(KEY_CARD_COLOR_CONFIGS, null)
        if (colorConfigsJson != null) {
            runCatching {
                newCardColorConfigs.putAll(CardColorPolicy.parseConfigMap(JSONObject(colorConfigsJson)))
            }
        }

        val newCardWeightOverrides = mutableMapOf<String, Double>()
        val weightOverridesJson = prefs.getString(KEY_CARD_WEIGHT_OVERRIDES, null)
        if (weightOverridesJson != null) {
            runCatching {
                newCardWeightOverrides.putAll(CardWeightPolicy.parseWeightMap(JSONObject(weightOverridesJson)))
            }
        }

        // Ensure all categories in cards are in the order list
        for (card in newCards) {
            if (!newCategoryOrder.contains(card.category)) {
                newCategoryOrder.add(card.category)
            }
        }
        if (newCategoryOrder.isEmpty()) newCategoryOrder.add("未分類")

        promptCards.clear()
        promptCards.addAll(newCards)
        categoryOrder.clear()
        categoryOrder.addAll(newCategoryOrder)
        randomEnabledCategories.clear()
        randomEnabledCategories.addAll(newRandomEnabled)
        selectionLevels.clear()
        selectionLevels.putAll(newSelectionLevels)
        collapsedCategories.clear()
        collapsedCategories.addAll(newCollapsed)
        randomizerIncludedIds.clear()
        randomizerIncludedIds.addAll(newRandomizerIncluded)
        cardColorConfigs.clear()
        cardColorConfigs.putAll(newCardColorConfigs)
        cardWeightOverrides.clear()
        cardWeightOverrides.putAll(newCardWeightOverrides)
        PromptBuilderCloudSync.onLocalCardsLoaded(context)
    }

    /**
     * Fast path for taps in the builder. It writes only the small mutable selection state,
     * avoiding serialization of every prompt card before visual feedback can be drawn.
     */
    @Synchronized
    fun saveInteractiveState(context: Context) {
        val levels = JSONObject()
        selectionLevels.forEach { (id, level) -> levels.put(id, level) }
        val randomCategories = JSONArray()
        randomEnabledCategories.forEach { randomCategories.put(it) }
        val includedIds = JSONArray()
        randomizerIncludedIds.forEach { includedIds.put(it) }
        val colorConfigsObj = CardColorPolicy.encodeConfigMap(cardColorConfigs)
        val weightOverridesObj = CardWeightPolicy.encodeWeightMap(cardWeightOverrides)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_SELECTION_LEVELS, levels.toString())
            .putString(KEY_RANDOM_CATEGORIES, randomCategories.toString())
            .putString(KEY_RANDOMIZER_INCLUDED_IDS, includedIds.toString())
            .putString(KEY_CARD_COLOR_CONFIGS, colorConfigsObj.toString())
            .putString(KEY_CARD_WEIGHT_OVERRIDES, weightOverridesObj.toString())
            .apply()
        PromptBuilderCloudSync.schedulePushInteractiveState(context)
    }

    @Synchronized
    fun saveCards(context: Context, explicitDeletedIds: Collection<String> = emptyList()) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        // Save Cards
        val cardsArray = JSONArray()
        promptCards.forEach { card ->
            val obj = JSONObject().apply {
                put("id", card.id)
                put("label", card.label)
                put("mainPrompt", card.mainPrompt)
                put("negativePrompt", card.negativePrompt)
                put("thumbnailUri", card.thumbnailUri?.toString() ?: "")
                put("category", card.category)
                put("useIndividualRandomizer", card.useIndividualRandomizer)
                put("randomizerProbability", card.randomizerProbability)
                val tagsArray = JSONArray()
                card.appliedTags.forEach { tagsArray.put(it) }
                put("appliedTags", tagsArray)
            }
            cardsArray.put(obj)
        }

        // Save Categories
        val catsArray = JSONArray()
        categoryOrder.forEach { catsArray.put(it) }

        // Save Random Categories
        val randomCatsArray = JSONArray()
        randomEnabledCategories.forEach { randomCatsArray.put(it) }

        // Save Selection Levels
        val levelsObj = JSONObject()
        selectionLevels.forEach { (id, level) ->
            levelsObj.put(id, level)
        }

        // Save Collapsed Categories
        val collapsedArray = JSONArray()
        collapsedCategories.forEach { collapsedArray.put(it) }

        // Save Randomizer Included IDs
        val randomizerIncludedArray = JSONArray()
        randomizerIncludedIds.forEach { randomizerIncludedArray.put(it) }

        val colorConfigsObj = CardColorPolicy.encodeConfigMap(cardColorConfigs)
        val weightOverridesObj = CardWeightPolicy.encodeWeightMap(cardWeightOverrides)
        prefs.edit()
            .putString(KEY_CARDS, cardsArray.toString())
            .putString(KEY_CATEGORIES, catsArray.toString())
            .putString(KEY_RANDOM_CATEGORIES, randomCatsArray.toString())
            .putString(KEY_SELECTION_LEVELS, levelsObj.toString())
            .putString(KEY_COLLAPSED_CATEGORIES, collapsedArray.toString())
            .putString(KEY_RANDOMIZER_INCLUDED_IDS, randomizerIncludedArray.toString())
            .putString(KEY_CARD_COLOR_CONFIGS, colorConfigsObj.toString())
            .putString(KEY_CARD_WEIGHT_OVERRIDES, weightOverridesObj.toString())
            .apply()
        CloudDirtyTracker.markDirty(context, SyncDomain.VISUAL, "prompt_cards")
        DriveBackupSync.scheduleAutoBackupIfEnabled(context)
        PromptBuilderCloudSync.schedulePushCards(context, explicitDeletedIds = explicitDeletedIds)
    }

    @Synchronized
    fun addCard(context: Context, card: PromptCard) {
        promptCards.add(card)
        if (!categoryOrder.contains(card.category)) {
            categoryOrder.add(card.category)
        }
        saveCards(context)
    }

    @Synchronized
    fun deleteCard(context: Context, card: PromptCard) {
        promptCards.remove(card)
        selectionLevels.remove(card.id)
        randomizerIncludedIds.remove(card.id)
        cardColorConfigs.remove(card.id)
        cardWeightOverrides.remove(card.id)
        saveCards(context, explicitDeletedIds = listOf(card.id))
    }

    @Synchronized
    fun renameCategory(context: Context, oldName: String, newName: String) {
        val index = categoryOrder.indexOf(oldName)
        if (index != -1) {
            categoryOrder[index] = newName
        }
        promptCards.forEach {
            if (it.category == oldName) it.category = newName
        }
        if (randomEnabledCategories.contains(oldName)) {
            randomEnabledCategories.remove(oldName)
            randomEnabledCategories.add(newName)
        }
        if (collapsedCategories.contains(oldName)) {
            collapsedCategories.remove(oldName)
            collapsedCategories.add(newName)
        }
        saveCards(context)
    }

    @Synchronized
    fun deleteCategory(context: Context, category: String) {
        categoryOrder.remove(category)
        val removedCards = promptCards.filter { it.category == category }
        promptCards.removeAll { it.category == category }
        randomEnabledCategories.remove(category)
        collapsedCategories.remove(category)
        removedCards.forEach {
            selectionLevels.remove(it.id)
            randomizerIncludedIds.remove(it.id)
            cardColorConfigs.remove(it.id)
            cardWeightOverrides.remove(it.id)
        }
        saveCards(context, explicitDeletedIds = removedCards.map { it.id })
    }

    @Synchronized
    fun addCategory(context: Context, category: String) {
        if (!categoryOrder.contains(category)) {
            categoryOrder.add(category)
            saveCards(context)
        }
    }

    @Synchronized
    fun toggleRandom(context: Context, category: String) {
        if (randomEnabledCategories.contains(category)) {
            randomEnabledCategories.remove(category)
        } else {
            randomEnabledCategories.add(category)
        }
        saveInteractiveState(context)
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

    @Synchronized
    fun toggleRandomizerInclusion(context: Context, cardId: String) {
        if (randomizerIncludedIds.contains(cardId)) {
            randomizerIncludedIds.remove(cardId)
        } else {
            randomizerIncludedIds.add(cardId)
        }
        saveInteractiveState(context)
    }

    @Synchronized
    fun setCardColorConfig(context: Context, cardId: String, config: CardColorPolicy.ColorConfig?) {
        val clean = CardColorPolicy.sanitize(config)
        if (!clean.isActive) {
            cardColorConfigs.remove(cardId)
        } else {
            cardColorConfigs[cardId] = clean
        }
        saveInteractiveState(context)
    }

    @Synchronized
    fun setCardWeightOverride(context: Context, cardId: String, weight: Double?) {
        if (cardId.isBlank()) return
        val clean = CardWeightPolicy.sanitize(weight)
        if (clean == null) {
            cardWeightOverrides.remove(cardId)
        } else {
            cardWeightOverrides[cardId] = clean
        }
        saveInteractiveState(context)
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

    /** ストレージ移住後にカードの file:// サムネイルパスを新しい保存先へ再解決して永続化する */
    @Synchronized
    fun relocateThumbnails(context: Context): Int {
        if (promptCards.isEmpty()) {
            loadCards(context)
        }
        var updated = 0
        for (card in promptCards) {
            val resolved = resolveThumbnailUri(context, card.thumbnailUri)
            if (resolved != card.thumbnailUri) {
                card.thumbnailUri = resolved
                updated++
            }
        }
        if (updated > 0) {
            val cardsArray = JSONArray()
            promptCards.forEach { card ->
                val obj = JSONObject().apply {
                    put("id", card.id)
                    put("label", card.label)
                    put("mainPrompt", card.mainPrompt)
                    put("negativePrompt", card.negativePrompt)
                    put("thumbnailUri", card.thumbnailUri?.toString() ?: "")
                    put("category", card.category)
                    put("useIndividualRandomizer", card.useIndividualRandomizer)
                    put("randomizerProbability", card.randomizerProbability)
                    val tagsArray = JSONArray()
                    card.appliedTags.forEach { tagsArray.put(it) }
                    put("appliedTags", tagsArray)
                }
                cardsArray.put(obj)
            }
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_CARDS, cardsArray.toString())
                .apply()
        }
        return updated
    }
}
