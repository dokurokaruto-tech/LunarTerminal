package com.example.kennys_dokidoki_wallpaper

import android.net.Uri

data class Preset(
    val id: String,
    var name: String,
    var category: String,
    var activePromptStates: Map<String, Int>, // cardId -> level
    var width: Int,
    var height: Int,
    var steps: Int,
    var batchCount: Int,
    var sampler: String,
    var randomEnabledCategories: Set<String>,
    var thumbnailUri: Uri? = null,
    var applyGenSettings: Boolean = true,
    var baseModelName: String? = null,
    var cfgScale: Float? = null,
    var seedLock: Long? = null,
    var baseNegativePrompt: String? = null
)
