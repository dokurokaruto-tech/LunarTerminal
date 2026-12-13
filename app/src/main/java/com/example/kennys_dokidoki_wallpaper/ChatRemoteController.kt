package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.view.KeyEvent
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Multi-profile Bluetooth remote / gamepad key-binding store and cursor/hover scroll configuration
 * for hands-free AI character chat navigation (e.g., ELECOM JC-XR05BK, 8BitDo, Joy-Con).
 */
object ChatRemoteController {

    private const val PREFS_NAME = "settings"
    const val KEY_ENABLED = "chat_remote_enabled"
    private const val KEY_PROFILES = "chat_remote_profiles_json"
    private const val KEY_ACTIVE_PROFILE_ID = "chat_remote_active_profile_id"

    enum class HoverScrollMode(val id: String, val label: String) {
        FOLLOW("follow", "カーソル連動"),
        EDGE("edge", "画面端ホバー"),
        OFF("off", "オフ");

        companion object {
            fun fromId(id: String?): HoverScrollMode =
                entries.firstOrNull { it.id == id } ?: FOLLOW
        }
    }

    enum class HoverScrollAxis(val id: String, val label: String) {
        VERTICAL("vertical", "上下"),
        HORIZONTAL("horizontal", "左右"),
        BOTH("both", "両方（上下＆左右）");

        companion object {
            fun fromId(id: String?): HoverScrollAxis =
                entries.firstOrNull { it.id == id } ?: VERTICAL
        }
    }

    enum class Action(val id: String, val label: String) {
        SCROLL_UP("scroll_up", "上にスクロール"),
        SCROLL_DOWN("scroll_down", "下にスクロール"),
        SUGGEST_NEXT("suggest_next", "選択送り (A→B→C→入力枠)"),
        SUGGEST_PREV("suggest_prev", "選択戻し (入力枠→C→B→A)"),
        SUGGEST_CONFIRM("suggest_confirm", "選択中を送信 / 初回生成"),
        SUGGEST_A("suggest_a", "サジェスト A を即送信"),
        SUGGEST_B("suggest_b", "サジェスト B を即送信"),
        SUGGEST_C("suggest_c", "サジェスト C を即送信"),
        REGENERATE("regenerate", "AI 返答を再生成"),
        BRANCH_PREV("branch_prev", "前の分岐へ (<)"),
        BRANCH_NEXT("branch_next", "次の分岐へ (>)"),
        TOGGLE_UI_HIDE("toggle_ui_hide", "チャット枠の表示 / 非表示"),
        VOICE_INPUT_TOGGLE("voice_input", "音声入力の開始 / 停止");

        companion object {
            fun fromId(id: String): Action? = entries.firstOrNull { it.id == id }
        }
    }

    data class Profile(
        val id: String = UUID.randomUUID().toString(),
        val name: String,
        val hoverScrollEnabled: Boolean = true,
        val hoverScrollMode: String = HoverScrollMode.FOLLOW.id,
        val hoverScrollAxis: String = HoverScrollAxis.VERTICAL.id,
        val hoverInvertDirection: Boolean = false,
        val pointerCaptureEnabled: Boolean = false,
        val hoverSpeedDp: Int = 14,
        val scrollStepPercent: Int = 45,
        val bindings: Map<String, Int> = emptyMap()
    ) {
        fun hoverMode(): HoverScrollMode = HoverScrollMode.fromId(hoverScrollMode)

        fun scrollAxis(): HoverScrollAxis = HoverScrollAxis.fromId(hoverScrollAxis)

        fun keyCodeFor(action: Action): Int? = bindings[action.id]

        fun actionForKeyCode(keyCode: Int): Action? {
            if (keyCode == KeyEvent.KEYCODE_UNKNOWN) return null
            val entry = bindings.entries.firstOrNull { it.value == keyCode } ?: return null
            return Action.fromId(entry.key)
        }
    }

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }

    private fun defaultProfiles(): List<Profile> = listOf(
        Profile(
            id = "preset_elecom_jc_xr05bk",
            name = "ELECOM JC-XR05BK",
            hoverScrollEnabled = true,
            hoverScrollMode = HoverScrollMode.FOLLOW.id,
            hoverInvertDirection = false,
            hoverSpeedDp = 14,
            scrollStepPercent = 45,
            bindings = mapOf(
                Action.SCROLL_UP.id to KeyEvent.KEYCODE_VOLUME_UP,
                Action.SCROLL_DOWN.id to KeyEvent.KEYCODE_VOLUME_DOWN,
                Action.SUGGEST_NEXT.id to KeyEvent.KEYCODE_MEDIA_NEXT,
                Action.SUGGEST_CONFIRM.id to KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                Action.REGENERATE.id to KeyEvent.KEYCODE_MEDIA_PREVIOUS
            )
        ),
        Profile(
            id = "preset_gamepad_standard",
            name = "ゲームパッド（標準）",
            hoverScrollEnabled = false,
            hoverScrollMode = HoverScrollMode.OFF.id,
            hoverInvertDirection = false,
            hoverSpeedDp = 14,
            scrollStepPercent = 45,
            bindings = mapOf(
                Action.SCROLL_UP.id to KeyEvent.KEYCODE_DPAD_UP,
                Action.SCROLL_DOWN.id to KeyEvent.KEYCODE_DPAD_DOWN,
                Action.SUGGEST_A.id to KeyEvent.KEYCODE_BUTTON_A,
                Action.SUGGEST_B.id to KeyEvent.KEYCODE_BUTTON_B,
                Action.SUGGEST_C.id to KeyEvent.KEYCODE_BUTTON_X,
                Action.REGENERATE.id to KeyEvent.KEYCODE_BUTTON_Y,
                Action.BRANCH_PREV.id to KeyEvent.KEYCODE_DPAD_LEFT,
                Action.BRANCH_NEXT.id to KeyEvent.KEYCODE_DPAD_RIGHT,
                Action.TOGGLE_UI_HIDE.id to KeyEvent.KEYCODE_BUTTON_L1
            )
        )
    )

    fun loadProfiles(context: Context): List<Profile> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_PROFILES, null)
        val parsed = if (raw.isNullOrBlank()) {
            emptyList()
        } else {
            runCatching {
                val arr = JSONArray(raw)
                buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val id = obj.optString("id").ifBlank { UUID.randomUUID().toString() }
                        val name = obj.optString("name").trim().ifBlank { "コントローラー ${i + 1}" }
                        val hoverEnabled = obj.optBoolean("hoverScrollEnabled", true)
                        val rawMode = obj.optString("hoverScrollMode", "")
                        val hoverMode = if (rawMode.isNotBlank()) {
                            HoverScrollMode.fromId(rawMode).id
                        } else {
                            if (hoverEnabled) HoverScrollMode.FOLLOW.id else HoverScrollMode.OFF.id
                        }
                        val hoverAxis = HoverScrollAxis.fromId(obj.optString("hoverScrollAxis", "")).id
                        val invertDir = obj.optBoolean("hoverInvertDirection", false)
                        val pointerCapture = obj.optBoolean("pointerCaptureEnabled", false)
                        val hoverSpeed = obj.optInt("hoverSpeedDp", 14).coerceIn(4, 32)
                        val scrollStep = obj.optInt("scrollStepPercent", 45).coerceIn(15, 90)
                        val bindObj = obj.optJSONObject("bindings")
                        val map = mutableMapOf<String, Int>()
                        if (bindObj != null) {
                            val keys = bindObj.keys()
                            while (keys.hasNext()) {
                                val k = keys.next()
                                val code = bindObj.optInt(k, KeyEvent.KEYCODE_UNKNOWN)
                                if (code != KeyEvent.KEYCODE_UNKNOWN && Action.fromId(k) != null) {
                                    map[k] = code
                                }
                            }
                        }
                        add(
                            Profile(
                                id = id,
                                name = name,
                                hoverScrollEnabled = hoverMode != HoverScrollMode.OFF.id,
                                hoverScrollMode = hoverMode,
                                hoverScrollAxis = hoverAxis,
                                hoverInvertDirection = invertDir,
                                pointerCaptureEnabled = pointerCapture,
                                hoverSpeedDp = hoverSpeed,
                                scrollStepPercent = scrollStep,
                                bindings = map
                            )
                        )
                    }
                }
            }.getOrDefault(emptyList())
        }
        if (parsed.isEmpty()) {
            val defaults = defaultProfiles()
            saveProfiles(context, defaults, defaults.first().id)
            return defaults
        }
        return parsed
    }

    fun activeProfile(context: Context): Profile {
        val profiles = loadProfiles(context)
        val activeId = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_PROFILE_ID, null)
        return profiles.firstOrNull { it.id == activeId } ?: profiles.first()
    }

    fun saveProfiles(context: Context, profiles: List<Profile>, activeId: String) {
        val list = if (profiles.isEmpty()) defaultProfiles() else profiles
        val selected = list.firstOrNull { it.id == activeId } ?: list.first()
        val arr = JSONArray()
        for (p in list) {
            val bindObj = JSONObject()
            for ((k, v) in p.bindings) {
                if (v != KeyEvent.KEYCODE_UNKNOWN) {
                    bindObj.put(k, v)
                }
            }
            arr.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put("hoverScrollEnabled", p.hoverMode() != HoverScrollMode.OFF)
                    put("hoverScrollMode", p.hoverMode().id)
                    put("hoverScrollAxis", p.scrollAxis().id)
                    put("hoverInvertDirection", p.hoverInvertDirection)
                    put("pointerCaptureEnabled", p.pointerCaptureEnabled)
                    put("hoverSpeedDp", p.hoverSpeedDp)
                    put("scrollStepPercent", p.scrollStepPercent)
                    put("bindings", bindObj)
                }
            )
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PROFILES, arr.toString())
            .putString(KEY_ACTIVE_PROFILE_ID, selected.id)
            .apply()
    }

    fun setActiveProfile(context: Context, profileId: String) {
        val profiles = loadProfiles(context)
        if (profiles.any { it.id == profileId }) {
            saveProfiles(context, profiles, profileId)
        }
    }

    fun updateProfile(context: Context, updated: Profile) {
        val profiles = loadProfiles(context)
        val normalized = updated.copy(
            hoverScrollEnabled = updated.hoverMode() != HoverScrollMode.OFF
        )
        val next = profiles.map { if (it.id == normalized.id) normalized else it }
        saveProfiles(context, next, activeProfile(context).id)
    }

    fun addProfile(context: Context, name: String): Profile {
        val profiles = loadProfiles(context).toMutableList()
        val created = Profile(
            id = UUID.randomUUID().toString(),
            name = name.trim().ifBlank { "コントローラー ${profiles.size + 1}" },
            hoverScrollEnabled = true,
            hoverScrollMode = HoverScrollMode.FOLLOW.id,
            hoverInvertDirection = false,
            hoverSpeedDp = 14,
            scrollStepPercent = 45,
            bindings = emptyMap()
        )
        profiles.add(created)
        saveProfiles(context, profiles, created.id)
        return created
    }

    fun deleteProfile(context: Context, profileId: String): Boolean {
        val profiles = loadProfiles(context)
        if (profiles.size <= 1) return false
        val remaining = profiles.filterNot { it.id == profileId }
        val activeId = activeProfile(context).id
        val nextActive = if (activeId == profileId) remaining.first().id else activeId
        saveProfiles(context, remaining, nextActive)
        return true
    }

    fun setBinding(context: Context, profileId: String, action: Action, keyCode: Int?) {
        val profiles = loadProfiles(context)
        val target = profiles.firstOrNull { it.id == profileId } ?: return
        val newMap = target.bindings.toMutableMap()
        if (keyCode == null || keyCode == KeyEvent.KEYCODE_UNKNOWN) {
            newMap.remove(action.id)
        } else {
            val existingOwners = newMap.filterValues { it == keyCode }.keys.toList()
            for (k in existingOwners) {
                newMap.remove(k)
            }
            newMap[action.id] = keyCode
        }
        updateProfile(context, target.copy(bindings = newMap))
    }

    fun keyCodeLabel(keyCode: Int?): String {
        if (keyCode == null || keyCode == KeyEvent.KEYCODE_UNKNOWN) return "未設定"
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> "音量＋"
            KeyEvent.KEYCODE_VOLUME_DOWN -> "音量－"
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "再生/一時停止"
            KeyEvent.KEYCODE_MEDIA_PLAY -> "再生"
            KeyEvent.KEYCODE_MEDIA_PAUSE -> "一時停止"
            KeyEvent.KEYCODE_MEDIA_NEXT -> "次へ (NEXT)"
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "前へ (PREV)"
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> "早送り"
            KeyEvent.KEYCODE_MEDIA_REWIND -> "巻き戻し"
            KeyEvent.KEYCODE_DPAD_UP -> "上キー (↑)"
            KeyEvent.KEYCODE_DPAD_DOWN -> "下キー (↓)"
            KeyEvent.KEYCODE_DPAD_LEFT -> "左キー (←)"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "右キー (→)"
            KeyEvent.KEYCODE_DPAD_CENTER -> "決定 (中央)"
            KeyEvent.KEYCODE_ENTER -> "Enter"
            KeyEvent.KEYCODE_SPACE -> "Space"
            KeyEvent.KEYCODE_BACK -> "戻る (BACK)"
            KeyEvent.KEYCODE_BUTTON_A -> "Aボタン"
            KeyEvent.KEYCODE_BUTTON_B -> "Bボタン"
            KeyEvent.KEYCODE_BUTTON_X -> "Xボタン"
            KeyEvent.KEYCODE_BUTTON_Y -> "Yボタン"
            KeyEvent.KEYCODE_BUTTON_L1 -> "L1ボタン"
            KeyEvent.KEYCODE_BUTTON_R1 -> "R1ボタン"
            KeyEvent.KEYCODE_BUTTON_L2 -> "L2ボタン"
            KeyEvent.KEYCODE_BUTTON_R2 -> "R2ボタン"
            KeyEvent.KEYCODE_BUTTON_START -> "START"
            KeyEvent.KEYCODE_BUTTON_SELECT -> "SELECT"
            KeyEvent.KEYCODE_PAGE_UP -> "Page Up"
            KeyEvent.KEYCODE_PAGE_DOWN -> "Page Down"
            else -> KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_")
        }
    }
}
