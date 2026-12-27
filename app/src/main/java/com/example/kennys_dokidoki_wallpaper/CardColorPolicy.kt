package com.example.kennys_dokidoki_wallpaper

import org.json.JSONArray
import org.json.JSONObject

/**
 * 衣装などのプロンプトカードに対して、カードを増やさず色替え・複数色ランダムを適用するポリシー。
 *
 * 適用ルール（ハイブリッド方式）:
 * 1. プロンプト内に `{color}`（大文字小文字不問）がある場合は、選択色でピンポイント置換する。
 *    （`{sub_color}` / `{accent_color}` があればサブ色または同色で置換）
 * 2. `{color}` が無い既存カードは、肌・髪・目・背景などに掛かる色語句を避けつつ、
 *    衣装・小物側の既存色語句（`colorful`, `black`, `white`, `red` 等）をスマート置換する。
 * 3. 置換できる色語句も見つからない場合は、衣装カテゴリなら `({color} outfit, {color} clothes:1.2)`、
 *    それ以外なら `({color}:1.15)` を安全に補完する。
 */
object CardColorPolicy {
    const val MODE_NONE = "none"
    const val MODE_FIXED = "fixed"
    const val MODE_RANDOM_SELECTED = "random_selected"
    const val MODE_RANDOM_ALL = "random_all"

    const val TONE_NORMAL = "normal"
    const val TONE_VIVID = "vivid"
    const val TONE_PASTEL = "pastel"
    const val TONE_DARK = "dark"
    const val TONE_GLOSSY = "glossy"

    data class ColorPreset(
        val id: String,
        val label: String,
        val prompt: String,
        val hex: String
    )

    data class ColorConfig(
        val mode: String = MODE_NONE,
        val colors: List<String> = emptyList(),
        val tone: String = TONE_NORMAL
    ) {
        val isActive: Boolean
            get() = when (mode) {
                MODE_RANDOM_ALL -> true
                MODE_FIXED, MODE_RANDOM_SELECTED -> colors.any { it.isNotBlank() }
                else -> false
            }
    }

    val PRESETS: List<ColorPreset> = listOf(
        ColorPreset("red", "赤", "red", "#FF3B30"),
        ColorPreset("blue", "青", "blue", "#0A84FF"),
        ColorPreset("pink", "ピンク", "pink", "#FF69B4"),
        ColorPreset("purple", "紫", "purple", "#AF52DE"),
        ColorPreset("white", "白", "white", "#F5F5F7"),
        ColorPreset("black", "黒", "black", "#2C2C34"),
        ColorPreset("yellow", "黄", "yellow", "#FFD60A"),
        ColorPreset("green", "緑", "green", "#30D158"),
        ColorPreset("cyan", "水色", "light blue", "#5AC8FA"),
        ColorPreset("orange", "オレンジ", "orange", "#FF9F0A"),
        ColorPreset("gold", "金", "gold", "#E5B84B"),
        ColorPreset("silver", "銀", "silver", "#C0C5CE")
    )

    private val PRESET_BY_ID: Map<String, ColorPreset> = PRESETS.associateBy { it.id }

    private val JP_COLOR_MAP: Map<String, String> = mapOf(
        "赤" to "red",
        "あか" to "red",
        "深紅" to "crimson red",
        "ワインレッド" to "wine red",
        "青" to "blue",
        "あお" to "blue",
        "紺" to "navy blue",
        "ネイビー" to "navy blue",
        "水色" to "light blue",
        "みずいろ" to "light blue",
        "空色" to "sky blue",
        "ピンク" to "pink",
        "桃" to "pink",
        "桜色" to "pastel pink",
        "紫" to "purple",
        "むらさき" to "purple",
        "ラベンダー" to "lavender",
        "白" to "white",
        "しろ" to "white",
        "黒" to "black",
        "くろ" to "black",
        "黄" to "yellow",
        "黄色" to "yellow",
        "きいろ" to "yellow",
        "緑" to "green",
        "みどり" to "green",
        "エメラルド" to "emerald green",
        "エメラルドグリーン" to "emerald green",
        "ミント" to "mint green",
        "オレンジ" to "orange",
        "橙" to "orange",
        "茶" to "brown",
        "茶色" to "brown",
        "ベージュ" to "beige",
        "金" to "gold",
        "ゴールド" to "gold",
        "銀" to "silver",
        "シルバー" to "silver",
        "灰" to "gray",
        "グレー" to "gray",
        "虹" to "rainbow",
        "カラフル" to "colorful"
    )

    private val PLACEHOLDER_MAIN = Regex("""\{color\}""", RegexOption.IGNORE_CASE)
    private val PLACEHOLDER_SUB = Regex("""\{(?:sub_color|accent_color)\}""", RegexOption.IGNORE_CASE)

    // <lora:...> タグの内部は絶対に触らないための分割パターン
    private val LORA_OR_TEXT = Regex("""(<lora:[^>]+>)""", RegexOption.IGNORE_CASE)

    // 肌・髪・目・頬・背景・車などに掛かる色語句は保護しつつ、衣装側の色語句のみ置換する
    private val OUTFIT_COLOR_WORD = Regex(
        """\b(?:(?:light|dark|deep|bright|vivid|pastel|hot|neon|sky|navy|royal|crimson|ruby|emerald|mint|lime|baby|pale|glossy|shiny|matte|metallic)\s+)?""" +
            """(?:colorful|multicolored|multicolor|rainbow|red|blue|pink|purple|violet|magenta|white|black|yellow|green|orange|brown|cyan|aqua|turquoise|indigo|lavender|lilac|crimson|scarlet|maroon|burgundy|navy|beige|cream|ivory|gold|golden|silver|gray|grey|teal)\b""" +
            """(?!\s+(?:skin|complexion|hair|locks|ponytail|twintails|braids?|eyes?|irises?|pupils?|cheeks?|lips?|eyeshadow|lipstick|nails?|fingernails?|background|sky|clouds?|sun|moon|light|lighting|glow|car|hood|paint|body\s+paint|armpit|underarm|pubic)\b)""",
        RegexOption.IGNORE_CASE
    )

    fun sanitize(config: ColorConfig?): ColorConfig {
        if (config == null) return ColorConfig()
        val mode = when (config.mode.trim().lowercase()) {
            MODE_FIXED -> MODE_FIXED
            MODE_RANDOM_SELECTED -> MODE_RANDOM_SELECTED
            MODE_RANDOM_ALL -> MODE_RANDOM_ALL
            else -> MODE_NONE
        }
        val tone = when (config.tone.trim().lowercase()) {
            TONE_VIVID -> TONE_VIVID
            TONE_PASTEL -> TONE_PASTEL
            TONE_DARK -> TONE_DARK
            TONE_GLOSSY -> TONE_GLOSSY
            else -> TONE_NORMAL
        }
        val cleanedColors = config.colors
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if ((mode == MODE_FIXED || mode == MODE_RANDOM_SELECTED) && cleanedColors.isEmpty()) {
            return ColorConfig(MODE_NONE, emptyList(), tone)
        }
        return ColorConfig(mode = mode, colors = cleanedColors, tone = tone)
    }

    fun isCostumeLikeCategory(category: String): Boolean {
        val c = category.trim()
        return c.contains("衣装") ||
            c.contains("服") ||
            c.contains("水着") ||
            c.contains("コス") ||
            c.contains("靴") ||
            c.contains("下着") ||
            c.contains("アクセ")
    }

    fun resolveColorPhrase(colorToken: String, tone: String = TONE_NORMAL): String {
        val trimmed = colorToken.trim()
        if (trimmed.isEmpty()) return ""
        val base = PRESET_BY_ID[trimmed.lowercase()]?.prompt
            ?: JP_COLOR_MAP[trimmed]
            ?: trimmed
        val prefix = when (tone) {
            TONE_VIVID -> "vivid "
            TONE_PASTEL -> "pastel "
            TONE_DARK -> "dark "
            TONE_GLOSSY -> "shiny glossy "
            else -> ""
        }
        return if (prefix.isNotEmpty() && !base.lowercase().startsWith(prefix.trim())) {
            "$prefix$base"
        } else {
            base
        }
    }

    fun pickColorPhrase(config: ColorConfig?, pickIndex: (Int) -> Int): String? {
        val clean = sanitize(config)
        if (!clean.isActive) return null
        val chosenToken = when (clean.mode) {
            MODE_FIXED -> clean.colors.firstOrNull() ?: return null
            MODE_RANDOM_SELECTED -> {
                if (clean.colors.isEmpty()) return null
                clean.colors[pickIndex(clean.colors.size).coerceIn(0, clean.colors.lastIndex)]
            }
            MODE_RANDOM_ALL -> {
                PRESETS[pickIndex(PRESETS.size).coerceIn(0, PRESETS.lastIndex)].id
            }
            else -> return null
        }
        return resolveColorPhrase(chosenToken, clean.tone).takeIf { it.isNotBlank() }
    }

    fun applyColorToPrompt(
        mainPrompt: String,
        colorPhrase: String,
        category: String = ""
    ): String {
        val trimmedPrompt = mainPrompt.trim()
        val color = colorPhrase.trim()
        if (trimmedPrompt.isEmpty() || color.isEmpty()) return trimmedPrompt

        // 1. 明示的な {color} プレースホルダがあればピンポイント置換
        if (PLACEHOLDER_MAIN.containsMatchIn(trimmedPrompt) || PLACEHOLDER_SUB.containsMatchIn(trimmedPrompt)) {
            var replaced = PLACEHOLDER_MAIN.replace(trimmedPrompt, color)
            replaced = PLACEHOLDER_SUB.replace(replaced, color)
            return replaced
        }

        // 2. 既存カード向け: <lora:...> を保護しつつ衣装側の色語句をスマート置換
        var replacedCount = 0
        val out = StringBuilder(trimmedPrompt.length + 32)
        var lastEnd = 0
        for (match in LORA_OR_TEXT.findAll(trimmedPrompt)) {
            if (match.range.first > lastEnd) {
                val segment = trimmedPrompt.substring(lastEnd, match.range.first)
                val updated = OUTFIT_COLOR_WORD.replace(segment) {
                    replacedCount++
                    color
                }
                out.append(updated)
            }
            out.append(match.value)
            lastEnd = match.range.last + 1
        }
        if (lastEnd < trimmedPrompt.length) {
            val segment = trimmedPrompt.substring(lastEnd)
            val updated = OUTFIT_COLOR_WORD.replace(segment) {
                replacedCount++
                color
            }
            out.append(updated)
        }

        val result = out.toString().trim()
        if (replacedCount > 0) {
            return result
        }

        // 3. 色語句が見つからない場合は衣装限定の補助タグを安全に補完
        val suffix = if (isCostumeLikeCategory(category)) {
            "($color outfit, $color clothes:1.2)"
        } else {
            "($color:1.15)"
        }
        return "$result, $suffix"
    }

    fun applyToCard(
        mainPrompt: String,
        category: String,
        config: ColorConfig?,
        pickIndex: (Int) -> Int
    ): String {
        val colorPhrase = pickColorPhrase(config, pickIndex) ?: return mainPrompt
        return applyColorToPrompt(mainPrompt, colorPhrase, category)
    }

    fun toJsonObject(config: ColorConfig): JSONObject {
        val clean = sanitize(config)
        return JSONObject().apply {
            put("mode", clean.mode)
            put("tone", clean.tone)
            put("colors", JSONArray().also { arr -> clean.colors.forEach { arr.put(it) } })
        }
    }

    fun fromJsonObject(obj: JSONObject?): ColorConfig {
        if (obj == null) return ColorConfig()
        val mode = obj.optString("mode", MODE_NONE)
        val tone = obj.optString("tone", TONE_NORMAL)
        val arr = obj.optJSONArray("colors")
        val colors = buildList {
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i).trim()
                    if (v.isNotEmpty()) add(v)
                }
            }
        }
        return sanitize(ColorConfig(mode = mode, colors = colors, tone = tone))
    }

    fun parseConfigMap(obj: JSONObject?): Map<String, ColorConfig> {
        if (obj == null) return emptyMap()
        val result = linkedMapOf<String, ColorConfig>()
        obj.keys().forEach { id ->
            val key = id.trim()
            if (key.isEmpty()) return@forEach
            val cfg = fromJsonObject(obj.optJSONObject(id))
            if (cfg.isActive) {
                result[key] = cfg
            }
        }
        return result
    }

    fun encodeConfigMap(map: Map<String, ColorConfig>): JSONObject {
        val out = JSONObject()
        map.forEach { (id, cfg) ->
            val clean = sanitize(cfg)
            if (id.isNotBlank() && clean.isActive) {
                out.put(id, toJsonObject(clean))
            }
        }
        return out
    }

    fun fingerprintMap(map: Map<String, ColorConfig>): String {
        return map.entries
            .filter { it.value.isActive }
            .sortedBy { it.key }
            .joinToString(";") { (id, cfg) ->
                val clean = sanitize(cfg)
                "$id=${clean.mode}:${clean.tone}:${clean.colors.joinToString("|")}"
            }
    }

    fun presetsToJsonArray(): JSONArray {
        return JSONArray().also { arr ->
            PRESETS.forEach { p ->
                arr.put(JSONObject().apply {
                    put("id", p.id)
                    put("label", p.label)
                    put("prompt", p.prompt)
                    put("hex", p.hex)
                })
            }
        }
    }
}
