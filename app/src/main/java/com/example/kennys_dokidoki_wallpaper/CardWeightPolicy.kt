package com.example.kennys_dokidoki_wallpaper

import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * プロンプトカードのマスター定義（mainPrompt）を書き換えずに、
 * 選択中のカード単位で流動的な重み上書き（0.1刻み等）を適用・保存・復元するためのポリシー。
 *
 * 後方互換性の原則:
 * 1. overrideWeight が null のときは従来の Lv1/Lv2/Lv3 出力と 100% 同一の文字列を返す。
 * 2. LoRA カード（<lora:name:weight> を含む）に上書きが指定された場合は、
 *    括弧で二重囲みせず <lora:name:overrideWeight> の数値自体を直接差し替える。
 * 3. 通常カードに上書きが指定された場合は、単一の外側重み括弧 (body:w) があれば展開して
 *    (body:overrideWeight) へ綺麗に統一する（1.0 のときは素の body を出力）。
 * 4. 過去の生成画像（card_weight_overrides を持たない古い _index.json）からコピーする際も、
 *    parameters.prompt から当時の実効重み（LoRA重み・括弧重み）を自動推定して
 *    現在のマスターとの差分だけ非破壊オーバーライドとして復元する。
 */
object CardWeightPolicy {
    const val MIN_WEIGHT = 0.1
    const val MAX_WEIGHT = 3.0
    const val DEFAULT_STEP = 0.1

    private val LORA_TAG_REGEX = Regex(
        """<lora:([^:>]+)(?::([+-]?\d+(?:\.\d+)?))?>""",
        RegexOption.IGNORE_CASE
    )

    private val OUTER_WEIGHT_REGEX = Regex(
        """^\((.+):(\d+(?:\.\d+)?)\)$""",
        setOf(RegexOption.DOT_MATCHES_ALL)
    )

    fun sanitize(raw: Double?): Double? {
        if (raw == null || raw.isNaN() || raw.isInfinite() || raw <= 0.0) return null
        val clamped = raw.coerceIn(MIN_WEIGHT, MAX_WEIGHT)
        return (clamped * 100.0).roundToInt() / 100.0
    }

    fun formatWeight(weight: Double): String {
        val clean = sanitize(weight) ?: 1.0
        val rounded1 = (clean * 10.0).roundToInt() / 10.0
        return if (abs(clean - rounded1) < 0.005) {
            String.format(Locale.US, "%.1f", rounded1)
        } else {
            String.format(Locale.US, "%.2f", clean).trimEnd('0').trimEnd('.')
        }
    }

    fun hasLoraTag(mainPrompt: String): Boolean = LORA_TAG_REGEX.containsMatchIn(mainPrompt)

    /**
     * 外側全体が単一の `(body:weight)` で包まれている場合のみ `(body to weight)` を返す。
     * `(a:1.2), (b:1.3)` のように途中で括弧が閉じるケースは誤分解しない。
     */
    fun unwrapSingleWeightedGroup(text: String): Pair<String, Double>? {
        val trimmed = text.trim()
        if (!trimmed.startsWith("(") || !trimmed.endsWith(")")) return null
        var depth = 0
        for (i in trimmed.indices) {
            val ch = trimmed[i]
            if (ch == '\\' && i + 1 < trimmed.length) continue
            val prevEscaped = i > 0 && trimmed[i - 1] == '\\'
            if (!prevEscaped) {
                if (ch == '(') depth++
                else if (ch == ')') {
                    depth--
                    if (depth == 0 && i < trimmed.lastIndex) {
                        return null
                    }
                }
            }
        }
        if (depth != 0) return null
        val m = OUTER_WEIGHT_REGEX.matchEntire(trimmed) ?: return null
        val body = m.groupValues[1].trim()
        val weight = m.groupValues[2].toDoubleOrNull() ?: return null
        if (body.isEmpty() || weight <= 0.0) return null
        return body to weight
    }

    /** カードのマスター定義と選択レベルから、オーバーライド未設定時の基準重みを算出する。 */
    fun detectDefaultWeight(mainPrompt: String, level: Int): Double {
        val trimmed = mainPrompt.trim()
        val loraMatch = LORA_TAG_REGEX.find(trimmed)
        if (loraMatch != null) {
            val base = loraMatch.groupValues[2].toDoubleOrNull()?.takeIf { it > 0.0 } ?: 1.0
            return sanitize(base) ?: 1.0
        }
        val levelMult = when (level) {
            2 -> 1.2
            3 -> 1.6
            else -> 1.0
        }
        val unwrapped = unwrapSingleWeightedGroup(trimmed)
        if (unwrapped != null) {
            val eff = if (level <= 1) unwrapped.second else unwrapped.second * levelMult
            return sanitize(eff) ?: 1.0
        }
        return levelMult
    }

    /**
     * プロンプト文字列へ重みを適用する。
     * overrideWeight == null の場合は従来仕様（Lv1=そのまま, Lv2=:1.2, Lv3=:1.6）を完全維持する。
     */
    fun applyWeight(resolvedMain: String, level: Int, overrideWeight: Double?): String {
        val w = sanitize(overrideWeight)
        if (w == null) {
            return when (level) {
                2 -> "($resolvedMain:1.2)"
                3 -> "($resolvedMain:1.6)"
                else -> resolvedMain
            }
        }

        val trimmed = resolvedMain.trim()
        if (trimmed.isEmpty()) return resolvedMain

        val loraMatches = LORA_TAG_REGEX.findAll(trimmed).toList()
        if (loraMatches.isNotEmpty()) {
            val primaryBase = loraMatches.first().groupValues[2].toDoubleOrNull()?.takeIf { it > 0.0 } ?: 1.0
            val ratio = if (loraMatches.size > 1 && primaryBase > 0.0) w / primaryBase else null
            return LORA_TAG_REGEX.replace(trimmed) { mr ->
                val name = mr.groupValues[1]
                val orig = mr.groupValues[2].toDoubleOrNull()?.takeIf { it > 0.0 } ?: 1.0
                val nextW = if (ratio != null) sanitize(orig * ratio) ?: w else w
                "<lora:$name:${formatWeight(nextW)}>"
            }
        }

        val unwrapped = unwrapSingleWeightedGroup(trimmed)
        val coreBody = unwrapped?.first ?: trimmed
        return if (abs(w - 1.0) < 0.005) {
            coreBody
        } else {
            "($coreBody:${formatWeight(w)})"
        }
    }

    /**
     * 過去の生成画像の完成プロンプト（parameters.prompt）から、現在のマスター定義と
     * 異なっていた重みを自動抽出し、非破壊オーバーライドマップとして返す。
     */
    fun inferWeightOverridesFromPrompt(
        prompt: String?,
        cardStates: Map<String, Int>,
        roster: Collection<GeneratedImagePresetPolicy.InferableCard>
    ): Map<String, Double> {
        val rawPrompt = prompt?.trim().orEmpty()
        if (rawPrompt.isEmpty() || cardStates.isEmpty()) return emptyMap()

        val rosterById = roster.associateBy { it.id }
        val inferred = linkedMapOf<String, Double>()

        cardStates.forEach { (cardId, level) ->
            val card = rosterById[cardId] ?: return@forEach
            val main = card.mainPrompt.trim()
            if (main.isEmpty()) return@forEach

            // 1. LoRA カード: <lora:名前:数値> の当時値を検索
            val masterLora = LORA_TAG_REGEX.find(main)
            if (masterLora != null) {
                val loraName = masterLora.groupValues[1].trim()
                val masterW = masterLora.groupValues[2].toDoubleOrNull()?.takeIf { it > 0.0 } ?: 1.0
                if (loraName.isNotEmpty()) {
                    val promptLoraRegex = Regex(
                        """<lora:${Regex.escape(loraName)}:([+-]?\d+(?:\.\d+)?)>""",
                        RegexOption.IGNORE_CASE
                    )
                    val found = promptLoraRegex.find(rawPrompt)
                    val oldW = found?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let(::sanitize)
                    if (oldW != null && abs(oldW - masterW) >= 0.01) {
                        inferred[cardId] = oldW
                    }
                }
                return@forEach
            }

            // 2. 外側重み付きカード (body:masterW) の当時値を検索
            val unwrapped = unwrapSingleWeightedGroup(main)
            if (unwrapped != null) {
                val (coreBody, masterW) = unwrapped
                val pattern = Regex(
                    """\(${Regex.escape(coreBody)}\s*:\s*(\d+(?:\.\d+)?)\)"""
                )
                val found = pattern.find(rawPrompt)
                val oldW = found?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let(::sanitize)
                if (oldW != null && abs(oldW - masterW) >= 0.01) {
                    inferred[cardId] = oldW
                }
                return@forEach
            }

            // 3. 通常カード: (main:customW) で標準の Lv1/2/3 以外の数値が付いていれば復元
            val pattern = Regex("""\(${Regex.escape(main)}\s*:\s*(\d+(?:\.\d+)?)\)""")
            val found = pattern.find(rawPrompt)
            val oldW = found?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let(::sanitize)
            val expectedStd = when (level) {
                2 -> 1.2
                3 -> 1.6
                else -> 1.0
            }
            if (oldW != null && abs(oldW - expectedStd) >= 0.01) {
                inferred[cardId] = oldW
            }
        }
        return inferred
    }

    fun parseWeightMap(obj: JSONObject?): Map<String, Double> {
        if (obj == null) return emptyMap()
        val out = linkedMapOf<String, Double>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            if (id.isBlank()) continue
            val w = sanitize(obj.optDouble(id, Double.NaN))
            if (w != null) out[id] = w
        }
        return out
    }

    fun encodeWeightMap(map: Map<String, Double>): JSONObject {
        val obj = JSONObject()
        map.forEach { (id, raw) ->
            if (id.isBlank()) return@forEach
            val w = sanitize(raw) ?: return@forEach
            obj.put(id, w)
        }
        return obj
    }

    fun fingerprintMap(map: Map<String, Double>): String {
        if (map.isEmpty()) return ""
        return map.entries
            .mapNotNull { (id, raw) -> sanitize(raw)?.let { id to formatWeight(it) } }
            .sortedBy { it.first }
            .joinToString(";") { "${it.first}=${it.second}" }
    }
}
