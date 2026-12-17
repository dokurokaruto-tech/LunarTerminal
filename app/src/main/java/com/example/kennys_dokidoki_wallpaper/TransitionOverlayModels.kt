package com.example.kennys_dokidoki_wallpaper

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

enum class TransitionTriggerType(val wireName: String, val label: String) {
    FEATURE_LAUNCH("feature_launch", "機能起動"),
    UI_ACTION("ui_action", "UI操作"),
    LIFECYCLE("lifecycle", "ライフサイクル"),
    MANUAL("manual", "手動");

    companion object {
        fun fromWire(value: String?): TransitionTriggerType {
            val clean = value?.trim()?.lowercase(Locale.US).orEmpty()
            return entries.firstOrNull { it.wireName == clean || it.name.lowercase(Locale.US) == clean }
                ?: MANUAL
        }
    }
}

enum class TransitionDismissPolicy(val wireName: String, val label: String) {
    ANIMATION_END("animation_end", "アニメ終了"),
    TARGET_READY("target_ready", "準備完了時"),
    MIN_DURATION("min_duration", "最小時間後"),
    TIMEOUT_ONLY("timeout_only", "タイムアウトまで");

    companion object {
        fun fromWire(value: String?): TransitionDismissPolicy {
            val clean = value?.trim()?.lowercase(Locale.US).orEmpty()
            return entries.firstOrNull { it.wireName == clean || it.name.lowercase(Locale.US) == clean }
                ?: ANIMATION_END
        }
    }
}

enum class TransitionFallbackPolicy(val wireName: String, val label: String) {
    SKIP("skip", "素通り（再生しない）"),
    PROCEDURAL("procedural", "軽量ベクター演出で代替");

    companion object {
        fun fromWire(value: String?): TransitionFallbackPolicy {
            val clean = value?.trim()?.lowercase(Locale.US).orEmpty()
            return entries.firstOrNull { it.wireName == clean || it.name.lowercase(Locale.US) == clean }
                ?: SKIP
        }
    }
}

data class TransitionTriggerSpec(
    val type: TransitionTriggerType,
    val target: String
) {
    fun matches(eventType: TransitionTriggerType, eventTarget: String): Boolean {
        if (type != eventType) return false
        val ruleTarget = target.trim().lowercase(Locale.US)
        val actualTarget = eventTarget.trim().lowercase(Locale.US)
        if (ruleTarget.isEmpty() || ruleTarget == "*") return true
        return ruleTarget == actualTarget
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("type", type.wireName)
        put("target", target)
    }

    companion object {
        fun fromJson(obj: JSONObject?): TransitionTriggerSpec {
            if (obj == null) return TransitionTriggerSpec(TransitionTriggerType.MANUAL, "")
            return TransitionTriggerSpec(
                type = TransitionTriggerType.fromWire(obj.optString("type", "manual")),
                target = obj.optString("target", "").trim()
            )
        }
    }
}

data class TransitionLoopRange(
    val startFrame: Int,
    val endFrame: Int
) {
    val isValid: Boolean
        get() = startFrame >= 0 && endFrame > startFrame

    fun toJson(): JSONArray = JSONArray().apply {
        put(startFrame)
        put(endFrame)
    }

    companion object {
        fun fromJson(arr: JSONArray?): TransitionLoopRange? {
            if (arr == null || arr.length() < 2) return null
            val s = arr.optInt(0, -1)
            val e = arr.optInt(1, -1)
            val range = TransitionLoopRange(s, e)
            return if (range.isValid) range else null
        }
    }
}

data class TransitionOverlayRule(
    val id: String,
    val label: String = "",
    val enabled: Boolean = true,
    val trigger: TransitionTriggerSpec,
    val animation: String,
    val loopRange: TransitionLoopRange? = null,
    val minDurationMs: Long = 450L,
    val timeoutMs: Long = 2600L,
    val dismissPolicy: TransitionDismissPolicy = TransitionDismissPolicy.ANIMATION_END,
    val blockInput: Boolean = true,
    val priority: Int = 50,
    val cooldownMs: Long = 500L,
    val fallback: TransitionFallbackPolicy = TransitionFallbackPolicy.SKIP
) {
    fun displayName(): String = label.trim().ifEmpty { id }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("label", label)
        put("enabled", enabled)
        put("trigger", trigger.toJson())
        put("animation", animation)
        if (loopRange != null && loopRange.isValid) {
            put("loopRange", loopRange.toJson())
        } else {
            put("loopRange", JSONObject.NULL)
        }
        put("minDurationMs", minDurationMs.coerceAtLeast(0L))
        put("timeoutMs", timeoutMs.coerceAtLeast(250L))
        put("dismissPolicy", dismissPolicy.wireName)
        put("blockInput", blockInput)
        put("priority", priority)
        put("cooldown", cooldownMs.coerceAtLeast(0L))
        put("fallback", fallback.wireName)
    }

    companion object {
        fun fromJson(obj: JSONObject): TransitionOverlayRule? {
            val id = obj.optString("id", "").trim()
            val animation = obj.optString("animation", "").trim()
            if (id.isEmpty() || animation.isEmpty()) return null
            val cooldown = if (obj.has("cooldown")) {
                obj.optLong("cooldown", 500L)
            } else {
                obj.optLong("cooldownMs", 500L)
            }
            return TransitionOverlayRule(
                id = id,
                label = obj.optString("label", "").trim(),
                enabled = obj.optBoolean("enabled", true),
                trigger = TransitionTriggerSpec.fromJson(obj.optJSONObject("trigger")),
                animation = animation,
                loopRange = TransitionLoopRange.fromJson(obj.optJSONArray("loopRange")),
                minDurationMs = obj.optLong("minDurationMs", 450L).coerceAtLeast(0L),
                timeoutMs = obj.optLong("timeoutMs", 2600L).coerceAtLeast(250L),
                dismissPolicy = TransitionDismissPolicy.fromWire(obj.optString("dismissPolicy", "animation_end")),
                blockInput = obj.optBoolean("blockInput", true),
                priority = obj.optInt("priority", 50),
                cooldownMs = cooldown.coerceAtLeast(0L),
                fallback = TransitionFallbackPolicy.fromWire(obj.optString("fallback", "skip"))
            )
        }
    }
}

data class TransitionOverlayConfig(
    val globalEnabled: Boolean = true,
    val assetThemeId: String = DEFAULT_ASSET_THEME_ID,
    val rules: List<TransitionOverlayRule> = defaultDemoRules()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("schemaVersion", 1)
        put("globalEnabled", globalEnabled)
        put("assetThemeId", assetThemeId)
        val arr = JSONArray()
        rules.forEach { arr.put(it.toJson()) }
        put("rules", arr)
    }

    companion object {
        const val DEFAULT_ASSET_THEME_ID = "live2d_vivid_wave"

        const val ANIM_SHUTTER_0 = "shutter0"
        const val ANIM_SHUTTER_1 = "shutter1"
        const val ANIM_SHUTTER_2 = "shutter2"
        const val ANIM_SHUTTER_3 = "shutter3"

        val KNOWN_ANIMATIONS: List<Pair<String, String>> = listOf(
            ANIM_SHUTTER_1 to "Shutter 1（ダーク絵＋装飾）",
            ANIM_SHUTTER_2 to "Shutter 2（白絵＋装飾）",
            ANIM_SHUTTER_0 to "Shutter 0（ピンク斜め帯遷移）",
            ANIM_SHUTTER_3 to "Shutter 3（ピンクワイプ高速）"
        )

        const val TARGET_HOME_AI_CHAT_GESTURE = "home_ai_chat_gesture"
        const val TARGET_MENU_ICON_TAP = "menu_icon_tap"
        const val TARGET_SCREEN_LOAD_START = "screen_load_start"
        const val TARGET_FEATURE_AI_CHAT = "ai_chat"
        const val TARGET_FEATURE_SETTINGS = "settings"
        const val TARGET_FEATURE_THEME_SWITCH = "theme_switch"

        val KNOWN_TRIGGERS: List<Triple<TransitionTriggerType, String, String>> = listOf(
            Triple(TransitionTriggerType.UI_ACTION, TARGET_HOME_AI_CHAT_GESTURE, "ホーム: AIチャット起動ジェスチャー"),
            Triple(TransitionTriggerType.UI_ACTION, TARGET_MENU_ICON_TAP, "メニュー: 各アイコンタップ"),
            Triple(TransitionTriggerType.LIFECYCLE, TARGET_SCREEN_LOAD_START, "ライフサイクル: 画面ロード開始"),
            Triple(TransitionTriggerType.FEATURE_LAUNCH, TARGET_FEATURE_AI_CHAT, "機能起動: AIチャット"),
            Triple(TransitionTriggerType.FEATURE_LAUNCH, TARGET_FEATURE_SETTINGS, "機能起動: 設定画面"),
            Triple(TransitionTriggerType.FEATURE_LAUNCH, TARGET_FEATURE_THEME_SWITCH, "機能起動: テーマ切替"),
            Triple(TransitionTriggerType.MANUAL, "manual_test", "手動テスト")
        )

        fun defaultDemoRules(): List<TransitionOverlayRule> = listOf(
            TransitionOverlayRule(
                id = "demo_home_ai_chat_gesture",
                label = "ホーム AIチャット起動ジェスチャー",
                enabled = true,
                trigger = TransitionTriggerSpec(
                    type = TransitionTriggerType.UI_ACTION,
                    target = TARGET_HOME_AI_CHAT_GESTURE
                ),
                animation = ANIM_SHUTTER_1,
                loopRange = TransitionLoopRange(90, 210),
                minDurationMs = 650L,
                timeoutMs = 2600L,
                dismissPolicy = TransitionDismissPolicy.TARGET_READY,
                blockInput = true,
                priority = 90,
                cooldownMs = 800L,
                fallback = TransitionFallbackPolicy.SKIP
            ),
            TransitionOverlayRule(
                id = "demo_menu_icon_tap",
                label = "メニュー各アイコンタップ",
                enabled = true,
                trigger = TransitionTriggerSpec(
                    type = TransitionTriggerType.UI_ACTION,
                    target = TARGET_MENU_ICON_TAP
                ),
                animation = ANIM_SHUTTER_0,
                loopRange = TransitionLoopRange(66, 201),
                minDurationMs = 420L,
                timeoutMs = 1800L,
                dismissPolicy = TransitionDismissPolicy.ANIMATION_END,
                blockInput = true,
                priority = 70,
                cooldownMs = 350L,
                fallback = TransitionFallbackPolicy.SKIP
            ),
            TransitionOverlayRule(
                id = "demo_screen_load_start",
                label = "画面ロード開始",
                enabled = true,
                trigger = TransitionTriggerSpec(
                    type = TransitionTriggerType.LIFECYCLE,
                    target = TARGET_SCREEN_LOAD_START
                ),
                animation = ANIM_SHUTTER_2,
                loopRange = TransitionLoopRange(90, 210),
                minDurationMs = 480L,
                timeoutMs = 2200L,
                dismissPolicy = TransitionDismissPolicy.TARGET_READY,
                blockInput = false,
                priority = 50,
                cooldownMs = 1200L,
                fallback = TransitionFallbackPolicy.SKIP
            ),
            TransitionOverlayRule(
                id = "demo_feature_ai_chat",
                label = "AIチャット起動",
                enabled = true,
                trigger = TransitionTriggerSpec(
                    type = TransitionTriggerType.FEATURE_LAUNCH,
                    target = TARGET_FEATURE_AI_CHAT
                ),
                animation = ANIM_SHUTTER_1,
                loopRange = TransitionLoopRange(90, 210),
                minDurationMs = 550L,
                timeoutMs = 2400L,
                dismissPolicy = TransitionDismissPolicy.TARGET_READY,
                blockInput = true,
                priority = 85,
                cooldownMs = 800L,
                fallback = TransitionFallbackPolicy.SKIP
            ),
            TransitionOverlayRule(
                id = "demo_theme_switch",
                label = "テーマ切替",
                enabled = true,
                trigger = TransitionTriggerSpec(
                    type = TransitionTriggerType.FEATURE_LAUNCH,
                    target = TARGET_FEATURE_THEME_SWITCH
                ),
                animation = ANIM_SHUTTER_3,
                loopRange = TransitionLoopRange(66, 180),
                minDurationMs = 450L,
                timeoutMs = 1800L,
                dismissPolicy = TransitionDismissPolicy.ANIMATION_END,
                blockInput = true,
                priority = 80,
                cooldownMs = 600L,
                fallback = TransitionFallbackPolicy.SKIP
            )
        )

        fun fromJsonString(raw: String?): TransitionOverlayConfig {
            if (raw.isNullOrBlank()) return TransitionOverlayConfig()
            return runCatching {
                val root = JSONObject(raw)
                val globalEnabled = root.optBoolean("globalEnabled", true)
                val assetThemeId = root.optString("assetThemeId", DEFAULT_ASSET_THEME_ID)
                    .trim()
                    .ifEmpty { DEFAULT_ASSET_THEME_ID }
                val rulesArr = root.optJSONArray("rules")
                val rules = if (rulesArr != null) {
                    buildList {
                        for (i in 0 until rulesArr.length()) {
                            val obj = rulesArr.optJSONObject(i) ?: continue
                            TransitionOverlayRule.fromJson(obj)?.let { add(it) }
                        }
                    }
                } else {
                    defaultDemoRules()
                }
                TransitionOverlayConfig(
                    globalEnabled = globalEnabled,
                    assetThemeId = assetThemeId,
                    rules = rules
                )
            }.getOrElse { TransitionOverlayConfig() }
        }
    }
}

/**
 * Pure Kotlin rule-matching & dismiss-condition engine for full-screen transition overlays.
 * Kept Android-free so every policy can be verified by JVM unit tests.
 */
internal class TransitionOverlayRuleEngine {

    private val lastFiredAtByRuleId = mutableMapOf<String, Long>()

    fun matchRule(
        config: TransitionOverlayConfig,
        eventType: TransitionTriggerType,
        eventTarget: String,
        nowMs: Long
    ): TransitionOverlayRule? {
        if (!config.globalEnabled) return null
        val candidates = config.rules
            .asSequence()
            .filter { it.enabled && it.trigger.matches(eventType, eventTarget) }
            .filter { rule ->
                val last = lastFiredAtByRuleId[rule.id]
                last == null || rule.cooldownMs <= 0L || (nowMs - last) >= rule.cooldownMs
            }
            .sortedByDescending { it.priority }
            .toList()
        return candidates.firstOrNull()
    }

    fun recordFired(ruleId: String, nowMs: Long) {
        lastFiredAtByRuleId[ruleId] = nowMs
    }

    fun resetCooldowns() {
        lastFiredAtByRuleId.clear()
    }

    companion object {
        fun shouldDismiss(
            policy: TransitionDismissPolicy,
            elapsedMs: Long,
            minDurationMs: Long,
            timeoutMs: Long,
            animationFinished: Boolean,
            targetReady: Boolean
        ): Boolean {
            if (elapsedMs >= timeoutMs) return true
            if (elapsedMs < minDurationMs) return false
            return when (policy) {
                TransitionDismissPolicy.ANIMATION_END -> animationFinished
                TransitionDismissPolicy.TARGET_READY -> targetReady || animationFinished
                TransitionDismissPolicy.MIN_DURATION -> true
                TransitionDismissPolicy.TIMEOUT_ONLY -> false
            }
        }
    }
}
