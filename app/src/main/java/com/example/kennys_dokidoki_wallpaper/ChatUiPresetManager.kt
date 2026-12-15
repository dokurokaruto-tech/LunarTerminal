package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * ドライブ同期型 AIキャラチャット UIプリセットの「器（コンテナ）」マネージャー。
 *
 * - Google Drive 上の `My digital record/user data/chat/ui_presets/` フォルダに配置された
 *   任意の数の `.json` プリセットファイルをダウンロードし、端末ローカル
 *   (`filesDir/chat_ui_presets/`) に無制限で保存・切り替え・削除できる。
 * - APKの再インストールなしで、配色・ネオン枠・保留玉演出・封印シール・3D確定バナー文言・
 *   追加演出プロンプトなどを Drive 上の JSON 編集だけで即時反映できる。
 */
object ChatUiPresetManager {

    const val PREF_ACTIVE_PRESET_ID = "chat_active_drive_ui_preset_id"
    const val PREF_OVERRIDES_JSON = "chat_drive_ui_preset_overrides_v1"
    private const val SYNC_PREFS_NAME = "chat_ui_preset_sync_prefs"
    private const val KEY_PRESETS_FOLDER_ID = "ui_presets_folder_id"
    private const val KEY_LAST_AUTO_SYNC_MS = "ui_presets_last_auto_sync_ms"
    private const val LOCAL_DIR_NAME = "chat_ui_presets"
    private const val META_FILE_NAME = "_meta.json"
    private const val AUTO_SYNC_COOLDOWN_MS = 30_000L

    data class ReserveStage(
        val minSec: Int,
        val orb: String,
        val label: String,
        val colorHex: String
    )

    data class ColorSpec(
        val charDialogue: String? = null,
        val userDialogue: String? = null,
        val narration: String? = null,
        val thought: String? = null,
        val thoughtBar: String? = null,
        val emphasis: String? = null,
        val emphasisGlow: String? = null,
        val whisper: String? = null,
        val quoteAccent: String? = null,
        val heart: String? = null,
        val unlockedText: String? = null,
        val markerBg: String? = null,
        val markerText: String? = null,
        val userBadgeBg: String? = null,
        val userBadgeText: String? = null
    ) {
        fun rawForSlot(slot: ChatRichTextFormatter.PachinkoColorSlot): String? = when (slot) {
            ChatRichTextFormatter.PachinkoColorSlot.UNLOCKED_TEXT -> unlockedText
            ChatRichTextFormatter.PachinkoColorSlot.CHAR_DIALOGUE -> charDialogue
            ChatRichTextFormatter.PachinkoColorSlot.THOUGHT -> thought
            ChatRichTextFormatter.PachinkoColorSlot.NARRATION -> narration
            ChatRichTextFormatter.PachinkoColorSlot.USER_DIALOGUE -> userDialogue
            ChatRichTextFormatter.PachinkoColorSlot.EMPHASIS -> emphasis
            ChatRichTextFormatter.PachinkoColorSlot.WHISPER -> whisper
            ChatRichTextFormatter.PachinkoColorSlot.QUOTE_ACCENT -> quoteAccent
            ChatRichTextFormatter.PachinkoColorSlot.HEART -> heart
        }

        fun isSlotRainbow(slot: ChatRichTextFormatter.PachinkoColorSlot): Boolean? {
            val raw = rawForSlot(slot)?.trim() ?: return null
            if (raw.isEmpty()) return null
            return raw.equals(ChatRichTextFormatter.PACHINKO_COLOR_RAINBOW_KEY, ignoreCase = true)
        }

        fun colorIntForSlot(slot: ChatRichTextFormatter.PachinkoColorSlot): Int? {
            val raw = rawForSlot(slot)?.trim() ?: return null
            if (raw.isEmpty() || raw.equals(ChatRichTextFormatter.PACHINKO_COLOR_RAINBOW_KEY, ignoreCase = true)) {
                return null
            }
            return parseColorOrNull(raw)
        }
    }

    data class BubbleSpec(
        val fillColor: String? = null,
        val borderColors: List<String> = emptyList(),
        val lightweightBorderColor: String? = null,
        val particleColors: List<String> = emptyList(),
        val spotlightEnabled: Boolean = true
    )

    /** 各Drive UIプリセットが独自に定義できる専用設定項目（boolean / int / string / choice） */
    data class CustomSettingSpec(
        val key: String,
        val label: String,
        val type: String = "boolean",
        val description: String = "",
        val defaultValue: String = "",
        val min: Int = 0,
        val max: Int = 100,
        val choices: List<String> = emptyList(),
        val promptTemplate: String = ""
    )

    data class EffectsSpec(
        val enableReserveOrb: Boolean = true,
        val reserveStages: List<ReserveStage> = emptyList(),
        val enableFrostedSeal: Boolean = true,
        val sealMaxHits: Int = 3,
        val enable3dBanner: Boolean = true,
        val bannerTopLabel: String? = null,
        val bannerMainText: String? = null,
        val enablePuchun: Boolean = true,
        val enableSGame: Boolean = true
    )

    data class ChatUiPreset(
        val id: String,
        val name: String,
        val badge: String = "☁️",
        val description: String = "",
        val version: Int = 1,
        val author: String = "",
        val sortOrder: Int = 100,
        val basePresetCode: String = ChatRichTextFormatter.Preset.PACHINKO_FEVER.code,
        val buttonGradientColors: List<String> = emptyList(),
        val buttonStrokeColor: String? = null,
        val buttonTextColor: String? = null,
        val colors: ColorSpec = ColorSpec(),
        val bubble: BubbleSpec = BubbleSpec(),
        val effects: EffectsSpec = EffectsSpec(),
        val promptAddon: String = "",
        val customSettings: List<CustomSettingSpec> = emptyList(),
        val customValues: Map<String, String> = emptyMap(),
        val sourceFileName: String = "",
        val driveFileId: String = "",
        val remoteModifiedTimeMs: Long = 0L
    ) {
        val displayTitle: String
            get() = if (badge.isNotBlank() && !name.startsWith(badge)) "$badge $name" else name

        val cacheSignature: String
            get() = "$id:v$version:$remoteModifiedTimeMs"
    }

    data class RemotePresetEntry(
        val meta: DriveFileMeta,
        val presetId: String,
        val localPreset: ChatUiPreset?,
        val isDownloaded: Boolean,
        val hasUpdate: Boolean
    )

    data class SyncResult(
        val totalRemote: Int = 0,
        val downloadedCount: Int = 0,
        val updatedCount: Int = 0,
        val skippedCount: Int = 0,
        val errorMessage: String? = null
    ) {
        val ok: Boolean get() = errorMessage == null
    }

    @Volatile
    private var cachedPresets: List<ChatUiPreset>? = null

    @Volatile
    var activePresetCached: ChatUiPreset? = null
        private set

    fun parseColorOrNull(raw: String?): Int? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty()) return null
        return runCatching { Color.parseColor(trimmed) }.getOrNull()
    }

    private fun presetDir(context: Context): File {
        val dir = File(context.applicationContext.filesDir, LOCAL_DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun sanitizeId(raw: String): String {
        val cleaned = raw.trim().lowercase().replace(Regex("[^a-z0-9_\\-]"), "_")
        return cleaned.trim('_').ifBlank { "preset_${System.currentTimeMillis()}" }
    }

    private fun loadMetaMap(context: Context): MutableMap<String, JSONObject> {
        val out = LinkedHashMap<String, JSONObject>()
        val file = File(presetDir(context), META_FILE_NAME)
        if (!file.exists()) return out
        runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                root.optJSONObject(k)?.let { out[k] = it }
            }
        }
        return out
    }

    private fun saveMetaMap(context: Context, map: Map<String, JSONObject>) {
        val root = JSONObject()
        for ((k, v) in map) {
            root.put(k, v)
        }
        val file = File(presetDir(context), META_FILE_NAME)
        val tmp = File(file.parentFile, "$META_FILE_NAME.tmp")
        tmp.writeText(root.toString(2), Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(root.toString(2), Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun getActivePresetId(context: Context): String {
        return context.applicationContext
            .getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getString(PREF_ACTIVE_PRESET_ID, "")
            ?.trim()
            .orEmpty()
    }

    fun selectPreset(context: Context, presetId: String?): ChatUiPreset? {
        val app = context.applicationContext
        val normalized = presetId?.trim().orEmpty()
        app.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_ACTIVE_PRESET_ID, normalized)
            .apply()
        val resolved = if (normalized.isEmpty()) {
            null
        } else {
            listLocalPresets(app).firstOrNull { it.id == normalized }
        }
        activePresetCached = resolved
        ChatRichTextFormatter.loadActiveUiPreset(app)
        return resolved
    }

    fun getActivePreset(context: Context): ChatUiPreset? {
        val id = getActivePresetId(context)
        if (id.isEmpty()) {
            activePresetCached = null
            return null
        }
        val current = activePresetCached
        if (current != null && current.id == id) return current
        val found = listLocalPresets(context).firstOrNull { it.id == id }
        activePresetCached = found
        return found
    }

    fun invalidateCache() {
        cachedPresets = null
    }

    private fun loadAllOverridesRoot(context: Context): JSONObject {
        val raw = context.applicationContext
            .getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getString(PREF_OVERRIDES_JSON, null)
            ?.trim()
        if (raw.isNullOrEmpty()) return JSONObject()
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }

    fun getPresetOverrides(context: Context, presetId: String): JSONObject {
        return loadAllOverridesRoot(context).optJSONObject(sanitizeId(presetId)) ?: JSONObject()
    }

    fun savePresetOverrides(context: Context, presetId: String, overrideObj: JSONObject) {
        val app = context.applicationContext
        val root = loadAllOverridesRoot(app)
        root.put(sanitizeId(presetId), overrideObj)
        app.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_OVERRIDES_JSON, root.toString())
            .apply()
        invalidateCache()
        listLocalPresets(app, forceReload = true)
        ChatRichTextFormatter.loadActiveUiPreset(app)
        ChatRealtimeCloudSync.schedulePushConfig(
            app,
            immediate = true,
            changedKey = PREF_OVERRIDES_JSON
        )
    }

    fun resetPresetOverrides(context: Context, presetId: String) {
        val app = context.applicationContext
        val root = loadAllOverridesRoot(app)
        root.remove(sanitizeId(presetId))
        app.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_OVERRIDES_JSON, root.toString())
            .apply()
        invalidateCache()
        listLocalPresets(app, forceReload = true)
        ChatRichTextFormatter.loadActiveUiPreset(app)
        ChatRealtimeCloudSync.schedulePushConfig(
            app,
            immediate = true,
            changedKey = PREF_OVERRIDES_JSON
        )
    }

    private fun applyUserOverrides(context: Context, preset: ChatUiPreset): ChatUiPreset {
        val ov = getPresetOverrides(context, preset.id)
        val mergedCustom = LinkedHashMap<String, String>(preset.customValues)
        val customObj = ov.optJSONObject("custom")
        if (customObj != null) {
            val ks = customObj.keys()
            while (ks.hasNext()) {
                val k = ks.next()
                mergedCustom[k] = customObj.optString(k, "")
            }
        }
        val effects = preset.effects.copy(
            enableReserveOrb = if (ov.has("enableReserveOrb")) ov.optBoolean("enableReserveOrb", preset.effects.enableReserveOrb) else preset.effects.enableReserveOrb,
            enableFrostedSeal = if (ov.has("enableFrostedSeal")) ov.optBoolean("enableFrostedSeal", preset.effects.enableFrostedSeal) else preset.effects.enableFrostedSeal,
            sealMaxHits = if (ov.has("sealMaxHits")) ov.optInt("sealMaxHits", preset.effects.sealMaxHits).coerceIn(1, 5) else preset.effects.sealMaxHits,
            enable3dBanner = if (ov.has("enable3dBanner")) ov.optBoolean("enable3dBanner", preset.effects.enable3dBanner) else preset.effects.enable3dBanner,
            bannerTopLabel = ov.optNonBlank("bannerTopLabel") ?: preset.effects.bannerTopLabel,
            bannerMainText = ov.optNonBlank("bannerMainText") ?: preset.effects.bannerMainText,
            enablePuchun = if (ov.has("enablePuchun")) ov.optBoolean("enablePuchun", preset.effects.enablePuchun) else preset.effects.enablePuchun,
            enableSGame = if (ov.has("enableSGame")) ov.optBoolean("enableSGame", preset.effects.enableSGame) else preset.effects.enableSGame
        )
        val baseAddon = if (ov.has("promptAddon")) ov.optString("promptAddon", "").trim() else preset.promptAddon
        val extraFromCustom = preset.customSettings.mapNotNull { spec ->
            val v = mergedCustom[spec.key]?.trim().orEmpty()
            if (spec.promptTemplate.isBlank() || v.isEmpty()) return@mapNotNull null
            if (spec.type == "boolean" && !v.equals("true", ignoreCase = true)) return@mapNotNull null
            spec.promptTemplate.replace("{{value}}", v)
        }
        val fullAddon = buildString {
            if (baseAddon.isNotBlank()) append(baseAddon)
            if (extraFromCustom.isNotEmpty()) {
                if (isNotEmpty()) append("\n")
                append(extraFromCustom.joinToString("\n"))
            }
        }
        return preset.copy(
            effects = effects,
            promptAddon = fullAddon,
            customValues = mergedCustom
        )
    }

    fun listLocalPresets(context: Context, forceReload: Boolean = false): List<ChatUiPreset> {
        if (!forceReload) {
            cachedPresets?.let { return it }
        }
        val app = context.applicationContext
        val dir = presetDir(app)
        val metaMap = loadMetaMap(app)
        val files = dir.listFiles { f ->
            f.isFile && f.name.endsWith(".json", ignoreCase = true) && !f.name.startsWith("_")
        }?.sortedBy { it.name.lowercase() } ?: emptyList()

        val result = ArrayList<ChatUiPreset>()
        for (file in files) {
            val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            val fallbackId = file.nameWithoutExtension
            val metaObj = metaMap[fallbackId]
            val parsed = parsePresetJson(
                rawJson = raw,
                fallbackId = fallbackId,
                sourceFileName = metaObj?.optString("sourceFileName").takeUnless { it.isNullOrBlank() } ?: file.name,
                driveFileId = metaObj?.optString("driveFileId").orEmpty(),
                remoteModifiedTimeMs = metaObj?.optLong("remoteModifiedTimeMs", 0L) ?: 0L
            ) ?: continue
            result.add(applyUserOverrides(app, parsed))
        }
        val sorted = result.sortedWith(compareBy<ChatUiPreset>({ it.sortOrder }, { it.name.lowercase() }))
        cachedPresets = sorted

        val activeId = getActivePresetId(app)
        activePresetCached = if (activeId.isEmpty()) null else sorted.firstOrNull { it.id == activeId }
        return sorted
    }

    fun deleteLocalPreset(context: Context, presetId: String): Boolean {
        val app = context.applicationContext
        val safeId = sanitizeId(presetId)
        val dir = presetDir(app)
        val target = File(dir, "$safeId.json")
        val deleted = if (target.exists()) target.delete() else false

        val metaMap = loadMetaMap(app)
        if (metaMap.remove(safeId) != null) {
            saveMetaMap(app, metaMap)
        }
        if (getActivePresetId(app) == safeId || getActivePresetId(app) == presetId) {
            selectPreset(app, null)
        }
        invalidateCache()
        listLocalPresets(app, forceReload = true)
        return deleted
    }

    fun parsePresetJson(
        rawJson: String,
        fallbackId: String = "custom_preset",
        sourceFileName: String = "",
        driveFileId: String = "",
        remoteModifiedTimeMs: Long = 0L
    ): ChatUiPreset? {
        return runCatching {
            val root = JSONObject(rawJson)
            val id = sanitizeId(root.optString("id").ifBlank { fallbackId })
            val name = root.optString("name").trim().ifBlank { id }
            val badge = root.optString("badge", "☁️").trim()
            val description = root.optString("description", "").trim()
            val version = root.optInt("version", 1).coerceAtLeast(1)
            val author = root.optString("author", "").trim()
            val sortOrder = root.optInt("sortOrder", 100)
            val basePresetCode = root.optString(
                "basePresetCode",
                ChatRichTextFormatter.Preset.PACHINKO_FEVER.code
            ).trim().ifBlank { ChatRichTextFormatter.Preset.PACHINKO_FEVER.code }

            val btnGrad = readStringList(root.optJSONArray("buttonGradientColors"))
            val btnStroke = root.optString("buttonStrokeColor", "").trim().ifBlank { null }
            val btnText = root.optString("buttonTextColor", "").trim().ifBlank { null }

            val cObj = root.optJSONObject("colors")
            val colors = if (cObj != null) {
                ColorSpec(
                    charDialogue = cObj.optNonBlank("charDialogue"),
                    userDialogue = cObj.optNonBlank("userDialogue"),
                    narration = cObj.optNonBlank("narration"),
                    thought = cObj.optNonBlank("thought"),
                    thoughtBar = cObj.optNonBlank("thoughtBar"),
                    emphasis = cObj.optNonBlank("emphasis"),
                    emphasisGlow = cObj.optNonBlank("emphasisGlow"),
                    whisper = cObj.optNonBlank("whisper"),
                    quoteAccent = cObj.optNonBlank("quoteAccent"),
                    heart = cObj.optNonBlank("heart"),
                    unlockedText = cObj.optNonBlank("unlockedText"),
                    markerBg = cObj.optNonBlank("markerBg"),
                    markerText = cObj.optNonBlank("markerText"),
                    userBadgeBg = cObj.optNonBlank("userBadgeBg"),
                    userBadgeText = cObj.optNonBlank("userBadgeText")
                )
            } else {
                ColorSpec()
            }

            val bObj = root.optJSONObject("bubble")
            val bubble = if (bObj != null) {
                BubbleSpec(
                    fillColor = bObj.optNonBlank("fillColor"),
                    borderColors = readStringList(bObj.optJSONArray("borderColors")),
                    lightweightBorderColor = bObj.optNonBlank("lightweightBorderColor"),
                    particleColors = readStringList(bObj.optJSONArray("particleColors")),
                    spotlightEnabled = bObj.optBoolean("spotlightEnabled", true)
                )
            } else {
                BubbleSpec()
            }

            val eObj = root.optJSONObject("effects")
            val effects = if (eObj != null) {
                val stagesArr = eObj.optJSONArray("reserveStages")
                val stages = ArrayList<ReserveStage>()
                if (stagesArr != null) {
                    for (i in 0 until stagesArr.length()) {
                        val s = stagesArr.optJSONObject(i) ?: continue
                        val minSec = s.optInt("minSec", 0)
                        val orb = s.optString("orb", "⚪").ifBlank { "⚪" }
                        val label = s.optString("label", "").trim()
                        val colorHex = s.optString("colorHex", "#FFFFFF").trim().ifBlank { "#FFFFFF" }
                        if (label.isNotEmpty()) {
                            stages.add(ReserveStage(minSec, orb, label, colorHex))
                        }
                    }
                }
                EffectsSpec(
                    enableReserveOrb = eObj.optBoolean("enableReserveOrb", true),
                    reserveStages = stages.sortedByDescending { it.minSec },
                    enableFrostedSeal = eObj.optBoolean("enableFrostedSeal", true),
                    sealMaxHits = eObj.optInt("sealMaxHits", ChatRichTextFormatter.PACHINKO_SEAL_MAX_HITS).coerceIn(1, 5),
                    enable3dBanner = eObj.optBoolean("enable3dBanner", true),
                    bannerTopLabel = eObj.optNonBlank("bannerTopLabel"),
                    bannerMainText = eObj.optNonBlank("bannerMainText"),
                    enablePuchun = eObj.optBoolean("enablePuchun", true),
                    enableSGame = eObj.optBoolean("enableSGame", true)
                )
            } else {
                EffectsSpec()
            }

            val promptAddon = root.optString("promptAddon", "").trim()
            val csArr = root.optJSONArray("customSettings")
            val customSettings = ArrayList<CustomSettingSpec>()
            if (csArr != null) {
                for (i in 0 until csArr.length()) {
                    val o = csArr.optJSONObject(i) ?: continue
                    val key = o.optString("key", "").trim()
                    val label = o.optString("label", "").trim()
                    if (key.isEmpty() || label.isEmpty()) continue
                    customSettings.add(
                        CustomSettingSpec(
                            key = key,
                            label = label,
                            type = o.optString("type", "boolean").trim().lowercase(),
                            description = o.optString("description", "").trim(),
                            defaultValue = o.optString("defaultValue", "").trim(),
                            min = o.optInt("min", 0),
                            max = o.optInt("max", 100),
                            choices = readStringList(o.optJSONArray("choices")),
                            promptTemplate = o.optString("promptTemplate", "").trim()
                        )
                    )
                }
            }

            ChatUiPreset(
                id = id,
                name = name,
                badge = badge,
                description = description,
                version = version,
                author = author,
                sortOrder = sortOrder,
                basePresetCode = basePresetCode,
                buttonGradientColors = btnGrad,
                buttonStrokeColor = btnStroke,
                buttonTextColor = btnText,
                colors = colors,
                bubble = bubble,
                effects = effects,
                promptAddon = promptAddon,
                customSettings = customSettings,
                customValues = customSettings.associate { it.key to it.defaultValue },
                sourceFileName = sourceFileName,
                driveFileId = driveFileId,
                remoteModifiedTimeMs = remoteModifiedTimeMs
            )
        }.getOrNull()
    }

    private fun JSONObject.optNonBlank(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key, "").trim().ifBlank { null }
    }

    private fun readStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    private suspend fun resolvePresetsFolderId(
        app: Context,
        accessToken: String,
        rootFolderId: String,
        rootFolderName: String
    ): String? {
        val prefs = app.getSharedPreferences(SYNC_PREFS_NAME, Context.MODE_PRIVATE)
        val cached = prefs.getString(KEY_PRESETS_FOLDER_ID, null)?.takeIf { it.isNotBlank() }
        if (cached != null) return cached

        val layout = DriveRootResolver.resolveLayoutCached(app, accessToken, rootFolderId, rootFolderName)
        val userDataFolderId = layout.userDataFolderId?.takeIf { it.isNotBlank() } ?: return null
        val chatFolderId = GoogleDriveClient.ensureSubfolderDirect(
            accessToken = accessToken,
            parentFolderId = userDataFolderId,
            defaultName = "chat",
            aliasNames = listOf("chat", "Chat")
        )
        val presetsFolderId = GoogleDriveClient.ensureSubfolderDirect(
            accessToken = accessToken,
            parentFolderId = chatFolderId,
            defaultName = "ui_presets",
            aliasNames = listOf("ui_presets", "uiPresets", "UI Presets")
        )
        prefs.edit().putString(KEY_PRESETS_FOLDER_ID, presetsFolderId).apply()
        return presetsFolderId
    }

    suspend fun listRemotePresets(context: Context): Result<List<RemotePresetEntry>> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Drive同期が未設定です"))
        }
        val rootFolder = DriveRootResolver.getRootFolder(app)
            ?: return@withContext Result.failure(IllegalStateException("Driveルートフォルダが未設定です"))

        runCatching {
            DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                val folderId = resolvePresetsFolderId(
                    app, session.accessToken, rootFolder.first, rootFolder.second
                ) ?: throw IllegalStateException("user data/chat/ui_presets フォルダを解決できませんでした")

                val remoteFiles = GoogleDriveClient.listFolderFileMetaDirect(session.accessToken, folderId)
                    .filter { it.name.endsWith(".json", ignoreCase = true) && !it.name.startsWith("_") }
                    .sortedBy { it.name.lowercase() }

                val locals = listLocalPresets(app, forceReload = true)
                val metaMap = loadMetaMap(app)

                remoteFiles.map { meta ->
                    val fallbackId = sanitizeId(meta.name.substringBeforeLast('.'))
                    val matchedLocal = locals.firstOrNull {
                        it.driveFileId == meta.id ||
                            it.sourceFileName.equals(meta.name, ignoreCase = true) ||
                            it.id == fallbackId
                    }
                    val metaObj = matchedLocal?.let { metaMap[it.id] } ?: metaMap[fallbackId]
                    val localMd5 = metaObj?.optString("md5Checksum").orEmpty()
                    val localMod = metaObj?.optLong("remoteModifiedTimeMs", 0L) ?: 0L
                    val isDownloaded = matchedLocal != null
                    val hasUpdate = isDownloaded && (
                        (meta.md5Checksum.isNotBlank() && localMd5.isNotBlank() && meta.md5Checksum != localMd5) ||
                            (meta.modifiedTimeMs > 0L && meta.modifiedTimeMs > localMod)
                        )
                    RemotePresetEntry(
                        meta = meta,
                        presetId = matchedLocal?.id ?: fallbackId,
                        localPreset = matchedLocal,
                        isDownloaded = isDownloaded,
                        hasUpdate = hasUpdate
                    )
                }
            }
        }
    }

    suspend fun downloadPreset(context: Context, meta: DriveFileMeta): Result<ChatUiPreset> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Drive同期が未設定です"))
        }
        runCatching {
            DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                downloadPresetWithToken(app, session.accessToken, meta)
            }
        }
    }

    private suspend fun downloadPresetWithToken(
        app: Context,
        accessToken: String,
        meta: DriveFileMeta
    ): ChatUiPreset {
        val rawJson = GoogleDriveClient.downloadFileTextDirect(accessToken, meta.id)
        val fallbackId = sanitizeId(meta.name.substringBeforeLast('.'))
        val parsed = parsePresetJson(
            rawJson = rawJson,
            fallbackId = fallbackId,
            sourceFileName = meta.name,
            driveFileId = meta.id,
            remoteModifiedTimeMs = meta.modifiedTimeMs
        ) ?: throw IllegalArgumentException("JSON形式が不正です: ${meta.name}")

        val dir = presetDir(app)
        val outFile = File(dir, "${parsed.id}.json")
        val tmpFile = File(dir, "${parsed.id}.json.tmp")
        tmpFile.writeText(rawJson, Charsets.UTF_8)
        if (!tmpFile.renameTo(outFile)) {
            outFile.writeText(rawJson, Charsets.UTF_8)
            tmpFile.delete()
        }

        val metaMap = loadMetaMap(app)
        metaMap[parsed.id] = JSONObject().apply {
            put("id", parsed.id)
            put("sourceFileName", meta.name)
            put("driveFileId", meta.id)
            put("md5Checksum", meta.md5Checksum)
            put("remoteModifiedTimeMs", meta.modifiedTimeMs)
            put("downloadedAtMs", System.currentTimeMillis())
        }
        saveMetaMap(app, metaMap)
        invalidateCache()
        listLocalPresets(app, forceReload = true)
        ChatRichTextFormatter.loadActiveUiPreset(app)
        return parsed
    }

    suspend fun syncAllFromDrive(
        context: Context,
        force: Boolean = false
    ): SyncResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val syncPrefs = app.getSharedPreferences(SYNC_PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!force && (now - syncPrefs.getLong(KEY_LAST_AUTO_SYNC_MS, 0L)) < AUTO_SYNC_COOLDOWN_MS) {
            return@withContext SyncResult()
        }

        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) {
            return@withContext SyncResult(errorMessage = "Drive同期が未設定です")
        }
        val rootFolder = DriveRootResolver.getRootFolder(app)
            ?: return@withContext SyncResult(errorMessage = "Driveルートフォルダが未設定です")

        runCatching {
            DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                val folderId = resolvePresetsFolderId(
                    app, session.accessToken, rootFolder.first, rootFolder.second
                ) ?: return@withValidSession SyncResult(errorMessage = "ui_presetsフォルダが見つかりません")

                val remoteFiles = GoogleDriveClient.listFolderFileMetaDirect(session.accessToken, folderId)
                    .filter { it.name.endsWith(".json", ignoreCase = true) && !it.name.startsWith("_") }
                    .sortedBy { it.name.lowercase() }

                val locals = listLocalPresets(app, forceReload = true)
                val metaMap = loadMetaMap(app)
                var downloaded = 0
                var updated = 0
                var skipped = 0

                for (meta in remoteFiles) {
                    val fallbackId = sanitizeId(meta.name.substringBeforeLast('.'))
                    val matchedLocal = locals.firstOrNull {
                        it.driveFileId == meta.id ||
                            it.sourceFileName.equals(meta.name, ignoreCase = true) ||
                            it.id == fallbackId
                    }
                    val metaObj = matchedLocal?.let { metaMap[it.id] } ?: metaMap[fallbackId]
                    val localMd5 = metaObj?.optString("md5Checksum").orEmpty()
                    val localMod = metaObj?.optLong("remoteModifiedTimeMs", 0L) ?: 0L
                    val needsDownload = force || matchedLocal == null ||
                        (meta.md5Checksum.isNotBlank() && localMd5.isNotBlank() && meta.md5Checksum != localMd5) ||
                        (meta.modifiedTimeMs > 0L && meta.modifiedTimeMs > localMod)

                    if (!needsDownload) {
                        skipped++
                        continue
                    }
                    runCatching {
                        downloadPresetWithToken(app, session.accessToken, meta)
                    }.onSuccess {
                        if (matchedLocal == null) downloaded++ else updated++
                    }
                }
                syncPrefs.edit().putLong(KEY_LAST_AUTO_SYNC_MS, System.currentTimeMillis()).apply()
                SyncResult(
                    totalRemote = remoteFiles.size,
                    downloadedCount = downloaded,
                    updatedCount = updated,
                    skippedCount = skipped
                )
            }
        }.getOrElse { e ->
            SyncResult(errorMessage = e.message ?: "Drive同期に失敗しました")
        }
    }
}
