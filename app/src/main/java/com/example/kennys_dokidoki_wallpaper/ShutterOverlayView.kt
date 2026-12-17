package com.example.kennys_dokidoki_wallpaper

import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.util.LruCache
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import org.json.JSONObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

internal data class ShutterAnimationSpec(
    val id: String,
    val style: String, // "dark_chara" | "light_chara" | "pink_stripe" | "pink_wipe"
    val fps: Int = 60,
    val totalFrames: Int = 180,
    val inEndFrame: Int = 45,
    val defaultLoopStart: Int = 66,
    val defaultLoopEnd: Int = 140,
    val outStartFrame: Int = 141,
    val imageRelativePath: String? = null,
    val titleText: String = "VIVID WAVE",
    val subText: String = "LUNAR TERMINAL // LOADING"
)

internal data class ResolvedShutterAssets(
    val spec: ShutterAnimationSpec,
    val charaBitmap: Bitmap?,
    val isProceduralFallback: Boolean
)

internal object ShutterAssetResolver {

    private const val MANIFEST_REL = "assets/shutter/shutter_manifest.json"
    private const val VARIANTS_REL = "assets/shutter/shutter_variants.json"
    const val ANIM_RANDOM_CHARA = "random_chara"
    const val ANIM_RANDOM_ALL = "random_all"

    // シャッター一枚絵のメモリ常駐キャッシュ上限（32MB：画面解像度相当の画像 3〜5 枚分）
    private const val BITMAP_CACHE_MAX_KB = 32 * 1024
    private const val PREWARM_MAX_ANIMATIONS = 3

    private data class CachedVariants(
        val lastModified: Long,
        val entries: List<Pair<ShutterAnimationSpec, String>>
    )

    private data class CachedManifest(
        val lastModified: Long,
        val specsById: Map<String, ShutterAnimationSpec>
    )

    private val prewarmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prewarmRunning = AtomicBoolean(false)
    private val variantsCache = ConcurrentHashMap<String, CachedVariants>()
    private val manifestCache = ConcurrentHashMap<String, CachedManifest>()

    private val bitmapCache = object : LruCache<String, Bitmap>(BITMAP_CACHE_MAX_KB) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    fun onTrimMemory(level: Int) {
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                bitmapCache.evictAll()
            }
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> {
                bitmapCache.trimToSize(BITMAP_CACHE_MAX_KB / 2)
            }
        }
    }

    fun onLowMemory() {
        bitmapCache.evictAll()
        variantsCache.clear()
        manifestCache.clear()
    }

    /**
     * メニュー画面などのアイドル時に、設定済みシャッター画像と JSON メタデータを
     * 裏スレッドで先読みして LruCache へ常駐させる（初回タップから待ち時間ゼロにする）。
     */
    fun prewarmInBackground(context: Context) {
        val app = context.applicationContext
        if (!prewarmRunning.compareAndSet(false, true)) return
        prewarmScope.launch {
            try {
                val config = TransitionOverlayStore.load(app)
                if (!config.globalEnabled) return@launch
                val searchOrder = themeSearchOrder(app, config.assetThemeId)
                val targetAnims = LinkedHashSet<String>()

                for (rule in config.rules) {
                    if (!rule.enabled) continue
                    val anim = rule.animation.trim().lowercase(Locale.US)
                    if (anim == ANIM_RANDOM_CHARA || anim == ANIM_RANDOM_ALL) {
                        targetAnims.add(TransitionOverlayConfig.ANIM_SHUTTER_1)
                        targetAnims.add(TransitionOverlayConfig.ANIM_SHUTTER_2)
                        for (themeId in searchOrder) {
                            val menuDir = LunarThemeManager.getMenuThemeDir(app, themeId)
                            val firstVariant = loadVariantEntries(menuDir).firstOrNull()?.first?.id
                            if (!firstVariant.isNullOrBlank()) {
                                targetAnims.add(firstVariant)
                                break
                            }
                        }
                    } else if (anim.isNotEmpty()) {
                        targetAnims.add(anim)
                    }
                    if (targetAnims.size >= PREWARM_MAX_ANIMATIONS) break
                }
                if (targetAnims.isEmpty()) {
                    targetAnims.add(TransitionOverlayConfig.ANIM_SHUTTER_1)
                    targetAnims.add(TransitionOverlayConfig.ANIM_SHUTTER_2)
                }

                targetAnims.take(PREWARM_MAX_ANIMATIONS).forEach { animId ->
                    resolve(
                        context = app,
                        preferredThemeId = config.assetThemeId,
                        animationId = animId,
                        fallback = TransitionFallbackPolicy.SKIP
                    )
                }
            } finally {
                prewarmRunning.set(false)
            }
        }
    }

    private fun themeSearchOrder(context: Context, preferredThemeId: String = ""): List<String> = buildList {
        if (preferredThemeId.isNotBlank() && preferredThemeId != LunarThemeManager.THEME_ID_DEFAULT) {
            add(preferredThemeId)
        }
        val activeMenu = LunarThemeManager.getActiveMenuThemeId(context)
        if (activeMenu != LunarThemeManager.THEME_ID_DEFAULT && activeMenu !in this) {
            add(activeMenu)
        }
        if (TransitionOverlayConfig.DEFAULT_ASSET_THEME_ID !in this) {
            add(TransitionOverlayConfig.DEFAULT_ASSET_THEME_ID)
        }
    }

    private fun loadVariantEntries(menuDir: File): List<Pair<ShutterAnimationSpec, String>> {
        val file = File(menuDir, VARIANTS_REL)
        if (!file.isFile || file.length() <= 0L) return emptyList()
        val key = file.absolutePath
        val lastMod = file.lastModified()
        variantsCache[key]?.let { cached ->
            if (cached.lastModified == lastMod) return cached.entries
        }
        val parsed = runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val arr = root.optJSONArray("variants") ?: return@runCatching emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").trim().lowercase(Locale.US)
                    if (id.isEmpty()) continue
                    val label = obj.optString("label", "").trim().ifEmpty {
                        val chara = obj.optString("character", "").trim()
                        val costume = obj.optString("costume", "").trim()
                        listOf(chara, costume).filter { it.isNotEmpty() }.joinToString(" / ").ifEmpty { id }
                    }
                    val spec = ShutterAnimationSpec(
                        id = id,
                        style = obj.optString("style", "dark_chara").trim().ifEmpty { "dark_chara" },
                        fps = obj.optInt("fps", 60).coerceIn(24, 120),
                        totalFrames = obj.optInt("totalFrames", 270).coerceAtLeast(30),
                        inEndFrame = obj.optInt("inEndFrame", 89),
                        defaultLoopStart = obj.optInt("loopStart", 90),
                        defaultLoopEnd = obj.optInt("loopEnd", 210),
                        outStartFrame = obj.optInt("outStartFrame", 211),
                        imageRelativePath = obj.optString("image", "").trim().takeIf { it.isNotEmpty() },
                        titleText = obj.optString("title", "VIVID WAVE").trim().ifEmpty { "VIVID WAVE" },
                        subText = obj.optString("subtitle", "VIVID WAVE // CUSTOM VARIANT").trim()
                    )
                    add(spec to label)
                }
            }
        }.getOrDefault(emptyList())
        variantsCache[key] = CachedVariants(lastMod, parsed)
        return parsed
    }

    fun listAvailableAnimations(context: Context): List<Pair<String, String>> {
        val out = LinkedHashMap<String, String>()
        TransitionOverlayConfig.KNOWN_ANIMATIONS.forEach { (id, label) ->
            out[id] = label
        }
        for (themeId in themeSearchOrder(context)) {
            val menuDir = LunarThemeManager.getMenuThemeDir(context, themeId)
            loadVariantEntries(menuDir).forEach { (spec, label) ->
                if (!out.containsKey(spec.id)) {
                    out[spec.id] = label
                }
            }
        }
        out[ANIM_RANDOM_CHARA] = "ランダム（キャラ・別衣装）"
        out[ANIM_RANDOM_ALL] = "ランダム（全シャッター）"
        return out.entries.map { it.key to it.value }
    }

    fun resolveLabel(context: Context, animationId: String): String {
        val clean = animationId.trim().lowercase(Locale.US)
        return listAvailableAnimations(context).firstOrNull { it.first == clean }?.second ?: animationId
    }

    fun resolve(
        context: Context,
        preferredThemeId: String,
        animationId: String,
        fallback: TransitionFallbackPolicy
    ): ResolvedShutterAssets? {
        var cleanAnim = animationId.trim().lowercase(Locale.US)
        val searchOrder = themeSearchOrder(context, preferredThemeId)

        if (cleanAnim == ANIM_RANDOM_CHARA || cleanAnim == ANIM_RANDOM_ALL) {
            val pool = buildList {
                add(TransitionOverlayConfig.ANIM_SHUTTER_1)
                add(TransitionOverlayConfig.ANIM_SHUTTER_2)
                if (cleanAnim == ANIM_RANDOM_ALL) {
                    add(TransitionOverlayConfig.ANIM_SHUTTER_0)
                    add(TransitionOverlayConfig.ANIM_SHUTTER_3)
                }
                for (themeId in searchOrder) {
                    val menuDir = LunarThemeManager.getMenuThemeDir(context, themeId)
                    loadVariantEntries(menuDir).forEach { (spec, _) ->
                        if (spec.id !in this) add(spec.id)
                    }
                }
            }
            if (pool.isNotEmpty()) {
                cleanAnim = pool[(SystemClock.uptimeMillis().toInt() and Int.MAX_VALUE) % pool.size]
            }
        }

        for (themeId in searchOrder) {
            val menuDir = LunarThemeManager.getMenuThemeDir(context, themeId)
            val variantSpec = loadVariantEntries(menuDir).firstOrNull { it.first.id == cleanAnim }?.first
            val spec = variantSpec ?: run {
                val manifestFile = File(menuDir, MANIFEST_REL)
                if (!manifestFile.isFile || manifestFile.length() <= 0L) null
                else parseManifestForAnimation(manifestFile, cleanAnim)
            } ?: continue

            val bitmap = if (!spec.imageRelativePath.isNullOrBlank()) {
                val imgFile = File(menuDir, spec.imageRelativePath)
                if (!imgFile.isFile || imgFile.length() <= 0L) {
                    if (fallback == TransitionFallbackPolicy.SKIP) return null
                    null
                } else {
                    val (maxW, maxH) = resolveTargetDecodeBounds(context)
                    loadCachedBitmap(imgFile, maxW, maxH)
                }
            } else {
                null
            }
            if (!spec.imageRelativePath.isNullOrBlank() && bitmap == null && fallback == TransitionFallbackPolicy.SKIP) {
                return null
            }
            return ResolvedShutterAssets(
                spec = spec,
                charaBitmap = bitmap,
                isProceduralFallback = bitmap == null && !spec.imageRelativePath.isNullOrBlank()
            )
        }

        // アセット欠損時: SKIP なら null を返して完全に素通りさせる
        if (fallback == TransitionFallbackPolicy.SKIP) {
            return null
        }

        // PROCEDURAL フォールバック
        return ResolvedShutterAssets(
            spec = defaultSpecFor(cleanAnim),
            charaBitmap = null,
            isProceduralFallback = true
        )
    }

    private fun parseManifestForAnimation(manifestFile: File, animationId: String): ShutterAnimationSpec? {
        val key = manifestFile.absolutePath
        val lastMod = manifestFile.lastModified()
        val cached = manifestCache[key]
        if (cached != null && cached.lastModified == lastMod) {
            return cached.specsById[animationId]
        }
        val parsedMap = runCatching {
            val root = JSONObject(manifestFile.readText(Charsets.UTF_8))
            val anims = root.optJSONObject("animations") ?: return@runCatching emptyMap<String, ShutterAnimationSpec>()
            val out = LinkedHashMap<String, ShutterAnimationSpec>()
            val iter = anims.keys()
            while (iter.hasNext()) {
                val id = iter.next()
                val obj = anims.optJSONObject(id) ?: continue
                val labels = obj.optJSONObject("labels")
                out[id] = ShutterAnimationSpec(
                    id = id,
                    style = obj.optString("style", defaultSpecFor(id).style),
                    fps = obj.optInt("fps", 60).coerceIn(24, 120),
                    totalFrames = obj.optInt("totalFrames", 180).coerceAtLeast(30),
                    inEndFrame = labels?.optInt("end_in", 45) ?: obj.optInt("inEndFrame", 45),
                    defaultLoopStart = labels?.optInt("loop", 66) ?: obj.optInt("loopStart", 66),
                    defaultLoopEnd = labels?.optInt("loop_end", labels.optInt("out", 140) - 1)
                        ?: obj.optInt("loopEnd", 140),
                    outStartFrame = labels?.optInt("out", 141) ?: obj.optInt("outStartFrame", 141),
                    imageRelativePath = obj.optString("image", "").trim().takeIf { it.isNotEmpty() },
                    titleText = obj.optString("title", "VIVID WAVE").trim().ifEmpty { "VIVID WAVE" },
                    subText = obj.optString("subtitle", "LUNAR TERMINAL // LOADING").trim()
                )
            }
            out
        }.getOrDefault(emptyMap())
        manifestCache[key] = CachedManifest(lastMod, parsedMap)
        return parsedMap[animationId]
    }

    private fun defaultSpecFor(animationId: String): ShutterAnimationSpec = when (animationId) {
        TransitionOverlayConfig.ANIM_SHUTTER_1 -> ShutterAnimationSpec(
            id = animationId,
            style = "dark_chara",
            fps = 60,
            totalFrames = 270,
            inEndFrame = 42,
            defaultLoopStart = 90,
            defaultLoopEnd = 210,
            outStartFrame = 211,
            imageRelativePath = "assets/shutter/chara_dark.webp",
            titleText = "VIVID WAVE",
            subText = "DARK SHUTTER // SYSTEM LINK"
        )
        TransitionOverlayConfig.ANIM_SHUTTER_2 -> ShutterAnimationSpec(
            id = animationId,
            style = "light_chara",
            fps = 60,
            totalFrames = 270,
            inEndFrame = 42,
            defaultLoopStart = 90,
            defaultLoopEnd = 210,
            outStartFrame = 211,
            imageRelativePath = "assets/shutter/chara_light.webp",
            titleText = "VIVID WAVE",
            subText = "WHITE SHUTTER // NOW LOADING"
        )
        TransitionOverlayConfig.ANIM_SHUTTER_3 -> ShutterAnimationSpec(
            id = animationId,
            style = "pink_wipe",
            fps = 60,
            totalFrames = 140,
            inEndFrame = 32,
            defaultLoopStart = 66,
            defaultLoopEnd = 104,
            outStartFrame = 105,
            imageRelativePath = null,
            titleText = "VIVID WAVE",
            subText = "STAGE TRANSITION"
        )
        else -> ShutterAnimationSpec(
            id = animationId,
            style = "pink_stripe",
            fps = 60,
            totalFrames = 226,
            inEndFrame = 36,
            defaultLoopStart = 66,
            defaultLoopEnd = 201,
            outStartFrame = 202,
            imageRelativePath = null,
            titleText = "VIVID WAVE",
            subText = "SYNC TRANSITION // VER.05"
        )
    }

    private fun resolveTargetDecodeBounds(context: Context): Pair<Int, Int> {
        val dm = context.resources.displayMetrics
        val shortSide = min(dm.widthPixels, dm.heightPixels).coerceIn(720, 1440)
        val longSide = max(dm.widthPixels, dm.heightPixels).coerceIn(1280, 2560)
        return shortSide to longSide
    }

    private fun loadCachedBitmap(file: File, maxW: Int, maxH: Int): Bitmap? {
        val cacheKey = "${file.absolutePath}|${file.lastModified()}|${maxW}x${maxH}"
        bitmapCache.get(cacheKey)?.let { cached ->
            if (!cached.isRecycled) return cached
            bitmapCache.remove(cacheKey)
        }
        val decoded = decodeSampledBitmap(file, maxW, maxH) ?: return null
        bitmapCache.put(cacheKey, decoded)
        return decoded
    }

    private fun decodeSampledBitmap(file: File, maxW: Int, maxH: Int): Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            var sample = 1
            while (bounds.outWidth / sample > maxW || bounds.outHeight / sample > maxH) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(file.absolutePath, opts)
        }.getOrNull()
    }
}

/**
 * 60fps Choreographer 駆動の VIVID WAVE シャッター全画面演出ビュー。
 * - 45° ピンク斜めストライプ / 斜めロゴ帯 / フローティングアイコン / 六角形 / キャラ一枚絵を描画
 * - in → loop(loopRange) → out の3フェーズを制御し、終了条件が満たされると滑らかにアウト演出して完了する
 */
internal class ShutterOverlayView(
    context: Context,
    private val resolved: ResolvedShutterAssets,
    private val rule: TransitionOverlayRule,
    private val startFullyOpaque: Boolean = false,
    initialFrame: Float = 0f,
    private val onFinished: () -> Unit
) : View(context), Choreographer.FrameCallback {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { isFilterBitmap = true }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val path = Path()
    private val rect = RectF()
    private val bitmapMatrix = Matrix()

    private val startedAtMs = SystemClock.uptimeMillis()
    private var lastFrameNanos = 0L
    private var currentFrame = initialFrame
    private var targetReady = false
    private var holdDuringHandoff = false
    private var exiting = false
    private var exitProgress = 0f
    private var finished = false
    private var running = false

    private val loopStart = (rule.loopRange?.startFrame ?: resolved.spec.defaultLoopStart)
        .coerceIn(0, (resolved.spec.totalFrames - 2).coerceAtLeast(1))
    private val loopEnd = (rule.loopRange?.endFrame ?: resolved.spec.defaultLoopEnd)
        .coerceIn(loopStart + 1, resolved.spec.totalFrames)

    private val colorPrimaryPink = Color.parseColor("#FF2E86")
    private val colorDeepMagenta = Color.parseColor("#C01060")
    private val colorLightPink = Color.parseColor("#FF7AB8")
    private val colorCyan = Color.parseColor("#10C0C0")
    private val colorDarkBg = Color.parseColor("#0B0B0B")
    private val colorLightBg = Color.parseColor("#F7F7F7")

    init {
        isClickable = rule.blockInput
        isFocusable = rule.blockInput
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        elevation = 96f * resources.displayMetrics.density
    }

    fun currentFramePosition(): Float = currentFrame

    fun startPlayback() {
        if (running || finished) return
        running = true
        lastFrameNanos = System.nanoTime()
        Choreographer.getInstance().postFrameCallback(this)
    }

    fun markTargetReady() {
        targetReady = true
    }

    fun setHoldDuringHandoff(hold: Boolean) {
        holdDuringHandoff = hold
    }

    fun forceDismiss() {
        if (!exiting) {
            exiting = true
        }
    }

    fun stopAndRelease() {
        running = false
        Choreographer.getInstance().removeFrameCallback(this)
        // charaBitmap は ShutterAssetResolver の LruCache がライフサイクル管理するため recycle しない
    }

    override fun onTouchEvent(event: MotionEvent?): Boolean {
        // blockInput == true のときだけ下位画面への入力を遮断
        return rule.blockInput
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running || finished) return
        val dtSec = ((frameTimeNanos - lastFrameNanos).coerceIn(1_000_000L, 50_000_000L)) / 1_000_000_000f
        lastFrameNanos = frameTimeNanos

        val elapsedMs = SystemClock.uptimeMillis() - startedAtMs
        val fps = resolved.spec.fps.toFloat()

        if (!exiting) {
            currentFrame += dtSec * fps

            val animationReachedEnd = currentFrame >= loopEnd.toFloat()
            val shouldStartExit = !holdDuringHandoff && TransitionOverlayRuleEngine.shouldDismiss(
                policy = rule.dismissPolicy,
                elapsedMs = elapsedMs,
                minDurationMs = rule.minDurationMs,
                timeoutMs = rule.timeoutMs,
                animationFinished = animationReachedEnd,
                targetReady = targetReady
            )

            if (shouldStartExit) {
                exiting = true
                exitProgress = 0f
            } else if (currentFrame >= loopEnd.toFloat()) {
                // ループ区間を維持して待機
                currentFrame = loopStart.toFloat() + ((currentFrame - loopEnd.toFloat()) % (loopEnd - loopStart).coerceAtLeast(1))
            }
        } else {
            exitProgress += dtSec / 0.26f // 260ms で滑らかにフェードアウト
            if (exitProgress >= 1f) {
                finished = true
                running = false
                invalidate()
                stopAndRelease()
                onFinished()
                return
            }
        }

        invalidate()
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val inDurationFrames = 10f
        val inT = (currentFrame / inDurationFrames).coerceIn(0f, 1f)
        val easedIn = if (startFullyOpaque) 1f else easeOutExpo(inT)
        val easedOut = easeInCubic(exitProgress.coerceIn(0f, 1f))
        val alphaFactor = ((if (exiting) 1f - easedOut else easedIn)).coerceIn(0f, 1f)
        val phase = currentFrame / 60f

        canvas.save()

        when (resolved.spec.style) {
            "light_chara" -> drawCharaShutter(canvas, w, h, dark = false, easedIn = easedIn, alphaFactor = alphaFactor, phase = phase)
            "dark_chara" -> drawCharaShutter(canvas, w, h, dark = true, easedIn = easedIn, alphaFactor = alphaFactor, phase = phase)
            "pink_wipe" -> drawPinkStripeShutter(canvas, w, h, fastWipe = true, easedIn = easedIn, alphaFactor = alphaFactor, phase = phase)
            else -> drawPinkStripeShutter(canvas, w, h, fastWipe = false, easedIn = easedIn, alphaFactor = alphaFactor, phase = phase)
        }

        canvas.restore()
    }

    private fun drawCharaShutter(
        canvas: Canvas,
        w: Float,
        h: Float,
        dark: Boolean,
        easedIn: Float,
        alphaFactor: Float,
        phase: Float
    ) {
        // 1. ベース背景（ダーク #0b0b0b / ライト #f7f7f7）
        paint.shader = null
        paint.color = applyAlpha(if (dark) colorDarkBg else colorLightBg, alphaFactor)
        canvas.drawRect(0f, 0f, w, h, paint)

        // 2. 45° 同色系斜めストライプ
        drawDiagonalStripes(
            canvas = canvas,
            w = w,
            h = h,
            stripeColor = if (dark) Color.parseColor("#24101C") else Color.parseColor("#FFE4F0"),
            accentStripeColor = if (dark) Color.parseColor("#42142E") else Color.parseColor("#FFC4DF"),
            stripeWidth = w * 0.085f,
            scrollOffset = (phase * w * 0.22f) % (w * 0.17f),
            alpha = alphaFactor * 0.92f
        )

        // 3. 左下・右上の大胆な斜めピンクスラッシュ面
        path.reset()
        path.moveTo(0f, h * 0.62f)
        path.lineTo(w, h * 0.34f)
        path.lineTo(w, h)
        path.lineTo(0f, h)
        path.close()
        paint.shader = LinearGradient(
            0f, h * 0.35f, w, h,
            intArrayOf(
                applyAlpha(if (dark) colorDeepMagenta else colorPrimaryPink, alphaFactor * 0.85f),
                applyAlpha(if (dark) Color.parseColor("#4D0928") else colorLightPink, alphaFactor * 0.9f)
            ),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(path, paint)
        paint.shader = null

        // 4. キャラクター一枚絵（shutter1=ダーク / shutter2=白）
        val bmp = resolved.charaBitmap
        if (bmp != null && !bmp.isRecycled) {
            val scale = max(w / bmp.width.toFloat(), (h * 0.92f) / bmp.height.toFloat()) * (0.94f + 0.06f * easedIn)
            val dx = (w - bmp.width * scale) * 0.5f + (1f - easedIn) * w * 0.12f
            val dy = (h - bmp.height * scale) * 0.42f + sin(phase * 2.2f) * (h * 0.008f)
            bitmapMatrix.reset()
            bitmapMatrix.postScale(scale, scale)
            bitmapMatrix.postTranslate(dx, dy)
            paint.alpha = (255 * alphaFactor).toInt()
            canvas.drawBitmap(bmp, bitmapMatrix, paint)
            paint.alpha = 255
        } else {
            // PROCEDURAL 代替時：六角形 NEMSYS エンブレムを中央に描画
            drawHexagonEmblem(canvas, w * 0.5f, h * 0.44f, w * 0.26f * easedIn, alphaFactor, phase)
        }

        // 5. フローティング記号アイコン（星・プラス・六角形）
        drawFloatingIcons(canvas, w, h, alphaFactor, phase, dark)

        // 6. 右下〜左下へ走る斜めロゴ帯＋シアン技術線
        drawDiagonalLogoBand(
            canvas = canvas,
            w = w,
            h = h,
            yRatio = 0.78f,
            bandColor = if (dark) colorPrimaryPink else colorDarkBg,
            textColor = Color.WHITE,
            alpha = alphaFactor,
            phase = phase,
            title = resolved.spec.titleText,
            subtitle = resolved.spec.subText
        )
    }

    private fun drawPinkStripeShutter(
        canvas: Canvas,
        w: Float,
        h: Float,
        fastWipe: Boolean,
        easedIn: Float,
        alphaFactor: Float,
        phase: Float
    ) {
        // 斜めワイプのクリップ（in 時に画面全体を 45° で覆い尽くす）
        canvas.save()
        val wipeExtent = (w + h) * (0.25f + 0.95f * easedIn)
        path.reset()
        path.moveTo(-w * 0.2f, -h * 0.2f)
        path.lineTo(wipeExtent, -h * 0.2f)
        path.lineTo(-w * 0.2f, wipeExtent)
        path.close()
        if (easedIn < 0.98f) {
            canvas.clipPath(path)
        }

        // 1. プライマリピンク全面ベース
        paint.shader = LinearGradient(
            0f, 0f, w, h,
            intArrayOf(
                applyAlpha(colorPrimaryPink, alphaFactor),
                applyAlpha(colorDeepMagenta, alphaFactor)
            ),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null

        // 2. 45° ピンク濃淡ストライプ
        val speed = if (fastWipe) 0.42f else 0.24f
        drawDiagonalStripes(
            canvas = canvas,
            w = w,
            h = h,
            stripeColor = Color.parseColor("#E31A72"),
            accentStripeColor = Color.parseColor("#FF4A98"),
            stripeWidth = w * 0.072f,
            scrollOffset = (phase * w * speed) % (w * 0.144f),
            alpha = alphaFactor * 0.88f
        )

        // 3. 左上の S エンブレム + クロス装飾
        drawFloatingIcons(canvas, w, h, alphaFactor, phase, dark = true)

        // 4. シアン技術線ハッチング帯 + 斜めロゴ帯
        drawDiagonalLogoBand(
            canvas = canvas,
            w = w,
            h = h,
            yRatio = 0.72f,
            bandColor = Color.parseColor("#111111"),
            textColor = Color.WHITE,
            alpha = alphaFactor,
            phase = phase,
            title = resolved.spec.titleText,
            subtitle = resolved.spec.subText
        )

        canvas.restore()
    }

    private fun drawDiagonalStripes(
        canvas: Canvas,
        w: Float,
        h: Float,
        stripeColor: Int,
        accentStripeColor: Int,
        stripeWidth: Float,
        scrollOffset: Float,
        alpha: Float
    ) {
        canvas.save()
        canvas.rotate(-45f, w * 0.5f, h * 0.5f)
        val diag = max(w, h) * 1.8f
        val startX = -diag * 0.5f - scrollOffset
        val endX = diag * 1.5f
        var x = startX
        var idx = 0
        while (x < endX) {
            paint.color = applyAlpha(if (idx % 2 == 0) stripeColor else accentStripeColor, alpha)
            canvas.drawRect(x, -diag * 0.5f, x + stripeWidth, diag * 1.5f, paint)
            x += stripeWidth * 2f
            idx++
        }
        canvas.restore()
    }

    private fun drawDiagonalLogoBand(
        canvas: Canvas,
        w: Float,
        h: Float,
        yRatio: Float,
        bandColor: Int,
        textColor: Int,
        alpha: Float,
        phase: Float,
        title: String,
        subtitle: String
    ) {
        canvas.save()
        canvas.translate(w * 0.5f, h * yRatio)
        canvas.rotate(-35f)

        val bandW = max(w, h) * 1.6f
        val bandH = h * 0.105f

        // メイン帯
        paint.color = applyAlpha(bandColor, alpha * 0.94f)
        canvas.drawRect(-bandW * 0.5f, -bandH * 0.5f, bandW * 0.5f, bandH * 0.5f, paint)

        // 上下ホワイトエッジ＆シアンアクセントライン
        paint.color = applyAlpha(Color.WHITE, alpha * 0.95f)
        canvas.drawRect(-bandW * 0.5f, -bandH * 0.5f - 6f, bandW * 0.5f, -bandH * 0.5f, paint)
        paint.color = applyAlpha(colorCyan, alpha * 0.95f)
        canvas.drawRect(-bandW * 0.5f, bandH * 0.5f, bandW * 0.5f, bandH * 0.5f + 10f, paint)

        // メイン斜体タイトル（流れる帯）
        textPaint.color = applyAlpha(textColor, alpha)
        textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD_ITALIC)
        textPaint.textSize = bandH * 0.58f
        textPaint.letterSpacing = 0.08f
        val marquee = "  $title  //  $title  //  $title  "
        val textW = textPaint.measureText("$title  //  ")
        val shift = -((phase * w * 0.35f) % max(1f, textW))
        canvas.drawText(marquee, -bandW * 0.45f + shift, bandH * 0.14f, textPaint)

        // マイクロコピー
        textPaint.textSize = bandH * 0.19f
        textPaint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textPaint.color = applyAlpha(colorCyan, alpha)
        canvas.drawText(subtitle, -bandW * 0.30f, bandH * 0.40f, textPaint)

        canvas.restore()
    }

    private fun drawFloatingIcons(
        canvas: Canvas,
        w: Float,
        h: Float,
        alpha: Float,
        phase: Float,
        dark: Boolean
    ) {
        val fg = if (dark) Color.WHITE else colorPrimaryPink
        val sub = if (dark) colorCyan else colorDeepMagenta

        // 左上プラス＆六角アイコン
        val bob1 = sin(phase * 3.1f) * 10f
        drawCross(canvas, w * 0.18f, h * 0.12f + bob1, w * 0.042f, applyAlpha(fg, alpha * 0.92f), 20f + phase * 18f)
        drawCross(canvas, w * 0.27f, h * 0.10f - bob1, w * 0.028f, applyAlpha(sub, alpha * 0.85f), -15f - phase * 24f)

        // 右上六角リング
        drawHexagonRing(canvas, w * 0.84f, h * 0.16f - bob1 * 0.8f, w * 0.065f, applyAlpha(colorCyan, alpha * 0.85f), phase * 22f)

        // 中段アクセント星・ダイヤ
        drawDiamond(canvas, w * 0.13f, h * 0.44f + bob1, w * 0.032f, applyAlpha(colorLightPink, alpha * 0.88f))
        drawDiamond(canvas, w * 0.87f, h * 0.56f - bob1, w * 0.038f, applyAlpha(fg, alpha * 0.86f))
    }

    private fun drawHexagonEmblem(canvas: Canvas, cx: Float, cy: Float, radius: Float, alpha: Float, phase: Float) {
        if (radius <= 2f) return
        drawHexagonRing(canvas, cx, cy, radius, applyAlpha(colorPrimaryPink, alpha * 0.95f), phase * 14f)
        drawHexagonRing(canvas, cx, cy, radius * 0.78f, applyAlpha(colorCyan, alpha * 0.85f), -phase * 20f)
        textPaint.color = applyAlpha(Color.WHITE, alpha)
        textPaint.typeface = Typeface.create("sans-serif-black", Typeface.BOLD_ITALIC)
        textPaint.textSize = radius * 0.42f
        textPaint.textAlign = Paint.Align.CENTER
        canvas.drawText("VW", cx, cy + radius * 0.15f, textPaint)
        textPaint.textAlign = Paint.Align.LEFT
    }

    private fun drawHexagonRing(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, deg: Float) {
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(deg)
        path.reset()
        for (i in 0 until 6) {
            val angle = (i * 60.0) * PI / 180.0
            val px = (cos(angle) * r).toFloat()
            val py = (sin(angle) * r).toFloat()
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        path.close()
        strokePaint.color = color
        strokePaint.strokeWidth = max(3f, r * 0.10f)
        canvas.drawPath(path, strokePaint)
        canvas.restore()
    }

    private fun drawCross(canvas: Canvas, cx: Float, cy: Float, size: Float, color: Int, deg: Float) {
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(deg)
        paint.color = color
        val t = size * 0.26f
        canvas.drawRect(-size, -t, size, t, paint)
        canvas.drawRect(-t, -size, t, size, paint)
        canvas.restore()
    }

    private fun drawDiamond(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int) {
        path.reset()
        path.moveTo(cx, cy - r)
        path.lineTo(cx + r, cy)
        path.lineTo(cx, cy + r)
        path.lineTo(cx - r, cy)
        path.close()
        paint.color = color
        canvas.drawPath(path, paint)
    }

    private fun applyAlpha(color: Int, factor: Float): Int {
        val baseA = Color.alpha(color)
        val a = (baseA * factor.coerceIn(0f, 1f)).toInt().coerceIn(0, 255)
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun easeOutExpo(t: Float): Float =
        if (t >= 1f) 1f else 1f - Math.pow(2.0, (-10.0 * t)).toFloat()

    private fun easeInCubic(t: Float): Float = t * t * t
}
