package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 画風レンズ (Style Lens) メタデータ抽出器。
 * AIキャラチャット用の意味タグ (entry.tags) を一切汚染せず、
 * 生成プロンプト (GeneratedImageDraftStore / PNG parameters チャンク) および
 * PromptCardManager の「Lora(画風)」カード定義から画風LoRAと強度を自動抽出する。
 */
internal object StyleLookExtractor {

    const val STANDARD_LOOK_KEY = "__STANDARD__"
    const val STANDARD_LOOK_LABEL = "標準画風"

    private const val PNG_SIG_LEN = 8
    private const val MAX_TEXT_CHUNK_BYTES = 128 * 1024
    private const val CHUNK_TEXT = "tEXt"
    private const val CHUNK_ITXT = "iTXt"
    private const val CHUNK_IEND = "IEND"
    private const val KEY_PARAMETERS = "parameters"

    private val LORA_REGEX = Regex("""<lora:([^:>]+)(?::\s*(-?\d+(?:\.\d+)?))?(?::[^>]+)?>""", RegexOption.IGNORE_CASE)
    private val NON_STYLE_NAME_REGEX = Regex(
        """(?i)(?:slider|bust|breast|chest|muscle|skinny|chubby|body|tall|short|height|weight|age_slider|detail_tweaker_char)""",
        RegexOption.IGNORE_CASE
    )
    private val pngParamsCache = ConcurrentHashMap<String, String>()

    data class StyleLoraHit(
        val key: String,
        val label: String,
        val weight: Double
    )

    data class ImageStyleLook(
        val styleLoras: List<StyleLoraHit>,
        val lookKey: String,
        val lookLabel: String,
        val maxWeight: Double
    )

    data class StyleCatalogItem(
        val key: String,
        val label: String,
        val count: Int,
        val avgWeight: Double
    )

    data class LookCatalogItem(
        val key: String,
        val label: String,
        val count: Int
    )

    data class LibraryStyleResult(
        val byIndex: List<ImageStyleLook>,
        val styleCatalog: List<StyleCatalogItem>,
        val lookCatalog: List<LookCatalogItem>
    )

    private data class CardStyleIndex(
        val styleLabelByKey: Map<String, String>,
        val excludedKeys: Set<String>,
        val styleHitByCardId: Map<String, List<StyleLoraHit>>
    )

    fun analyzeLibrary(context: Context, entries: List<ImageEntry>): LibraryStyleResult {
        val app = context.applicationContext
        if (PromptCardManager.promptCards.isEmpty()) {
            PromptCardManager.loadCards(app)
        }
        val cardIndex = buildCardStyleIndex(PromptCardManager.promptCards)

        val styleCounts = LinkedHashMap<String, Int>()
        val styleWeightSums = LinkedHashMap<String, Double>()
        val styleLabels = LinkedHashMap<String, String>()
        val lookCounts = LinkedHashMap<String, Int>()
        val lookLabels = LinkedHashMap<String, String>()

        val perImage = ArrayList<ImageStyleLook>(entries.size)

        for (entry in entries) {
            val look = extractForEntry(app, entry, cardIndex)
            perImage.add(look)

            for (hit in look.styleLoras) {
                styleCounts[hit.key] = (styleCounts[hit.key] ?: 0) + 1
                styleWeightSums[hit.key] = (styleWeightSums[hit.key] ?: 0.0) + abs(hit.weight)
                if (!styleLabels.containsKey(hit.key)) {
                    styleLabels[hit.key] = hit.label
                }
            }

            lookCounts[look.lookKey] = (lookCounts[look.lookKey] ?: 0) + 1
            if (!lookLabels.containsKey(look.lookKey)) {
                lookLabels[look.lookKey] = look.lookLabel
            }
        }

        val styleCatalog = styleCounts.entries
            .map { (key, count) ->
                val avg = ((styleWeightSums[key] ?: 0.0) / count.coerceAtLeast(1) * 100.0).roundToInt() / 100.0
                StyleCatalogItem(
                    key = key,
                    label = styleLabels[key] ?: prettifyLoraName(key),
                    count = count,
                    avgWeight = avg
                )
            }
            .sortedWith(compareByDescending<StyleCatalogItem> { it.count }.thenBy { it.label })

        val lookCatalog = lookCounts.entries
            .map { (key, count) ->
                LookCatalogItem(
                    key = key,
                    label = lookLabels[key] ?: STANDARD_LOOK_LABEL,
                    count = count
                )
            }
            .sortedWith(
                compareBy<LookCatalogItem> { if (it.key == STANDARD_LOOK_KEY) 1 else 0 }
                    .thenByDescending { it.count }
                    .thenBy { it.label }
            )

        return LibraryStyleResult(
            byIndex = perImage,
            styleCatalog = styleCatalog,
            lookCatalog = lookCatalog
        )
    }

    private fun buildCardStyleIndex(cards: List<PromptCard>): CardStyleIndex {
        val styleLabelByKey = LinkedHashMap<String, String>()
        val excludedKeys = HashSet<String>()
        val styleHitByCardId = LinkedHashMap<String, List<StyleLoraHit>>()

        for (card in cards) {
            val cat = card.category.trim()
            val catLower = cat.lowercase(Locale.ROOT)
            val loras = parseLorasFromText(card.mainPrompt)
            if (loras.isEmpty()) continue

            val isCharOrBody = cat.contains("キャラ") ||
                catLower.contains("character") ||
                cat.contains("体形") ||
                cat.contains("体型") ||
                catLower.contains("body")

            val isStyleCategory = !isCharOrBody && (
                cat.contains("画風") ||
                    catLower.contains("style") ||
                    catLower.startsWith("lora")
                )

            if (isCharOrBody) {
                loras.forEach { (k, _) -> excludedKeys.add(k) }
            } else if (isStyleCategory) {
                val cleanLabel = card.label.trim().ifEmpty { prettifyLoraName(loras.first().first) }
                val cardHits = mutableListOf<StyleLoraHit>()
                for ((normKey, weight) in loras) {
                    if (!styleLabelByKey.containsKey(normKey)) {
                        styleLabelByKey[normKey] = cleanLabel
                    }
                    cardHits.add(StyleLoraHit(normKey, styleLabelByKey[normKey] ?: cleanLabel, roundWeight(weight)))
                }
                if (card.id.isNotBlank() && cardHits.isNotEmpty()) {
                    styleHitByCardId[card.id] = cardHits
                }
            }
        }

        // もし同じ LoRA がスタイル側にも登録されていたらスタイル側を優先
        excludedKeys.removeAll(styleLabelByKey.keys)

        return CardStyleIndex(
            styleLabelByKey = styleLabelByKey,
            excludedKeys = excludedKeys,
            styleHitByCardId = styleHitByCardId
        )
    }

    private fun extractForEntry(
        context: Context,
        entry: ImageEntry,
        cardIndex: CardStyleIndex
    ): ImageStyleLook {
        val draft = runCatching {
            GeneratedImageDraftStore.get(context, GeneratedImageDraftStore.keyFor(entry.uri))
        }.getOrNull()

        val hitsByKey = LinkedHashMap<String, StyleLoraHit>()

        // 1. DraftStore の保存プロンプトから LoRA を抽出 (WebP / PNG 共通)
        val draftPrompt = draft?.prompt
        if (!draftPrompt.isNullOrBlank()) {
            collectStyleHitsFromPrompt(draftPrompt, cardIndex, hitsByKey)
        }

        // 2. プロンプトが空または LoRA 未記録の場合、DraftStore の cardStates (選択カードID) を参照
        if (hitsByKey.isEmpty() && draft != null && draft.cardStates.isNotEmpty()) {
            for ((cardId, level) in draft.cardStates) {
                if (level <= 0) continue
                val cardHits = cardIndex.styleHitByCardId[cardId] ?: continue
                for (hit in cardHits) {
                    val existing = hitsByKey[hit.key]
                    if (existing == null || abs(hit.weight) > abs(existing.weight)) {
                        hitsByKey[hit.key] = hit
                    }
                }
            }
        }

        // 3. それでも未取得なら PNG の parameters チャンクをメモリキャッシュ付きでフォールバック読取
        if (hitsByKey.isEmpty()) {
            val pngParams = readCachedPngParameters(context, entry)
            if (pngParams.isNotEmpty()) {
                collectStyleHitsFromPrompt(pngParams, cardIndex, hitsByKey)
            }
        }

        if (hitsByKey.isEmpty()) {
            return ImageStyleLook(
                styleLoras = emptyList(),
                lookKey = STANDARD_LOOK_KEY,
                lookLabel = STANDARD_LOOK_LABEL,
                maxWeight = 0.0
            )
        }

        val sortedHits = hitsByKey.values.sortedWith(
            compareByDescending<StyleLoraHit> { abs(it.weight) }.thenBy { it.label }
        )

        val lookKey = if (sortedHits.size == 1) {
            sortedHits[0].key
        } else {
            sortedHits.map { it.key }.sorted().joinToString("+")
        }

        val lookLabel = when (sortedHits.size) {
            1 -> sortedHits[0].label
            2 -> "${sortedHits[0].label} × ${sortedHits[1].label}"
            else -> "${sortedHits[0].label} × ${sortedHits[1].label} +${sortedHits.size - 2}"
        }

        val maxWeight = sortedHits.maxOfOrNull { abs(it.weight) } ?: 0.0
        return ImageStyleLook(
            styleLoras = sortedHits,
            lookKey = lookKey,
            lookLabel = lookLabel,
            maxWeight = roundWeight(maxWeight)
        )
    }

    private fun collectStyleHitsFromPrompt(
        promptText: String,
        cardIndex: CardStyleIndex,
        out: MutableMap<String, StyleLoraHit>
    ) {
        val positivePart = promptText.substringBefore("\nNegative prompt:")
            .substringBefore("\nSteps:")
        val parsed = parseLorasFromText(positivePart)
        for ((normKey, weight) in parsed) {
            if (cardIndex.excludedKeys.contains(normKey)) continue
            val mappedLabel = cardIndex.styleLabelByKey[normKey]
            if (mappedLabel == null && NON_STYLE_NAME_REGEX.containsMatchIn(normKey)) {
                continue
            }
            val label = mappedLabel ?: prettifyLoraName(normKey)
            val rounded = roundWeight(weight)
            val existing = out[normKey]
            if (existing == null || abs(rounded) > abs(existing.weight)) {
                out[normKey] = StyleLoraHit(normKey, label, rounded)
            }
        }
    }

    private fun parseLorasFromText(text: String): List<Pair<String, Double>> {
        if (text.isBlank() || !text.contains("<lora:", ignoreCase = true)) {
            return emptyList()
        }
        val list = mutableListOf<Pair<String, Double>>()
        for (match in LORA_REGEX.findAll(text)) {
            val rawName = match.groupValues.getOrNull(1)?.trim().orEmpty()
            if (rawName.isEmpty()) continue
            val normKey = normalizeLoraKey(rawName)
            if (normKey.isEmpty()) continue
            val w = match.groupValues.getOrNull(2)?.toDoubleOrNull() ?: 1.0
            list.add(normKey to w)
        }
        return list
    }

    private fun normalizeLoraKey(rawName: String): String {
        val trimmed = rawName.trim()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .removeSuffix(".safetensors")
            .removeSuffix(".pt")
            .removeSuffix(".ckpt")
        return trimmed.lowercase(Locale.ROOT)
    }

    private fun prettifyLoraName(normKey: String): String {
        val cleaned = normKey
            .replace('_', ' ')
            .replace('-', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (cleaned.isEmpty()) return normKey
        return cleaned.split(' ').joinToString(" ") { token ->
            token.replaceFirstChar { ch ->
                if (ch.isLowerCase()) ch.titlecase(Locale.ROOT) else ch.toString()
            }
        }
    }

    private fun roundWeight(w: Double): Double = (w * 100.0).roundToInt() / 100.0

    private fun readCachedPngParameters(context: Context, entry: ImageEntry): String {
        val uriStr = entry.uri.toString()
        val cacheKey = "$uriStr|${entry.updatedAtMs}"
        pngParamsCache[cacheKey]?.let { return it }

        val extracted = runCatching {
            val uri = entry.uri
            when {
                uri.scheme.equals("file", ignoreCase = true) -> {
                    val path = uri.path ?: return@runCatching ""
                    if (!path.endsWith(".png", ignoreCase = true)) return@runCatching ""
                    val file = File(path)
                    if (!file.isFile || file.length() < PNG_SIG_LEN) return@runCatching ""
                    FileInputStream(file).buffered().use { readParametersText(it) }.orEmpty()
                }
                uri.scheme.equals("content", ignoreCase = true) -> {
                    val lower = uriStr.lowercase(Locale.ROOT)
                    if (lower.endsWith(".webp") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
                        return@runCatching ""
                    }
                    context.contentResolver.openInputStream(uri)?.buffered()?.use {
                        readParametersText(it)
                    }.orEmpty()
                }
                else -> ""
            }
        }.getOrDefault("")

        pngParamsCache[cacheKey] = extracted
        return extracted
    }

    private fun readParametersText(input: InputStream): String? {
        val dis = DataInputStream(input)
        val sig = ByteArray(PNG_SIG_LEN)
        if (!readFully(dis, sig)) return null
        if (sig[0] != 0x89.toByte() || sig[1] != 0x50.toByte() || sig[2] != 0x4E.toByte() || sig[3] != 0x47.toByte()) {
            return null
        }
        val typeBuf = ByteArray(4)
        while (true) {
            val len = runCatching { dis.readInt() }.getOrNull() ?: break
            if (len < 0 || !readFully(dis, typeBuf)) break
            val type = String(typeBuf, Charsets.US_ASCII)
            if (type == CHUNK_IEND) break
            if ((type == CHUNK_TEXT || type == CHUNK_ITXT) && len in 1..MAX_TEXT_CHUNK_BYTES) {
                val data = ByteArray(len)
                if (!readFully(dis, data)) break
                skipBytes(dis, 4L) // CRC
                val extracted = parseTextChunk(type, data)
                if (extracted != null) return extracted
            } else {
                skipBytes(dis, len.toLong() + 4L)
            }
        }
        return null
    }

    private fun parseTextChunk(type: String, data: ByteArray): String? {
        val nullIdx = data.indexOf(0.toByte())
        if (nullIdx <= 0) return null
        val key = String(data, 0, nullIdx, Charsets.ISO_8859_1)
        if (!key.equals(KEY_PARAMETERS, ignoreCase = true)) return null
        return if (type == CHUNK_TEXT) {
            String(data, nullIdx + 1, data.size - nullIdx - 1, Charsets.ISO_8859_1)
        } else {
            var pos = nullIdx + 1
            if (pos + 2 > data.size) return null
            val compressionFlag = data[pos].toInt()
            pos += 2 // compression flag + method
            if (compressionFlag != 0) return null
            while (pos < data.size && data[pos] != 0.toByte()) pos++
            pos++ // null after language tag
            while (pos < data.size && data[pos] != 0.toByte()) pos++
            pos++ // null after translated keyword
            if (pos >= data.size) return null
            String(data, pos, data.size - pos, Charsets.UTF_8)
        }
    }

    private fun readFully(dis: DataInputStream, buf: ByteArray): Boolean {
        return runCatching {
            dis.readFully(buf)
            true
        }.getOrDefault(false)
    }

    private fun skipBytes(dis: DataInputStream, count: Long) {
        var remaining = count
        while (remaining > 0) {
            val skipped = runCatching { dis.skip(remaining) }.getOrDefault(0L)
            if (skipped <= 0) {
                val b = runCatching { dis.read() }.getOrDefault(-1)
                if (b < 0) break
                remaining -= 1
            } else {
                remaining -= skipped
            }
        }
    }
}
