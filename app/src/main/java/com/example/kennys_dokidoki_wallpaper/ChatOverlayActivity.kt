package com.example.kennys_dokidoki_wallpaper

import android.content.BroadcastReceiver
import android.Manifest
import android.content.pm.PackageManager
import android.text.InputType
import androidx.core.app.ActivityCompat
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.HorizontalScrollView
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.text.Spannable
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.random.Random
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.core.view.ViewCompat
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textview.MaterialTextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/** 
 * 上部をフェードアウト（透明化）させるためのカスタムレイアウト
 */
class FadingLayout @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {
    var fadeEnabled = false
    var fadeStart = 300f
    var fadeHeight = 50f

    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }
    private var cachedFadeGradient: LinearGradient? = null
    private var cachedFadeStart: Float = Float.NaN
    private var cachedFadeHeight: Float = Float.NaN

    // フェード領域の上からでも全画面でスムーズにチャットをスクロールできるよう、
    // タッチイベントの遮断は行わず子ビュー（RecyclerView）へそのまま渡す。

    override fun dispatchDraw(canvas: Canvas) {
        if (!fadeEnabled) {
            super.dispatchDraw(canvas)
            return
        }
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val bandTop = fadeStart.coerceIn(0f, h)
        val bandBottom = (fadeStart + fadeHeight).coerceIn(bandTop, h)

        // 1. フェード帯より下のメイン領域は saveLayer なしで直接描画（GPU負荷を大幅削減）
        if (bandBottom < h) {
            val mainSave = canvas.save()
            canvas.clipRect(0f, bandBottom, w, h)
            super.dispatchDraw(canvas)
            canvas.restoreToCount(mainSave)
        }

        // 2. 薄いフェード帯（bandTop..bandBottom）だけ最小サイズの saveLayer でマスク合成
        if (bandBottom > bandTop) {
            if (cachedFadeGradient == null || cachedFadeStart != fadeStart || cachedFadeHeight != fadeHeight) {
                cachedFadeStart = fadeStart
                cachedFadeHeight = fadeHeight
                cachedFadeGradient = LinearGradient(
                    0f, fadeStart,
                    0f, fadeStart + fadeHeight,
                    intArrayOf(0x00000000, 0xFF000000.toInt()),
                    null,
                    Shader.TileMode.CLAMP
                )
                maskPaint.shader = cachedFadeGradient
            }
            val bandSave = canvas.saveLayer(0f, bandTop, w, bandBottom, null)
            canvas.clipRect(0f, bandTop, w, bandBottom)
            super.dispatchDraw(canvas)
            canvas.drawRect(0f, bandTop, w, bandBottom, maskPaint)
            canvas.restoreToCount(bandSave)
        }
        // bandTop より上は完全透明なので描画自体をスキップ
    }
}

// --- データモデル ---
data class ChatDisplayItem(
    val node: ChatNode,
    val siblingIndex: Int,
    val siblingCount: Int
)

// --- パチンコ激アツ専用：ネオン周回枠＆背景ボケ玉パーティクル付き吹き出しDrawable ---
class PachinkoBubbleNeonDrawable(private val density: Float) : android.graphics.drawable.Drawable() {
    var backdropAlpha: Int = 155
    private val cornerPx = 16f * density
    private val bgPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.FILL
        color = Color.parseColor("#0D0612")
    }
    private val borderPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = (2.6f * density).coerceAtLeast(3.2f)
    }
    private val particlePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.FILL
    }
    private val rect = android.graphics.RectF()
    private val sweepMatrix = android.graphics.Matrix()
    private var sweepShader: android.graphics.SweepGradient? = null
    private var lastW = 0
    private var lastH = 0
    private var lastPresetSig: String? = null

    // Deterministic gentle bokeh/sparkle particle seeds (xRatio, yOffset, radiusDp, color)
    private val particles = arrayOf(
        floatArrayOf(0.12f, 0.15f, 3.2f, 0f),
        floatArrayOf(0.28f, 0.62f, 2.4f, 1f),
        floatArrayOf(0.45f, 0.35f, 3.8f, 2f),
        floatArrayOf(0.64f, 0.78f, 2.6f, 0f),
        floatArrayOf(0.79f, 0.24f, 3.4f, 1f),
        floatArrayOf(0.91f, 0.55f, 2.2f, 2f),
        floatArrayOf(0.19f, 0.88f, 2.8f, 2f),
        floatArrayOf(0.55f, 0.10f, 2.5f, 0f)
    )
    private val particleColors = intArrayOf(
        Color.parseColor("#55FF0000"),
        Color.parseColor("#55FFFF00"),
        Color.parseColor("#5500FFFF"),
        Color.parseColor("#55FF00FF")
    )

    override fun draw(canvas: android.graphics.Canvas) {
        val b = bounds
        val w = b.width()
        val h = b.height()
        if (w <= 0 || h <= 0) return

        val inset = borderPaint.strokeWidth * 0.6f
        rect.set(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset)

        val activePreset = ChatRichTextFormatter.activeDrivePreset
        val bubbleSpec = activePreset?.bubble

        // 1. Dark glass backdrop respecting user's bubbleOpacity setting
        bgPaint.color = ChatUiPresetManager.parseColorOrNull(bubbleSpec?.fillColor) ?: Color.parseColor("#0D0612")
        bgPaint.alpha = backdropAlpha.coerceIn(25, 245)
        canvas.drawRoundRect(rect, cornerPx, cornerPx, bgPaint)

        // 軽量描画モード時はボケ玉パーティクルと回転SweepGradientを省略し、静的枠のみで描画
        if (ChatRichTextFormatter.lightweightMode) {
            borderPaint.shader = null
            borderPaint.color = ChatUiPresetManager.parseColorOrNull(bubbleSpec?.lightweightBorderColor)
                ?: Color.parseColor("#CCFFD700")
            canvas.drawRoundRect(rect, cornerPx, cornerPx, borderPaint)
            return
        }

        // 2. Ultra-subtle floating bokeh particles behind the text (clipped inside bubble)
        val customParticles = bubbleSpec?.particleColors?.mapNotNull { ChatUiPresetManager.parseColorOrNull(it) }
            ?.takeIf { it.isNotEmpty() }?.toIntArray() ?: particleColors
        val phase = ChatRichTextFormatter.animationPhase
        val save = canvas.save()
        canvas.clipRect(rect)
        for (p in particles) {
            val px = rect.left + rect.width() * p[0]
            val drift = (p[1] - phase * 0.55f + 1f) % 1f
            val py = rect.top + rect.height() * drift
            val r = p[2] * density
            particlePaint.color = customParticles[p[3].toInt() % customParticles.size]
            canvas.drawCircle(px, py, r, particlePaint)
        }
        canvas.restoreToCount(save)

        // 3. Smoothly orbiting rainbow-gold (or Drive preset) neon border
        val curSig = activePreset?.cacheSignature
        if (sweepShader == null || lastW != w || lastH != h || lastPresetSig != curSig) {
            lastW = w
            lastH = h
            lastPresetSig = curSig
            val customBorder = bubbleSpec?.borderColors?.mapNotNull { ChatUiPresetManager.parseColorOrNull(it) }
                ?.takeIf { it.size >= 2 }?.toIntArray()
            val borderArr = customBorder ?: intArrayOf(
                Color.parseColor("#FFFF0000"),
                Color.parseColor("#FFFFFF00"),
                Color.parseColor("#FF00FF00"),
                Color.parseColor("#FF00FFFF"),
                Color.parseColor("#FFFF00FF"),
                Color.parseColor("#FFFF0000")
            )
            sweepShader = android.graphics.SweepGradient(
                rect.centerX(),
                rect.centerY(),
                borderArr,
                null
            )
        }
        borderPaint.shader = sweepShader
        sweepMatrix.setRotate(phase * 360f, rect.centerX(), rect.centerY())
        sweepShader?.setLocalMatrix(sweepMatrix)
        canvas.drawRoundRect(rect, cornerPx, cornerPx, borderPaint)
    }

    override fun setAlpha(alpha: Int) {
        backdropAlpha = alpha
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        bgPaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}

// --- パチンコ激アツ専用：アナログTV電源OFF風「プチュン！」暗転収束アニメーションView ---
/**
 * パチンコ・スロット確定演出風の軽量3D漢字「激熱 突入!!」オーバーレイビュー。
 * 激甘タップ判定がONになった瞬間に、放射状スピード集中線＋立体押し出し金属漢字＋光沢スキャン＋星形フレアを60fpsで描画する。
 * タッチを一切ブロックしないため、演出中でも画面どこでも即タップして封印を砕ける。
 */
private class Pachinko3DKakuteiBannerView(context: Context) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val camera = android.graphics.Camera()
    private val matrix3D = android.graphics.Matrix()
    private var progress: Float = 0f
    private var animator: android.animation.ValueAnimator? = null

    private data class Spark(
        val angleRad: Float,
        val speed: Float,
        val size: Float,
        val color: Int,
        val phase: Float
    )
    private val sparks = ArrayList<Spark>(28)

    private val reusablePath = android.graphics.Path()
    private val rayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val flashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sparkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC)
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD_ITALIC)
    }

    init {
        isClickable = false
        isFocusable = false
        visibility = GONE
    }

    fun playKakutei() {
        animator?.cancel()
        sparks.clear()
        val palette = intArrayOf(
            Color.parseColor("#FFFFFF"),
            Color.parseColor("#FFF04D"),
            Color.parseColor("#FF00CC"),
            Color.parseColor("#00F0FF"),
            Color.parseColor("#FF5500")
        )
        val rnd = java.util.Random(System.nanoTime())
        for (i in 0 until 28) {
            sparks.add(
                Spark(
                    angleRad = (rnd.nextFloat() * Math.PI * 2.0).toFloat(),
                    speed = (0.35f + rnd.nextFloat() * 0.85f),
                    size = (5f + rnd.nextFloat() * 10f) * density,
                    color = palette[i % palette.size],
                    phase = rnd.nextFloat() * 6.28f
                )
            )
        }
        progress = 0f
        visibility = VISIBLE
        alpha = 1f
        animator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1350L
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    visibility = GONE
                }
            })
            start()
        }
    }

    fun dismissImmediate() {
        animator?.cancel()
        visibility = GONE
    }

    private fun drawStarFlare(canvas: Canvas, cx: Float, cy: Float, radius: Float, alphaInt: Int) {
        if (alphaInt <= 0 || radius <= 1f) return
        sparkPaint.shader = null
        sparkPaint.color = Color.argb(alphaInt, 255, 255, 255)
        // 4-point diamond star flare (reuse path to avoid per-frame GC)
        reusablePath.reset()
        reusablePath.moveTo(cx, cy - radius)
        reusablePath.lineTo(cx + radius * 0.22f, cy - radius * 0.22f)
        reusablePath.lineTo(cx + radius, cy)
        reusablePath.lineTo(cx + radius * 0.22f, cy + radius * 0.22f)
        reusablePath.lineTo(cx, cy + radius)
        reusablePath.lineTo(cx - radius * 0.22f, cy + radius * 0.22f)
        reusablePath.lineTo(cx - radius, cy)
        reusablePath.lineTo(cx - radius * 0.22f, cy - radius * 0.22f)
        reusablePath.close()
        canvas.drawPath(reusablePath, sparkPaint)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val p = progress.coerceIn(0f, 1f)
        val cx = w * 0.5f
        val cy = h * 0.42f

        // Overall alpha envelope: snappy fade-in, vibrant hold, smooth fade-out
        val overallAlpha = when {
            p < 0.08f -> (p / 0.08f)
            p > 0.76f -> ((1f - p) / 0.24f).coerceIn(0f, 1f)
            else -> 1f
        }
        if (overallAlpha <= 0.01f) return

        // 1. Initial impact flash
        if (p < 0.16f) {
            val fAlpha = ((1f - p / 0.16f) * 185f).toInt().coerceIn(0, 185)
            flashPaint.color = Color.argb(fAlpha, 255, 245, 220)
            canvas.drawRect(0f, 0f, w, h, flashPaint)
        }

        val lightMode = ChatRichTextFormatter.lightweightMode

        // 2. High-energy Pachinko radial speed-lines (magenta / cyan / crimson / gold / white)
        val rayCount = if (lightMode) 12 else 24
        val maxR = kotlin.math.hypot(w.toDouble(), h.toDouble()).toFloat() * 0.72f
        val rayColors = intArrayOf(
            Color.parseColor("#FF00AA"),
            Color.parseColor("#00E5FF"),
            Color.parseColor("#FF2A00"),
            Color.parseColor("#FFD700"),
            Color.parseColor("#FFFFFF")
        )
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(p * 42f)
        val rayPath = android.graphics.Path()
        for (i in 0 until rayCount) {
            val a0 = (i.toFloat() / rayCount) * 360f
            val spread = if (i % 2 == 0) 5.5f else 3.2f
            val baseCol = rayColors[i % rayColors.size]
            val rAlpha = (overallAlpha * (if (i % 2 == 0) 130f else 85f)).toInt().coerceIn(0, 255)
            rayPaint.color = Color.argb(rAlpha, Color.red(baseCol), Color.green(baseCol), Color.blue(baseCol))
            rayPath.reset()
            rayPath.moveTo(0f, 0f)
            val rad1 = Math.toRadians((a0 - spread).toDouble())
            val rad2 = Math.toRadians((a0 + spread).toDouble())
            rayPath.lineTo((kotlin.math.cos(rad1) * maxR).toFloat(), (kotlin.math.sin(rad1) * maxR).toFloat())
            rayPath.lineTo((kotlin.math.cos(rad2) * maxR).toFloat(), (kotlin.math.sin(rad2) * maxR).toFloat())
            rayPath.close()
            canvas.drawPath(rayPath, rayPaint)
        }
        canvas.restore()

        // 3. Flying diamond sparks
        for (sp in sparks) {
            val dist = (0.14f + p * sp.speed) * (w.coerceAtMost(h) * 0.62f)
            val sx = cx + kotlin.math.cos(sp.angleRad.toDouble()).toFloat() * dist
            val sy = cy + kotlin.math.sin(sp.angleRad.toDouble()).toFloat() * dist
            val twinkle = 0.55f + 0.45f * kotlin.math.sin((p * 18f + sp.phase).toDouble()).toFloat()
            val sAlpha = (overallAlpha * twinkle * 245f).toInt().coerceIn(0, 255)
            sparkPaint.shader = null
            sparkPaint.color = Color.argb(sAlpha, Color.red(sp.color), Color.green(sp.color), Color.blue(sp.color))
            val r = sp.size * (1f - p * 0.35f)
            reusablePath.reset()
            reusablePath.moveTo(sx, sy - r)
            reusablePath.lineTo(sx + r * 0.55f, sy)
            reusablePath.lineTo(sx, sy + r)
            reusablePath.lineTo(sx - r * 0.55f, sy)
            reusablePath.close()
            canvas.drawPath(reusablePath, sparkPaint)
        }

        // 4. 3D Perspective Camera Transform (slam in from Z-depth with dynamic tilt)
        val slamT = (p / 0.22f).coerceIn(0f, 1f)
        // Overshoot curve for arcade slam
        val easeScale = if (slamT < 1f) {
            val inv = 1f - slamT
            1f + inv * inv * 1.9f
        } else {
            val settle = ((p - 0.22f) / 0.14f).coerceIn(0f, 1f)
            1f + kotlin.math.sin(settle * Math.PI).toFloat() * 0.08f
        }
        val rotY = when {
            p < 0.22f -> -24f * (1f - slamT)
            else -> kotlin.math.sin(((p - 0.22f) * 4.5f).toDouble()).toFloat() * 9f
        }
        val rotX = 10f - p * 6f
        val rotZ = -5.5f + kotlin.math.sin((p * 6f).toDouble()).toFloat() * 1.5f

        canvas.save()
        camera.save()
        camera.setLocation(0f, 0f, -12f)
        camera.rotateX(rotX)
        camera.rotateY(rotY)
        camera.rotateZ(rotZ)
        camera.getMatrix(matrix3D)
        camera.restore()
        matrix3D.preTranslate(-cx, -cy)
        matrix3D.postScale(easeScale, easeScale, cx, cy)
        matrix3D.postTranslate(cx, cy)
        canvas.concat(matrix3D)

        val alpha255 = (overallAlpha * 255f).toInt().coerceIn(0, 255)

        // 4a. Top chrome/magenta arc title ("DOKIDOKI CHANCE")
        val topLabel = ChatRichTextFormatter.activeDrivePreset?.effects?.bannerTopLabel ?: "DOKIDOKI CHANCE"
        subPaint.textSize = (24f * density).coerceAtMost(w * 0.068f)
        val topY = cy - 66f * density
        // Extrusion for top label
        subPaint.shader = null
        subPaint.style = Paint.Style.FILL_AND_STROKE
        subPaint.strokeWidth = 6f * density
        subPaint.color = Color.argb(alpha255, 24, 6, 48)
        val topDepth = if (lightMode) 2 else 5
        for (d in topDepth downTo 1) {
            canvas.drawText(topLabel, cx + d * 1.1f * density, topY + d * 1.3f * density, subPaint)
        }
        // Silver-white outline
        subPaint.strokeWidth = 4.2f * density
        subPaint.color = Color.argb(alpha255, 255, 255, 255)
        canvas.drawText(topLabel, cx, topY, subPaint)
        // Metallic violet-cyan-white face gradient
        subPaint.style = Paint.Style.FILL
        subPaint.shader = LinearGradient(
            cx - 140f * density, topY - 22f * density,
            cx + 140f * density, topY + 6f * density,
            intArrayOf(
                Color.argb(alpha255, 255, 255, 255),
                Color.argb(alpha255, 230, 120, 255),
                Color.argb(alpha255, 90, 240, 255),
                Color.argb(alpha255, 255, 255, 255)
            ),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawText(topLabel, cx, topY, subPaint)

        // 4b. MASSIVE 3D Extruded Pachinko Kanji ("激熱突入")
        val mainKanji = ChatRichTextFormatter.activeDrivePreset?.effects?.bannerMainText ?: "激熱突入"
        val kanjiSize = (78f * density).coerceAtMost(w * 0.21f)
        textPaint.textSize = kanjiSize
        val kanjiY = cy + 16f * density

        // Deep 3D block extrusion (11 stacked depth layers: dark crimson -> bronze -> gold)
        textPaint.shader = null
        textPaint.style = Paint.Style.FILL_AND_STROKE
        textPaint.strokeJoin = Paint.Join.ROUND
        textPaint.strokeWidth = 10f * density
        val mainDepth = if (lightMode) 4 else 11
        for (layer in mainDepth downTo 1) {
            val t = layer / mainDepth.toFloat()
            val rCol = (60 + (1f - t) * 150).toInt().coerceIn(0, 255)
            val gCol = (12 + (1f - t) * 55).toInt().coerceIn(0, 255)
            val bCol = (35 + t * 40).toInt().coerceIn(0, 255)
            textPaint.color = Color.argb(alpha255, rCol, gCol, bCol)
            canvas.drawText(
                mainKanji,
                cx + layer * 1.15f * density,
                kanjiY + layer * 1.65f * density,
                textPaint
            )
        }

        // Outer chrome-silver rim (classic pachinko metallic edge)
        textPaint.style = Paint.Style.STROKE
        textPaint.strokeWidth = 11.5f * density
        textPaint.color = Color.argb(alpha255, 255, 255, 255)
        canvas.drawText(mainKanji, cx, kanjiY, textPaint)

        // Inner dark contrast bevel
        textPaint.strokeWidth = 5.5f * density
        textPaint.color = Color.argb(alpha255, 45, 5, 20)
        canvas.drawText(mainKanji, cx, kanjiY, textPaint)

        // Fiery crimson -> blazing orange -> gold -> white-hot metallic face
        textPaint.style = Paint.Style.FILL
        textPaint.shader = LinearGradient(
            cx, kanjiY - kanjiSize * 0.85f,
            cx, kanjiY + kanjiSize * 0.15f,
            intArrayOf(
                Color.argb(alpha255, 255, 255, 210),
                Color.argb(alpha255, 255, 210, 40),
                Color.argb(alpha255, 255, 65, 10),
                Color.argb(alpha255, 255, 0, 120),
                Color.argb(alpha255, 255, 235, 110)
            ),
            floatArrayOf(0f, 0.25f, 0.55f, 0.80f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawText(mainKanji, cx, kanjiY, textPaint)

        // Diagonal specular light sweep across the 3D Kanji
        val sweepX = cx + ((p * 2.4f - 0.9f) * w * 0.65f)
        textPaint.shader = LinearGradient(
            sweepX - 55f * density, kanjiY - kanjiSize,
            sweepX + 55f * density, kanjiY + 20f * density,
            intArrayOf(
                Color.TRANSPARENT,
                Color.argb((overallAlpha * 235f).toInt().coerceIn(0, 255), 255, 255, 255),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawText(mainKanji, cx, kanjiY, textPaint)

        // 4c. Bottom neon callout pill ("⚡ 画面どこでもタップで砕け!! ⚡")
        val bottomLabel = "⚡ 画面どこでもタップで砕け!! ⚡"
        subPaint.textSize = (15.5f * density).coerceAtMost(w * 0.044f)
        val botY = kanjiY + 42f * density
        val pillW = subPaint.measureText(bottomLabel) + 28f * density
        val pillRect = RectF(cx - pillW * 0.5f, botY - 20f * density, cx + pillW * 0.5f, botY + 9f * density)
        rayPaint.shader = LinearGradient(
            pillRect.left, pillRect.top, pillRect.right, pillRect.bottom,
            intArrayOf(
                Color.argb((overallAlpha * 230f).toInt(), 210, 0, 110),
                Color.argb((overallAlpha * 230f).toInt(), 255, 110, 0)
            ),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(pillRect, 14f * density, 14f * density, rayPaint)
        rayPaint.shader = null
        rayPaint.style = Paint.Style.STROKE
        rayPaint.strokeWidth = 2f * density
        rayPaint.color = Color.argb(alpha255, 255, 240, 90)
        canvas.drawRoundRect(pillRect, 14f * density, 14f * density, rayPaint)
        rayPaint.style = Paint.Style.FILL

        subPaint.shader = null
        subPaint.style = Paint.Style.FILL
        subPaint.color = Color.argb(alpha255, 255, 255, 235)
        canvas.drawText(bottomLabel, cx, botY, subPaint)

        // 4d. Gleaming 4-point star flares perched on the Kanji corners
        val flarePulse = 0.65f + 0.35f * kotlin.math.sin((p * 24f).toDouble()).toFloat()
        drawStarFlare(canvas, cx - kanjiSize * 1.45f, kanjiY - kanjiSize * 0.65f, 22f * density * flarePulse, alpha255)
        drawStarFlare(canvas, cx + kanjiSize * 1.38f, kanjiY - kanjiSize * 0.52f, 26f * density * (1.25f - flarePulse * 0.4f), alpha255)
        drawStarFlare(canvas, cx + kanjiSize * 0.35f, kanjiY + 8f * density, 18f * density * flarePulse, alpha255)

        canvas.restore()
    }
}

/**
 * パチンコ激アツの「3連タップでガラス・岩の封印を砕く」物理パーティクル演出ビュー。
 * 暗転を使わず、タップした封印エリアから衝撃波・飛び散るガラス片＆岩片（3D回転＋光沢反射＋重力落下）・
 * 細かい飛沫をリアルタイム60fpsで描画する。
 */
class PachinkoGlassShatterView(context: Context) : View(context) {

    private class GlassShard(
        var x: Float,
        var y: Float,
        var vx: Float,
        var vy: Float,
        val gravity: Float,
        var rotation: Float,
        val rotSpeed: Float,
        var tumblePhase: Float,
        val tumbleSpeed: Float,
        val verts: FloatArray,
        val fillColor: Int,
        val rimColor: Int,
        val isRockChunk: Boolean,
        var life: Float,
        val maxLife: Float
    )

    private class DustParticle(
        var x: Float,
        var y: Float,
        var vx: Float,
        var vy: Float,
        val gravity: Float,
        val radius: Float,
        val color: Int,
        var life: Float,
        val maxLife: Float
    )

    private class ShockRing(
        val cx: Float,
        val cy: Float,
        val maxRadius: Float,
        val color: Int,
        val strokeWidth: Float,
        val rayCount: Int,
        var life: Float,
        val maxLife: Float
    )

    private val density = context.resources.displayMetrics.density
    private val shards = ArrayList<GlassShard>(72)
    private val dust = ArrayList<DustParticle>(64)
    private val rings = ArrayList<ShockRing>(4)

    private var flashRect: RectF? = null
    private var flashLife: Float = 0f
    private var flashMaxLife: Float = 0.22f
    private var flashColor: Int = Color.WHITE

    private var lastFrameNanos: Long = 0L
    private var running: Boolean = false

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(120, 8, 4, 20)
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.BEVEL
    }
    private val glintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val polyPath = Path()
    private val rng = java.util.Random()

    private val frameCallback = object : android.view.Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val dt = if (lastFrameNanos == 0L) {
                0.016f
            } else {
                ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.004f, 0.045f)
            }
            lastFrameNanos = frameTimeNanos
            stepSimulation(dt)
            invalidate()
            if (shards.isEmpty() && dust.isEmpty() && rings.isEmpty() && flashLife <= 0f) {
                running = false
                visibility = GONE
            } else {
                android.view.Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    init {
        isClickable = false
        isFocusable = false
        visibility = GONE
    }

    override fun onDetachedFromWindow() {
        running = false
        android.view.Choreographer.getInstance().removeFrameCallback(frameCallback)
        shards.clear()
        dust.clear()
        rings.clear()
        super.onDetachedFromWindow()
    }

    fun playGlassCrack(originRect: RectF, stage: Int) {
        val cx = originRect.centerX()
        val cy = originRect.centerY()
        val isStage2 = stage >= 2

        // Crisp localized impact ring + fracture spikes
        rings.add(
            ShockRing(
                cx = cx,
                cy = cy,
                maxRadius = (if (isStage2) 105f else 68f) * density,
                color = if (isStage2) Color.parseColor("#FFE082") else Color.parseColor("#E1F5FE"),
                strokeWidth = (if (isStage2) 3.4f else 2.2f) * density,
                rayCount = if (isStage2) 10 else 6,
                life = 0f,
                maxLife = if (isStage2) 0.30f else 0.22f
            )
        )
        if (isStage2) {
            rings.add(
                ShockRing(
                    cx = cx,
                    cy = cy,
                    maxRadius = 148f * density,
                    color = Color.parseColor("#FF80AB"),
                    strokeWidth = 1.8f * density,
                    rayCount = 0,
                    life = 0f,
                    maxLife = 0.36f
                )
            )
            flashRect = RectF(originRect)
            flashColor = Color.parseColor("#FFF59D")
            flashLife = 0.16f
            flashMaxLife = 0.16f
        }

        val shardCount = if (isStage2) 28 else 15
        for (i in 0 until shardCount) {
            val spawnX = cx + (rng.nextFloat() - 0.5f) * originRect.width() * (if (isStage2) 0.55f else 0.30f)
            val spawnY = cy + (rng.nextFloat() - 0.5f) * originRect.height() * 0.55f
            val angle = rng.nextFloat() * (2.0 * Math.PI)
            val speed = ((if (isStage2) 190f else 130f) + rng.nextFloat() * (if (isStage2) 320f else 210f)) * density
            val size = ((if (isStage2) 5.5f else 3.8f) + rng.nextFloat() * (if (isStage2) 8.5f else 5.8f)) * density
            val isRock = rng.nextFloat() < 0.38f
            shards.add(
                GlassShard(
                    x = spawnX,
                    y = spawnY,
                    vx = kotlin.math.cos(angle).toFloat() * speed,
                    vy = kotlin.math.sin(angle).toFloat() * speed - (110f + rng.nextFloat() * 140f) * density,
                    gravity = (1550f + rng.nextFloat() * 450f) * density,
                    rotation = rng.nextFloat() * 360f,
                    rotSpeed = (rng.nextFloat() - 0.5f) * 820f,
                    tumblePhase = rng.nextFloat() * 6.28f,
                    tumbleSpeed = 6f + rng.nextFloat() * 12f,
                    verts = buildIrregularPolygon(size, if (isRock) 5 else 4),
                    fillColor = pickShardFillColor(isRock, isStage2),
                    rimColor = if (isStage2 && rng.nextFloat() < 0.35f) Color.parseColor("#FFF59D") else Color.parseColor("#F5FBFF"),
                    isRockChunk = isRock,
                    life = 0f,
                    maxLife = 0.52f + rng.nextFloat() * 0.36f
                )
            )
        }

        val dustCount = if (isStage2) 26 else 14
        spawnDust(originRect, dustCount, intense = isStage2)
        ensureAnimating()
    }

    fun playGlassShatter(originRect: RectF) {
        val cx = originRect.centerX()
        val cy = originRect.centerY()

        // Localized luminous crystal burst (NO screen blackout!)
        flashRect = RectF(originRect).apply { inset(-8f * density, -6f * density) }
        flashColor = Color.parseColor("#FFFDF2")
        flashLife = 0.24f
        flashMaxLife = 0.24f

        rings.add(
            ShockRing(
                cx = cx,
                cy = cy,
                maxRadius = 175f * density,
                color = Color.parseColor("#FFFFFF"),
                strokeWidth = 4.2f * density,
                rayCount = 14,
                life = 0f,
                maxLife = 0.34f
            )
        )
        rings.add(
            ShockRing(
                cx = cx,
                cy = cy,
                maxRadius = 240f * density,
                color = Color.parseColor("#FFD54F"),
                strokeWidth = 2.6f * density,
                rayCount = 8,
                life = 0f,
                maxLife = 0.44f
            )
        )

        // Generate 52 weighty glass slabs & angular rock-like crystal chunks spanning the entire sealed glass pane
        val w = originRect.width().coerceAtLeast(60f * density)
        val h = originRect.height().coerceAtLeast(28f * density)
        for (i in 0 until 52) {
            val fracX = (i % 13 + rng.nextFloat()) / 13f
            val fracY = (i / 13 + rng.nextFloat()) / 4f
            val spawnX = originRect.left + fracX * w
            val spawnY = originRect.top + fracY * h

            val dx = spawnX - cx
            val dy = spawnY - cy
            val dist = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
            val dirX = dx / dist
            val dirY = dy / dist

            val radialSpeed = (160f + rng.nextFloat() * 440f) * density
            val vx = dirX * radialSpeed + (rng.nextFloat() - 0.5f) * 180f * density
            val vy = dirY * radialSpeed * 0.65f - (180f + rng.nextFloat() * 280f) * density

            val isRock = rng.nextFloat() < 0.42f
            val baseSize = (if (isRock) 7.5f else 8.5f) + rng.nextFloat() * (if (isRock) 11.5f else 13.5f)
            shards.add(
                GlassShard(
                    x = spawnX,
                    y = spawnY,
                    vx = vx,
                    vy = vy,
                    gravity = (1650f + rng.nextFloat() * 620f) * density,
                    rotation = rng.nextFloat() * 360f,
                    rotSpeed = (rng.nextFloat() - 0.5f) * 960f,
                    tumblePhase = rng.nextFloat() * 6.28f,
                    tumbleSpeed = 7f + rng.nextFloat() * 14f,
                    verts = buildIrregularPolygon(baseSize * density, if (isRock) 5 else 3 + rng.nextInt(2)),
                    fillColor = pickShardFillColor(isRock, intense = true),
                    rimColor = when (i % 4) {
                        0 -> Color.parseColor("#FFFFFF")
                        1 -> Color.parseColor("#FFE082")
                        2 -> Color.parseColor("#80D8FF")
                        else -> Color.parseColor("#F8BBD0")
                    },
                    isRockChunk = isRock,
                    life = 0f,
                    maxLife = 0.72f + rng.nextFloat() * 0.48f
                )
            )
        }

        spawnDust(originRect, 44, intense = true)
        ensureAnimating()
    }

    private fun spawnDust(originRect: RectF, count: Int, intense: Boolean) {
        val cx = originRect.centerX()
        val cy = originRect.centerY()
        val colors = intArrayOf(
            Color.parseColor("#FFFFFF"),
            Color.parseColor("#FFE57F"),
            Color.parseColor("#80D8FF"),
            Color.parseColor("#EA80FC")
        )
        for (i in 0 until count) {
            val sx = originRect.left + rng.nextFloat() * originRect.width().coerceAtLeast(1f)
            val sy = originRect.top + rng.nextFloat() * originRect.height().coerceAtLeast(1f)
            val angle = kotlin.math.atan2((sy - cy).toDouble(), (sx - cx).toDouble()) + (rng.nextFloat() - 0.5f) * 1.1
            val speed = ((if (intense) 120f else 70f) + rng.nextFloat() * (if (intense) 360f else 190f)) * density
            dust.add(
                DustParticle(
                    x = sx,
                    y = sy,
                    vx = kotlin.math.cos(angle).toFloat() * speed,
                    vy = kotlin.math.sin(angle).toFloat() * speed - (60f + rng.nextFloat() * 150f) * density,
                    gravity = (680f + rng.nextFloat() * 520f) * density,
                    radius = (1.3f + rng.nextFloat() * (if (intense) 2.6f else 1.8f)) * density,
                    color = colors[i % colors.size],
                    life = 0f,
                    maxLife = 0.42f + rng.nextFloat() * 0.46f
                )
            )
        }
    }

    private fun buildIrregularPolygon(radiusPx: Float, vertexCount: Int): FloatArray {
        val out = FloatArray(vertexCount * 2)
        val step = (2.0 * Math.PI) / vertexCount
        for (i in 0 until vertexCount) {
            val a = i * step + (rng.nextFloat() - 0.5f) * step * 0.45
            val r = radiusPx * (0.52f + rng.nextFloat() * 0.62f)
            out[i * 2] = kotlin.math.cos(a).toFloat() * r
            out[i * 2 + 1] = kotlin.math.sin(a).toFloat() * r
        }
        return out
    }

    private fun pickShardFillColor(isRock: Boolean, intense: Boolean): Int {
        return if (isRock) {
            when (rng.nextInt(3)) {
                0 -> Color.argb(232, 224, 228, 234)
                1 -> Color.argb(226, 198, 204, 212)
                else -> Color.argb(224, 242, 245, 250)
            }
        } else {
            when (rng.nextInt(4)) {
                0 -> Color.argb(if (intense) 235 else 210, 255, 255, 255)
                1 -> Color.argb(if (intense) 225 else 200, 244, 248, 255)
                2 -> Color.argb(if (intense) 220 else 195, 235, 240, 248)
                else -> Color.argb(if (intense) 230 else 205, 250, 252, 255)
            }
        }
    }

    private fun ensureAnimating() {
        visibility = VISIBLE
        if (!running) {
            running = true
            lastFrameNanos = 0L
            android.view.Choreographer.getInstance().postFrameCallback(frameCallback)
        }
    }

    private fun stepSimulation(dt: Float) {
        if (flashLife > 0f) {
            flashLife = (flashLife - dt).coerceAtLeast(0f)
        }
        val ringIter = rings.iterator()
        while (ringIter.hasNext()) {
            val r = ringIter.next()
            r.life += dt
            if (r.life >= r.maxLife) ringIter.remove()
        }
        val shardIter = shards.iterator()
        while (shardIter.hasNext()) {
            val s = shardIter.next()
            s.life += dt
            if (s.life >= s.maxLife) {
                shardIter.remove()
                continue
            }
            s.vy += s.gravity * dt
            s.vx *= (1f - 0.45f * dt).coerceAtLeast(0.85f)
            s.x += s.vx * dt
            s.y += s.vy * dt
            s.rotation += s.rotSpeed * dt
            s.tumblePhase += s.tumbleSpeed * dt
        }
        val dustIter = dust.iterator()
        while (dustIter.hasNext()) {
            val d = dustIter.next()
            d.life += dt
            if (d.life >= d.maxLife) {
                dustIter.remove()
                continue
            }
            d.vy += d.gravity * dt
            d.vx *= (1f - 1.2f * dt).coerceAtLeast(0.75f)
            d.x += d.vx * dt
            d.y += d.vy * dt
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // 1. Localized crystal flash right where the glass broke
        val fRect = flashRect
        if (fRect != null && flashLife > 0f) {
            val t = (flashLife / flashMaxLife).coerceIn(0f, 1f)
            fillPaint.color = flashColor
            fillPaint.alpha = (210 * t * t).toInt().coerceIn(0, 220)
            canvas.drawRoundRect(fRect, 12f * density, 12f * density, fillPaint)
        }

        // 2. Expanding shockwave rings + radial impact spikes
        for (r in rings) {
            val p = (r.life / r.maxLife).coerceIn(0f, 1f)
            val ease = 1f - (1f - p) * (1f - p)
            val radius = r.maxRadius * ease
            val alpha = ((1f - p) * 230).toInt().coerceIn(0, 230)
            ringPaint.color = r.color
            ringPaint.alpha = alpha
            ringPaint.strokeWidth = r.strokeWidth * (1f - p * 0.65f)
            canvas.drawCircle(r.cx, r.cy, radius, ringPaint)

            if (r.rayCount > 0 && p < 0.72f) {
                val rayAlpha = (((0.72f - p) / 0.72f) * 235).toInt().coerceIn(0, 235)
                ringPaint.alpha = rayAlpha
                ringPaint.strokeWidth = (1.8f * density) * (1f - p)
                val innerR = radius * 0.45f
                val outerR = radius * 1.18f
                for (k in 0 until r.rayCount) {
                    val a = (k.toDouble() / r.rayCount) * 2.0 * Math.PI + 0.25
                    val cosA = kotlin.math.cos(a).toFloat()
                    val sinA = kotlin.math.sin(a).toFloat()
                    canvas.drawLine(
                        r.cx + cosA * innerR,
                        r.cy + sinA * innerR,
                        r.cx + cosA * outerR,
                        r.cy + sinA * outerR,
                        ringPaint
                    )
                }
            }
        }

        // 3. 3D-tumbling polygonal glass slabs & angular rock chunks
        for (s in shards) {
            val p = (s.life / s.maxLife).coerceIn(0f, 1f)
            val fade = if (p < 0.65f) 1f else ((1f - p) / 0.35f).coerceIn(0f, 1f)
            val tumbleScale = kotlin.math.cos(s.tumblePhase.toDouble()).toFloat()
            val absTumble = kotlin.math.abs(tumbleScale).coerceAtLeast(0.18f)

            polyPath.reset()
            polyPath.moveTo(s.verts[0], s.verts[1])
            var vi = 2
            while (vi < s.verts.size) {
                polyPath.lineTo(s.verts[vi], s.verts[vi + 1])
                vi += 2
            }
            polyPath.close()

            canvas.save()
            canvas.translate(s.x, s.y)
            canvas.rotate(s.rotation)
            canvas.scale(if (tumbleScale >= 0f) absTumble else -absTumble, 1f)

            // Beveled depth shadow for weighty crystal/rock feel
            canvas.save()
            canvas.translate(1.4f * density, 1.8f * density)
            shadowPaint.alpha = (115 * fade).toInt().coerceIn(0, 130)
            canvas.drawPath(polyPath, shadowPaint)
            canvas.restore()

            // Main shard body
            fillPaint.color = s.fillColor
            fillPaint.alpha = (Color.alpha(s.fillColor) * fade).toInt().coerceIn(0, 255)
            canvas.drawPath(polyPath, fillPaint)

            // Specular glint flash when shard face catches the light mid-tumble!
            if (absTumble > 0.84f && !s.isRockChunk) {
                val glintIntensity = ((absTumble - 0.84f) / 0.16f) * fade
                glintPaint.alpha = (190 * glintIntensity).toInt().coerceIn(0, 210)
                canvas.drawPath(polyPath, glintPaint)
            }

            // Crisp fractured glass/crystal rim
            rimPaint.color = s.rimColor
            rimPaint.alpha = (235 * fade).toInt().coerceIn(0, 240)
            rimPaint.strokeWidth = (if (s.isRockChunk) 1.5f else 1.15f) * density
            canvas.drawPath(polyPath, rimPaint)

            canvas.restore()
        }

        // 4. Sparkling glass dust & rock grit particles
        for (d in dust) {
            val p = (d.life / d.maxLife).coerceIn(0f, 1f)
            val fade = (1f - p).coerceIn(0f, 1f)
            fillPaint.color = d.color
            fillPaint.alpha = (240 * fade).toInt().coerceIn(0, 245)
            canvas.drawCircle(d.x, d.y, d.radius * (0.4f + 0.6f * fade), fillPaint)
        }
    }
}

class PachinkoCrtPuchunView(context: Context) : View(context) {
    private val density = context.resources.displayMetrics.density
    private var progress: Float = 1f
    private var animator: android.animation.ValueAnimator? = null

    private val blackPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.FILL
        color = Color.BLACK
    }
    private val glowPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.FILL
        color = Color.parseColor("#CC7DF9FF")
    }
    private val corePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.FILL
        color = Color.WHITE
    }
    private val rect = android.graphics.RectF()

    init {
        isClickable = false
        isFocusable = false
        visibility = GONE
    }

    fun playPuchun() {
        animator?.cancel()
        progress = 0f
        visibility = VISIBLE
        alpha = 1f
        animator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 430L
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { anim ->
                progress = anim.animatedValue as Float
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    visibility = GONE
                    alpha = 0f
                }
            })
            start()
        }
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w * 0.5f
        val cy = h * 0.5f
        val p = progress

        when {
            // Phase 1 (0.00..0.34): 画面全体が上下から黒に潰れ、中央へ横一線の白い光線が収束
            p < 0.34f -> {
                val t = (p / 0.34f).coerceIn(0f, 1f)
                val eased = t * t
                blackPaint.alpha = (180 + (75 * t).toInt()).coerceIn(0, 255)
                val bandHalfH = ((1f - eased) * h * 0.5f).coerceAtLeast(2.2f * density)
                // 上下の黒シャッター
                canvas.drawRect(0f, 0f, w, (cy - bandHalfH).coerceAtLeast(0f), blackPaint)
                canvas.drawRect(0f, (cy + bandHalfH).coerceAtMost(h), w, h, blackPaint)
                // 中央の眩しい白い光帯（潰れるほど明るく鋭くなる）
                val glowHalfH = (bandHalfH * 1.45f).coerceAtMost(24f * density)
                glowPaint.alpha = (40 + (190 * eased).toInt()).coerceIn(0, 235)
                rect.set(0f, cy - glowHalfH, w, cy + glowHalfH)
                canvas.drawRect(rect, glowPaint)

                corePaint.alpha = (90 + (165 * eased).toInt()).coerceIn(0, 255)
                val coreHalfH = (bandHalfH * 0.55f).coerceAtLeast(1.8f * density).coerceAtMost(10f * density)
                rect.set(0f, cy - coreHalfH, w, cy + coreHalfH)
                canvas.drawRect(rect, corePaint)
            }
            // Phase 2 (0.34..0.64): 横一線の光が画面ど真ん中の1点に向かって吸い込まれ、星型に閃く
            p < 0.64f -> {
                val t = ((p - 0.34f) / 0.30f).coerceIn(0f, 1f)
                val eased = 1f - (1f - t) * (1f - t)
                blackPaint.alpha = 250
                canvas.drawRect(0f, 0f, w, h, blackPaint)

                val halfW = ((1f - eased) * cx).coerceAtLeast(3f * density)
                val halfH = ((1f - eased * 0.65f) * 3.5f * density).coerceAtLeast(1.6f * density)

                // 外側シアン〜白の光彩ライン
                glowPaint.alpha = (220 * (1f - t * 0.3f)).toInt().coerceIn(0, 255)
                rect.set(cx - halfW - 6f * density, cy - halfH * 2.4f, cx + halfW + 6f * density, cy + halfH * 2.4f)
                canvas.drawRoundRect(rect, halfH * 2f, halfH * 2f, glowPaint)

                // 真っ白な中心光線
                corePaint.alpha = 255
                rect.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
                canvas.drawRoundRect(rect, halfH, halfH, corePaint)

                // 中心点の閃光（吸い込まれた瞬間にパチッと光る）
                val dotRadius = ((10f + 14f * kotlin.math.sin(t * kotlin.math.PI).toFloat()) * density) * (1f - t * 0.65f)
                glowPaint.alpha = (210 * (1f - t * 0.45f)).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx, cy, dotRadius * 1.45f, glowPaint)
                corePaint.alpha = (255 * (1f - t * 0.35f)).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx, cy, dotRadius * 0.7f, corePaint)
            }
            // Phase 3 (0.64..0.80): 中心の点が消えた一瞬の完全暗転の「間」
            p < 0.80f -> {
                val t = ((p - 0.64f) / 0.16f).coerceIn(0f, 1f)
                blackPaint.alpha = 250
                canvas.drawRect(0f, 0f, w, h, blackPaint)
                // 余韻の極小残光がフッと消える
                if (t < 0.5f) {
                    val fade = 1f - (t / 0.5f)
                    corePaint.alpha = (200 * fade).toInt().coerceIn(0, 255)
                    canvas.drawCircle(cx, cy, 4f * density * fade, corePaint)
                }
            }
            // Phase 4 (0.80..1.00): 暗転がパッと晴れて解放へ！
            else -> {
                val t = ((p - 0.80f) / 0.20f).coerceIn(0f, 1f)
                blackPaint.alpha = (250 * (1f - t)).toInt().coerceIn(0, 255)
                canvas.drawRect(0f, 0f, w, h, blackPaint)
            }
        }
    }
}

// --- アダプター ---
class ChatAdapter(
    private val messages: List<ChatDisplayItem>,
    private val onRegenerate: (ChatNode) -> Unit,
    private val onEditUser: (ChatNode) -> Unit,
    private val onNavigateBranch: (ChatNode, Int) -> Unit,
    private val onSelectSuggestion: (String) -> Unit,
    private val onRetrySuggestions: (ChatNode) -> Unit,
    private val onRevealSeal: (String, Int, RectF?) -> Unit = { _, _, _ -> },
    private val onSelectSuggestionA: ((String) -> Unit)? = null,
    private val onSelectSuggestionB: ((String) -> Unit)? = null,
    private val onSelectSuggestionC: ((String) -> Unit)? = null,
    private val pachinkoScopeKeyProvider: () -> String? = { null },
    private val isReplayModeProvider: () -> Boolean = { false }
) : RecyclerView.Adapter<ChatAdapter.ViewHolder>() {

    /** 再生成を押されてから結果が返るまでのノードID。この間はローディング表示にする。 */
    var retryingSuggestionNodeId: String? = null
    var retryingSuggestionStatus: String? = null
    companion object {
        const val PAYLOAD_STREAM = "stream"
    }

    private var bubbleOpacity: Int = 60
    private var bubbleWidth: Int = 670
    private var textStylePreset: ChatRichTextFormatter.Preset = ChatRichTextFormatter.Preset.NOVEL
    private var remoteFocusedSuggestionIndex: Int = -1
    private val manualReasoningOverrides = mutableMapOf<String, ChatReasoningPolicy.AccordionState>()

    fun setRemoteFocusedSuggestionIndex(index: Int) {
        if (this.remoteFocusedSuggestionIndex != index) {
            this.remoteFocusedSuggestionIndex = index
            if (messages.isNotEmpty()) {
                notifyItemChanged(messages.lastIndex)
            }
        }
    }

    fun setTextStylePreset(preset: ChatRichTextFormatter.Preset) {
        if (this.textStylePreset != preset) {
            this.textStylePreset = preset
            notifyDataSetChanged()
        }
    }

    private fun activeUserSpeakerNames(): List<String> {
        val names = mutableListOf("ケニー")
        val activeName = UserPersonaManager.activePersona?.name?.trim().orEmpty()
        if (activeName.isNotEmpty()) {
            names.add(activeName)
            val base = activeName.split(" ", "　", "（", "(").firstOrNull()?.trim().orEmpty()
            if (base.isNotEmpty() && base !in names) names.add(base)
        }
        return names
    }

    private fun formatKvCacheFooter(node: ChatNode?): Pair<String, Int>? {
        val prompt = node?.promptTokens ?: return null
        if (prompt <= 0) return null
        val cached = (node.cachedTokens ?: 0).coerceIn(0, prompt)
        val written = node.cacheWriteTokens ?: 0
        val hitPct = ((cached * 100.0) / prompt).toInt().coerceIn(0, 100)
        val elapsedPart = node.elapsedSincePrevTurnSec?.let { sec ->
            " · ⏱+${ChatKvCacheMonitor.formatCompactElapsed(sec)}"
        }.orEmpty()
        var cumPrompt = 0L
        var cumCached = 0L
        var cumTurns = 0
        for (item in messages) {
            val n = item.node
            if (!n.isUser) {
                val p = n.promptTokens ?: 0
                if (p > 0) {
                    cumPrompt += p.toLong()
                    cumCached += (n.cachedTokens ?: 0).coerceIn(0, p).toLong()
                    cumTurns++
                }
            }
            if (n.id == node.id) break
        }
        val cumPart = if (cumTurns >= 2 && cumPrompt > 0L) {
            val cumPct = ((cumCached * 100.0) / cumPrompt).toInt().coerceIn(0, 100)
            " · 累計${cumPct}%"
        } else {
            ""
        }
        val costPart = node.usageCostUsd?.let { c ->
            if (c > 0.0) String.format(java.util.Locale.US, " · \$%.5f", c) else ""
        }.orEmpty()
        val provPart = node.cacheProvider?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
        return when {
            cached > 0 ->
                "⚡ KV ${hitPct}% (${cached}/${prompt} tok${if (written > 0) " · 書込${written}" else ""}$elapsedPart$cumPart$costPart$provPart)" to Color.parseColor("#7CE8B8")
            written > 0 ->
                "📝 KV書込 ${written}/${prompt} tok$elapsedPart$cumPart$costPart$provPart" to Color.parseColor("#FFD27F")
            else ->
                "KV 0% (${prompt} tok$elapsedPart$cumPart$costPart$provPart)" to Color.parseColor("#9A9AA8")
        }
    }

    private var pachinkoPendingStartMs: Long = 0L

    private fun formatPachinkoReserveOrb(rawStatus: String): CharSequence {
        val now = android.os.SystemClock.uptimeMillis()
        if (pachinkoPendingStartMs == 0L || (now - pachinkoPendingStartMs) > 120_000L) {
            pachinkoPendingStartMs = now
        }
        val elapsedSec = ((now - pachinkoPendingStartMs) / 1000L).toInt()
        val customStages = ChatRichTextFormatter.activeDrivePreset?.effects?.reserveStages.orEmpty()
        val matchedStage = customStages.firstOrNull { elapsedSec >= it.minSec }
        val (orb, label, colorHex) = if (matchedStage != null) {
            Triple(matchedStage.orb, matchedStage.label, matchedStage.colorHex)
        } else when {
            elapsedSec >= 20 -> Triple("🌈", "虹保留!! 超激アツ確定!!", "#FF00FF")
            elapsedSec >= 13 -> Triple("🟡", "金保留!! 激アツ!!", "#FFFF00")
            elapsedSec >= 8 -> Triple("🔴", "赤保留!! 熱いぞ!!", "#FF0000")
            elapsedSec >= 4 -> Triple("🟢", "緑保留! チャンス", "#00FF00")
            elapsedSec >= 2 -> Triple("🔵", "青保留… 反応あり", "#00FFFF")
            else -> Triple("⚪", "保留変化待ち…", "#FFFFFF")
        }
        val ssb = SpannableStringBuilder("$orb $label\n$rawStatus")
        val firstLineEnd = ssb.indexOf("\n").coerceAtLeast(0)
        ssb.setSpan(ForegroundColorSpan(Color.parseColor(colorHex)), 0, firstLineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        ssb.setSpan(android.text.style.StyleSpan(Typeface.BOLD), 0, firstLineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        ssb.setSpan(RelativeSizeSpan(1.08f), 0, firstLineEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        return ssb
    }

    fun resetPachinkoPendingTimer() {
        pachinkoPendingStartMs = 0L
    }

    private fun applyRichAiText(textView: TextView, displayText: String, modelFooter: String?, node: ChatNode? = null) {
        val density = textView.context.resources.displayMetrics.density
        val isStatus = displayText.startsWith("推論中") ||
            displayText.startsWith("思考中") ||
            ChatPendingBubble.isPending(displayText) ||
            displayText.startsWith("🧠") ||
            displayText.startsWith("📥")
        if (isStatus && textStylePreset == ChatRichTextFormatter.Preset.PACHINKO_FEVER) {
            textView.movementMethod = null
            if (ChatRichTextFormatter.lightweightMode) {
                textView.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            } else {
                textView.setShadowLayer(4f, 0f, 0f, Color.argb(200, 255, 190, 0))
            }
            val orbText = formatPachinkoReserveOrb(displayText)
            textView.text = orbText
            return
        }
        if (isStatus || textStylePreset == ChatRichTextFormatter.Preset.PLAIN) {
            textView.movementMethod = null
            textView.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            val clean = if (isStatus) displayText else ChatRichTextFormatter.stripMarkup(displayText)
            val kvFooter = if (!isStatus) formatKvCacheFooter(node) else null
            if ((modelFooter != null || kvFooter != null) && !isStatus) {
                val ssb = SpannableStringBuilder(clean)
                if (modelFooter != null) {
                    ssb.append("\n\n")
                    val start = ssb.length
                    ssb.append("via $modelFooter")
                    ssb.setSpan(ForegroundColorSpan(Color.GRAY), start, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    ssb.setSpan(RelativeSizeSpan(0.7f), start, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                if (kvFooter != null) {
                    ssb.append(if (modelFooter != null) "\n" else "\n\n")
                    val kStart = ssb.length
                    ssb.append(kvFooter.first)
                    ssb.setSpan(ForegroundColorSpan(kvFooter.second), kStart, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    ssb.setSpan(RelativeSizeSpan(0.68f), kStart, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                textView.text = ssb
            } else {
                textView.text = clean
            }
            return
        }
        if (ChatRichTextFormatter.lightweightMode) {
            textView.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
        } else {
            textView.setShadowLayer(3.5f, 0f, 1.2f, Color.argb(175, 0, 0, 0))
        }
        val sGameEnabledForDisplay = textStylePreset == ChatRichTextFormatter.Preset.PACHINKO_FEVER &&
            PachinkoSGamePolicy.loadConfig(
                textView.context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            ).enabled
        val allowSealForNode = when {
            !sGameEnabledForDisplay -> true
            node?.allowPachinkoSeal != null -> node.allowPachinkoSeal == true
            else -> true
        }
        val allowAutoSealFallback = when {
            !sGameEnabledForDisplay -> true
            node?.allowPachinkoSeal == true -> true
            else -> false
        }
        val formatted = ChatRichTextFormatter.format(
            rawText = displayText,
            preset = textStylePreset,
            density = density,
            userNames = activeUserSpeakerNames(),
            nodeId = node?.id,
            onRevealSeal = { revealedId, hitCount, sealRect -> onRevealSeal(revealedId, hitCount, sealRect) },
            allowSeal = allowSealForNode,
            allowAutoSealFallback = allowAutoSealFallback
        )
        if (textStylePreset == ChatRichTextFormatter.Preset.PACHINKO_FEVER) {
            textView.movementMethod = android.text.method.LinkMovementMethod.getInstance()
            textView.highlightColor = Color.TRANSPARENT
        } else {
            textView.movementMethod = null
        }
        val kvFooter = formatKvCacheFooter(node)
        if (modelFooter != null || kvFooter != null) {
            val ssb = SpannableStringBuilder(formatted)
            if (modelFooter != null) {
                ssb.append("\n\n")
                val start = ssb.length
                ssb.append("via $modelFooter")
                ssb.setSpan(ForegroundColorSpan(Color.GRAY), start, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(RelativeSizeSpan(0.7f), start, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (kvFooter != null) {
                ssb.append(if (modelFooter != null) "\n" else "\n\n")
                val kStart = ssb.length
                ssb.append(kvFooter.first)
                ssb.setSpan(ForegroundColorSpan(kvFooter.second), kStart, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(RelativeSizeSpan(0.68f), kStart, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            textView.text = ssb
        } else {
            textView.text = formatted
        }
        if (textStylePreset == ChatRichTextFormatter.Preset.PACHINKO_FEVER) {
            textView.post {
                (textView.context as? ChatOverlayActivity)?.checkPachinkoSweetSpotArming()
            }
        }
    }

    init {
        setHasStableIds(true)
    }

    private fun effectiveReasoningPhase(node: ChatNode): ChatReasoningPolicy.Phase {
        if (node.reasoningPhase == ChatReasoningPolicy.Phase.THINKING) {
            val active = ChatGenerationManager.isGenerating &&
                ChatGenerationManager.activeAiNodeId == node.id
            return if (active) {
                ChatReasoningPolicy.Phase.THINKING
            } else {
                ChatReasoningPolicy.Phase.FINISHED
            }
        }
        if (node.reasoningPhase == ChatReasoningPolicy.Phase.FINISHED || !node.reasoningText.isNullOrBlank()) {
            return ChatReasoningPolicy.Phase.FINISHED
        }
        return ChatReasoningPolicy.Phase.NONE
    }

    private fun bindReasoningSection(holder: ViewHolder, node: ChatNode) {
        val phase = effectiveReasoningPhase(node)
        val reasoning = node.reasoningText?.trim().orEmpty()
        if (phase == ChatReasoningPolicy.Phase.NONE || (reasoning.isEmpty() && phase != ChatReasoningPolicy.Phase.THINKING)) {
            holder.layoutReasoningSection.visibility = View.GONE
            holder.btnReasoningHeader.setOnClickListener(null)
            return
        }

        holder.layoutReasoningSection.visibility = View.VISIBLE
        holder.tvReasoningHeader.text = ChatReasoningPolicy.headerLabel(phase, node.reasoningDurationMs)
        holder.tvReasoningBody.text = reasoning

        val state = ChatReasoningPolicy.resolveAccordion(phase, manualReasoningOverrides[node.id])
        val expanded = state == ChatReasoningPolicy.AccordionState.EXPANDED && reasoning.isNotEmpty()
        holder.layoutReasoningBody.visibility = if (expanded) View.VISIBLE else View.GONE
        holder.ivReasoningChevron.rotation = if (expanded) 180f else 0f

        holder.btnReasoningHeader.setOnClickListener {
            val currentPhase = effectiveReasoningPhase(node)
            val currentState = ChatReasoningPolicy.resolveAccordion(
                currentPhase,
                manualReasoningOverrides[node.id]
            )
            val next = if (currentState == ChatReasoningPolicy.AccordionState.EXPANDED) {
                ChatReasoningPolicy.AccordionState.COLLAPSED
            } else {
                ChatReasoningPolicy.AccordionState.EXPANDED
            }
            manualReasoningOverrides[node.id] = next
            val pos = holder.bindingAdapterPosition
            if (pos in messages.indices) {
                notifyItemChanged(pos)
            }
        }
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.any { it == PAYLOAD_STREAM }) {
            bindStreamingPayload(holder, messages[position].node)
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    fun bindStreamingPayload(holder: ViewHolder, node: ChatNode) {
        if (node.isUser) {
            holder.textUser.text = node.text
            holder.itemView.requestLayout()
            return
        }
        bindReasoningSection(holder, node)
        val visible = ChatSuggestionParser.visibleText(node.text)
        val hasReasoning = effectiveReasoningPhase(node) != ChatReasoningPolicy.Phase.NONE
        if (hasReasoning && ChatPendingBubble.isPending(visible)) {
            holder.textAi.text = ""
            holder.textAi.visibility = View.GONE
        } else {
            holder.textAi.visibility = View.VISIBLE
            applyRichAiText(holder.textAi, visible, null)
        }
        val streaming = (ChatGenerationManager.isGenerating && ChatGenerationManager.activeAiNodeId == node.id) ||
            node.text.startsWith("思考中") ||
            node.text.startsWith("推論中") ||
            ChatPendingBubble.isPending(node.text) ||
            node.text.startsWith("🧠") ||
            node.text.startsWith("📥")
        holder.btnAiRegen.visibility = if (streaming) View.GONE else View.VISIBLE
        holder.btnAiCopy.visibility = if (streaming) View.GONE else View.VISIBLE
        bindSuggestionViews(holder, node, isLastMessage = true)
        holder.itemView.requestLayout()
    }

    override fun onViewAttachedToWindow(holder: ViewHolder) {
        super.onViewAttachedToWindow(holder)
        val pos = holder.bindingAdapterPosition
        if (pos !in messages.indices) return
        onBindViewHolder(holder, pos)
    }

    override fun onViewRecycled(holder: ViewHolder) {
        stopSuggestPulse(holder)
        super.onViewRecycled(holder)
    }

    private fun bindSuggestionViews(holder: ViewHolder, node: ChatNode, isLastMessage: Boolean) {
        val prefs = holder.itemView.context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val enabled = prefs.getBoolean("chat_suggest_reply", true)
        val generatingThis = ChatGenerationManager.isGenerating &&
            ChatGenerationManager.activeAiNodeId == node.id
        val phase = ChatSuggestionUiPolicy.phase(
            enabled = enabled,
            isLastMessage = isLastMessage,
            isUser = node.isUser,
            generatingThis = generatingThis,
            retryingThis = retryingSuggestionNodeId == node.id,
            rawText = node.text,
            suggestionA = node.suggestionA,
            suggestionB = node.suggestionB,
            suggestionC = node.suggestionC
        )
        when (phase) {
            ChatSuggestionUiPolicy.Phase.HIDDEN -> {
                stopSuggestPulse(holder)
                holder.layoutSuggestions.visibility = View.GONE
            }
            ChatSuggestionUiPolicy.Phase.GENERATING -> {
                holder.layoutSuggestions.visibility = View.VISIBLE
                holder.layoutSuggestLoading.visibility = View.VISIBLE
                holder.layoutSuggestChoices.visibility = View.GONE
                holder.btnSuggestRetry.visibility = View.GONE
                holder.tvSuggestLoading.text = if (retryingSuggestionNodeId == node.id && !retryingSuggestionStatus.isNullOrBlank()) {
                    retryingSuggestionStatus
                } else {
                    ChatSuggestionUiPolicy.LOADING_LABEL
                }
                startSuggestPulse(holder)
            }
            ChatSuggestionUiPolicy.Phase.FAILED -> {
                stopSuggestPulse(holder)
                if (isReplayModeProvider()) {
                    holder.layoutSuggestions.visibility = View.GONE
                    holder.btnSuggestRetry.visibility = View.GONE
                } else {
                    // 返信は終わったのに候補が取れなかった。履歴から作り直すボタンだけ出す
                    holder.layoutSuggestions.visibility = View.VISIBLE
                    holder.layoutSuggestLoading.visibility = View.GONE
                    holder.layoutSuggestChoices.visibility = View.GONE
                    holder.btnSuggestRetry.visibility = View.VISIBLE
                    holder.btnSuggestRetry.text = ChatSuggestionUiPolicy.RETRY_LABEL
                    holder.btnSuggestRetry.setOnClickListener { onRetrySuggestions(node) }
                }
            }
            ChatSuggestionUiPolicy.Phase.READY -> {
                stopSuggestPulse(holder)
                holder.layoutSuggestions.visibility = View.VISIBLE
                holder.layoutSuggestLoading.visibility = View.GONE
                holder.btnSuggestRetry.visibility = View.GONE
                holder.layoutSuggestChoices.visibility = View.VISIBLE
                val density = holder.itemView.context.resources.displayMetrics.density
                val isCasinoStyle = textStylePreset == ChatRichTextFormatter.Preset.CASINO_FEVER
                val isPachinkoStyle = textStylePreset == ChatRichTextFormatter.Preset.PACHINKO_FEVER
                val suggestPrefs = if (isPachinkoStyle) {
                    holder.itemView.context.getSharedPreferences("settings", Context.MODE_PRIVATE)
                } else {
                    null
                }
                val scopeKey = if (isPachinkoStyle) pachinkoScopeKeyProvider() else null
                val choiceAPrefix = suggestPrefs?.let { PachinkoSGamePolicy.choiceABadgePrefix(it, scopeKey) } ?: ""
                val choiceBPrefix = suggestPrefs?.let { PachinkoSGamePolicy.choiceBBadgePrefix(it, scopeKey) } ?: ""
                val choiceCPrefix = suggestPrefs?.let { PachinkoSGamePolicy.choiceCBadgePrefix(it, scopeKey) } ?: ""
                holder.btnSuggestA.text = node.suggestionA?.let {
                    ChatRichTextFormatter.formatSuggestionText("A", "$choiceAPrefix$it", 0, textStylePreset, density)
                } ?: ""
                holder.btnSuggestB.text = node.suggestionB?.let {
                    ChatRichTextFormatter.formatSuggestionText("B", "$choiceBPrefix$it", 1, textStylePreset, density)
                } ?: ""
                holder.btnSuggestC.text = node.suggestionC?.let {
                    ChatRichTextFormatter.formatSuggestionText("C", "$choiceCPrefix$it", 2, textStylePreset, density)
                } ?: ""
                holder.btnSuggestA.visibility = if (node.suggestionA.isNullOrBlank()) View.GONE else View.VISIBLE
                holder.btnSuggestB.visibility = if (node.suggestionB.isNullOrBlank()) View.GONE else View.VISIBLE
                holder.btnSuggestC.visibility = if (node.suggestionC.isNullOrBlank()) View.GONE else View.VISIBLE
                val aOnCooldown = suggestPrefs?.let { PachinkoSGamePolicy.isRouteOnCooldown(it, PachinkoSGamePolicy.Route.AFFECTIONATE, scopeKey) } ?: false
                val bOnCooldown = suggestPrefs?.let { PachinkoSGamePolicy.isRouteOnCooldown(it, PachinkoSGamePolicy.Route.POSSESSIVE, scopeKey) } ?: false
                val cOnCooldown = suggestPrefs?.let { PachinkoSGamePolicy.isRouteOnCooldown(it, PachinkoSGamePolicy.Route.SADISTIC, scopeKey) } ?: false
                holder.btnSuggestA.alpha = if (aOnCooldown) 0.45f else 1f
                holder.btnSuggestB.alpha = if (bOnCooldown) 0.45f else 1f
                holder.btnSuggestC.alpha = if (cOnCooldown) 0.45f else 1f
                holder.btnSuggestA.setOnClickListener {
                    val txt = node.suggestionA ?: ""
                    if (isPachinkoStyle && onSelectSuggestionA != null) {
                        onSelectSuggestionA.invoke(txt)
                    } else {
                        onSelectSuggestion(txt)
                    }
                }
                holder.btnSuggestB.setOnClickListener {
                    val txt = node.suggestionB ?: ""
                    if (isPachinkoStyle && onSelectSuggestionB != null) {
                        onSelectSuggestionB.invoke(txt)
                    } else {
                        onSelectSuggestion(txt)
                    }
                }
                holder.btnSuggestC.setOnClickListener {
                    val txt = node.suggestionC ?: ""
                    if (isPachinkoStyle && onSelectSuggestionC != null) {
                        onSelectSuggestionC.invoke(txt)
                    } else {
                        onSelectSuggestion(txt)
                    }
                }
                val chipPairs = listOf(
                    holder.btnSuggestA to holder.defaultSuggestBgA,
                    holder.btnSuggestB to holder.defaultSuggestBgB,
                    holder.btnSuggestC to holder.defaultSuggestBgC
                )
                chipPairs.forEachIndexed { idx, (btn, origBg) ->
                    val focused = isLastMessage && remoteFocusedSuggestionIndex == idx
                    when {
                        isPachinkoStyle -> {
                            btn.setShadowLayer(4f * density, 0f, 0f, Color.argb(190, 0, 0, 0))
                            btn.scaleX = if (focused) 1.03f else 1f
                            btn.scaleY = if (focused) 1.03f else 1f
                            btn.background = if (focused) {
                                GradientDrawable(
                                    GradientDrawable.Orientation.LEFT_RIGHT,
                                    intArrayOf(
                                        Color.parseColor("#F5FF0000"),
                                        Color.parseColor("#F5FFFF00"),
                                        Color.parseColor("#F500FF00"),
                                        Color.parseColor("#F500FFFF"),
                                        Color.parseColor("#F5FF00FF")
                                    )
                                ).apply {
                                    cornerRadius = 14f * density
                                    setStroke((3.2f * density).toInt().coerceAtLeast(4), Color.parseColor("#FFFFFFFF"))
                                }
                            } else {
                                when (idx) {
                                    0 -> GradientDrawable(
                                        GradientDrawable.Orientation.LEFT_RIGHT,
                                        intArrayOf(Color.parseColor("#EE00796B"), Color.parseColor("#EE26A69A"))
                                    ).apply {
                                        cornerRadius = 14f * density
                                        setStroke((2.2f * density).toInt().coerceAtLeast(3), Color.parseColor("#FF80CBC4"))
                                    }
                                    1 -> GradientDrawable(
                                        GradientDrawable.Orientation.LEFT_RIGHT,
                                        intArrayOf(Color.parseColor("#EEB71C1C"), Color.parseColor("#EEE91E63"))
                                    ).apply {
                                        cornerRadius = 14f * density
                                        setStroke((2.4f * density).toInt().coerceAtLeast(3), Color.parseColor("#FFFFD54F"))
                                    }
                                    else -> GradientDrawable(
                                        GradientDrawable.Orientation.LEFT_RIGHT,
                                        intArrayOf(Color.parseColor("#EEB800CC"), Color.parseColor("#EE0088FF"))
                                    ).apply {
                                        cornerRadius = 14f * density
                                        setStroke((2.4f * density).toInt().coerceAtLeast(3), Color.parseColor("#FF00FFFF"))
                                    }
                                }
                            }
                        }
                        isCasinoStyle -> {
                            btn.setShadowLayer(3.5f * density, 0f, 0f, Color.argb(180, 0, 0, 0))
                            btn.scaleX = if (focused) 1.025f else 1f
                            btn.scaleY = if (focused) 1.025f else 1f
                            btn.background = if (focused) {
                                GradientDrawable(
                                    GradientDrawable.Orientation.LEFT_RIGHT,
                                    intArrayOf(
                                        Color.parseColor("#CCFF2A6D"),
                                        Color.parseColor("#CCFFB800"),
                                        Color.parseColor("#CC00D4FF")
                                    )
                                ).apply {
                                    cornerRadius = 14f * density
                                    setStroke((2.8f * density).toInt().coerceAtLeast(3), Color.parseColor("#FFFFF59D"))
                                }
                            } else {
                                GradientDrawable(
                                    GradientDrawable.Orientation.LEFT_RIGHT,
                                    intArrayOf(Color.parseColor("#D9241226"), Color.parseColor("#D93D1A2B"))
                                ).apply {
                                    cornerRadius = 14f * density
                                    setStroke((1.5f * density).toInt().coerceAtLeast(2), Color.parseColor("#E6FFD700"))
                                }
                            }
                        }
                        else -> {
                            btn.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
                            btn.scaleX = 1f
                            btn.scaleY = 1f
                            if (focused) {
                                btn.background = GradientDrawable().apply {
                                    cornerRadius = 14f * density
                                    setColor(Color.parseColor("#55FA2D48"))
                                    setStroke((2.5f * density).toInt().coerceAtLeast(3), Color.parseColor("#FA2D48"))
                                }
                            } else {
                                btn.background = origBg
                            }
                        }
                    }
                }
            }
        }
    }

    private fun startSuggestPulse(holder: ViewHolder) {
        if (holder.suggestPulse?.isRunning == true) return
        stopSuggestPulse(holder)
        val views = listOf(
            holder.tvSuggestLoading,
            holder.suggestSkelA,
            holder.suggestSkelB,
            holder.suggestSkelC
        )
        val anims = views.mapIndexed { index, view ->
            ObjectAnimator.ofFloat(view, View.ALPHA, 0.35f, 1f).apply {
                duration = 650
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                startDelay = index * 90L
            }
        }
        holder.suggestPulse = AnimatorSet().apply {
            playTogether(anims)
            start()
        }
    }

    private fun stopSuggestPulse(holder: ViewHolder) {
        holder.suggestPulse?.cancel()
        holder.suggestPulse = null
        holder.tvSuggestLoading.alpha = 1f
        holder.suggestSkelA.alpha = 1f
        holder.suggestSkelB.alpha = 1f
        holder.suggestSkelC.alpha = 1f
    }

    override fun getItemId(position: Int): Long {
        return messages[position].node.id.hashCode().toLong()
    }

    fun setBubbleOpacity(opacity: Int) {
        this.bubbleOpacity = opacity
        notifyDataSetChanged()
    }

    fun setBubbleWidth(width: Int) {
        this.bubbleWidth = width
        notifyDataSetChanged()
    }

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val containerAi: LinearLayout = view.findViewById(R.id.container_ai)
        val bubbleAi: LinearLayout = view.findViewById(R.id.bubble_ai)
        val defaultBubbleAiBg: android.graphics.drawable.Drawable? = bubbleAi.background
        var pachinkoBubbleBg: PachinkoBubbleNeonDrawable? = null
        val layoutReasoningSection: LinearLayout = view.findViewById(R.id.layout_reasoning_section)
        val btnReasoningHeader: LinearLayout = view.findViewById(R.id.btn_reasoning_header)
        val tvReasoningHeader: TextView = view.findViewById(R.id.tv_reasoning_header)
        val ivReasoningChevron: ImageView = view.findViewById(R.id.iv_reasoning_chevron)
        val layoutReasoningBody: LinearLayout = view.findViewById(R.id.layout_reasoning_body)
        val tvReasoningBody: TextView = view.findViewById(R.id.tv_reasoning_body)
        val textAi: TextView = view.findViewById(R.id.text_message_ai)
        val imageAi: ImageView = view.findViewById(R.id.image_message_ai)
        val btnAiPrev: TextView = view.findViewById(R.id.btn_ai_prev)
        val btnAiNext: TextView = view.findViewById(R.id.btn_ai_next)
        val tvAiBranch: TextView = view.findViewById(R.id.tv_ai_branch)
        val btnAiRegen: TextView = view.findViewById(R.id.btn_ai_regenerate)
        val btnAiCopy: TextView = view.findViewById(R.id.btn_ai_copy)
        val layoutSuggestions: LinearLayout = view.findViewById(R.id.layout_suggestions)
        val layoutSuggestLoading: LinearLayout = view.findViewById(R.id.layout_suggest_loading)
        val layoutSuggestChoices: LinearLayout = view.findViewById(R.id.layout_suggest_choices)
        val tvSuggestLoading: TextView = view.findViewById(R.id.tv_suggest_loading)
        val suggestSkelA: View = view.findViewById(R.id.suggest_skel_a)
        val suggestSkelB: View = view.findViewById(R.id.suggest_skel_b)
        val suggestSkelC: View = view.findViewById(R.id.suggest_skel_c)
        val btnSuggestA: TextView = view.findViewById(R.id.btn_suggest_a)
        val btnSuggestB: TextView = view.findViewById(R.id.btn_suggest_b)
        val btnSuggestC: TextView = view.findViewById(R.id.btn_suggest_c)
        val defaultSuggestBgA = btnSuggestA.background
        val defaultSuggestBgB = btnSuggestB.background
        val defaultSuggestBgC = btnSuggestC.background
        val btnSuggestRetry: TextView = view.findViewById(R.id.btn_suggest_retry)
        var suggestPulse: AnimatorSet? = null

        val containerUser: LinearLayout = view.findViewById(R.id.container_user)
        val textUser: TextView = view.findViewById(R.id.text_message_user)
        val btnUserEdit: TextView = view.findViewById(R.id.btn_user_edit)
        val btnUserPrev: TextView = view.findViewById(R.id.btn_user_prev)
        val btnUserNext: TextView = view.findViewById(R.id.btn_user_next)
        val tvUserBranch: TextView = view.findViewById(R.id.tv_user_branch)
        val btnUserCopy: TextView = view.findViewById(R.id.btn_user_copy)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_chat_message, parent, false)
        return ViewHolder(view)
    }

    private fun copyToClipboard(context: Context, text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText("chat_message", text)
        clipboard.setPrimaryClip(clip)
        Toast.makeText(context, "クリップボードにコピーしました。", Toast.LENGTH_SHORT).show()
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = messages[position]
        val node = item.node
        val alpha = (bubbleOpacity * 2.55).toInt().coerceIn(0, 255)
        
        val density = holder.itemView.context.resources.displayMetrics.density
        val maxWidthPx = (bubbleWidth * density).toInt()

        if (node.isUser) {
            holder.containerAi.visibility = View.GONE
            holder.containerUser.visibility = View.VISIBLE
            
            holder.textUser.text = node.text
            holder.textUser.background.alpha = alpha
            
            holder.textUser.maxWidth = maxWidthPx
            holder.textUser.minWidth = maxWidthPx
            holder.containerUser.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                width = maxWidthPx
            }

            holder.btnUserEdit.setOnClickListener { onEditUser(node) }
            holder.btnUserCopy.setOnClickListener { copyToClipboard(holder.itemView.context, node.text) }

            if (item.siblingCount > 1) {
                holder.tvUserBranch.visibility = View.VISIBLE
                holder.btnUserPrev.visibility = View.VISIBLE
                holder.btnUserNext.visibility = View.VISIBLE
                holder.tvUserBranch.text = "${item.siblingIndex + 1}/${item.siblingCount}"
                holder.btnUserPrev.setOnClickListener { onNavigateBranch(node, item.siblingIndex - 1) }
                holder.btnUserNext.setOnClickListener { onNavigateBranch(node, item.siblingIndex + 1) }
                
                holder.btnUserPrev.alpha = if (item.siblingIndex > 0) 1.0f else 0.3f
                holder.btnUserNext.alpha = if (item.siblingIndex < item.siblingCount - 1) 1.0f else 0.3f
                holder.btnUserPrev.isEnabled = item.siblingIndex > 0
                holder.btnUserNext.isEnabled = item.siblingIndex < item.siblingCount - 1
            } else {
                holder.tvUserBranch.visibility = View.GONE
                holder.btnUserPrev.visibility = View.GONE
                holder.btnUserNext.visibility = View.GONE
            }

        } else {
            holder.containerAi.visibility = View.VISIBLE
            holder.containerUser.visibility = View.GONE
            
            // HTMLの<img>タグ、またはMarkdownの![...] (url) をパースして画像があれば表示するわよ！
            val imgRegex = "(?i)<img[^>]+src=\"([^\"]+)\"[^>]*>".toRegex()
            val mdImgRegex = """!\[.*?\]\((.*?)\)""".toRegex()
            
            var imageUrl: String? = null
            var cleanText = node.text
            
            val htmlMatch = imgRegex.find(node.text)
            if (htmlMatch != null) {
                imageUrl = htmlMatch.groups[1]?.value
                cleanText = node.text.replace(imgRegex, "").trim()
            } else {
                val mdMatch = mdImgRegex.find(node.text)
                if (mdMatch != null) {
                    imageUrl = mdMatch.groups[1]?.value
                    cleanText = node.text.replace(mdImgRegex, "").trim()
                }
            }
            
            if (!imageUrl.isNullOrEmpty()) {
                holder.imageAi.visibility = View.VISIBLE
                com.bumptech.glide.Glide.with(holder.itemView.context)
                    .load(imageUrl)
                    .into(holder.imageAi)
                
                holder.imageAi.setOnClickListener {
                    val context = holder.itemView.context
                    val dialog = android.app.Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
                    val frameLayout = android.widget.FrameLayout(context).apply {
                        setBackgroundColor(android.graphics.Color.BLACK)
                        layoutParams = android.view.ViewGroup.LayoutParams(
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    }
                    val fullImageView = android.widget.ImageView(context).apply {
                        layoutParams = android.widget.FrameLayout.LayoutParams(
                            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                            android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                        )
                        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                        adjustViewBounds = true
                    }
                    com.bumptech.glide.Glide.with(context)
                        .load(imageUrl)
                        .into(fullImageView)
                    
                    frameLayout.addView(fullImageView)
                    
                    val closeListener = android.view.View.OnClickListener {
                        dialog.dismiss()
                    }
                    fullImageView.setOnClickListener(closeListener)
                    frameLayout.setOnClickListener(closeListener)
                    
                    dialog.setContentView(frameLayout)
                    dialog.show()
                }
            } else {
                holder.imageAi.visibility = View.GONE
                holder.imageAi.setOnClickListener(null)
            }
            bindReasoningSection(holder, node)
            val displayText = ChatSuggestionParser.visibleText(cleanText)
            val hasReasoning = effectiveReasoningPhase(node) != ChatReasoningPolicy.Phase.NONE

            if (hasReasoning && ChatPendingBubble.isPending(displayText)) {
                holder.textAi.text = ""
                holder.textAi.visibility = View.GONE
            } else {
                holder.textAi.visibility = View.VISIBLE
                applyRichAiText(holder.textAi, displayText, node.modelName, node)
            }
            if (textStylePreset == ChatRichTextFormatter.Preset.PACHINKO_FEVER) {
                val bg = holder.pachinkoBubbleBg ?: PachinkoBubbleNeonDrawable(
                    holder.itemView.context.resources.displayMetrics.density
                ).also { holder.pachinkoBubbleBg = it }
                bg.backdropAlpha = alpha
                if (holder.bubbleAi.background !== bg) {
                    holder.bubbleAi.background = bg
                }
            } else {
                if (holder.defaultBubbleAiBg != null && holder.bubbleAi.background !== holder.defaultBubbleAiBg) {
                    holder.bubbleAi.background = holder.defaultBubbleAiBg
                }
                holder.bubbleAi.background?.alpha = alpha
            }
            
            val bubblePadH = holder.bubbleAi.paddingLeft + holder.bubbleAi.paddingRight
            val innerTextWidthPx = (maxWidthPx - bubblePadH).coerceAtLeast(1)
            holder.textAi.maxWidth = innerTextWidthPx
            holder.textAi.minWidth = innerTextWidthPx
            holder.containerAi.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                width = maxWidthPx
            }

            holder.btnAiRegen.setOnClickListener { onRegenerate(node) }
            holder.btnAiCopy.setOnClickListener { copyToClipboard(holder.itemView.context, ChatRichTextFormatter.stripMarkup(displayText)) }
            
            if ((ChatGenerationManager.isGenerating && ChatGenerationManager.activeAiNodeId == node.id) ||
                node.text.startsWith("思考中") ||
                node.text.startsWith("推論中") ||
                ChatPendingBubble.isPending(node.text) ||
                node.text.startsWith("🧠") ||
                node.text.startsWith("📥")
            ) {
                holder.btnAiRegen.visibility = View.GONE
                holder.btnAiCopy.visibility = View.GONE
            } else {
                holder.btnAiRegen.visibility = View.VISIBLE
                holder.btnAiCopy.visibility = View.VISIBLE
            }

            if (item.siblingCount > 1) {
                holder.tvAiBranch.visibility = View.VISIBLE
                holder.btnAiPrev.visibility = View.VISIBLE
                holder.btnAiNext.visibility = View.VISIBLE
                holder.tvAiBranch.text = "${item.siblingIndex + 1}/${item.siblingCount}"
                holder.btnAiPrev.setOnClickListener { onNavigateBranch(node, item.siblingIndex - 1) }
                holder.btnAiNext.setOnClickListener { onNavigateBranch(node, item.siblingIndex + 1) }
                
                holder.btnAiPrev.alpha = if (item.siblingIndex > 0) 1.0f else 0.3f
                holder.btnAiNext.alpha = if (item.siblingIndex < item.siblingCount - 1) 1.0f else 0.3f
                holder.btnAiPrev.isEnabled = item.siblingIndex > 0
                holder.btnAiNext.isEnabled = item.siblingIndex < item.siblingCount - 1
            } else {
                holder.tvAiBranch.visibility = View.GONE
                holder.btnAiPrev.visibility = View.GONE
                holder.btnAiNext.visibility = View.GONE
            }

            bindSuggestionViews(holder, node, isLastMessage = position == messages.size - 1)
        }
    }
    override fun getItemCount() = messages.size
}

/** セッション選択用のアダプター */
class ChatSessionAdapter(
    private val sessions: List<Pair<String, String>>,
    private val onSelect: (String, String) -> Unit,
    private val onMenuClick: (String, String, View) -> Unit
) : RecyclerView.Adapter<ChatSessionAdapter.ViewHolder>() {
    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvName: TextView = view.findViewById(R.id.tv_session_name)
        val btnMenu: ImageButton = view.findViewById(R.id.btn_session_menu)
    }
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_chat_session, parent, false)
        return ViewHolder(view)
    }
    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val (id, name) = sessions[position]
        holder.tvName.text = name
        holder.itemView.setOnClickListener { onSelect(id, name) }
        holder.btnMenu.setOnClickListener { onMenuClick(id, name, it) }
    }
    override fun getItemCount() = sessions.size
}

private const val TOOL_FINDER_ACTION = "TOOL_FINDER"

class ChatOverlayActivity : androidx.appcompat.app.AppCompatActivity(), SharedPreferences.OnSharedPreferenceChangeListener, ChatGenerationManager.Listener {

    private val OPENROUTER_API_URL = "https://openrouter.ai/api/v1/chat/completions"

    /** OpenRouter未選択時に使う既定モデル */
    private val DEFAULT_OPENROUTER_MODEL = "deepseek/deepseek-v4-flash:free"

    private var chatTree = ChatTree(mutableMapOf(), null)
    private val displayMessages = mutableListOf<ChatDisplayItem>()
    private lateinit var adapter: ChatAdapter
    
    private val coroutineScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val replyNoticeOwner = Any()
    private var replyChatResumed = false
    private var replySessionPinned: String? = null
    private var currentChatId: String? = null
        set(value) {
            field = value
            if (replyChatResumed) {
                ChatReplyNotifications.viewing(this, replyNoticeOwner, value)
            }
        }

    private val replyPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        ChatReplyNotifications.configure(this, if (granted) { ChatReplyNoticePolicy.Setting.ON } else { ChatReplyNoticePolicy.Setting.OFF })
        if (!granted) {
            Toast.makeText(this, "通知はOFFです。Androidの設定から通知を許可できます。", Toast.LENGTH_LONG).show()
        }
    }

    /** 直近の読み込みで閲覧位置の復元まで済ませたか。壁紙変更時の末尾スクロール抑止用 */
    private var lastLoadScheduledViewportRestore = false
    private var currentImageEntry: ImageEntry? = null

    /** タグごとに発動させる性格（バリエーション名）の選択結果 */
    private var activeTagVariants = mutableMapOf<String, String>()

    /** 同じ画像に対して選択UIを二重に表示しないためのガード */
    private var variantPickerShownForImage: String? = null

    private lateinit var tvOpenRouterCounter: TextView
    private var kvFreshnessContainer: LinearLayout? = null
    private val autoRetriedSuggestionNodeIds = mutableSetOf<String>()

    // --- 神回リプレイモード状態 ---
    private var isReplayMode: Boolean = false
    private var replayEntry: ChatReplayManager.ReplayEntry? = null
    private var replayFullTree: ChatTree? = null
    private var replayActiveTurns: List<ChatReplayManager.ReplayTurn> = emptyList()
    private var replayCurrentAnchorNodeId: String? = null
    private var replayTurnIndex: Int = 0
    private var replayAutoPlay: Boolean = false
    private var replayCharsPerSec: Int = 70 // 10..500 文字/秒（自由調整）
    private var replayInstantMode: Boolean = false
    private var replayAutoDelayMs: Long = 2000L // 500..8000ms
    private var replayNormalTreeSnapshot: ChatTree? = null
    private var replayNormalChatIdSnapshot: String? = null
    private var replayStreamingJob: kotlinx.coroutines.Job? = null
    private var replayStreamingFinishNow: Boolean = false
    private var replayWaitingLottery: Boolean = false
    private var replayAutoNextRunnable: Runnable? = null
    private var replayControlBar: LinearLayout? = null
    private var replayStatusTitle: TextView? = null
    private var replayNextButton: TextView? = null
    private var replayAutoButton: TextView? = null
    private var replaySpeedButton: TextView? = null
    private var kvFreshnessLabel: TextView? = null
    private var kvFreshnessProgressFill: View? = null
    private val kvFreshnessHandler = Handler(Looper.getMainLooper())
    private val kvFreshnessTicker = object : Runnable {
        override fun run() {
            updateKvFreshnessBar()
            kvFreshnessHandler.postDelayed(this, 1000L)
        }
    }
    private var openRouterBalanceLabel: OpenRouterBalanceLabel? = null

    /** 残数表記の左に出す「現在のモデル」ボタン。タップでモデル選択を開く */
    private lateinit var btnCurrentModel: TextView

    private lateinit var chatInput: EditText
    private lateinit var btnSend: ImageButton
    private lateinit var btnGenerateFirstUserLine: ImageButton
    private lateinit var btnOptions: ImageButton
    private var btnCloudRefresh: ImageButton? = null
    private var fadeHandleContainer: FrameLayout? = null
    private var fadeHandlePill: View? = null
    private var fadeGuideLine: View? = null
    private var fadeValueBadge: TextView? = null
    private var lastFadeHandleTapMs: Long = 0L
    private var cloudRefreshAnim: ObjectAnimator? = null
    private var cloudSyncInFlight: Boolean = false

    // Bluetooth リモコン＆カーソル連動／ホバー自動スクロール用状態
    private var remoteHoverScrollDir: Int = 0
    private var remoteLastHoverX: Float = Float.NaN
    private var remoteLastHoverY: Float = Float.NaN
    private var remoteLastHoverDy: Float = 0f
    private var remoteLastHoverTimeMs: Long = 0L
    private var remoteTopExitAutoScrollUntilMs: Long = 0L
    private var remoteUiHidden: Boolean = false
    private val REMOTE_FOCUS_INPUT_BOX = 3
    private var remoteFocusedSuggestionIndex: Int = -1
    private var defaultChatInputBg: android.graphics.drawable.Drawable? = null
    private var defaultChatInputBgSaved: Boolean = false
    private val remoteHoverHandler = Handler(Looper.getMainLooper())
    private val remoteHoverRunnable = object : Runnable {
        override fun run() {
            val dir = remoteHoverScrollDir
            if (dir == 0 || !ChatRemoteController.isEnabled(this@ChatOverlayActivity)) {
                return
            }
            if (remoteTopExitAutoScrollUntilMs > 0L && System.currentTimeMillis() > remoteTopExitAutoScrollUntilMs) {
                stopRemoteHoverScroll()
        updateRemotePointerCapture(false)
                return
            }
            if (::recyclerView.isInitialized) {
                val profile = ChatRemoteController.activeProfile(this@ChatOverlayActivity)
                val sign = if (profile.hoverInvertDirection) -1 else 1
                val scrollDir = dir * sign
                if (remoteTopExitAutoScrollUntilMs > 0L && !recyclerView.canScrollVertically(scrollDir)) {
                    stopRemoteHoverScroll()
                    return
                }
                val stepPx = (profile.hoverSpeedDp * resources.displayMetrics.density).toInt().coerceAtLeast(4)
                recyclerView.scrollBy(0, scrollDir * stepPx)
            }
            remoteHoverHandler.postDelayed(this, 16L)
        }
    }

    private fun isStatusBarHidden(): Boolean =
        getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getBoolean("chat_hide_status_bar", true)

    private fun applyStatusBarVisibility() {
        val hide = isStatusBarHidden()
        val win = window ?: return
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            val lp = win.attributes
            lp.layoutInDisplayCutoutMode = if (hide) {
                android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            } else {
                android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            }
            win.attributes = lp
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            win.insetsController?.let { ctrl ->
                if (hide) {
                    ctrl.systemBarsBehavior =
                        android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    ctrl.hide(android.view.WindowInsets.Type.statusBars())
                } else {
                    ctrl.show(android.view.WindowInsets.Type.statusBars())
                }
            }
        } else {
            @Suppress("DEPRECATION")
            val flags = win.decorView.systemUiVisibility
            @Suppress("DEPRECATION")
            win.decorView.systemUiVisibility = if (hide) {
                flags or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            } else {
                flags and View.SYSTEM_UI_FLAG_FULLSCREEN.inv() and View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY.inv()
            }
        }
    }

    private fun getTopStatusInsetPx(): Float {
        if (isStatusBarHidden()) return 0f
        val insets = window?.decorView?.rootWindowInsets
        val top = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            insets?.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars())?.top ?: 0
        } else {
            @Suppress("DEPRECATION")
            insets?.systemWindowInsetTop ?: 0
        }
        return top.toFloat().coerceAtLeast(24f * resources.displayMetrics.density)
    }

    private fun updateRemotePointerCapture(wantFocus: Boolean = hasWindowFocus()) {
        val decor = window?.decorView ?: return
        val profile = ChatRemoteController.activeProfile(this)
        val shouldCapture = wantFocus &&
            ChatRemoteController.isEnabled(this) &&
            !remoteUiHidden &&
            profile.hoverMode() == ChatRemoteController.HoverScrollMode.FOLLOW &&
            profile.pointerCaptureEnabled
        if (shouldCapture) {
            decor.setOnCapturedPointerListener { _, ev ->
                if (!ChatRemoteController.isEnabled(this) || remoteUiHidden) return@setOnCapturedPointerListener false
                val p = ChatRemoteController.activeProfile(this)
                if (p.hoverMode() != ChatRemoteController.HoverScrollMode.FOLLOW) return@setOnCapturedPointerListener false
                val relY = ev.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
                val dy = if (kotlin.math.abs(relY) > 0.01f) relY else ev.y
                val relX = ev.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
                val dx = if (kotlin.math.abs(relX) > 0.01f) relX else ev.x
                val sign = if (p.hoverInvertDirection) -1f else 1f
                val multiplier = (p.hoverSpeedDp / 10f).coerceIn(0.4f, 3.2f)
                val axis = p.scrollAxis()
                val primary = when (axis) {
                    ChatRemoteController.HoverScrollAxis.HORIZONTAL -> dx
                    ChatRemoteController.HoverScrollAxis.BOTH -> if (kotlin.math.abs(dx) >= kotlin.math.abs(dy)) dx else dy
                    ChatRemoteController.HoverScrollAxis.VERTICAL -> dy
                }
                val secondary = if (axis == ChatRemoteController.HoverScrollAxis.HORIZONTAL) dy else dx
                val allowAxis = axis == ChatRemoteController.HoverScrollAxis.BOTH ||
                    kotlin.math.abs(secondary) <= kotlin.math.abs(primary) * 2.0f
                if (kotlin.math.abs(primary) >= 0.3f && allowAxis && ::recyclerView.isInitialized) {
                    val scrollPx = (primary * multiplier * sign).toInt()
                    if (scrollPx != 0) {
                        recyclerView.scrollBy(0, scrollPx)
                    }
                }
                true
            }
            if (!decor.hasPointerCapture()) {
                decor.isFocusableInTouchMode = true
                decor.requestFocus()
                decor.requestPointerCapture()
            }
        } else {
            if (decor.hasPointerCapture()) {
                decor.releasePointerCapture()
            }
            decor.setOnCapturedPointerListener(null)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyStatusBarVisibility()
        updateRemotePointerCapture(hasFocus)
    }

    private fun stopRemoteHoverScroll() {
        remoteHoverScrollDir = 0
        remoteTopExitAutoScrollUntilMs = 0L
        remoteLastHoverX = Float.NaN
        remoteLastHoverY = Float.NaN
        remoteLastHoverDy = 0f
        remoteLastHoverTimeMs = 0L
        remoteHoverHandler.removeCallbacks(remoteHoverRunnable)
    }

    private fun updateRemoteHoverScroll(dir: Int) {
        if (remoteHoverScrollDir == dir) return
        remoteHoverScrollDir = dir
        remoteHoverHandler.removeCallbacks(remoteHoverRunnable)
        if (dir != 0) {
            remoteHoverHandler.post(remoteHoverRunnable)
        }
    }

    // Gemini API 音声入力用状態
    private val REQUEST_CODE_VOICE_AUDIO = 9401
    private var btnVoiceMic: AppleMusicVoiceButton? = null
    private var activeVoiceSession: ChatGeminiVoiceManager.VoiceSession? = null
    private var isVoiceRecording: Boolean = false
    private var isVoiceProcessing: Boolean = false
    private var voiceBaseInputText: String = ""
    private var defaultChatInputHint: CharSequence = "Enter Your Message"

    private var personaPrefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    // 別端末生成のライブ受信（Drive Live Stream Watch）用状態
    private var liveWatchJob: Job? = null
    private var liveWatchSessionId: String? = null
    private var liveWatchNodeId: String? = null
    private var liveTargetText: String = ""
    private var liveDisplayedLen: Int = 0
    private val liveTypewriterHandler = Handler(Looper.getMainLooper())
    private val liveTypewriterRunnable = object : Runnable {
        override fun run() {
            val nodeId = liveWatchNodeId ?: return
            val node = chatTree.nodes[nodeId] ?: return
            val target = liveTargetText
            if (liveDisplayedLen < target.length) {
                val remaining = target.length - liveDisplayedLen
                val step = when {
                    remaining > 180 -> 14
                    remaining > 80 -> 8
                    remaining > 24 -> 4
                    else -> 2
                }
                liveDisplayedLen = (liveDisplayedLen + step).coerceAtMost(target.length)
                node.text = target.substring(0, liveDisplayedLen)
                val idx = displayMessages.indexOfLast { it.node.id == nodeId }
                if (idx >= 0) {
                    applyStreamingItemChange(idx)
                }
                if (liveDisplayedLen < target.length && replyChatResumed && liveWatchJob?.isActive == true) {
                    liveTypewriterHandler.postDelayed(this, 36L)
                }
            }
        }
    }
    private var firstUserLineGenerationJob: Job? = null
    private var firstUserLineGenerationToken = 0L
    private var isGeneratingFirstUserLine = false
    private lateinit var recyclerView: RecyclerView
    private val chatStick = ChatStickToBottom()
    private var userScrollingChat = false
    private var isChatScrolling = false
    private var lastChatScrollUptimeMs: Long = 0L
    private var lastSweetSpotCheckMs: Long = 0L
    private var bottomScrollSeq = 0
    private var viewportRestoreSeq = 0
    private var pendingGrowthCompensationView: View? = null
    private var pendingGrowthBaselineHeight: Int = -1
    private var pendingGrowthCompensationSeq: Int = -1
    private var pendingGrowthPreDrawListener: android.view.ViewTreeObserver.OnPreDrawListener? = null

    /** チャット画面のダイアログ類を Apple Music 風のポップアップテーマで統一するためのコンテキスト */
    private val md3Context: Context by lazy {
        AppleMusicSettingsUi.wrapContext(this)
    }

    private fun md3Color(attr: Int): Int = MaterialColors.getColor(md3Context, attr, 0)

    private fun Int.dp(): Int = (this * resources.displayMetrics.density).toInt()

    private fun updateCounter() {
        openRouterBalanceLabel?.refresh()
        refreshCurrentModelButton()
    }

    private fun toggleReasoningMode() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val next = ChatReasoningPolicy.toggle(prefs)
        val label = if (next == ChatReasoningPolicy.Mode.ENABLED) {
            "推論をONにしました（${ChatReasoningPolicy.Effort.fromPrefs(prefs).label}）。"
        } else {
            "推論をOFFにしました。"
        }
        Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
    }

    /** 残数表記の左の「現在のモデル」ボタンを最新化する。OpenRouter以外のエンジンでは隠す */
    private fun refreshCurrentModelButton() {
        if (!::btnCurrentModel.isInitialized) {
            return
        }
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val engine = prefs.getString("chat_llm_engine", "CLOUD")
        val provider = prefs.getString("chat_cloud_provider", "GROK")
        if (engine != "CLOUD" || provider != "OPENROUTER") {
            btnCurrentModel.visibility = View.GONE
            return
        }
        val modelId = prefs.getString("chat_openrouter_model", DEFAULT_OPENROUTER_MODEL)
        btnCurrentModel.text = modelDisplayName(modelId)
        btnCurrentModel.visibility = View.VISIBLE
    }

    /** モデルIDの表示名。キャッシュ済み一覧にあれば人間 readable な名前、無ければIDそのもの */
    private fun modelDisplayName(modelId: String?): String {
        if (modelId == null) {
            return getString(R.string.model_current_none)
        }
        if (openRouterModels.none { it.id == modelId }) {
            loadCachedOpenRouterModels()
        }
        return openRouterModels.firstOrNull { it.id == modelId }?.name ?: modelId
    }

    // タップ判定用
    private var tapCount: Int = 0
    private val tapTimeout: Long = 350L
    private val tapTimeoutHandler = Handler(Looper.getMainLooper())
    private var lastTapTime: Long = 0
    private val tapRunnable = Runnable {
        if (tapCount >= 2) {
            executeTapAction(tapCount)
        }
        tapCount = 0
    }

    private var holdRunnable: Runnable? = null
    private val holdTimeout = 400L
    private var longPressRunnable: Runnable? = null
    private val longPress1sTimeout = 1000L
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private val TOUCH_TOLERANCE = 50f
    private var suppressWallpaperTapUntilMs: Long = 0L
    private var activeSealTouchTarget: ChatRichTextFormatter.SealHitTarget? = null
    private var sealTouchDownRawX: Float = 0f
    private var sealTouchDownRawY: Float = 0f
    private var sealTouchDownTimeMs: Long = 0L
    private var sealRevealDispatchSeq: Int = 0
    // 封印連打直後の余韻（tapTimeout=350ms）のみ吸収する最小クールダウン
    private val SEAL_POST_TAP_COOLDOWN_MS = 400L

    private fun cancelWallpaperTapGesture(suppressWindowMs: Long = SEAL_POST_TAP_COOLDOWN_MS) {
        tapTimeoutHandler.removeCallbacks(tapRunnable)
        holdRunnable?.let { tapTimeoutHandler.removeCallbacks(it); holdRunnable = null }
        longPressRunnable?.let { tapTimeoutHandler.removeCallbacks(it); longPressRunnable = null }
        tapCount = 0
        lastTapTime = 0L
        val targetUntil = android.os.SystemClock.uptimeMillis() + suppressWindowMs
        if (targetUntil > suppressWallpaperTapUntilMs) {
            suppressWallpaperTapUntilMs = targetUntil
        }
        GestureDebugLog.extendWallpaperGestureSuppression(suppressWindowMs)
    }

    /** 80%激甘ゾーンに封印が入った瞬間に3D確定演出を一度だけ再生するための記録 */
    private val pachinkoArmedAnnouncedNodeIds = mutableSetOf<String>()
    private var pachinko3DKakuteiView: Pachinko3DKakuteiBannerView? = null

    /**
     * 現在画面上に実際に視認できるチャット領域の上端・下端（画面座標）を返す。
     * リモコン UI 非表示中や親レイアウトが非表示の場合は null を返す。
     */
    private fun computeVisibleChatBounds(): Pair<Float, Float>? {
        if (remoteUiHidden || !::recyclerView.isInitialized || !recyclerView.isShown) return null
        val fadeLayout = findViewById<FadingLayout>(R.id.fade_layout)
        if (fadeLayout != null && !fadeLayout.isShown) return null

        val rvLoc = IntArray(2)
        recyclerView.getLocationOnScreen(rvLoc)
        val rvTop = rvLoc[1].toFloat()
        val rvBottom = (rvLoc[1] + recyclerView.height).toFloat()
        if (rvBottom <= rvTop) return null

        val visibleTop = if (fadeLayout != null && fadeLayout.fadeEnabled) {
            val flLoc = IntArray(2)
            fadeLayout.getLocationOnScreen(flLoc)
            (flLoc[1] + fadeLayout.fadeStart + fadeLayout.fadeHeight).coerceIn(rvTop, rvBottom)
        } else {
            rvTop
        }
        if (rvBottom <= visibleTop) return null
        return visibleTop to rvBottom
    }

    /**
     * チャット枠の可視領域（上部透明化フェード終了ライン〜下端）の中央80%（上下10%ずつ内側）に
     * 未解放のパチンコ封印が少しでも触れているかを判定し、該当する封印ターゲットを返す。
     */
    private fun findArmedPachinkoSealInSweetSpot(): ChatRichTextFormatter.SealHitTarget? {
        if (ChatRichTextFormatter.currentPreset(this) != ChatRichTextFormatter.Preset.PACHINKO_FEVER) return null
        val (visibleTop, rvBottom) = computeVisibleChatBounds() ?: return null

        val visibleHeight = (rvBottom - visibleTop).coerceAtLeast(1f)
        val margin = visibleHeight * 0.10f
        val sweetTop = visibleTop + margin
        val sweetBottom = rvBottom - margin

        for (i in 0 until recyclerView.childCount) {
            val child = recyclerView.getChildAt(i) ?: continue
            val tv = child.findViewById<TextView>(R.id.text_message_ai) ?: continue
            if (!tv.isShown) continue
            val bounds = ChatRichTextFormatter.findFirstActiveSealBounds(tv) ?: continue
            // 少しでも80%ゾーンに接触していれば激甘タップ判定ON
            if (bounds.rectOnScreen.bottom >= sweetTop && bounds.rectOnScreen.top <= sweetBottom) {
                return bounds.target
            }
        }
        return null
    }

    /** スクロール・レイアウト更新時に激甘判定ONの瞬間を検知して3D漢字確定演出を発火する */
    internal fun checkPachinkoSweetSpotArming() {
        val armed = findArmedPachinkoSealInSweetSpot() ?: return
        if (pachinkoArmedAnnouncedNodeIds.add(armed.nodeId)) {
            playPachinko3DKakuteiOverlay()
            triggerPachinkoHaptics(heavy = true)
            GestureDebugLog.log(
                this,
                "Chat.ARMED",
                "SWEET_SPOT_ON node=${armed.nodeId.take(8)}"
            )
        }
    }

    /** 激甘判定ON時にパチンコ3D漢字「激熱突入」確定演出を再生する */
    private fun playPachinko3DKakuteiOverlay() {
        ensurePachinkoOverlays()
        pachinko3DKakuteiView?.playKakutei()
    }

    /** 画面どこでもタップ時に、上部ボタンや下部入力バーなど操作UIへのタップだけは誤爆させない判定 */
    private fun isTouchOnInteractiveChatControl(rawX: Float, rawY: Float): Boolean {
        val loc = IntArray(2)
        val protectedIds = intArrayOf(
            R.id.btn_close_chat,
            R.id.btn_options,
            R.id.btn_chat_set_images,
            R.id.btn_send,
            R.id.chat_input,
            R.id.btn_current_model,
            R.id.btn_generate_first_user_line,
            R.id.tv_openrouter_counter
        )
        for (id in protectedIds) {
            val v = findViewById<View>(id) ?: continue
            if (v.visibility != View.VISIBLE || v.width <= 0 || v.height <= 0) continue
            v.getLocationOnScreen(loc)
            if (rawX >= loc[0] && rawX <= loc[0] + v.width && rawY >= loc[1] && rawY <= loc[1] + v.height) {
                return true
            }
        }
        // 下部入力枠（ピル本体）の矩形のみ保護し、それより下の画面下端までの領域はタップで砕く判定を有効にする
        if (::chatInput.isInitialized) {
            val inputParent = chatInput.parent as? View
            if (inputParent != null && inputParent.visibility == View.VISIBLE && inputParent.width > 0 && inputParent.height > 0) {
                inputParent.getLocationOnScreen(loc)
                val left = (loc[0] + inputParent.paddingLeft).toFloat()
                val right = (loc[0] + inputParent.width - inputParent.paddingRight).toFloat()
                val top = (loc[1] + inputParent.paddingTop).toFloat()
                val bottom = (loc[1] + inputParent.height - inputParent.paddingBottom).toFloat()
                if (rawX in left..right && rawY in top..bottom) return true
            }
        }
        return false
    }

    /** Finds an active (unrevealed) Pachinko frosted-glass seal under screen coordinates (rawX, rawY) within the visible chat area. */
    private fun findPachinkoSealAtScreenPos(rawX: Float, rawY: Float): ChatRichTextFormatter.SealHitTarget? {
        if (ChatRichTextFormatter.currentPreset(this) != ChatRichTextFormatter.Preset.PACHINKO_FEVER) return null
        val (visibleTop, visibleBottom) = computeVisibleChatBounds() ?: return null
        if (rawY < visibleTop || rawY > visibleBottom) return null
        for (i in 0 until recyclerView.childCount) {
            val child = recyclerView.getChildAt(i) ?: continue
            val tv = child.findViewById<TextView>(R.id.text_message_ai) ?: continue
            if (!tv.isShown) continue
            val bounds = ChatRichTextFormatter.findFirstActiveSealBounds(tv) ?: continue
            if (bounds.rectOnScreen.bottom <= visibleTop || bounds.rectOnScreen.top >= visibleBottom) continue
            val hit = ChatRichTextFormatter.findActiveSealAt(tv, rawX, rawY)
            if (hit != null) return hit
        }
        return null
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        val event = ev ?: return super.dispatchTouchEvent(null)
        val nowUptime = android.os.SystemClock.uptimeMillis()

        // 1) Proactive Pachinko seal hit-test (TouchRouter):
        //    - チャット可視領域外（上部フェードより上のキャラ・背景エリアや UI 非表示中）のタップは
        //      常に壁紙ジェスチャーへ通し、未解放シールがあっても妨げない。
        //    - チャット可視領域内では直タップおよび80%激甘ゾーンを有効にし、該当タッチだけを
        //      壁紙ジェスチャー集計から分離する（固定2.5秒タイマーではなく400ms最小クールダウンのみ）。
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val preset = ChatRichTextFormatter.currentPreset(this)
                val visibleBounds = computeVisibleChatBounds()
                val inVisibleChatArea = visibleBounds != null && event.rawY >= visibleBounds.first
                val sealHit = if (inVisibleChatArea) findPachinkoSealAtScreenPos(event.rawX, event.rawY) else null
                if (sealHit != null) {
                    activeSealTouchTarget = sealHit
                    sealTouchDownRawX = event.rawX
                    sealTouchDownRawY = event.rawY
                    sealTouchDownTimeMs = nowUptime
                    cancelWallpaperTapGesture(suppressWindowMs = SEAL_POST_TAP_COOLDOWN_MS)
                    GestureDebugLog.log(
                        this,
                        "Chat.DOWN",
                        "raw=(${event.rawX.toInt()},${event.rawY.toInt()}) preset=${preset.code} SEAL_HIT=${sealHit.nodeId.take(8)} hits=${ChatRichTextFormatter.getSealHitCount(sealHit.nodeId)}"
                    )
                    return super.dispatchTouchEvent(event)
                }
                // 激甘判定: 封印がチャット可視領域の中央80%に少しでも入っていれば、チャット領域内（フェードより下・操作ボタン以外）のどこをタップしても砕ける
                val armedSeal = if (inVisibleChatArea) findArmedPachinkoSealInSweetSpot() else null
                if (armedSeal != null && !isTouchOnInteractiveChatControl(event.rawX, event.rawY)) {
                    pachinkoArmedAnnouncedNodeIds.add(armedSeal.nodeId)
                    activeSealTouchTarget = armedSeal
                    sealTouchDownRawX = event.rawX
                    sealTouchDownRawY = event.rawY
                    sealTouchDownTimeMs = nowUptime
                    cancelWallpaperTapGesture(suppressWindowMs = SEAL_POST_TAP_COOLDOWN_MS)
                    GestureDebugLog.log(
                        this,
                        "Chat.DOWN",
                        "raw=(${event.rawX.toInt()},${event.rawY.toInt()}) preset=${preset.code} SWEET_SPOT_HIT=${armedSeal.nodeId.take(8)} hits=${ChatRichTextFormatter.getSealHitCount(armedSeal.nodeId)}"
                    )
                    return super.dispatchTouchEvent(event)
                }
                activeSealTouchTarget = null
                val remMs = (suppressWallpaperTapUntilMs - nowUptime).coerceAtLeast(0L)
                val zoneTag = if (visibleBounds == null) "uiHidden" else if (inVisibleChatArea) "chatArea" else "upperWallpaperArea"
                GestureDebugLog.log(
                    this,
                    "Chat.DOWN",
                    "raw=(${event.rawX.toInt()},${event.rawY.toInt()}) preset=${preset.code} seal=null($zoneTag) supRem=${remMs}ms tapCnt=$tapCount"
                )
            }
            MotionEvent.ACTION_MOVE -> {
                if (activeSealTouchTarget != null) {
                    return super.dispatchTouchEvent(event)
                }
            }
            MotionEvent.ACTION_UP -> {
                val sealTarget = activeSealTouchTarget
                if (sealTarget != null) {
                    activeSealTouchTarget = null
                    cancelWallpaperTapGesture(suppressWindowMs = SEAL_POST_TAP_COOLDOWN_MS)
                    val seqBefore = sealRevealDispatchSeq
                    val handled = super.dispatchTouchEvent(event)
                    // If LinkMovementMethod didn't fire ClickableSpan (e.g., user tapped empty right side
                    // of the frosted glass or RecyclerView was shaking from Tap 1/2), fire the seal hit cleanly.
                    val fallbackFired: Boolean
                    if (sealRevealDispatchSeq == seqBefore && !ChatRichTextFormatter.isSealRevealed(sealTarget.nodeId)) {
                        val dx = event.rawX - sealTouchDownRawX
                        val dy = event.rawY - sealTouchDownRawY
                        val dist = Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                        val elapsed = nowUptime - sealTouchDownTimeMs
                        if (dist <= TOUCH_TOLERANCE * 1.4f && elapsed < 550L) {
                            val newHits = ChatRichTextFormatter.registerSealHit(sealTarget.nodeId)
                            triggerPachinkoSealReveal(sealTarget.nodeId, newHits, sealTarget.rectInWindow)
                            fallbackFired = true
                        } else {
                            fallbackFired = false
                        }
                    } else {
                        fallbackFired = false
                    }
                    GestureDebugLog.log(
                        this,
                        "Chat.UP",
                        "SEAL_UP node=${sealTarget.nodeId.take(8)} spanFired=${sealRevealDispatchSeq > seqBefore} fallback=$fallbackFired handled=$handled"
                    )
                    return handled
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                if (activeSealTouchTarget != null) {
                    activeSealTouchTarget = null
                    cancelWallpaperTapGesture(suppressWindowMs = SEAL_POST_TAP_COOLDOWN_MS)
                    GestureDebugLog.log(this, "Chat.CANCEL", "SEAL_CANCEL")
                    return super.dispatchTouchEvent(event)
                }
            }
        }

        val tapSuppressed = nowUptime < suppressWallpaperTapUntilMs || GestureDebugLog.remainingSuppressionMs() > 0L
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                if (tapSuppressed) {
                    tapTimeoutHandler.removeCallbacks(tapRunnable)
                    tapCount = 0
                } else {
                    val intent = Intent("com.example.kennys_dokidoki_wallpaper.ACTION_SHOW_SET_NAME")
                    intent.setPackage(packageName)
                    sendBroadcast(intent)

                    tapTimeoutHandler.removeCallbacks(tapRunnable)

                    downX = event.x
                    downY = event.y
                    downTime = System.currentTimeMillis()

                    if (tapCount == 1 && (downTime - lastTapTime) <= tapTimeout) {
                        holdRunnable = Runnable {
                            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
                            val action = prefs.getString("action_tap_2_hold", "NONE") ?: "NONE"
                            executeActionString(action)
                            tapCount = 0
                        }
                        tapTimeoutHandler.postDelayed(holdRunnable!!, holdTimeout)
                    } else if (tapCount == 2 && (downTime - lastTapTime) <= tapTimeout) {
                        holdRunnable = Runnable {
                            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
                            val action = prefs.getString("action_tap_3_hold", "NONE") ?: "NONE"
                            executeActionString(action)
                            tapCount = 0
                        }
                        tapTimeoutHandler.postDelayed(holdRunnable!!, holdTimeout)
                    } else {
                        if ((downTime - lastTapTime) > tapTimeout) {
                            tapCount = 0
                        }
                        if (tapCount == 0) {
                            longPressRunnable = Runnable {
                                val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
                                val action = prefs.getString("action_hold_2s", "NONE") ?: "NONE"
                                executeActionString(action)
                                tapCount = 0
                            }
                            tapTimeoutHandler.postDelayed(longPressRunnable!!, longPress1sTimeout)
                        }
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - downX
                val dy = event.y - downY
                val distance = Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                if (distance > TOUCH_TOLERANCE) {
                    holdRunnable?.let { r -> tapTimeoutHandler.removeCallbacks(r); holdRunnable = null }
                    longPressRunnable?.let { r -> tapTimeoutHandler.removeCallbacks(r); longPressRunnable = null }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                holdRunnable?.let { r -> tapTimeoutHandler.removeCallbacks(r); holdRunnable = null }
                longPressRunnable?.let { r -> tapTimeoutHandler.removeCallbacks(r); longPressRunnable = null }
                if (event.action == MotionEvent.ACTION_UP && !tapSuppressed) {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    val distance = Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()

                    if (distance <= TOUCH_TOLERANCE && (System.currentTimeMillis() - downTime) < 300L) {
                        val currentTime = System.currentTimeMillis()
                        if (currentTime - lastTapTime > tapTimeout) {
                            tapCount = 1
                        } else {
                            tapCount++
                        }
                        lastTapTime = currentTime
                        tapTimeoutHandler.postDelayed(tapRunnable, tapTimeout)
                        GestureDebugLog.log(
                            this,
                            "Chat.UP",
                            "raw=(${event.rawX.toInt()},${event.rawY.toInt()}) tapCnt->$tapCount dist=${distance.toInt()} dt=${currentTime - downTime}ms"
                        )
                    }
                } else if (event.action == MotionEvent.ACTION_UP && tapSuppressed) {
                    GestureDebugLog.log(
                        this,
                        "Chat.UP",
                        "SUPPRESSED raw=(${event.rawX.toInt()},${event.rawY.toInt()}) rem=${GestureDebugLog.remainingSuppressionMs()}ms"
                    )
                }
            }
            else -> {}
        }
        return super.dispatchTouchEvent(event)
    }

    private fun executeTapAction(count: Int) {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val defaultAction = when (count) {
            2 -> "NEXT_IMAGE"
            3 -> "NEXT_SET"
            else -> "NONE"
        }
        val action = prefs.getString("action_tap_$count", defaultAction) ?: "NONE"
        val supRem = GestureDebugLog.remainingSuppressionMs()
        if (supRem > 0L && GestureDebugLog.isWallpaperGestureBlockedAction(action)) {
            GestureDebugLog.log(this, "Chat.EXEC", "BLOCKED tapCnt=$count action=$action supRem=${supRem}ms")
            return
        }
        GestureDebugLog.log(this, "Chat.EXEC", "FIRE tapCnt=$count action=$action")
        executeActionString(action)
    }

    private fun executeActionString(action: String) {
        if (action == "TOGGLE_AI_CHAT") {
            finish()
        } else if (action == "EDIT_TAGS") {
            // チャット表示中の画像を直接開く。壁紙サービス経由だと
            // 登録壁紙の画像になり、生成画像の閲覧から来た場合に
            // 別画像のタグ編集が開いてしまう。
            val entry = currentImageEntry
            if (entry == null) {
                Toast.makeText(this, "表示中の画像がありません。", Toast.LENGTH_SHORT).show()
                return
            }
            startActivity(Intent(this, ImageTagEditorActivity::class.java).apply {
                putExtra("IMAGE_URI", entry.uri.toString())
            })
        } else if (action == "CROP_IMAGE") {
            // チャット表示中の画像を直接クロップする。壁紙サービス経由だと
            // 登録壁紙の画像になり、未保存の生成イラスト一時チャット等で
            // 別の壁紙画像のクロップが開いてしまう。
            val entry = currentImageEntry
            if (entry == null) {
                Toast.makeText(this, "表示中の画像がありません。", Toast.LENGTH_SHORT).show()
                return
            }
            launchCropForEntry(entry)
        } else if (action == TOOL_FINDER_ACTION) {
            Toast.makeText(this, "ツールファインダーはホーム画面で利用できます。", Toast.LENGTH_SHORT).show()
        } else if (action != "NONE") {
            val intent = Intent("com.example.kennys_dokidoki_wallpaper.ACTION_EXECUTE_ACTION")
            intent.setPackage(packageName)
            intent.putExtra("action_string", action)
            sendBroadcast(intent)
        }
    }

    private var currentPinnedCropRect: RectF? = null
    private var pinnedBgLayoutListenerAttached: Boolean = false

    private fun launchCropForEntry(entry: ImageEntry) {
        val imageUriStr = entry.uri.toString()
        if (!ImageStoragePolicy.isRemote(entry.uri)) {
            startActivity(Intent(this, CropHandlerActivity::class.java).apply {
                putExtra("SOURCE_URI", imageUriStr)
                putExtra("IMAGE_URI", imageUriStr)
            })
            return
        }
        val cached = OriginalImageMemoryCache.getFileIfPresent(entry.uri)
        if (cached != null && cached.isFile && cached.length() > 0L) {
            startActivity(Intent(this, CropHandlerActivity::class.java).apply {
                putExtra("SOURCE_URI", android.net.Uri.fromFile(cached).toString())
                putExtra("IMAGE_URI", imageUriStr)
            })
            return
        }
        Toast.makeText(this, "クロップ用に画像を準備しています…", Toast.LENGTH_SHORT).show()
        coroutineScope.launch(Dispatchers.IO) {
            val localFile = runCatching { OriginalImageMemoryCache.getFile(entry.uri) }.getOrNull()
                ?: runCatching {
                    Glide.with(applicationContext).downloadOnly().load(entry.uri).submit().get()
                }.getOrNull()
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                if (localFile != null && localFile.isFile && localFile.length() > 0L) {
                    startActivity(Intent(this@ChatOverlayActivity, CropHandlerActivity::class.java).apply {
                        putExtra("SOURCE_URI", android.net.Uri.fromFile(localFile).toString())
                        putExtra("IMAGE_URI", imageUriStr)
                    })
                } else {
                    Toast.makeText(this@ChatOverlayActivity, "画像の読み込みに失敗しました。", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun applyPinnedBackgroundCropMatrix(bgView: ImageView, cropRect: RectF?) {
        currentPinnedCropRect = cropRect
        if (!pinnedBgLayoutListenerAttached) {
            pinnedBgLayoutListenerAttached = true
            bgView.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                if (currentPinnedCropRect != null && v is ImageView) {
                    applyPinnedBackgroundCropMatrix(v, currentPinnedCropRect)
                }
            }
        }
        if (cropRect == null) {
            if (bgView.scaleType != ImageView.ScaleType.CENTER_CROP) {
                bgView.scaleType = ImageView.ScaleType.CENTER_CROP
            }
            return
        }
        val drawable = bgView.drawable ?: return
        val dW = drawable.intrinsicWidth.toFloat()
        val dH = drawable.intrinsicHeight.toFloat()
        val vW = bgView.width.toFloat()
        val vH = bgView.height.toFloat()
        if (dW <= 0f || dH <= 0f || vW <= 0f || vH <= 0f) return

        val left = (cropRect.left * dW).coerceIn(0f, dW)
        val top = (cropRect.top * dH).coerceIn(0f, dH)
        val right = (cropRect.right * dW).coerceIn(left, dW)
        val bottom = (cropRect.bottom * dH).coerceIn(top, dH)
        val cropW = right - left
        val cropH = bottom - top
        if (cropW <= 1f || cropH <= 1f) {
            bgView.scaleType = ImageView.ScaleType.CENTER_CROP
            return
        }

        val scale = maxOf(vW / cropW, vH / cropH)
        val cropCenterX = (left + right) * 0.5f
        val cropCenterY = (top + bottom) * 0.5f
        val matrix = android.graphics.Matrix()
        matrix.postScale(scale, scale)
        matrix.postTranslate(vW * 0.5f - cropCenterX * scale, vH * 0.5f - cropCenterY * scale)
        bgView.scaleType = ImageView.ScaleType.MATRIX
        bgView.imageMatrix = matrix
    }

    private fun loadPinnedBackgroundImage(bgView: ImageView, entry: ImageEntry, useThumbnail: Boolean) {
        val entryUri = entry.uri.toString()
        val crop = entry.cropRect
        currentPinnedCropRect = crop
        bgView.visibility = View.VISIBLE
        bgView.setBackgroundColor(Color.BLACK)
        val cached = OriginalImageMemoryCache.getFileIfPresent(entry.uri)
        val thumbnail = if (useThumbnail) {
            ChatPinnedBackgroundPolicy.thumbnailUri(
                intent.getStringExtra("THUMBNAIL_URI"),
                entry.thumbnailUri?.toString()
            )
        } else null
        val request = Glide.with(this)
            .load(cached ?: entryUri)
            .diskCacheStrategy(
                if (cached != null) DiskCacheStrategy.RESOURCE
                else ImageStoragePolicy.glideDiskCache(entry.uri)
            )
            .placeholder(ColorDrawable(Color.BLACK))
            .error(ColorDrawable(Color.BLACK))
            .dontAnimate()
        if (cached == null && thumbnail != null) {
            request.thumbnail(Glide.with(this).load(android.net.Uri.parse(thumbnail)))
        }
        request.into(object : com.bumptech.glide.request.target.DrawableImageViewTarget(bgView) {
            override fun setResource(resource: android.graphics.drawable.Drawable?) {
                super.setResource(resource)
                bgView.post { applyPinnedBackgroundCropMatrix(bgView, currentPinnedCropRect) }
            }
        })
    }

    private val wallpaperChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "com.example.kennys_dokidoki_wallpaper.ACTION_WALLPAPER_CHANGED") {
                runOnUiThread {
                    currentImageEntry?.let { entry ->
                        if (isDraftGeneratedImage(entry)) {
                            GeneratedImageDraftStore.entryFor(this@ChatOverlayActivity, entry.uri)?.cropRect?.let { freshCrop ->
                                entry.cropRect = freshCrop
                            }
                        }
                    }
                    persistCurrentChatLink()
                    currentChatId?.let { ChatSessionManager.saveSessionData(this@ChatOverlayActivity, it, chatTree) }
                    DataManager.loadData(this@ChatOverlayActivity)
                    val previousChatId = currentChatId
                    loadCurrentSession()
                    val restored = lastLoadScheduledViewportRestore
                    lastLoadScheduledViewportRestore = false
                    if (currentChatId != previousChatId) {
                        if (!restored) {
                            chatStick.stickForNewContent()
                            scrollChatToBottom(force = true)
                        }
                    } else if (!restored) {
                        followChatIfStuck()
                    }
                }
            }
        }
    }

    private fun hideKeyboard() {
        val view = this.currentFocus
        if (view != null) {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(view.windowToken, 0)
        }
    }

    private fun chatDistanceFromBottomPx(): Int {
        if (!::recyclerView.isInitialized) return 0
        return ChatAutoScrollPolicy.distanceFromBottom(
            recyclerView.computeVerticalScrollRange(),
            recyclerView.computeVerticalScrollOffset(),
            recyclerView.computeVerticalScrollExtent()
        )
    }

    private fun isUserInteractingWithChat(): Boolean {
        if (userScrollingChat) return true
        if (!::recyclerView.isInitialized) return false
        return recyclerView.scrollState == RecyclerView.SCROLL_STATE_DRAGGING
    }

    private fun cancelPendingBottomScroll() {
        bottomScrollSeq++
        if (::recyclerView.isInitialized) {
            recyclerView.removeCallbacks(tuneChatToBottomRunnable)
        }
    }

    private val tuneChatToBottomRunnable = Runnable {
        if (!::recyclerView.isInitialized) return@Runnable
        if (recyclerView.isComputingLayout) return@Runnable
        if (isUserInteractingWithChat()) return@Runnable
        if (recyclerView.scrollState == RecyclerView.SCROLL_STATE_DRAGGING) return@Runnable
        if (displayMessages.isEmpty()) return@Runnable
        val last = displayMessages.size - 1
        val lastView = recyclerView.layoutManager?.findViewByPosition(last) ?: return@Runnable
        val dy = lastView.bottom - (recyclerView.height - recyclerView.paddingBottom)
        if (dy != 0) recyclerView.scrollBy(0, dy)
    }

    private fun scrollChatToBottom(force: Boolean = false) {
        if (!::recyclerView.isInitialized) return
        if (displayMessages.isEmpty()) return
        if (isUserInteractingWithChat()) return
        if (!force && !shouldMoveChatWithGeneration()) return
        val seq = ++bottomScrollSeq
        val last = displayMessages.size - 1
        recyclerView.scrollToPosition(last)
        recyclerView.removeCallbacks(tuneChatToBottomRunnable)
        recyclerView.post {
            if (seq != bottomScrollSeq) return@post
            tuneChatToBottomRunnable.run()
        }
    }

    private fun shouldMoveChatWithGeneration(): Boolean {
        return ChatAutoScrollPolicy.shouldFollowStreamingNewLine(
            userInteracting = isUserInteractingWithChat(),
            distanceFromBottomPx = chatDistanceFromBottomPx(),
            followThresholdPx = chatStick.rejoinThresholdPx
        )
    }

    private fun lastVisibleChatPosition(): Int {
        if (!::recyclerView.isInitialized) return RecyclerView.NO_POSITION
        val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return RecyclerView.NO_POSITION
        return lm.findLastVisibleItemPosition()
    }

    private fun captureChatViewport(): ChatAutoScrollPolicy.ViewportAnchor? {
        if (!::recyclerView.isInitialized) return null
        val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return null
        val position = lm.findFirstVisibleItemPosition()
        if (position == RecyclerView.NO_POSITION) return null
        val child = lm.findViewByPosition(position) ?: recyclerView.getChildAt(0) ?: return null
        val offsetPx = child.top - recyclerView.paddingTop
        return ChatAutoScrollPolicy.ViewportAnchor(position, offsetPx)
    }

    private fun restoreChatViewport(anchor: ChatAutoScrollPolicy.ViewportAnchor) {
        if (!::recyclerView.isInitialized) return
        if (recyclerView.isComputingLayout) {
            val seq = viewportRestoreSeq
            recyclerView.post {
                if (seq != viewportRestoreSeq) return@post
                if (isUserInteractingWithChat()) return@post
                if (!::recyclerView.isInitialized || recyclerView.isComputingLayout) return@post
                restoreChatViewport(anchor)
            }
            return
        }
        val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
        val child = lm.findViewByPosition(anchor.position)
        if (child != null) {
            val dy = ChatAutoScrollPolicy.scrollByToRestoreChild(
                currentTop = child.top,
                paddingTop = recyclerView.paddingTop,
                savedOffsetPx = anchor.offsetPx
            )
            if (dy != 0) recyclerView.scrollBy(0, dy)
        } else if (anchor.position in displayMessages.indices) {
            recyclerView.scrollToPosition(anchor.position)
        }
    }

    private fun restoreChatViewportAfterLayout(anchor: ChatAutoScrollPolicy.ViewportAnchor) {
        if (!::recyclerView.isInitialized) return
        val seq = ++viewportRestoreSeq
        fun runRestore() {
            if (seq != viewportRestoreSeq) return
            if (isUserInteractingWithChat()) return
            restoreChatViewport(anchor)
        }
        recyclerView.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View?,
                left: Int,
                top: Int,
                right: Int,
                bottom: Int,
                oldLeft: Int,
                oldTop: Int,
                oldRight: Int,
                oldBottom: Int
            ) {
                recyclerView.removeOnLayoutChangeListener(this)
                runRestore()
            }
        })
        recyclerView.post {
            runRestore()
            recyclerView.post { runRestore() }
        }
    }

    /**
     * 閲覧位置をチャットごとに保存する。端末に書くので再起動後も残る。
     * 先頭メッセージのIDと位置・ずれ・末尾にいたかを残す。
     */
    private fun saveChatViewport() {
        val chatId = currentChatId ?: return
        val anchor = captureChatViewport()
        val nodeId = anchor?.let { displayMessages.getOrNull(it.position)?.node?.id }
        val atBottom = chatDistanceFromBottomPx() <= chatStick.rejoinThresholdPx
        ChatSessionManager.saveViewport(
            this, chatId,
            ChatSessionManager.ChatViewport(
                nodeId, anchor?.position ?: 0, anchor?.offsetPx ?: 0, atBottom
            )
        )
    }

    /**
     * 保存した閲覧位置から再開する。メッセージが消えていたら近い位置へ寄せる。
     * 末尾にいた・記録なし・空なら今まで通り末尾へ。
     */
    private fun restoreSavedChatViewport(sessionId: String) {
        lastLoadScheduledViewportRestore = true
        cancelPendingBottomScroll()
        val saved = ChatSessionManager.loadViewport(this, sessionId)
        if (saved == null || saved.atBottom || displayMessages.isEmpty()) {
            chatStick.stickForNewContent()
            scrollChatToBottom(force = true)
            return
        }
        var index = if (saved.nodeId != null) {
            displayMessages.indexOfFirst { it.node.id == saved.nodeId }
        } else {
            -1
        }
        if (index < 0) {
            index = saved.position.coerceIn(0, displayMessages.lastIndex)
        }
        chatStick.release()
        restoreChatViewportAfterLayout(ChatAutoScrollPolicy.ViewportAnchor(index, saved.offsetPx))
    }

    private fun followChatIfStuck() {
        if (shouldMoveChatWithGeneration()) {
            scrollChatToBottom()
        } else {
            cancelPendingBottomScroll()
        }
    }

    private fun applyStreamingItemChange(index: Int) {
        if (!::adapter.isInitialized) return

        val follow = !isReplayMode && ChatAutoScrollPolicy.shouldFollowStreamingNewLine(
            userInteracting = isUserInteractingWithChat(),
            distanceFromBottomPx = chatDistanceFromBottomPx(),
            followThresholdPx = chatStick.rejoinThresholdPx
        )
        val holder = if (::recyclerView.isInitialized) {
            recyclerView.findViewHolderForAdapterPosition(index) as? ChatAdapter.ViewHolder
        } else {
            null
        }
        val bind = ChatAutoScrollPolicy.shouldBindStreamingText(
            itemIsAttached = holder != null,
            lastVisiblePosition = lastVisibleChatPosition(),
            changedIndex = index
        )
        if (!bind) {
            if (follow) {
                viewportRestoreSeq++
                scrollChatToBottom(force = true)
            } else {
                cancelPendingBottomScroll()
            }
            return
        }
        // ストリーミングで吹き出しが成長する前の高さを記憶しておく。
        // ドラッグ中もストリーミング本文は更新（テキストは伸びる）させたいが、
        // 改行のたびに表示位置がずれるのは防ぐため、成長分だけ後で打ち消す。
        val preHeight = holder?.itemView?.height ?: -1
        if (holder != null && index in displayMessages.indices) {
            adapter.bindStreamingPayload(holder, displayMessages[index].node)
        }
        adapter.notifyItemChanged(index, ChatAdapter.PAYLOAD_STREAM)
        if (follow) {
            viewportRestoreSeq++
            scrollChatToBottom(force = true)
        } else {
            cancelPendingBottomScroll()
            if (holder != null && preHeight >= 0) {
                compensateStreamingGrowth(holder, preHeight)
            }
        }
    }

    /**
     * ストリーミングで吹き出しが成長した分だけビューポートを打ち消しスクロールし、
     * ユーザーが見ている位置を保つ。ドラッグ中もストリーミングは更新させつつ、
     * 「改行のたびに表示がずれる」のを防ぐための仕組み。
     *
     * 吹き出しの「高さの増加分(growth)」は、ユーザーの指スクロールの影響を一切受けない
     * 純粋な値なので、これを基準にする。stackFromEnd では最後尾アイテムが成長すると
     * 手前が上へずれるため、成長分だけ scrollBy(0, -growth) で戻せば見ている位置が安定する。
     * 慣性スクロール中も打ち消す：指を離したあとのフリングで残り速度がある状態で改行が
     * 来ても、RecyclerView 側でフリングが継続するので、見ている文は動かない。
     */
    private fun clearPendingGrowthCompensation() {
        val listener = pendingGrowthPreDrawListener
        if (listener != null && ::recyclerView.isInitialized) {
            val vto = recyclerView.viewTreeObserver
            if (vto.isAlive) {
                vto.removeOnPreDrawListener(listener)
            }
        }
        pendingGrowthPreDrawListener = null
        pendingGrowthCompensationView = null
        pendingGrowthBaselineHeight = -1
        pendingGrowthCompensationSeq = -1
    }

    private fun compensateStreamingGrowth(holder: RecyclerView.ViewHolder, preHeight: Int) {
        if (!::recyclerView.isInitialized) return
        val view = holder.itemView
        // 同一フレーム内で複数トークンが連続到着しても、最初の基準高さを保ったまま
        // 描画直前（onPreDraw）で合算分を一度に打ち消すことで取りこぼしとガクつきを防ぐ。
        if (pendingGrowthPreDrawListener != null &&
            pendingGrowthCompensationView === view &&
            pendingGrowthCompensationSeq == viewportRestoreSeq
        ) {
            return
        }
        clearPendingGrowthCompensation()
        val seq = ++viewportRestoreSeq
        pendingGrowthCompensationView = view
        pendingGrowthBaselineHeight = preHeight
        pendingGrowthCompensationSeq = seq

        val listener = object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val targetView = pendingGrowthCompensationView
                val baselineHeight = pendingGrowthBaselineHeight
                val targetSeq = pendingGrowthCompensationSeq
                clearPendingGrowthCompensation()

                if (targetSeq != viewportRestoreSeq) return true
                if (!::recyclerView.isInitialized || targetView == null || !targetView.isAttachedToWindow) {
                    return true
                }
                val growth = targetView.height - baselineHeight
                if (!ChatAutoScrollPolicy.shouldCompensateStreamingGrowth(growth)) return true

                if (!recyclerView.isComputingLayout) {
                    recyclerView.scrollBy(0, -growth)
                    return false
                }
                recyclerView.post {
                    if (targetSeq != viewportRestoreSeq) return@post
                    if (!::recyclerView.isInitialized || recyclerView.isComputingLayout) return@post
                    recyclerView.scrollBy(0, -growth)
                }
                return true
            }
        }
        pendingGrowthPreDrawListener = listener
        val vto = recyclerView.viewTreeObserver
        if (vto.isAlive) {
            vto.addOnPreDrawListener(listener)
        } else {
            clearPendingGrowthCompensation()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        replySessionPinned = savedInstanceState?.getString(ChatReplyNotifications.EXTRA_SESSION)
            ?: intent.getStringExtra(ChatReplyNotifications.EXTRA_SESSION)
        applyPinnedChatWindowCover()
        setContentView(R.layout.activity_chat_overlay)
        applyPinnedChatWindowCover()

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root_layout)) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
            
            findViewById<View>(R.id.btn_close_chat).let {
                val lp = it.layoutParams as ViewGroup.MarginLayoutParams
                lp.topMargin = systemBars.top + (16 * resources.displayMetrics.density).toInt()
                it.layoutParams = lp
            }
            findViewById<View>(R.id.btn_options).let {
                val lp = it.layoutParams as ViewGroup.MarginLayoutParams
                lp.topMargin = systemBars.top + (16 * resources.displayMetrics.density).toInt()
                it.layoutParams = lp
            }

            findViewById<View>(R.id.bottom_controls_container).let {
                val lp = it.layoutParams as ViewGroup.MarginLayoutParams
                val bottomPadding = if (imeInsets.bottom > systemBars.bottom) {
                    imeInsets.bottom + (8 * resources.displayMetrics.density).toInt()
                } else {
                    systemBars.bottom + (6 * resources.displayMetrics.density).toInt()
                }
                lp.bottomMargin = bottomPadding
                it.layoutParams = lp
            }
            
            insets
        }

        val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        settingsPrefs.registerOnSharedPreferenceChangeListener(this)

        val personaPrefs = getSharedPreferences("user_persona_prefs", Context.MODE_PRIVATE)
        val pListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (!ChatRealtimeCloudSync.isApplyingRemote && key != null && key in ChatRealtimeCloudSync.WATCHED_PERSONA_KEYS) {
                ChatRealtimeCloudSync.schedulePushConfig(this@ChatOverlayActivity)
            }
        }
        personaPrefsListener = pListener
        personaPrefs.registerOnSharedPreferenceChangeListener(pListener)

        val filter = IntentFilter("com.example.kennys_dokidoki_wallpaper.ACTION_WALLPAPER_CHANGED")
        ContextCompat.registerReceiver(this, wallpaperChangeReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        recyclerView = findViewById(R.id.chat_recycler_view)
        recyclerView.isFocusable = false
        recyclerView.isFocusableInTouchMode = false
        recyclerView.itemAnimator = null

        val density = resources.displayMetrics.density
        chatStick.leaveThresholdPx = (4 * density).toInt().coerceAtLeast(8)
        chatStick.rejoinThresholdPx = (12 * density).toInt().coerceAtLeast(24)
        
        val layoutManager = LinearLayoutManager(this).apply {
            stackFromEnd = true
        }
        recyclerView.layoutManager = layoutManager
        
        adapter = ChatAdapter(
            displayMessages,
            onRegenerate = { node ->
                regenerateResponse(node, recyclerView)
            },
            onEditUser = { node ->
                showEditUserMessageDialog(node, recyclerView)
            },
            onNavigateBranch = { node, newIndex ->
                navigateBranch(node, newIndex)
                chatStick.stickForNewContent()
                scrollChatToBottom(force = true)
            },
            onSelectSuggestion = { text ->
                if (isReplayMode) handleReplayChoiceTap(text) else sendSuggestedMessage(text)
            },
            onRetrySuggestions = { node ->
                if (isReplayMode) {
                    Toast.makeText(this, "リプレイ再生中はAPIを使わず記録済みの展開を再生します", Toast.LENGTH_SHORT).show()
                } else {
                    retrySuggestions(node)
                }
            },
            onRevealSeal = { nodeId, hitCount, sealRect ->
                triggerPachinkoSealReveal(nodeId, hitCount, sealRect)
            },
            onSelectSuggestionA = { text ->
                if (isReplayMode) handleReplayChoiceTap(text) else triggerChoiceAPachinkoAffectionateSend(text)
            },
            onSelectSuggestionB = { text ->
                if (isReplayMode) handleReplayChoiceTap(text) else triggerChoiceBPachinkoGachaAndSend(text)
            },
            onSelectSuggestionC = { text ->
                if (isReplayMode) handleReplayChoiceTap(text) else triggerChoiceCPachinkoGachaAndSend(text)
            },
            pachinkoScopeKeyProvider = { currentPachinkoScopeKey() },
            isReplayModeProvider = { isReplayMode }
        )
        recyclerView.adapter = adapter

        recyclerView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            recyclerView.post { checkPachinkoSweetSpotArming() }
        }
        recyclerView.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) {
                recyclerView.post { checkPachinkoSweetSpotArming() }
            }
            override fun onChildViewDetachedFromWindow(view: View) {}
        })
        recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                when (newState) {
                    RecyclerView.SCROLL_STATE_DRAGGING -> {
                        isChatScrolling = true
                        lastChatScrollUptimeMs = android.os.SystemClock.uptimeMillis()
                        userScrollingChat = true
                        viewportRestoreSeq++
                        cancelPendingBottomScroll()
                        chatStick.onUserMoved(chatDistanceFromBottomPx(), allowRejoin = false)
                    }
                    RecyclerView.SCROLL_STATE_SETTLING -> {
                        isChatScrolling = true
                        lastChatScrollUptimeMs = android.os.SystemClock.uptimeMillis()
                        if (userScrollingChat) {
                            chatStick.onUserMoved(chatDistanceFromBottomPx(), allowRejoin = false)
                        }
                    }
                    RecyclerView.SCROLL_STATE_IDLE -> {
                        isChatScrolling = false
                        if (userScrollingChat) {
                            chatStick.onUserMoved(chatDistanceFromBottomPx(), allowRejoin = true)
                        }
                        userScrollingChat = false
                        saveChatViewport()
                        checkPachinkoSweetSpotArming()
                        if (ChatGenerationManager.isGenerating &&
                            ::adapter.isInitialized &&
                            displayMessages.isNotEmpty()
                        ) {
                            val follow = shouldMoveChatWithGeneration()
                            val last = displayMessages.lastIndex
                            val bind = ChatAutoScrollPolicy.shouldBindStreamingText(
                                itemIsAttached = recyclerView.findViewHolderForAdapterPosition(last) != null,
                                lastVisiblePosition = lastVisibleChatPosition(),
                                changedIndex = last
                            )
                            val anchor = if (!follow) captureChatViewport() else null
                            if (bind) {
                                adapter.notifyItemChanged(last, ChatAdapter.PAYLOAD_STREAM)
                            }
                            if (follow) {
                                viewportRestoreSeq++
                                scrollChatToBottom(force = true)
                            } else {
                                cancelPendingBottomScroll()
                                if (anchor != null) restoreChatViewportAfterLayout(anchor)
                            }
                        }
                    }
                }
            }

            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dx != 0 || dy != 0) {
                    val now = android.os.SystemClock.uptimeMillis()
                    lastChatScrollUptimeMs = now
                    if (now - lastSweetSpotCheckMs >= 90L) {
                        lastSweetSpotCheckMs = now
                        checkPachinkoSweetSpotArming()
                    }
                }
                if (!userScrollingChat && rv.scrollState != RecyclerView.SCROLL_STATE_DRAGGING) return
                if (dy < 0) {
                    cancelPendingBottomScroll()
                }
                chatStick.onUserMoved(chatDistanceFromBottomPx(), allowRejoin = false)
            }
        })

        try {
            TagManager.loadTags(this)
            DataManager.loadData(this)
            UserPersonaManager.loadPersonas(this)
            MemoryManager.loadMemories(this)
            loadCurrentSession()
        } catch (e: Exception) {
            Log.e("ChatOverlay", "loadCurrentSession failed", e)
        }

        val btnClose = findViewById<ImageButton>(R.id.btn_close_chat)
        setupCloudRefreshButton(btnClose)
        setupFadeStartDragHandle()
        btnOptions = findViewById(R.id.btn_options)
        findViewById<ImageButton>(R.id.btn_chat_set_images)?.setOnClickListener {
            showChatSetImagePicker()
        }
        btnSend = findViewById(R.id.btn_send)
        chatInput = findViewById(R.id.chat_input)
        defaultChatInputHint = chatInput.hint ?: "Enter Your Message"
        setupVoiceMicButton()
        btnGenerateFirstUserLine = findViewById(R.id.btn_generate_first_user_line)
        btnGenerateFirstUserLine.setOnClickListener { confirmFirstLine() }
        tvOpenRouterCounter = findViewById(R.id.tv_openrouter_counter)
        setupKvFreshnessBar()
        updateFirstLineButton()
        openRouterBalanceLabel = OpenRouterBalanceLabel(tvOpenRouterCounter, this) {
            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            val engine = prefs.getString("chat_llm_engine", "CLOUD")
            val provider = prefs.getString("chat_cloud_provider", "GROK")
            if (engine == "CLOUD" && provider == "OPENROUTER") {
                prefs.getString("chat_openrouter_model", DEFAULT_OPENROUTER_MODEL)
            } else {
                null
            }
        }
        tvOpenRouterCounter.setOnClickListener {
            showOpenRouterKeySelector()
        }
        btnCurrentModel = findViewById(R.id.btn_current_model)
        btnCurrentModel.setOnClickListener {
            showMaterialModelPicker()
        }

        updateCounter()
        try {
            applyVisualConfigs()
        } catch (e: Exception) {
            Log.e("ChatOverlay", "applyVisualConfigs failed", e)
        }

        btnClose.setOnClickListener { view ->
            val allTagsOrdered = TagManager.categories.flatMap { it.tags }
            val priorityMap = allTagsOrdered.withIndex().associate { it.value to it.index }
            val tags = currentImageEntry?.tags?.toList()?.sortedBy { priorityMap[it] ?: Int.MAX_VALUE } ?: emptyList()
            
            val dialog = ApplePopupAlertDialogBuilder(md3Context).create()
            
            val dialogView = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(64, 64, 64, 64)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(android.graphics.Color.parseColor("#141418"))
                    setStroke(3, android.graphics.Color.parseColor("#49454F"))
                    cornerRadius = 48f
                }
                
                val prompt = getActiveImageTagsPrompt()
                val charCount = prompt.length
                val tokenCount = TagManager.estimateTokenCount(prompt)

                addView(TextView(this@ChatOverlayActivity).apply {
                    text = "ACTIVE CONTEXT"
                    setTextColor(android.graphics.Color.parseColor("#FA2D48"))
                    textSize = 12f
                    letterSpacing = 0.2f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                })

                addView(TextView(this@ChatOverlayActivity).apply {
                    text = "Total: $charCount chars | Approx. $tokenCount tokens"
                    setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
                    textSize = 10f
                    setPadding(0, 4, 0, 32)
                })
                
                val scrollView = ScrollView(this@ChatOverlayActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        weight = 1f
                    }
                }
                
                val tagsContainer = LinearLayout(this@ChatOverlayActivity).apply {
                    orientation = LinearLayout.VERTICAL
                }
                
                if (tags.isEmpty()) {
                    tagsContainer.addView(TextView(this@ChatOverlayActivity).apply {
                        text = "タグが設定されていません"
                        setTextColor(android.graphics.Color.GRAY)
                        setPadding(0, 16, 0, 16)
                    })
                } else {
                    tags.forEach { tag ->
                        val variants = TagManager.getTagPromptVariants(tag)
                        val prompt = activePromptFor(tag)
                        val tChars = prompt.length
                        val tTokens = TagManager.estimateTokenCount(prompt)
                        val tagLabel = if (variants.size >= 2) {
                            "$tag ［${activeVariantNameFor(tag)}］"
                        } else {
                            tag
                        }

                        val tagRow = LinearLayout(this@ChatOverlayActivity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = android.view.Gravity.CENTER_VERTICAL
                            setPadding(48, 32, 48, 32)
                            background = android.graphics.drawable.GradientDrawable().apply {
                                setColor(android.graphics.Color.parseColor("#1C1C1E"))
                                setStroke(2, android.graphics.Color.parseColor("#49454F"))
                                cornerRadius = 24f
                            }
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply {
                                setMargins(0, 16, 0, 16)
                            }
                            
                            addView(TextView(this@ChatOverlayActivity).apply {
                                text = "# "
                                setTextColor(android.graphics.Color.parseColor("#FA2D48"))
                                textSize = 16f
                                setTypeface(null, android.graphics.Typeface.BOLD)
                            })
                            
                            addView(LinearLayout(this@ChatOverlayActivity).apply {
                                orientation = LinearLayout.VERTICAL
                                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                                
                                addView(TextView(this@ChatOverlayActivity).apply {
                                    text = tagLabel
                                    setTextColor(android.graphics.Color.WHITE)
                                    textSize = 16f
                                })
                                
                                addView(TextView(this@ChatOverlayActivity).apply {
                                    text = "$tChars chars | approx. $tTokens tokens"
                                    setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
                                    textSize = 10f
                                })
                            })
                            
                            addView(TextView(this@ChatOverlayActivity).apply {
                                text = "EDIT"
                                setTextColor(android.graphics.Color.parseColor("#FA2D48"))
                                textSize = 12f
                                letterSpacing = 0.1f
                                setTypeface(null, android.graphics.Typeface.BOLD)
                            })
                            
                            setOnClickListener {
                                dialog.dismiss()
                                val intent = Intent(this@ChatOverlayActivity, TagPromptEditorActivity::class.java)
                                intent.putExtra("TAG_NAME", tag)
                                startActivity(intent)
                            }
                        }
                        tagsContainer.addView(tagRow)
                    }
                }
                
                scrollView.addView(tagsContainer)
                addView(scrollView)
                
                addView(View(this@ChatOverlayActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 2).apply {
                        setMargins(0, 48, 0, 32)
                    }
                    setBackgroundColor(android.graphics.Color.parseColor("#1C1C1E"))
                })

                val viewAllPromptsBtn = LinearLayout(this@ChatOverlayActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER
                    setPadding(32, 24, 32, 24)
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(android.graphics.Color.parseColor("#1C1C1E"))
                        setStroke(2, android.graphics.Color.parseColor("#49454F"))
                        cornerRadius = 24f
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        setMargins(0, 0, 0, 16)
                    }
                    
                    addView(TextView(this@ChatOverlayActivity).apply {
                        text = ChatInstructionCopy.TITLE
                        setTextColor(android.graphics.Color.parseColor("#FA2D48"))
                        textSize = 14f
                        letterSpacing = 0.1f
                        setTypeface(null, android.graphics.Typeface.BOLD)
                    })
                    
                    setOnClickListener {
                        showAllPromptsDialog()
                    }
                }
                addView(viewAllPromptsBtn)

                val closeChatBtn = LinearLayout(this@ChatOverlayActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER
                    setPadding(32, 24, 32, 24)
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(android.graphics.Color.parseColor("#141418"))
                        cornerRadius = 24f
                    }
                    
                    addView(TextView(this@ChatOverlayActivity).apply {
                        text = "✖  CLOSE"
                        setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
                        textSize = 14f
                        letterSpacing = 0.1f
                        setTypeface(null, android.graphics.Typeface.BOLD)
                    })
                    
                    setOnClickListener {
                        dialog.dismiss()
                        hideKeyboard()
                    }
                }
                addView(closeChatBtn)
            }
            
            dialog.setView(dialogView)
            dialog.show()
            dialog.window?.setLayout(
                (resources.displayMetrics.widthPixels * 0.85).toInt(),
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        btnOptions.setOnClickListener { view ->
            showOptionsMenu(view)
        }

        val btnAdd = findViewById<ImageButton>(R.id.btn_add)
        setupExtraMenu()
        btnAdd.setOnClickListener {
            toggleExtraMenu()
        }

        btnSend.setOnClickListener {
            val action = ChatInterruptPolicy.actionFor(
                ChatGenerationManager.isGenerating,
                ChatGenerationManager.activeSessionId,
                currentChatId
            )
            if (action == ChatInterruptPolicy.SendAction.STOP) {
                ChatGenerationManager.cancelActiveGeneration(this)
                updateSendButtonForGeneration()
                return@setOnClickListener
            }
            val typed = chatInput.text.toString().trim()
            submitOutgoingUserMessage(typed)
        }
        updateSendButtonForGeneration()
    }

    private var sendButtonInStopMode = false
    private val inputGlow by lazy { ChatInputGlow(findViewById(R.id.input_container)) }

    /** 生成中は送信ボタンを停止ボタンに切り替える。場面ごとに必ずここから直す。 */
    private fun updateSendButtonForGeneration() {
        if (!::btnSend.isInitialized) {
            return
        }
        val stop = ChatInterruptPolicy.actionFor(
            ChatGenerationManager.isGenerating,
            ChatGenerationManager.activeSessionId,
            currentChatId
        ) == ChatInterruptPolicy.SendAction.STOP
        inputGlow.setSparklesEnabled(isGeneratingFirstUserLine)
        inputGlow.setActive(stop || isGeneratingFirstUserLine)
        if (stop != sendButtonInStopMode) {
            sendButtonInStopMode = stop
            if (stop) {
                btnSend.setImageResource(R.drawable.ic_md3_gen_stop)
                btnSend.contentDescription = getString(R.string.chat_stop_generation)
            } else {
                btnSend.setImageResource(R.drawable.ic_md3_send)
                btnSend.contentDescription = getString(R.string.chat_send_message)
            }
        }
        updateFirstLineButton()
    }

    private fun updateFirstLineButton() {
        if (!::btnGenerateFirstUserLine.isInitialized) {
            return
        }
        val hasUserMessage = displayMessages.any { it.node.isUser }
        if (hasUserMessage) {
            btnGenerateFirstUserLine.visibility = View.GONE
            return
        }
        val enabled = !isGeneratingFirstUserLine && !ChatGenerationManager.isGenerating
        btnGenerateFirstUserLine.visibility = View.VISIBLE
        btnGenerateFirstUserLine.isEnabled = enabled
        btnGenerateFirstUserLine.alpha = if (enabled) 1f else if (isGeneratingFirstUserLine) 0.75f else 0.45f
        btnGenerateFirstUserLine.contentDescription = if (isGeneratingFirstUserLine) {
            "最初のユーザーセリフを生成中"
        } else {
            "最初のユーザーセリフを生成"
        }
    }

    private fun confirmFirstLine() {
        if (isGeneratingFirstUserLine || displayMessages.any { it.node.isUser }) {
            return
        }
        val currentInput = chatInput.text?.toString().orEmpty()
        if (currentInput.isBlank()) {
            generateFirstLine(currentInput)
            return
        }
        ApplePopupAlertDialogBuilder(md3Context)
            .setTitle("最初のセリフを生成")
            .setMessage("入力中の文章を生成したセリフに置き換えますか？")
            .setPositiveButton("生成して置き換える") { _, _ -> generateFirstLine(currentInput) }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun generateFirstLine(inputAtRequest: String) {
        if (isGeneratingFirstUserLine || ChatGenerationManager.isGenerating || displayMessages.any { it.node.isUser }) {
            return
        }
        UserPersonaManager.loadPersonas(this)
        MemoryManager.loadMemories(this)
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val profile = ChatSuggestProfileStore.active(this)
        val engine = prefs.getString("chat_llm_engine", "CLOUD") ?: "CLOUD"
        val userPersonaId = UserPersonaManager.activePersonaId
        val sessionIdAtRequest = currentChatId
        val imageUriAtRequest = currentImageEntry?.uri?.toString()
        val history = ChatGenerationManager.recentHistory(chatTree, chatTree.currentNodeId)
        val activePersonaName = UserPersonaManager.activePersona?.name?.trim().orEmpty()
        val systemPrompt = ChatFirstUserLinePolicy.buildSystemPrompt(
            userPersonaName = activePersonaName.ifBlank { null },
            userPersonaPrompt = getUserPersonaPrompt(),
            characterContextPrompt = getActiveImageTagsPrompt(),
            memoriesPrompt = getMemoriesPrompt()
        )
        val targetCharacters = ChatSuggestProfileStore.targetCharacters(this, userPersonaId)
        val request = ChatFirstUserLinePolicy.buildRequest(
            profileName = profile.name,
            savedInstructions = profile.instructions,
            targetCharacters = targetCharacters,
            userSpeakerName = activePersonaName.ifBlank { null }
        )
        val token = ++firstUserLineGenerationToken
        isGeneratingFirstUserLine = true
        if (::chatInput.isInitialized && chatInput.text.isNullOrEmpty()) {
            chatInput.hint = "最初のセリフを生成中…"
        }
        updateSendButtonForGeneration()

        val onFirstLineRetryProgress: (String, Int, Int) -> Unit = { reason, nextAttempt, maxRetries ->
            runOnUiThread {
                if (token == firstUserLineGenerationToken && isGeneratingFirstUserLine && ::chatInput.isInitialized) {
                    chatInput.hint = "$reason のため自動再試行中 ($nextAttempt/$maxRetries)…"
                }
            }
        }

        firstUserLineGenerationJob = coroutineScope.launch {
            try {
                if (engine == "LOCAL" && !LlmInferenceEngine.isModelLoaded()) {
                    val loadError = withContext(Dispatchers.IO) {
                        LlmInferenceEngine.autoLoadModelDetailed(this@ChatOverlayActivity)
                    }
                    if (loadError != null) {
                        Toast.makeText(
                            this@ChatOverlayActivity,
                            "ローカルモデルを読み込めませんでした。\n$loadError",
                            Toast.LENGTH_LONG
                        ).show()
                        return@launch
                    }
                }

                var raw = ChatSuggestionRetry.generateRaw(
                    context = this@ChatOverlayActivity,
                    systemPrompt = systemPrompt,
                    history = history,
                    request = request,
                    onRetryProgress = onFirstLineRetryProgress
                )
                if (ChatFirstUserLinePolicy.cleanGeneratedLine(raw) == null &&
                    ChatSuggestionRetry.getRetryModelId(prefs).isNotEmpty()
                ) {
                    runOnUiThread {
                        if (token == firstUserLineGenerationToken && isGeneratingFirstUserLine && ::chatInput.isInitialized) {
                            chatInput.hint = "${ChatSuggestionRetry.formatRetryModelSummary(prefs)} で再生成中…"
                        }
                    }
                    raw = ChatSuggestionRetry.generateRaw(
                        context = this@ChatOverlayActivity,
                        systemPrompt = systemPrompt,
                        history = history,
                        request = request,
                        useRetryModelOverride = true,
                        onRetryProgress = onFirstLineRetryProgress
                    )
                }
                updateCounter()
                if (token != firstUserLineGenerationToken) {
                    return@launch
                }
                if (currentChatId != sessionIdAtRequest ||
                    currentImageEntry?.uri?.toString() != imageUriAtRequest ||
                    UserPersonaManager.activePersonaId != userPersonaId ||
                    ChatSuggestProfileStore.active(this@ChatOverlayActivity).id != profile.id
                ) {
                    return@launch
                }
                val generated = ChatFirstUserLinePolicy.cleanGeneratedLine(raw)
                if (generated == null) {
                    val reason = ChatSuggestionRetry.lastFailureReason?.takeIf { it.isNotBlank() }
                    val failMsg = if (reason != null) {
                        "最初のセリフを生成できませんでした（$reason）。"
                    } else {
                        "最初のセリフを生成できませんでした。エンジンやAPIキーを確認してください。"
                    }
                    Toast.makeText(
                        this@ChatOverlayActivity,
                        failMsg,
                        Toast.LENGTH_LONG
                    ).show()
                    return@launch
                }
                insertFirstLine(generated, inputAtRequest)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (error: Exception) {
                Log.e("ChatOverlay", "Initial user line generation failed", error)
                Toast.makeText(
                    this@ChatOverlayActivity,
                    "最初のセリフを生成できませんでした。",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                if (token == firstUserLineGenerationToken) {
                    firstUserLineGenerationJob = null
                    isGeneratingFirstUserLine = false
                    if (::chatInput.isInitialized) {
                        chatInput.hint = defaultChatInputHint
                    }
                    updateSendButtonForGeneration()
                }
            }
        }
    }

    private fun insertFirstLine(generated: String, inputAtRequest: String) {
        val currentInput = chatInput.text?.toString().orEmpty()
        if (currentInput == inputAtRequest) {
            setFirstLine(generated)
            return
        }
        ApplePopupAlertDialogBuilder(md3Context)
            .setTitle("入力欄が変更されました")
            .setMessage("生成中に入力した文章があります。生成文で置き換えるか、末尾へ追加できます。")
            .setPositiveButton("置き換える") { _, _ -> setFirstLine(generated) }
            .setNeutralButton("末尾に追加") { _, _ ->
                val latest = chatInput.text?.toString().orEmpty()
                setFirstLine(if (latest.isBlank()) generated else "$latest\n$generated")
            }
            .setNegativeButton("入力を残す", null)
            .show()
    }

    private fun setFirstLine(text: String) {
        chatInput.setText(text)
        chatInput.setSelection(chatInput.text?.length ?: 0)
        chatInput.requestFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.showSoftInput(chatInput, InputMethodManager.SHOW_IMPLICIT)
        Toast.makeText(
            this,
            "最初のセリフを入力欄に入れました。確認・編集してから送信してください。",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun cancelFirstLine() {
        firstUserLineGenerationToken++
        firstUserLineGenerationJob?.cancel()
        firstUserLineGenerationJob = null
        isGeneratingFirstUserLine = false
        if (::chatInput.isInitialized) {
            chatInput.hint = defaultChatInputHint
        }
        updateSendButtonForGeneration()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        replySessionPinned = intent.getStringExtra(ChatReplyNotifications.EXTRA_SESSION)
        applyPinnedChatWindowCover()
        ChatRichTextFormatter.resetAllSeals()
        pachinkoArmedAnnouncedNodeIds.clear()
        try {
            TagManager.loadTags(this)
            loadCurrentSession()
        } catch (e: Exception) {
            Log.e("ChatOverlay", "onNewIntent loadCurrentSession failed", e)
        }
        applyVisualConfigs()
    }

    private fun applyPinnedChatWindowCover() {
        val pinned = ChatPinnedBackgroundPolicy.shouldCoverLiveWallpaper(intent.getStringExtra("IMAGE_URI"))
        if (pinned) {
            window.setBackgroundDrawableResource(android.R.color.black)
            window.decorView.setBackgroundColor(Color.BLACK)
            findViewById<View>(R.id.root_layout)?.setBackgroundColor(Color.BLACK)
            findViewById<ImageView>(R.id.chat_background_image)?.apply {
                visibility = View.VISIBLE
                setBackgroundColor(Color.BLACK)
                if (drawable == null) setImageDrawable(ColorDrawable(Color.BLACK))
            }
        } else {
            window.setBackgroundDrawableResource(android.R.color.transparent)
            window.decorView.setBackgroundColor(Color.TRANSPARENT)
            findViewById<View>(R.id.root_layout)?.setBackgroundColor(Color.TRANSPARENT)
        }
    }

    // --- Remote Model Data ---
    private data class RemoteModel(
        val id: String,
        val name: String,
        val isFree: Boolean,
        val contextLength: Int,
        val pricePerMillion: Double,
        val outputPricePerMillion: Double,
        val created: Long,
        val reasoningCapability: ChatReasoningPolicy.Capability = ChatReasoningPolicy.Capability.UNSUPPORTED
    )

    private var openRouterModels: List<RemoteModel> = emptyList()
    private var openRouterSortByDate: Boolean = true

    private fun loadCachedOpenRouterModels() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val json = prefs.getString("cached_openrouter_models", null) ?: return
        try {
            val dataArray = JSONObject(json).getJSONArray("data")
            val newList = mutableListOf<RemoteModel>()
            for (i in 0 until dataArray.length()) {
                val obj = dataArray.getJSONObject(i)
                if (!OpenRouterModelVisibility.isSelectable(obj.getString("id"))) {
                    continue
                }
                val pricing = obj.optJSONObject("pricing")
                val isFree = pricing?.optString("prompt") == "0" && pricing?.optString("completion") == "0"
                val price = pricing?.optDouble("prompt", 0.0) ?: 0.0
                val outputPrice = pricing?.optDouble("completion", 0.0) ?: 0.0
                
                newList.add(RemoteModel(
                    id = obj.getString("id"),
                    name = obj.getString("name"),
                    isFree = isFree,
                    contextLength = obj.optInt("context_length", 0),
                    pricePerMillion = price * 1000000.0,
                    outputPricePerMillion = outputPrice * 1000000.0,
                    created = obj.optLong("created", 0),
                    reasoningCapability = ChatReasoningPolicy.capabilityOf(obj)
                ))
            }
            openRouterModels = newList
        } catch (e: Exception) {
            Log.e("ChatOverlay", "Failed to parse cached models", e)
        }
    }

    private fun fetchOpenRouterModels(onComplete: ((Boolean) -> Unit)? = null) {
        coroutineScope.launch(Dispatchers.IO) {
            var success = false
            try {
                val url = URL("https://openrouter.ai/api/v1/models")
                val conn = url.openConnection() as HttpURLConnection
                if (conn.responseCode == 200) {
                    val response = conn.inputStream.bufferedReader().use { it.readText() }

                    val dataArray = JSONObject(response).getJSONArray("data")
                    val newList = mutableListOf<RemoteModel>()
                    for (i in 0 until dataArray.length()) {
                        val obj = dataArray.getJSONObject(i)
                        if (!OpenRouterModelVisibility.isSelectable(obj.getString("id"))) {
                            continue
                        }
                        val pricing = obj.optJSONObject("pricing")
                        val isFree = (pricing?.optString("prompt") == "0" || pricing?.optDouble("prompt", 1.0) == 0.0) &&
                                     (pricing?.optString("completion") == "0" || pricing?.optDouble("completion", 1.0) == 0.0)
                        val price = pricing?.optDouble("prompt", 0.0) ?: 0.0
                        val outputPrice = pricing?.optDouble("completion", 0.0) ?: 0.0

                        newList.add(RemoteModel(
                            id = obj.getString("id"),
                            name = obj.getString("name"),
                            isFree = isFree,
                            contextLength = obj.optInt("context_length", 0),
                            pricePerMillion = price * 1000000.0,
                            outputPricePerMillion = outputPrice * 1000000.0,
                            created = obj.optLong("created", 0),
                            reasoningCapability = ChatReasoningPolicy.capabilityOf(obj)
                        ))
                    }
                    openRouterModels = newList

                    getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                        .putString("cached_openrouter_models", response)
                        .apply()
                    success = true
                }
                conn.disconnect()
            } catch (e: Exception) {
                success = false
            }
            withContext(Dispatchers.Main) {
                onComplete?.invoke(success)
            }
        }
    }

    /**
     * モデル選択画面（Material Design 3 調）。
     * アプリ全体は独自のネオンテーマだが、この画面だけはガッチガチの MD3（Google公式アプリ風）にする。
     * 開くたびに必ずモデルリストを最新化してから表示する。
     */
    private fun showMaterialModelPicker() {
        // Apple Music 風ポップアップテーマで統一する
        val md3 = AppleMusicSettingsUi.wrapContext(this)
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val currentModel = prefs.getString("chat_openrouter_model", null)

        val view = LayoutInflater.from(md3).inflate(R.layout.dialog_model_picker_md3, null)
        val search = view.findViewById<EditText>(R.id.et_model_search)
        val rv = view.findViewById<RecyclerView>(R.id.rv_models)
        val progress = view.findViewById<com.google.android.material.progressindicator.CircularProgressIndicator>(R.id.progress_models)
        val empty = view.findViewById<TextView>(R.id.tv_empty)
        val count = view.findViewById<TextView>(R.id.tv_count)
        val chipAll = view.findViewById<com.google.android.material.chip.Chip>(R.id.chip_all)
        val chipFree = view.findViewById<com.google.android.material.chip.Chip>(R.id.chip_free)
        val chipFav = view.findViewById<com.google.android.material.chip.Chip>(R.id.chip_fav)
        val tvCurrentModel = view.findViewById<TextView>(R.id.tv_current_model)
        val layoutReasoning = view.findViewById<View>(R.id.layout_picker_reasoning)
        val tvReasoningSub = view.findViewById<TextView>(R.id.tv_picker_reasoning_subtitle)
        val switchReasoning = view.findViewById<MaterialSwitch>(R.id.switch_picker_reasoning)
        val btnSort = view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_sort)
        val btnRefresh = view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_refresh)

        rv.layoutManager = LinearLayoutManager(md3)

        val dialog = createChatPopup(view)
        var providerPicker: androidx.appcompat.app.AppCompatDialog? = null
        dialog.setOnDismissListener { providerPicker?.dismiss() }

        var filter = ModelListFilter.ALL
        var favoriteEntries = ModelFavorites.loadEntries(prefs)
        var isLoading = false

        // 未選択なら既定モデルが実質の選択中。表示名はキャッシュ済み一覧から解決する
        val currentModelId = currentModel ?: DEFAULT_OPENROUTER_MODEL
        val currentProviderTag = OpenRouterRouting.selected(prefs, currentModelId)

        fun syncReasoningRow() {
            layoutReasoning.visibility = View.VISIBLE
            val enabled = ChatReasoningPolicy.Mode.fromPrefs(prefs) == ChatReasoningPolicy.Mode.ENABLED
            switchReasoning.setOnCheckedChangeListener(null)
            switchReasoning.isChecked = enabled
            val currentSupports = openRouterModels
                .firstOrNull { it.id == currentModelId }
                ?.let { it.reasoningCapability == ChatReasoningPolicy.Capability.SUPPORTED }
                ?: ChatReasoningPolicy.supportsOpenRouter(
                    currentModelId,
                    prefs.getString("cached_openrouter_models", null)
                )
            val effort = ChatReasoningPolicy.Effort.fromPrefs(prefs)
            tvReasoningSub.text = if (!currentSupports) {
                "推論対応モデルで有効（選択中モデルは非対応）"
            } else if (enabled) {
                "推論ON · ${effort.label}（タップで強度を変更）"
            } else {
                "推論を行わず即答（OFF · タップで強度を選択）"
            }
            switchReasoning.setOnCheckedChangeListener { _, checked ->
                val next = if (checked) {
                    ChatReasoningPolicy.Mode.ENABLED
                } else {
                    ChatReasoningPolicy.Mode.DISABLED
                }
                ChatReasoningPolicy.save(prefs, next)
                syncReasoningRow()
            }
        }
        layoutReasoning.setOnClickListener {
            showReasoningOptions { syncReasoningRow() }
        }

        fun updateCurrentBar() {
            val baseName = openRouterModels
                .firstOrNull { it.id == currentModelId }?.name ?: currentModelId
            tvCurrentModel.text = if (!currentProviderTag.isNullOrBlank()) {
                "$baseName  ·  $currentProviderTag"
            } else {
                baseName
            }
            syncReasoningRow()
        }

        fun applySelection(modelId: String, displayName: String, providerTag: String?, providerName: String?) {
            OpenRouterRouting.save(prefs, modelId, providerTag)
            updateCounter()
            val resolvedProvider = providerName?.takeIf { it.isNotBlank() }
                ?: providerTag?.takeIf { it.isNotBlank() }
                ?: getString(R.string.or_provider_auto_short)
            Toast.makeText(
                this, getString(R.string.or_provider_selected, displayName, resolvedProvider),
                Toast.LENGTH_SHORT
            ).show()
            dialog.dismiss()
            if (findViewById<View>(R.id.extra_menu_scroll).visibility == View.VISIBLE) {
                toggleExtraMenu()
            }
        }

        var renderRef: (() -> Unit)? = null

        fun openProviderPickerFor(item: ModelMd3Item) {
            if (providerPicker?.isShowing == true) {
                return
            }
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(search.windowToken, 0)
            providerPicker = OpenRouterProviderPicker.show(
                this,
                coroutineScope,
                item,
                onReasoningChanged = { syncReasoningRow() },
                onFavoritesChanged = {
                    favoriteEntries = ModelFavorites.loadEntries(prefs)
                    renderRef?.invoke()
                }
            ) { endpoint ->
                applySelection(item.id, item.name, endpoint?.tag, endpoint?.name)
            }
        }

        fun render() {
            updateCurrentBar()
            // 取得中はリストも空表示も隠し、スピナーだけを出す（MD3らしい挙動）
            if (isLoading) {
                rv.visibility = View.GONE
                empty.visibility = View.GONE
            } else {
                val query = search.text.toString()
                if (filter == ModelListFilter.FAVORITE) {
                    val modelMap = openRouterModels.associateBy { it.id }
                    val favItems = favoriteEntries.mapNotNull { entry ->
                        val info = modelMap[entry.normalizedModelId]
                        val displayName = info?.name ?: entry.normalizedModelId
                        val providerLabel = entry.normalizedProviderName ?: entry.normalizedTag ?: "自動"
                        val searchableName = listOfNotNull(displayName, providerLabel, entry.normalizedMemo).joinToString(" ")
                        val searchableId = listOfNotNull(entry.normalizedModelId, entry.normalizedTag).joinToString(" ")
                        if (!ModelSearch.matches(searchableName, searchableId, query)) {
                            null
                        } else {
                            ModelMd3Item(
                                id = entry.normalizedModelId,
                                name = displayName,
                                contextLength = info?.contextLength ?: 0,
                                isFree = info?.isFree ?: false,
                                pricePerMillion = info?.pricePerMillion ?: 0.0,
                                outputPricePerMillion = info?.outputPricePerMillion ?: 0.0,
                                reasoningCapability = info?.reasoningCapability
                                    ?: ChatReasoningPolicy.Capability.UNSUPPORTED,
                                providerTag = entry.normalizedTag,
                                providerName = entry.normalizedProviderName,
                                memo = entry.normalizedMemo,
                                isFavoriteEntry = true
                            )
                        }
                    }
                    count.text = getString(R.string.model_result_count, favItems.size)
                    empty.setText(R.string.model_search_empty)
                    if (favItems.isEmpty()) {
                        rv.visibility = View.GONE
                        empty.visibility = View.VISIBLE
                    } else {
                        empty.visibility = View.GONE
                        rv.visibility = View.VISIBLE
                        val adapter = ModelMd3Adapter(
                            items = favItems,
                            selectedId = currentModel,
                            selectedProviderTag = currentProviderTag,
                            onToggleFavorite = { item ->
                                favoriteEntries = ModelFavorites.toggleEntry(
                                    prefs, item.id, item.providerTag, item.providerName
                                )
                                render()
                            },
                            onLongClick = { item ->
                                openProviderPickerFor(item)
                            },
                            onSelect = { item ->
                                applySelection(item.id, item.name, item.providerTag, item.providerName)
                            }
                        )
                        adapter.favorites = ModelFavorites.favoriteKeys(favoriteEntries)
                        rv.adapter = adapter
                    }
                } else {
                    val favModelIds = ModelFavorites.favoriteModelIds(favoriteEntries)
                    val filtered = openRouterModels.filter {
                        val passFilter = when (filter) {
                            ModelListFilter.ALL -> true
                            ModelListFilter.FREE -> it.isFree
                            ModelListFilter.FAVORITE -> it.id in favModelIds
                        }
                        passFilter && ModelSearch.matches(it.name, it.id, query)
                    }
                    val sorted = if (openRouterSortByDate) {
                        filtered.sortedByDescending { it.created }
                    } else {
                        filtered.sortedBy { it.name.lowercase() }
                    }
                    count.text = getString(R.string.model_result_count, filtered.size)
                    empty.setText(
                        if (openRouterModels.isEmpty()) R.string.model_load_empty else R.string.model_search_empty
                    )
                    if (sorted.isEmpty()) {
                        rv.visibility = View.GONE
                        empty.visibility = View.VISIBLE
                    } else {
                        empty.visibility = View.GONE
                        rv.visibility = View.VISIBLE
                        val items = sorted.map {
                            ModelMd3Item(
                                it.id, it.name, it.contextLength, it.isFree,
                                it.pricePerMillion, it.outputPricePerMillion,
                                it.reasoningCapability
                            )
                        }
                        val adapter = ModelMd3Adapter(
                            items = items,
                            selectedId = currentModel,
                            onToggleFavorite = { item ->
                                // 星だけ押した場合はリストを作り直さず差し替える（スクロール位置維持）
                                val currentFavIds = ModelFavorites.favoriteModelIds(favoriteEntries)
                                favoriteEntries = if (item.id in currentFavIds) {
                                    ModelFavorites.removeAllForModel(prefs, item.id)
                                } else {
                                    val pinnedTag = OpenRouterRouting.selected(prefs, item.id)
                                    ModelFavorites.toggleEntry(prefs, item.id, pinnedTag, null)
                                }
                                (rv.adapter as? ModelMd3Adapter)?.updateFavorites(
                                    ModelFavorites.favoriteModelIds(favoriteEntries)
                                )
                            },
                            onSelect = { item ->
                                openProviderPickerFor(item)
                            }
                        )
                        adapter.favorites = favModelIds
                        rv.adapter = adapter
                    }
                }
            }
        }

        renderRef = { render() }

        fun setLoading(loading: Boolean) {
            isLoading = loading
            if (loading) {
                progress.show()
                empty.visibility = View.GONE
            } else {
                progress.hide()
            }
            render()
        }

        search.doAfterTextChanged { render() }

        val filterClick = View.OnClickListener {
            filter = when {
                chipFree.isChecked -> ModelListFilter.FREE
                chipFav.isChecked -> ModelListFilter.FAVORITE
                else -> ModelListFilter.ALL
            }
            render()
        }
        chipAll.setOnClickListener(filterClick)
        chipFree.setOnClickListener(filterClick)
        chipFav.setOnClickListener(filterClick)

        fun updateSortLabel() {
            btnSort.text = if (openRouterSortByDate) "新着順" else "名前順"
        }
        updateSortLabel()
        btnSort.setOnClickListener {
            openRouterSortByDate = !openRouterSortByDate
            updateSortLabel()
            render()
        }

        fun doRefresh() {
            setLoading(true)
            coroutineScope.launch {
                val res = runCatching { ChatRealtimeCloudSync.syncNow(this@ChatOverlayActivity, force = true) }.getOrNull()
                if (dialog.isShowing && res?.configUpdated == true) {
                    favoriteEntries = ModelFavorites.loadEntries(prefs)
                    if (!isLoading) {
                        render()
                    }
                }
            }
            fetchOpenRouterModels { success ->
                if (!dialog.isShowing) return@fetchOpenRouterModels
                favoriteEntries = ModelFavorites.loadEntries(prefs)
                setLoading(false)
                if (!success && openRouterModels.isEmpty()) {
                    Toast.makeText(this, "モデルリストの取得に失敗しました。", Toast.LENGTH_SHORT).show()
                }
            }
        }

        btnRefresh.setOnClickListener { doRefresh() }

        dialog.show()

        // 開くたびに必ず最新リストを取得してから表示
        doRefresh()
    }

    /**
     * チャット画面用のコンシェルジュ実行口。
     * 単体データ(選択・設定・サムネイル)は直接触り、画面物(生成・絞り込み)はMainへ依頼する。
     */
    private fun chatConciergeHost(): ConciergeHost = object : ConciergeHost {
        // ビルダー画面は無い。MainActivity.onResumeで再同期する
        override fun refreshBuilder() {
        }

        // タグ画面は無い。TagManagerは保存時に即時反映済み
        override fun refreshTags() {
        }

        override fun applyPreset(preset: Preset) {
            val available = PromptCardManager.promptCards.mapTo(mutableSetOf()) { it.id }
            PromptCardManager.selectionLevels.clear()
            PromptCardManager.selectionLevels.putAll(
                preset.activePromptStates.filterKeys { it in available }
            )
            PromptCardManager.randomEnabledCategories.clear()
            PromptCardManager.randomEnabledCategories.addAll(preset.randomEnabledCategories)
            saveChatGenSettings(preset.width, preset.height, preset.steps, preset.batchCount, preset.sampler)
            PromptCardManager.saveCards(this@ChatOverlayActivity)
            Toast.makeText(this@ChatOverlayActivity, "プリセット『${preset.name}』を適用しました。", Toast.LENGTH_SHORT).show()
        }

        override fun selectCards(ids: Collection<String>, mode: CardSelectionMode) {
            val valid = ids.filter { id -> PromptCardManager.promptCards.any { it.id == id } }.toSet()
            if (mode == CardSelectionMode.REPLACE) {
                if (valid.isEmpty()) {
                    return
                }
                PromptCardManager.selectionLevels.clear()
            }
            valid.forEach { PromptCardManager.selectionLevels.put(it, 1) }
            PromptCardManager.saveInteractiveState(this@ChatOverlayActivity)
        }

        override fun filterImages(tag: String) {
            openMainForConcierge {
                putExtra("concierge_filter_apply", true)
                putExtra("concierge_filter_tag", tag)
            }
        }

        override fun startGeneration() {
            openMainForConcierge { putExtra("concierge_auto_generate", true) }
        }

        override fun selectionSnapshot(): Map<String, Int> =
            PromptCardManager.selectionLevels.toMap()

        override fun restoreSelection(levels: Map<String, Int>) {
            PromptCardManager.selectionLevels.clear()
            PromptCardManager.selectionLevels.putAll(levels)
            PromptCardManager.saveInteractiveState(this@ChatOverlayActivity)
        }

        override fun builderSnapshot(): ConciergeBuilderState {
            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            return ConciergeBuilderState(
                selection = PromptCardManager.selectionLevels.toMap(),
                random = PromptCardManager.randomEnabledCategories.toSet(),
                width = prefs.getInt("gen_width", 720),
                height = prefs.getInt("gen_height", 1280),
                steps = prefs.getInt("gen_steps", 20),
                batch = prefs.getInt("gen_batch_count", 1),
                sampler = prefs.getString("gen_sampler", "Euler a") ?: "Euler a"
            )
        }

        override fun restoreBuilder(state: ConciergeBuilderState) {
            PromptCardManager.selectionLevels.clear()
            PromptCardManager.selectionLevels.putAll(state.selection)
            PromptCardManager.randomEnabledCategories.clear()
            PromptCardManager.randomEnabledCategories.addAll(state.random)
            saveChatGenSettings(state.width, state.height, state.steps, state.batch, state.sampler)
            PromptCardManager.saveCards(this@ChatOverlayActivity)
        }

        // チャット画面に絞り込み表示は無い。履歴の取消はMain側の解除扱いになる
        override fun filterSnapshot(): ConciergeFilterState = ConciergeFilterState(null, false)

        override fun setFilter(target: String?, has: Boolean) {
            openMainForConcierge {
                putExtra("concierge_filter_apply", true)
                putExtra("concierge_filter_tag", if (has) target else null)
            }
        }

        override fun openBulkThumbnails(kind: ThumbKind, category: String, onDone: (Int) -> Unit) {
            if (kind == ThumbKind.CARD) {
                val cards = PromptCardManager.promptCards.filter { it.category == category }
                if (cards.isEmpty()) {
                    Toast.makeText(this@ChatOverlayActivity, "このカテゴリーには対象がありません。", Toast.LENGTH_SHORT).show()
                    onDone(0)
                    return
                }
                BulkThumbnailDialog.show(
                    this@ChatOverlayActivity,
                    "カードの一括サムネイル",
                    cards.map { BulkThumbnailPickerPolicy.entry(it.id, it.label, it.thumbnailUri?.toString()) }
                ) { ids ->
                    val items = cards.filter { it.id in ids.toSet() }.map { card ->
                        val (prompt, negative) = concatenatedPromptForCard(card.mainPrompt, card.negativePrompt)
                        ThumbnailBindPolicy.Item(
                            ThumbnailBindPolicy.Target.card(card.id),
                            AgentGenerationRequest(
                                prompt = prompt,
                                negativePrompt = negative,
                                width = 1080,
                                height = 1920,
                                steps = 20,
                                samplerName = "Euler a",
                                purpose = "thumbnail"
                            )
                        )
                    }
                    onDone(if (ThumbnailGenerationCoordinator.start(this@ChatOverlayActivity, items)) ids.size else 0)
                }
            } else {
                val presets = PresetManager.presets.filter { it.category == category }
                if (presets.isEmpty()) {
                    Toast.makeText(this@ChatOverlayActivity, "このカテゴリーには対象がありません。", Toast.LENGTH_SHORT).show()
                    onDone(0)
                    return
                }
                BulkThumbnailDialog.show(
                    this@ChatOverlayActivity,
                    "プリセットの一括サムネイル",
                    presets.map { BulkThumbnailPickerPolicy.entry(it.id, it.name, it.thumbnailUri?.toString()) }
                ) { ids ->
                    val items = presets.filter { it.id in ids.toSet() }.mapNotNull { preset ->
                        val request = PresetThumbnailPromptPolicy.request(
                            preset = preset,
                            roster = PromptCardManager.promptCards.toList(),
                            randomizerIncludedIds = PromptCardManager.randomizerIncludedIds.toSet(),
                            chance = { Random.nextInt(100) },
                            pickIndex = { size -> Random.nextInt(size) }
                        ) ?: return@mapNotNull null
                        ThumbnailBindPolicy.Item(ThumbnailBindPolicy.Target.preset(preset.id), request)
                    }
                    if (items.isEmpty()) {
                        Toast.makeText(this@ChatOverlayActivity, "カードもランダム対象も無い。", Toast.LENGTH_SHORT).show()
                        onDone(0)
                        return@show
                    }
                    onDone(if (ThumbnailGenerationCoordinator.start(this@ChatOverlayActivity, items)) items.size else 0)
                }
            }
        }
    }

    /** Main画面へ依頼を投げる。既に居れば手前の画面を畳んで戻る */
    private fun openMainForConcierge(fill: Intent.() -> Unit) {
        startActivity(Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            fill()
        })
    }

    private fun saveChatGenSettings(width: Int, height: Int, steps: Int, batch: Int, sampler: String) {
        getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putInt("gen_width", width)
            .putInt("gen_height", height)
            .putInt("gen_steps", steps)
            .putInt("gen_batch_count", batch)
            .putString("gen_sampler", sampler)
            .apply()
    }

    /** 選択中カード+対象カードの結合プロンプト。MainActivityと同一規則 */
    private fun concatenatedPromptForCard(targetMain: String, targetNegative: String): Pair<String, String> {
        val order = PromptCardManager.categoryOrder
        val selected = PromptCardManager.selectionLevels.keys.mapNotNull { id ->
            PromptCardManager.promptCards.firstOrNull { it.id == id }
                ?.let { it to (PromptCardManager.selectionLevels[id] ?: 1) }
        }.sortedBy { order.indexOf(it.first.category).let { i -> if (i >= 0) i else Int.MAX_VALUE } }
        val main = (selected.map { (card, level) ->
            when (level) {
                2 -> "(${card.mainPrompt}:1.2)"
                3 -> "(${card.mainPrompt}:1.6)"
                else -> card.mainPrompt
            }
        } + targetMain).filter { it.isNotEmpty() }.joinToString(", ").trim()
        val negative = (selected.map { it.first.negativePrompt } + targetNegative)
            .filter { it.isNotEmpty() }.distinct().joinToString(", ").trim()
        return main to negative
    }

    private fun setupExtraMenu() {
        loadCachedOpenRouterModels()
        showMainMenu()
        findViewById<View>(R.id.btn_chat_concierge).setOnClickListener {
            if (PromptCardManager.promptCards.isEmpty()) {
                PromptCardManager.loadCards(this)
            }
            if (PresetManager.presets.isEmpty()) {
                PresetManager.loadPresets(this)
            }
            JevConciergeDialog.show(this, ConciergeEntry.CHAT, chatConciergeHost())
        }
    }

    private fun showMainMenu() {
        val grid = findViewById<GridLayout>(R.id.extra_menu_grid)
        grid.removeAllViews()
        grid.columnCount = 4

        val items = listOf(
            Triple("Storylines", R.drawable.ic_md3_chat, { showSessionSelectionDialog() }),
            Triple("Replay", android.R.drawable.ic_media_play, { showReplayTheaterDialog() }),
            Triple("Roots", android.R.drawable.ic_menu_share, { showStoryRootTreeDialog() }),
            Triple("User", R.drawable.ic_md3_person, { showPersonaDialog() }),
            Triple("Character", R.drawable.ic_md3_photo_library, { showEditActiveImageSetDialog() }),
            Triple("Model", R.drawable.ic_md3_smart_toy, { showModelMenu() }),
            Triple("Instruction", R.drawable.ic_md3_description, { showAllPromptsDialog() }),
            Triple("Keys", R.drawable.ic_md3_key, { showApiKeysMenu() }),
            Triple("Visuals", R.drawable.ic_md3_tune, { showVisualConfigDialog() }),
            Triple("Suggest", R.drawable.ic_md3_lightbulb, { showSuggestSettingsDialog() })
        )

        for ((label, iconRes, action) in items) {
            addMenuIcon(grid, label, iconRes) {
                action()
                if (label != "Model" && label != "Keys") toggleExtraMenu()
            }
        }
    }

    private fun showSuggestSettingsDialog() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        UserPersonaManager.loadPersonas(this)

        val profiles = ChatSuggestProfileStore.load(this).toMutableList()
        val personas = UserPersonaManager.personas.toList()
        val targetLengths = ChatSuggestProfileStore.loadTargetCharacters(this).toMutableMap()
        val activeProfileId = ChatSuggestProfileStore.active(this).id
        var selectedProfileIndex = profiles.indexOfFirst { it.id == activeProfileId }.coerceAtLeast(0)
        var selectedLinkedPersonaId: String? = null
        val targetPersonaIds = listOf<String?>(null) + personas.map { it.id }
        var selectedTargetPersonaId = UserPersonaManager.activePersonaId
            ?.takeIf { activeId -> targetPersonaIds.contains(activeId) }
        var bindingProfile = false

        val content = LayoutInflater.from(md3Context)
            .inflate(R.layout.dialog_chat_suggest_settings, null, false)
        val suggestSwitch = content.findViewById<MaterialSwitch>(R.id.switch_suggest_enabled).apply {
            isChecked = prefs.getBoolean("chat_suggest_reply", true)
        }
        val profileSelector = content.findViewById<android.widget.AutoCompleteTextView>(R.id.act_suggest_profile)
        val profileNameInput = content.findViewById<EditText>(R.id.et_suggest_profile_name)
        val linkedPersonaSelector = content.findViewById<android.widget.AutoCompleteTextView>(R.id.act_suggest_linked_persona)
        val instructionsInput = content.findViewById<EditText>(R.id.et_suggest_profile_instructions)
        val targetPersonaSelector = content.findViewById<android.widget.AutoCompleteTextView>(R.id.act_first_line_target_persona)
        val targetLengthLayout = content.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.til_first_line_target_chars)
        val targetLengthInput = content.findViewById<EditText>(R.id.et_first_line_target_chars)
        val addProfileButton = content.findViewById<MaterialButton>(R.id.btn_add_suggest_profile)
        val deleteProfileButton = content.findViewById<MaterialButton>(R.id.btn_delete_suggest_profile)

        val profileLabels = profiles.map { it.name }.toMutableList()
        val profileAdapter = android.widget.ArrayAdapter(
            md3Context,
            android.R.layout.simple_dropdown_item_1line,
            profileLabels
        )
        profileSelector.setAdapter(profileAdapter)

        val linkedPersonaIds = listOf<String?>(null) + personas.map { it.id }
        val linkedPersonaLabels = (listOf("連動しない") + personas.map { it.name }).toMutableList()
        linkedPersonaSelector.setAdapter(
            android.widget.ArrayAdapter(
                md3Context,
                android.R.layout.simple_dropdown_item_1line,
                linkedPersonaLabels
            )
        )

        val targetPersonaLabels = (listOf("共通（ペルソナ未設定）") + personas.map { it.name }).toMutableList()
        targetPersonaSelector.setAdapter(
            android.widget.ArrayAdapter(
                md3Context,
                android.R.layout.simple_dropdown_item_1line,
                targetPersonaLabels
            )
        )

        fun personaLabel(personaId: String?): String {
            if (personaId == null) return "共通（ペルソナ未設定）"
            return personas.firstOrNull { it.id == personaId }?.name ?: "連動しない"
        }

        fun refreshProfileLabels() {
            profileLabels.clear()
            profileLabels.addAll(profiles.map { it.name })
            profileAdapter.notifyDataSetChanged()
        }

        fun captureCurrentProfile() {
            val current = profiles.getOrNull(selectedProfileIndex) ?: return
            profiles[selectedProfileIndex] = current.copy(
                name = profileNameInput.text?.toString().orEmpty().trim().ifBlank { current.name },
                instructions = instructionsInput.text?.toString().orEmpty(),
                personaId = selectedLinkedPersonaId
            )
        }

        fun bindSelectedProfile() {
            val profile = profiles.getOrNull(selectedProfileIndex) ?: return
            bindingProfile = true
            selectedLinkedPersonaId = profile.personaId?.takeIf { id -> personas.any { it.id == id } }
            profileSelector.setText(profile.name, false)
            profileNameInput.setText(profile.name)
            instructionsInput.setText(profile.instructions)
            val linkedIndex = linkedPersonaIds.indexOf(selectedLinkedPersonaId).coerceAtLeast(0)
            linkedPersonaSelector.setText(linkedPersonaLabels[linkedIndex], false)
            deleteProfileButton.isEnabled = profiles.size > 1
            bindingProfile = false
        }

        fun captureTargetLength(): Boolean {
            val value = targetLengthInput.text?.toString()?.trim()?.toIntOrNull()
            if (value == null || value !in ChatFirstUserLinePolicy.MIN_TARGET_CHARACTERS..ChatFirstUserLinePolicy.MAX_TARGET_CHARACTERS) {
                targetLengthLayout.error = "${ChatFirstUserLinePolicy.MIN_TARGET_CHARACTERS}〜${ChatFirstUserLinePolicy.MAX_TARGET_CHARACTERS}文字で入力してください。"
                return false
            }
            targetLengthLayout.error = null
            targetLengths[selectedTargetPersonaId] = value
            return true
        }

        fun bindSelectedTargetLength() {
            targetPersonaSelector.setText(personaLabel(selectedTargetPersonaId), false)
            targetLengthInput.setText(
                (targetLengths[selectedTargetPersonaId] ?: ChatFirstUserLinePolicy.DEFAULT_TARGET_CHARACTERS).toString()
            )
            targetLengthLayout.error = null
        }

        profileSelector.setOnItemClickListener { _, _, position, _ ->
            if (position !in profiles.indices) return@setOnItemClickListener
            captureCurrentProfile()
            refreshProfileLabels()
            selectedProfileIndex = position
            bindSelectedProfile()
        }
        linkedPersonaSelector.setOnItemClickListener { _, _, position, _ ->
            if (bindingProfile || position !in linkedPersonaIds.indices) return@setOnItemClickListener
            selectedLinkedPersonaId = linkedPersonaIds[position]
        }
        targetPersonaSelector.setOnItemClickListener { _, _, position, _ ->
            if (position !in targetPersonaIds.indices) return@setOnItemClickListener
            if (!captureTargetLength()) {
                targetPersonaSelector.setText(personaLabel(selectedTargetPersonaId), false)
                return@setOnItemClickListener
            }
            selectedTargetPersonaId = targetPersonaIds[position]
            bindSelectedTargetLength()
        }

        fun refreshProfileSelector() {
            refreshProfileLabels()
            profileSelector.setText(profiles.getOrNull(selectedProfileIndex)?.name.orEmpty(), false)
            deleteProfileButton.isEnabled = profiles.size > 1
        }

        addProfileButton.setOnClickListener {
            captureCurrentProfile()
            val nameInput = com.google.android.material.textfield.TextInputEditText(md3Context).apply {
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                setSingleLine(true)
            }
            val nameLayout = com.google.android.material.textfield.TextInputLayout(md3Context).apply {
                hint = "プロフィール名"
                setBoxBackgroundMode(com.google.android.material.textfield.TextInputLayout.BOX_BACKGROUND_OUTLINE)
                addView(
                    nameInput,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                )
            }
            val addContent = LinearLayout(md3Context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(24.dp(), 8.dp(), 24.dp(), 4.dp())
                addView(nameLayout)
            }
            val addDialog = ApplePopupAlertDialogBuilder(md3Context)
                .setTitle("Suggestプロフィールを追加")
                .setView(addContent)
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("追加", null)
                .create()
            addDialog.setOnShowListener {
                addDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val name = nameInput.text?.toString().orEmpty().trim()
                    if (name.isBlank()) {
                        nameLayout.error = "プロフィール名を入力してください。"
                    } else {
                        profiles += ChatSuggestProfile(
                            name = name,
                            personaId = UserPersonaManager.activePersonaId
                        )
                        selectedProfileIndex = profiles.lastIndex
                        refreshProfileSelector()
                        bindSelectedProfile()
                        addDialog.dismiss()
                    }
                }
            }
            addDialog.show()
        }

        deleteProfileButton.setOnClickListener {
            if (profiles.size <= 1) {
                Toast.makeText(this, "最後のプロフィールは削除できません。", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            captureCurrentProfile()
            val deleting = profiles[selectedProfileIndex]
            ApplePopupAlertDialogBuilder(md3Context)
                .setTitle("プロフィールを削除")
                .setMessage("「${deleting.name}」を削除しますか？")
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("削除") { _, _ ->
                    profiles.removeAt(selectedProfileIndex)
                    selectedProfileIndex = selectedProfileIndex.coerceAtMost(profiles.lastIndex)
                    refreshProfileSelector()
                    bindSelectedProfile()
                }
                .show()
        }

        // サジェスト失敗時の再生成（リトライ）専用モデル設定カード（無料モデル等を別指定可能・Drive同期）
        var pendingRetryModelId = ChatSuggestionRetry.getRetryModelId(prefs)
        var pendingRetryProviderTag = ChatSuggestionRetry.getRetryProviderTag(prefs)
        var pendingRetryModelLabel = ChatSuggestionRetry.getRetryModelLabel(prefs)

        fun formatPendingRetrySummary(): String {
            if (pendingRetryModelId.isBlank()) return "メインモデルと同じ（デフォルト）"
            val label = pendingRetryModelLabel.ifBlank { pendingRetryModelId }
            val tag = pendingRetryProviderTag?.takeIf { it.isNotBlank() }
            return if (tag != null) "$label [$tag]" else label
        }

        val retryModelContainer = (content as? ViewGroup)?.let { rootVg ->
            if (rootVg is LinearLayout) rootVg
            else (0 until rootVg.childCount).map { rootVg.getChildAt(it) }.firstOrNull { it is LinearLayout } as? LinearLayout
        }
        if (retryModelContainer != null) {
            val retryCard = LinearLayout(md3Context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(14.dp(), 12.dp(), 14.dp(), 12.dp())
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#241F2E"))
                    cornerRadius = 14.dp().toFloat()
                    setStroke(1.dp(), Color.parseColor("#55A888FF"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = 14.dp()
                    bottomMargin = 6.dp()
                }
            }
            retryCard.addView(TextView(md3Context).apply {
                text = "🔄 サジェスト失敗時の再生成専用モデル（Drive同期）"
                setTextColor(Color.parseColor("#E0D4FF"))
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
            })
            retryCard.addView(TextView(md3Context).apply {
                text = "返信生成時にサジェストが抜けて再生成するときだけ使うモデルを指定できます（OpenRouterの無料モデル等におすすめ）。"
                setTextColor(Color.parseColor("#B8B0C8"))
                textSize = 11.5f
                setPadding(0, 4.dp(), 0, 8.dp())
            })
            val tvRetryModelCurrent = TextView(md3Context).apply {
                text = "現在: ${formatPendingRetrySummary()}"
                setTextColor(Color.parseColor("#80D8FF"))
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                setPadding(0, 0, 0, 8.dp())
            }
            retryCard.addView(tvRetryModelCurrent)

            val btnRow = LinearLayout(md3Context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val btnPickRetryModel = MaterialButton(md3Context).apply {
                text = "モデルを変更"
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = 6.dp()
                }
                setOnClickListener {
                    showSuggestRetryModelPickerDialog(
                        currentModelId = pendingRetryModelId,
                        currentProviderTag = pendingRetryProviderTag
                    ) { newId, newTag, newLabel ->
                        pendingRetryModelId = newId
                        pendingRetryProviderTag = newTag
                        pendingRetryModelLabel = newLabel
                        tvRetryModelCurrent.text = "現在: ${formatPendingRetrySummary()}"
                    }
                }
            }
            val btnResetRetryModel = MaterialButton(md3Context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "メインと同じに戻す"
                textSize = 11.5f
                setOnClickListener {
                    pendingRetryModelId = ""
                    pendingRetryProviderTag = null
                    pendingRetryModelLabel = ""
                    tvRetryModelCurrent.text = "現在: ${formatPendingRetrySummary()}"
                }
            }
            btnRow.addView(btnPickRetryModel)
            btnRow.addView(btnResetRetryModel)
            retryCard.addView(btnRow)
            retryModelContainer.addView(retryCard)
        }

        bindSelectedProfile()
        bindSelectedTargetLength()

        val dialog = ApplePopupAlertDialogBuilder(md3Context)
            .setTitle("サジェスト設定")
            .setView(content)
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("保存", null)
            .create()
        dialog.setOnShowListener {
            val maxWidth = minOf(560.dp(), resources.displayMetrics.widthPixels - 32.dp())
            val maxHeight = (resources.displayMetrics.heightPixels * 0.86f).toInt()
            dialog.window?.setLayout(maxWidth, maxHeight)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                captureCurrentProfile()
                refreshProfileLabels()
                if (!captureTargetLength()) {
                    targetLengthInput.requestFocus()
                    return@setOnClickListener
                }

                val selected = profiles[selectedProfileIndex]
                val profilesToSave = profiles.mapIndexed { index, profile ->
                    if (index != selectedProfileIndex && selected.personaId != null && profile.personaId == selected.personaId) {
                        profile.copy(personaId = null)
                    } else {
                        profile
                    }
                }
                ChatSuggestProfileStore.save(this@ChatOverlayActivity, profilesToSave, selected.id)
                ChatSuggestProfileStore.saveTargetCharacters(this@ChatOverlayActivity, targetLengths)
                prefs.edit().putBoolean("chat_suggest_reply", suggestSwitch.isChecked).apply()
                ChatSuggestionRetry.saveRetryModel(
                    prefs,
                    pendingRetryModelId,
                    pendingRetryProviderTag,
                    pendingRetryModelLabel
                )
                ChatRealtimeCloudSync.schedulePushConfig(this@ChatOverlayActivity)

                Toast.makeText(this@ChatOverlayActivity, "サジェスト設定を保存しました。", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                showMainMenu()
                if (::adapter.isInitialized) {
                    adapter.notifyDataSetChanged()
                }
            }
        }
        dialog.show()
    }

    private fun showSuggestRetryModelPickerDialog(
        currentModelId: String,
        currentProviderTag: String?,
        onPicked: (modelId: String, providerTag: String?, label: String) -> Unit
    ) {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (openRouterModels.isEmpty()) {
            loadCachedOpenRouterModels()
        }
        data class Choice(val title: String, val modelId: String, val providerTag: String?, val label: String)
        val choices = mutableListOf<Choice>()
        choices += Choice(
            title = "🔄 メインのチャットモデルと同じ（デフォルト）",
            modelId = "",
            providerTag = null,
            label = ""
        )
        val seenKeys = mutableSetOf<String>()
        val modelNameMap = openRouterModels.associateBy { it.id }

        // 1. お気に入りモデル（無料モデルを先頭寄り）
        val favorites = ModelFavorites.loadEntries(prefs).sortedByDescending { entry ->
            entry.normalizedModelId.endsWith(":free", ignoreCase = true) || (modelNameMap[entry.normalizedModelId]?.isFree == true)
        }
        for (fav in favorites) {
            val id = fav.normalizedModelId
            val tag = fav.normalizedTag
            val key = "$id|${tag.orEmpty()}"
            if (!seenKeys.add(key)) continue
            val isFree = id.endsWith(":free", ignoreCase = true) || (modelNameMap[id]?.isFree == true)
            val baseName = modelNameMap[id]?.name ?: id
            val prov = fav.normalizedProviderName ?: tag ?: "自動"
            val prefix = if (isFree) "🆓★" else "★"
            val displayTitle = "$prefix $baseName ($prov)"
            choices += Choice(displayTitle, id, tag, baseName)
        }

        // 2. OpenRouterのキャッシュ済み無料モデル一覧（新しい順・最大30件）
        val freeModels = openRouterModels
            .filter { it.isFree || it.id.endsWith(":free", ignoreCase = true) }
            .sortedByDescending { it.created }
            .take(30)
        for (m in freeModels) {
            val key = "${m.id}|"
            if (!seenKeys.add(key)) continue
            choices += Choice("🆓 ${m.name} (${m.id})", m.id, null, m.name)
        }

        // 3. 自由入力オプション
        val customInputIndex = choices.size
        val labels = (choices.map { it.title } + "✏️ OpenRouterモデルIDを直接入力...").toTypedArray()

        ApplePopupAlertDialogBuilder(md3Context)
            .setTitle("サジェスト再生成専用モデルを選択")
            .setItems(labels) { _, which ->
                if (which == customInputIndex) {
                    val input = EditText(md3Context).apply {
                        hint = "例: meta/muse-ember-1.1:free"
                        setText(currentModelId)
                        setSingleLine(true)
                        setPadding(20.dp(), 16.dp(), 20.dp(), 16.dp())
                    }
                    ApplePopupAlertDialogBuilder(md3Context)
                        .setTitle("OpenRouterモデルIDを直接入力")
                        .setView(input)
                        .setNegativeButton("キャンセル", null)
                        .setPositiveButton("設定") { _, _ ->
                            val typed = input.text?.toString().orEmpty().trim()
                            onPicked(typed, null, typed)
                        }
                        .show()
                } else {
                    val c = choices[which]
                    onPicked(c.modelId, c.providerTag, c.label)
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showApiKeysMenu() {
        val grid = findViewById<GridLayout>(R.id.extra_menu_grid)
        grid.removeAllViews()
        grid.columnCount = 4

        addMenuIcon(grid, "Back", R.drawable.ic_md3_close) {
            showMainMenu()
        }

        addMenuIcon(grid, "Grok Key", R.drawable.ic_md3_key) {
            showApiKeyInputDialog("GROK")
        }

        addMenuIcon(grid, "OpenRouter Key", R.drawable.ic_md3_key) {
            showApiKeyInputDialog("OPENROUTER")
        }
    }

    private fun showModelMenu() {
        val grid = findViewById<GridLayout>(R.id.extra_menu_grid)
        grid.removeAllViews()
        grid.columnCount = 4

        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val engine = prefs.getString("chat_llm_engine", "CLOUD") ?: "CLOUD"
        val provider = prefs.getString("chat_cloud_provider", "GROK") ?: "GROK"

        addMenuIcon(grid, "Back", R.drawable.ic_md3_close) {
            showMainMenu()
        }

        val grokLabel = if (engine == "CLOUD" && provider == "GROK") "● Grok" else "Grok"
        addMenuIcon(grid, grokLabel, R.drawable.ic_md3_bolt) {
            prefs.edit().putString("chat_llm_engine", "CLOUD").putString("chat_cloud_provider", "GROK").apply()
            Toast.makeText(this, "AIエンジンをGrokに切り替えました。", Toast.LENGTH_SHORT).show()
            showMainMenu()
        }

        val orLabel = if (engine == "CLOUD" && provider == "OPENROUTER") "● OpenRouter" else "OpenRouter"
        addMenuIcon(grid, orLabel, R.drawable.ic_md3_smart_toy) {
            showMaterialModelPicker()
        }

        val localLabel = if (engine == "LOCAL") "● Local" else "Local"
        addMenuIcon(grid, localLabel, R.drawable.ic_md3_phone) {
            val models = LocalModelManager.getAllModels(this)
            if (models.isEmpty()) {
                Toast.makeText(this, "利用可能なモデルが見つかりません。ダウンロードを実行してください。", Toast.LENGTH_SHORT).show()
                startActivity(Intent(this, LocalModelActivity::class.java))
                return@addMenuIcon
            }
            prefs.edit().putString("chat_llm_engine", "LOCAL").apply()
            coroutineScope.launch {
                LlmInferenceEngine.autoLoadModel(this@ChatOverlayActivity)
            }
            Toast.makeText(this, "AIエンジンをローカルエンジンに切り替えました。", Toast.LENGTH_SHORT).show()
            showMainMenu()
        }

        val localName = LlmInferenceEngine.loadedModelName
            ?: LocalModelManager.getSelectedModel(this)?.file?.nameWithoutExtension
            ?: LocalModelManager.getFirstAvailableModel(this)?.file?.nameWithoutExtension
        if (ChatReasoningPolicy.isCurrentTargetSupported(prefs, DEFAULT_OPENROUTER_MODEL, localName)) {
            val mode = ChatReasoningPolicy.Mode.fromPrefs(prefs)
            val effort = ChatReasoningPolicy.Effort.fromPrefs(prefs)
            val reasoningLabel = if (mode == ChatReasoningPolicy.Mode.ENABLED) {
                "● 推論 ${effort.shortLabel}"
            } else {
                "推論 OFF"
            }
            addMenuIcon(grid, reasoningLabel, R.drawable.ic_md3_lightbulb) {
                showReasoningOptions { showModelMenu() }
            }
        }

        val retryShort = ChatGenerationManager.formatAutoRetriesShort(this)
        addMenuIcon(grid, "再試行 $retryShort", R.drawable.ic_md3_refresh) {
            ChatGenerationManager.showAutoRetryCountDialog(md3Context) {
                showModelMenu()
            }
        }

        addMenuIcon(grid, ChatReplyLengthPolicy.shortLabel(prefs), R.drawable.ic_md3_tune) {
            showReplyLengthSliderDialog { showModelMenu() }
        }
    }

    private fun addMenuIcon(grid: GridLayout, label: String, iconRes: Int, onClick: () -> Unit) {
        val inflater = LayoutInflater.from(this)
        val itemView = inflater.inflate(R.layout.item_extra_menu_icon, grid, false)
        itemView.findViewById<TextView>(R.id.menu_label).text = label
        itemView.findViewById<ImageView>(R.id.menu_icon).setImageResource(iconRes)
        itemView.setOnClickListener { onClick() }
        grid.addView(itemView)
    }

    private fun toggleExtraMenu() {
        val scroll = findViewById<androidx.core.widget.NestedScrollView>(R.id.extra_menu_scroll)
        val grid = findViewById<GridLayout>(R.id.extra_menu_grid)
        val btnAdd = findViewById<ImageButton>(R.id.btn_add)
        
        if (scroll.visibility == View.VISIBLE) {
            scroll.animate()
                .alpha(0f)
                .translationY(50f)
                .setDuration(200)
                .withEndAction { 
                    scroll.visibility = View.GONE 
                    btnAdd.setImageResource(R.drawable.ic_md3_add)
                    btnAdd.animate().rotation(0f).setDuration(200).start()
                    showMainMenu() 
                }
                .start()
        } else {
            showMainMenu()
            scroll.visibility = View.VISIBLE
            
            val maxHeight = (resources.displayMetrics.heightPixels * 0.5).toInt()
            scroll.post {
                if (grid.height > maxHeight) {
                    scroll.layoutParams.height = maxHeight
                } else {
                    scroll.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
                }
                scroll.requestLayout()
            }

            scroll.alpha = 0f
            scroll.translationY = 50f
            scroll.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(300)
                .start()
            
            btnAdd.setImageResource(R.drawable.ic_md3_close)
            btnAdd.animate().rotation(90f).setDuration(300).start()
        }
    }

    private fun handleResetChat() {
        if (chatTree.nodes.isEmpty() && currentChatId == null) {
            Toast.makeText(this, "履歴が空です。", Toast.LENGTH_SHORT).show()
            return
        }

        ApplePopupAlertDialogBuilder(md3Context)
            .setTitle("チャットのリセット")
            .setMessage("現在の会話履歴をすべて消去し、最初からやり直しますか？\n保存されていないデータは失われます。")
            .setPositiveButton("リセット") { _, _ ->
                val chatIdToDelete = currentChatId
                chatIdToDelete?.let {
                    ChatSessionManager.saveViewport(this, it, ChatSessionManager.ChatViewport(null, 0, 0, true))
                }
                bindChatToImage(currentImageEntry, null)
                currentChatId = null

                if (chatIdToDelete != null) {
                    val name = ChatSessionManager.getSessionName(this, chatIdToDelete)
                    if (name?.startsWith("⏳ ") == true) {
                        ChatSessionManager.deleteSession(this, chatIdToDelete)
                    }
                }

                chatTree = ChatTree(mutableMapOf(), null)
                persistImageBinding(currentImageEntry, saveLibrary = true)
                buildDisplayList()
                Toast.makeText(this, "チャットをリセットしました。新しいセッションを開始します。", Toast.LENGTH_SHORT).show()

                // 新しいチャットになるので、性格の選択UIをもう一度出す
                variantPickerShownForImage = null
                scheduleTagVariantPicker()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showEngineSelectionDialog() {
        showModelMenu()
        toggleExtraMenu()
    }

    private fun buildDisplayList(preserveViewport: Boolean = false) {
        displayMessages.clear()
        val path = mutableListOf<ChatNode>()
        val visited = mutableSetOf<String>()
        var trace = chatTree.currentNodeId
        while (trace != null && visited.add(trace)) {
            val node = chatTree.nodes[trace]
            if (node != null) {
                path.add(0, node)
                trace = node.parentId
            } else break
        }
        
        for (node in path) {
            val parent = node.parentId?.let { chatTree.nodes[it] }
            val siblings = if (parent == null) {
                chatTree.nodes.values
                    .filter { it.parentId == null || !chatTree.nodes.containsKey(it.parentId) }
                    .map { it.id }
            } else {
                parent.childrenIds
            }
            val idx = siblings.indexOf(node.id).coerceAtLeast(0)
            displayMessages.add(ChatDisplayItem(node, idx, siblings.size.coerceAtLeast(1)))
        }
        
        if (::adapter.isInitialized) {
            val lm = if (::recyclerView.isInitialized) recyclerView.layoutManager else null
            val state = if (preserveViewport) lm?.onSaveInstanceState() else null
            adapter.notifyDataSetChanged()
            if (state != null) lm?.onRestoreInstanceState(state)
        }
        updateFirstLineButton()
        updateKvFreshnessBar()
    }

    private fun addNodeToTree(newNode: ChatNode) {
        val validParent = newNode.parentId?.let { chatTree.nodes[it] }
        val nodeToInsert = if (newNode.parentId != null && validParent == null) {
            newNode.copy(parentId = null)
        } else {
            newNode
        }
        chatTree.nodes[nodeToInsert.id] = nodeToInsert
        if (validParent != null) {
            if (nodeToInsert.id !in validParent.childrenIds) {
                validParent.childrenIds.add(nodeToInsert.id)
            }
            validParent.lastActiveChildId = nodeToInsert.id
        }
        chatTree.currentNodeId = nodeToInsert.id
        buildDisplayList()
        currentChatId?.let { ChatSessionManager.saveSessionData(this, it, chatTree) }
    }

    private fun navigateBranch(node: ChatNode, newIndex: Int) {
        val parent = node.parentId?.let { chatTree.nodes[it] }
        val siblings = if (parent == null) {
            chatTree.nodes.values
                .filter { it.parentId == null || !chatTree.nodes.containsKey(it.parentId) }
                .map { it.id }
        } else {
            parent.childrenIds
        }
        if (newIndex in siblings.indices) {
            val newActiveSiblingId = siblings[newIndex]
            parent?.lastActiveChildId = newActiveSiblingId
            
            var curr = newActiveSiblingId
            val visited = mutableSetOf(curr)
            while (true) {
                val next = chatTree.nodes[curr]?.lastActiveChildId ?: break
                if (!chatTree.nodes.containsKey(next) || !visited.add(next)) break
                curr = next
            }
            chatTree.currentNodeId = curr
            buildDisplayList()
            currentChatId?.let { ChatSessionManager.saveSessionData(this, it, chatTree) }
        }
    }

    private fun regenerateResponse(aiNode: ChatNode, recyclerView: RecyclerView) {
        val parentId = aiNode.parentId
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val isPachinkoRegen = ChatRichTextFormatter.currentPreset(this) == ChatRichTextFormatter.Preset.PACHINKO_FEVER
        val sConfigRegen = PachinkoSGamePolicy.loadConfig(prefs)
        val allowSealRegen = aiNode.allowPachinkoSeal ?: if (isPachinkoRegen && sConfigRegen.enabled) {
            val sStateRegen = PachinkoSGamePolicy.loadState(prefs, currentPachinkoScopeKey())
            sStateRegen.isInRush || sStateRegen.hasCompletedLv3Climax
        } else {
            true
        }
        val newAiNode = ChatNode(
            text = ChatPendingBubble.text(0),
            isUser = false,
            parentId = parentId,
            allowPachinkoSeal = allowSealRegen
        )
        addNodeToTree(newAiNode)
        chatStick.stickForNewContent()
        scrollChatToBottom(force = true)

        val engine = prefs.getString("chat_llm_engine", "CLOUD") ?: "CLOUD"
        
        val userNode = chatTree.nodes[parentId] ?: return
        val sStateRegenForPrompt = PachinkoSGamePolicy.loadState(prefs, currentPachinkoScopeKey())
        val allowMazoRegen = sStateRegenForPrompt.isInRouteRush(PachinkoSGamePolicy.Route.SADISTIC)
        val (systemPrompt, turnDirectiveRegen) = buildKvOptimizedSystemAndTurnDirectives(
            prefs = prefs,
            allowPachinkoSeal = allowSealRegen,
            allowMazoAddress = allowMazoRegen,
            baseExtraTurnDirective = ""
        )

        val sessionId = currentChatId ?: ""

        ChatGenerationManager.startGeneration(
            this,
            engine,
            sessionId,
            systemPrompt,
            chatTree,
            userNode,
            newAiNode,
            currentImageEntry?.uri?.toString(),
            extraTurnDirective = turnDirectiveRegen
        )
        updateSendButtonForGeneration()
    }

    private fun showEditUserMessageDialog(userNode: ChatNode, recyclerView: RecyclerView) {
        val input = EditText(this).apply {
            setText(userNode.text)
            setTextColor(Color.WHITE)
        }
        ApplePopupAlertDialogBuilder(md3Context)
            .setTitle("メッセージを編集して再送信")
            .setView(input)
            .setPositiveButton("送信") { _, _ ->
                val newText = input.text.toString().trim()
                if (newText.isNotEmpty()) {
                    val parentId = userNode.parentId
                    val newNode = ChatNode(text = newText, isUser = true, parentId = parentId)
                    addNodeToTree(newNode)
                    val editPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
                    val isPachinkoEdit = ChatRichTextFormatter.currentPreset(this) == ChatRichTextFormatter.Preset.PACHINKO_FEVER
                    val sConfigEdit = PachinkoSGamePolicy.loadConfig(editPrefs)
                    val allowSealEdit = if (isPachinkoEdit && sConfigEdit.enabled) {
                        PachinkoSGamePolicy.loadState(editPrefs, currentPachinkoScopeKey()).isInRush
                    } else {
                        true
                    }
                    sendToLlm(newNode, recyclerView, allowPachinkoSeal = allowSealEdit)
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun applyChatBackgroundDim() {
        val dimOverlay = findViewById<View>(R.id.dim_overlay) ?: return
        if (intent.getStringExtra("IMAGE_URI") != null) {
            dimOverlay.alpha = 0f
            return
        }
        val wallpaperOpacity = getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getInt("chat_wallpaper_opacity", 100)
        dimOverlay.alpha = (100 - wallpaperOpacity) / 100f
    }

    /** パチンコ激アツプリセットの文字色カスタマイズダイアログ */
    private fun showPachinkoColorSettingsDialog(dialogContext: Context) {
        ChatRichTextFormatter.loadPachinkoColors(this)
        val density = resources.displayMetrics.density
        fun Int.dp(): Int = (this * density).toInt()

        val vividSwatches = listOf(
            "#FF0000", "#FF00E6", "#FF6600", "#FFFF00", "#FFF04D",
            "#00FF00", "#00FF66", "#00FFFF", "#0066FF", "#AA00FF", "#FFFFFF"
        )

        val scroll = android.widget.ScrollView(dialogContext)
        val container = LinearLayout(dialogContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16.dp(), 12.dp(), 16.dp(), 8.dp())
        }
        scroll.addView(container)

        // --- 選択肢C Sガチャ＆RUSH ゲーム設定（アプリ内編集＋Drive即時同期） ---
        val sGameCard = LinearLayout(dialogContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12.dp(), 11.dp(), 12.dp(), 11.dp())
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#2A1438"), Color.parseColor("#1D1433"))
            ).apply {
                cornerRadius = 10.dp().toFloat()
                setStroke(1.5f.let { (it * density).toInt() }, Color.parseColor("#CCAA66FF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 12.dp() }
        }
        val sGameSummaryTv = TextView(dialogContext).apply {
            val sc = PachinkoSGamePolicy.loadConfig(getSharedPreferences("settings", Context.MODE_PRIVATE))
            val statusStr = if (sc.enabled) "ON" else "OFF"
            text = "🎰 Sガチャ＆RUSH ゲーム設定（Drive同期）\n現在: $statusStr ｜ 当たり${sc.hitRatePercent}% ｜ 継続${sc.rushContinueRatePercent}% ｜ 天井${sc.ceilingMissCount}回 ｜ ${sc.rushDurationTurns}T"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F5E1FF"))
        }
        sGameCard.addView(sGameSummaryTv)
        val sGameOpenBtn = TextView(dialogContext).apply {
            text = "確率・天井・S指示書を編集してDrive同期する →"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFE57F"))
            setPadding(0, 6.dp(), 0, 2.dp())
            setOnClickListener {
                showPachinkoSGameSettingsDialog(dialogContext) {
                    val sc = PachinkoSGamePolicy.loadConfig(getSharedPreferences("settings", Context.MODE_PRIVATE))
                    val statusStr = if (sc.enabled) "ON" else "OFF"
                    sGameSummaryTv.text = "🎰 Sガチャ＆RUSH ゲーム設定（Drive同期）\n現在: $statusStr ｜ 当たり${sc.hitRatePercent}% ｜ 継続${sc.rushContinueRatePercent}% ｜ 天井${sc.ceilingMissCount}回 ｜ ${sc.rushDurationTurns}T"
                }
            }
        }
        sGameCard.addView(sGameOpenBtn)
        container.addView(sGameCard)

        // --- 激アツ文章構成プロンプト設定（パチンコ激アツ選択時のみ自動適用） ---
        val climaxCard = LinearLayout(dialogContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12.dp(), 11.dp(), 12.dp(), 11.dp())
            background = GradientDrawable().apply {
                cornerRadius = 10.dp().toFloat()
                setColor(Color.parseColor("#241524"))
                setStroke(1.dp(), Color.parseColor("#8A3D7A"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 12.dp() }
        }
        val climaxHeaderRow = LinearLayout(dialogContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val climaxTitleTv = TextView(dialogContext).apply {
            text = "🔥 激アツ文章構成プロンプト"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFE082"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val climaxEnabledInitial = ChatRichTextFormatter.isPachinkoClimaxPromptEnabled(this)
        val climaxSwitch = SwitchCompat(dialogContext).apply {
            isChecked = climaxEnabledInitial
        }
        climaxHeaderRow.addView(climaxTitleTv)
        climaxHeaderRow.addView(climaxSwitch)
        climaxCard.addView(climaxHeaderRow)

        val climaxSubTv = TextView(dialogContext).apply {
            text = "パチンコ激アツ選択時のみ自動追加されます（前兆→タメ→封印クライマックスの構成を指示／他プリセットやペルソナ本体には影響しません）"
            textSize = 11f
            setTextColor(Color.parseColor("#D6C6DC"))
            setPadding(0, 4.dp(), 0, 8.dp())
        }
        climaxCard.addView(climaxSubTv)

        val climaxInput = EditText(dialogContext).apply {
            setText(ChatRichTextFormatter.getPachinkoClimaxPromptText(this@ChatOverlayActivity))
            textSize = 11.5f
            setTextColor(Color.parseColor("#F5F0FA"))
            setHintTextColor(Color.parseColor("#8C7E96"))
            hint = "パチンコ激アツ選択時だけ追加する構成指示を入力…"
            minLines = 4
            maxLines = 8
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            setPadding(10.dp(), 8.dp(), 10.dp(), 8.dp())
            background = GradientDrawable().apply {
                cornerRadius = 8.dp().toFloat()
                setColor(Color.parseColor("#140D18"))
                setStroke(1.dp(), Color.parseColor("#4D3554"))
            }
            isEnabled = climaxEnabledInitial
            alpha = if (climaxEnabledInitial) 1.0f else 0.48f
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    ChatRichTextFormatter.setPachinkoClimaxPromptText(
                        this@ChatOverlayActivity,
                        s?.toString().orEmpty()
                    )
                }
            })
        }
        climaxCard.addView(climaxInput)

        val climaxResetBtn = TextView(dialogContext).apply {
            text = "↺ 構成プロンプトを初期文面に戻す"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFCC80"))
            gravity = android.view.Gravity.END
            setPadding(4.dp(), 7.dp(), 2.dp(), 2.dp())
            setOnClickListener {
                ChatRichTextFormatter.resetPachinkoClimaxPromptText(this@ChatOverlayActivity)
                climaxInput.setText(ChatRichTextFormatter.defaultPachinkoClimaxPrompt())
                Toast.makeText(this@ChatOverlayActivity, "激アツ構成プロンプトを初期文面に戻しました", Toast.LENGTH_SHORT).show()
            }
        }
        climaxCard.addView(climaxResetBtn)

        climaxSwitch.setOnCheckedChangeListener { _, isChecked ->
            ChatRichTextFormatter.setPachinkoClimaxPromptEnabled(this@ChatOverlayActivity, isChecked)
            climaxInput.isEnabled = isChecked
            climaxInput.alpha = if (isChecked) 1.0f else 0.48f
        }

        container.addView(climaxCard)

        val hintTv = TextView(dialogContext).apply {
            text = "各テキスト要素に使う色をタップで即反映できます（右端の「#」で自由なカラーコード指定も可）"
            textSize = 11.5f
            setTextColor(Color.parseColor("#C8C2D4"))
            setPadding(0, 0, 0, 10.dp())
        }
        container.addView(hintTv)

        val rowUpdaters = mutableListOf<() -> Unit>()

        for (slot in ChatRichTextFormatter.PachinkoColorSlot.entries) {
            val card = LinearLayout(dialogContext).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(12.dp(), 10.dp(), 12.dp(), 10.dp())
                background = GradientDrawable().apply {
                    cornerRadius = 10.dp().toFloat()
                    setColor(Color.parseColor("#1B1722"))
                    setStroke(1.dp(), Color.parseColor("#383146"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 9.dp() }
            }

            val topRow = LinearLayout(dialogContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            val labelTv = TextView(dialogContext).apply {
                text = slot.label
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val hexTv = TextView(dialogContext).apply {
                textSize = 11.5f
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setPadding(0, 0, 8.dp(), 0)
            }
            val swatchPreview = View(dialogContext).apply {
                layoutParams = LinearLayout.LayoutParams(20.dp(), 20.dp())
            }
            topRow.addView(labelTv)
            topRow.addView(hexTv)
            topRow.addView(swatchPreview)
            card.addView(topRow)

            val sampleTv = TextView(dialogContext).apply {
                text = slot.sampleText
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                setPadding(0, 4.dp(), 0, 8.dp())
            }
            card.addView(sampleTv)

            val swatchScroll = android.widget.HorizontalScrollView(dialogContext).apply {
                isHorizontalScrollBarEnabled = false
            }
            val swatchRow = LinearLayout(dialogContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            swatchScroll.addView(swatchRow)
            card.addView(swatchScroll)

            val rainbowGradientColors = intArrayOf(
                Color.parseColor("#FF0000"),
                Color.parseColor("#FFFF00"),
                Color.parseColor("#00FF66"),
                Color.parseColor("#00FFFF"),
                Color.parseColor("#FF00FF")
            )

            val dotViews = mutableListOf<Pair<Int, View>>()
            var rainbowBtn: TextView? = null

            fun refreshRow() {
                val isRainbow = ChatRichTextFormatter.isPachinkoColorRainbow(this@ChatOverlayActivity, slot)
                val curColor = ChatRichTextFormatter.getPachinkoColor(this@ChatOverlayActivity, slot)
                if (isRainbow) {
                    hexTv.text = "🌈 虹色発光"
                    hexTv.setTextColor(Color.parseColor("#00FFFF"))
                    sampleTv.setTextColor(Color.WHITE)
                    sampleTv.paint.shader = android.graphics.LinearGradient(
                        0f, 0f, 180f * density, 0f,
                        rainbowGradientColors,
                        null,
                        android.graphics.Shader.TileMode.CLAMP
                    )
                    sampleTv.invalidate()
                    swatchPreview.background = GradientDrawable(
                        GradientDrawable.Orientation.LEFT_RIGHT,
                        rainbowGradientColors
                    ).apply {
                        shape = GradientDrawable.OVAL
                        setStroke((1.8f * density).toInt(), Color.WHITE)
                    }
                } else {
                    val curHex = String.format("#%06X", 0xFFFFFF and curColor)
                    hexTv.text = curHex
                    hexTv.setTextColor(curColor)
                    sampleTv.paint.shader = null
                    sampleTv.setTextColor(curColor)
                    sampleTv.invalidate()
                    swatchPreview.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(curColor)
                        setStroke((1.5f * density).toInt(), Color.WHITE)
                    }
                }
                rainbowBtn?.let { btn ->
                    btn.background = GradientDrawable(
                        GradientDrawable.Orientation.LEFT_RIGHT,
                        rainbowGradientColors
                    ).apply {
                        cornerRadius = 13.dp().toFloat()
                        setStroke(
                            (if (isRainbow) 2.6f else 1.0f).let { (it * density).toInt() },
                            if (isRainbow) Color.WHITE else Color.parseColor("#66FFFFFF")
                        )
                    }
                    btn.scaleX = if (isRainbow) 1.08f else 1f
                    btn.scaleY = if (isRainbow) 1.08f else 1f
                }

                for ((dotColor, dotView) in dotViews) {
                    val selected = !isRainbow && (dotColor and 0xFFFFFF) == (curColor and 0xFFFFFF)
                    dotView.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(dotColor)
                        setStroke(
                            (if (selected) 2.6f else 1.0f).let { (it * density).toInt() },
                            if (selected) Color.WHITE else Color.parseColor("#55FFFFFF")
                        )
                    }
                    dotView.scaleX = if (selected) 1.16f else 1f
                    dotView.scaleY = if (selected) 1.16f else 1f
                }
            }
            rowUpdaters.add(::refreshRow)

            rainbowBtn = TextView(dialogContext).apply {
                text = "🌈虹"
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                setShadowLayer(3f, 0f, 1f, Color.BLACK)
                gravity = android.view.Gravity.CENTER
                setPadding(8.dp(), 0, 8.dp(), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    26.dp()
                ).apply {
                    marginEnd = 8.dp()
                }
                setOnClickListener {
                    ChatRichTextFormatter.setPachinkoColorRainbow(this@ChatOverlayActivity, slot)
                    refreshRow()
                    applyVisualConfigs()
                }
            }
            rainbowBtn?.let { swatchRow.addView(it) }

            for (hex in vividSwatches) {
                val c = Color.parseColor(hex)
                val dot = View(dialogContext).apply {
                    layoutParams = LinearLayout.LayoutParams(26.dp(), 26.dp()).apply {
                        marginEnd = 7.dp()
                    }
                    setOnClickListener {
                        ChatRichTextFormatter.setPachinkoColor(this@ChatOverlayActivity, slot, c)
                        refreshRow()
                        applyVisualConfigs()
                    }
                }
                dotViews.add(c to dot)
                swatchRow.addView(dot)
            }

            val customHexBtn = TextView(dialogContext).apply {
                text = "#"
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                gravity = android.view.Gravity.CENTER
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    cornerRadius = 6.dp().toFloat()
                    setColor(Color.parseColor("#352E42"))
                    setStroke(1.dp(), Color.parseColor("#99FFFFFF"))
                }
                layoutParams = LinearLayout.LayoutParams(28.dp(), 26.dp())
                setOnClickListener {
                    val curHex = String.format(
                        "#%06X",
                        0xFFFFFF and ChatRichTextFormatter.getPachinkoColor(this@ChatOverlayActivity, slot)
                    )
                    val input = android.widget.EditText(dialogContext).apply {
                        setText(curHex)
                        setHint("#FF00E6")
                        setSingleLine(true)
                        setSelection(text.length)
                    }
                    ApplePopupAlertDialogBuilder(dialogContext)
                        .setTitle("${slot.label} のカラーコード")
                        .setView(input)
                        .setPositiveButton("適用") { _, _ ->
                            val raw = input.text?.toString()?.trim().orEmpty()
                            val normalized = if (raw.startsWith("#")) raw else "#$raw"
                            val parsed = runCatching { Color.parseColor(normalized) }.getOrNull()
                            if (parsed != null) {
                                ChatRichTextFormatter.setPachinkoColor(this@ChatOverlayActivity, slot, parsed)
                                refreshRow()
                                applyVisualConfigs()
                            } else {
                                Toast.makeText(this@ChatOverlayActivity, "例: #FF00E6 の形式で入力してください", Toast.LENGTH_SHORT).show()
                            }
                        }
                        .setNegativeButton("キャンセル", null)
                        .show()
                }
            }
            swatchRow.addView(customHexBtn)
            refreshRow()
            container.addView(card)
        }

        val logBtn = TextView(dialogContext).apply {
            text = "📋 タッチ／ジェスチャー診断ログを見る・コピー"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#7CF6FF"))
            gravity = android.view.Gravity.CENTER
            setPadding(12.dp(), 11.dp(), 12.dp(), 11.dp())
            background = GradientDrawable().apply {
                cornerRadius = 10.dp().toFloat()
                setColor(Color.parseColor("#13222B"))
                setStroke(1.dp(), Color.parseColor("#2E6D7A"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = 4.dp()
                bottomMargin = 6.dp()
            }
            setOnClickListener {
                showGestureDebugLogDialog(dialogContext)
            }
        }
        container.addView(logBtn)

        ApplePopupAlertDialogBuilder(dialogContext)
            .setTitle("⚡ パチンコ激アツ 設定")
            .setView(scroll)
            .setNeutralButton("初期の原色に戻す") { _, _ ->
                ChatRichTextFormatter.resetPachinkoColors(this)
                rowUpdaters.forEach { it() }
                applyVisualConfigs()
                Toast.makeText(this, "パチンコ激アツの文字色を初期原色に戻しました", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton("閉じる", null)
            .show()
    }

    /** パチンコUI「選択肢C Sガチャ＆RUSH」の確率・天井・指示書をアプリ内で編集し、Driveへ即時同期するダイアログ */
    private fun showDriveUiPresetSettingsDialog(
        dialogContext: Context,
        preset: ChatUiPresetManager.ChatUiPreset,
        onSaved: (() -> Unit)? = null
    ) {
        val density = resources.displayMetrics.density
        fun Int.dp(): Int = (this * density).toInt()
        val currentOv = ChatUiPresetManager.getPresetOverrides(this, preset.id)

        val scroll = android.widget.ScrollView(dialogContext)
        val container = LinearLayout(dialogContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16.dp(), 12.dp(), 16.dp(), 10.dp())
        }
        scroll.addView(container)

        val metaTv = TextView(dialogContext).apply {
            text = buildString {
                append(preset.displayTitle)
                append(" (v${preset.version})")
                if (preset.sourceFileName.isNotBlank()) append("\nDriveファイル: ${preset.sourceFileName}")
                if (preset.description.isNotBlank()) append("\n${preset.description}")
            }
            textSize = 11.5f
            setTextColor(Color.parseColor("#C8C2D4"))
            setPadding(10.dp(), 8.dp(), 10.dp(), 8.dp())
            background = GradientDrawable().apply {
                cornerRadius = 10.dp().toFloat()
                setColor(Color.parseColor("#1D1A29"))
                setStroke(1.dp(), Color.parseColor("#4D80D8FF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10.dp() }
        }
        container.addView(metaTv)

        // 1. このDrive UIプリセット固有の専用設定（customSettings）
        val customValueGetters = LinkedHashMap<String, () -> String>()
        if (preset.customSettings.isNotEmpty()) {
            val secTitle = TextView(dialogContext).apply {
                text = "✨ このUI専用の固有設定"
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#FFD54F"))
                setPadding(0, 4.dp(), 0, 6.dp())
            }
            container.addView(secTitle)

            for (spec in preset.customSettings) {
                val curVal = preset.customValues[spec.key] ?: spec.defaultValue
                when (spec.type) {
                    "boolean" -> {
                        val sw = SwitchCompat(dialogContext).apply {
                            text = spec.label
                            textSize = 12.5f
                            setTextColor(Color.parseColor("#F3EDF7"))
                            isChecked = curVal.equals("true", ignoreCase = true)
                            setPadding(0, 4.dp(), 0, 2.dp())
                        }
                        container.addView(sw)
                        customValueGetters[spec.key] = { sw.isChecked.toString() }
                    }
                    "choice" -> {
                        val lbl = TextView(dialogContext).apply {
                            text = spec.label
                            textSize = 12.5f
                            setTextColor(Color.parseColor("#F3EDF7"))
                            setPadding(0, 6.dp(), 0, 4.dp())
                        }
                        container.addView(lbl)
                        var picked = curVal.ifBlank { spec.choices.firstOrNull().orEmpty() }
                        val row = LinearLayout(dialogContext).apply {
                            orientation = LinearLayout.HORIZONTAL
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { bottomMargin = 4.dp() }
                        }
                        val pills = mutableListOf<Pair<String, TextView>>()
                        fun refreshPills() {
                            for ((opt, tv) in pills) {
                                val act = opt == picked
                                tv.background = GradientDrawable().apply {
                                    cornerRadius = 8.dp().toFloat()
                                    setColor(if (act) Color.parseColor("#7C4DFF") else Color.parseColor("#252333"))
                                    setStroke(1.dp(), Color.parseColor(if (act) "#FFFFF59D" else "#4A4458"))
                                }
                                tv.setTextColor(if (act) Color.WHITE else Color.parseColor("#CAC4D0"))
                                tv.setTypeface(null, if (act) Typeface.BOLD else Typeface.NORMAL)
                            }
                        }
                        spec.choices.forEachIndexed { idx, opt ->
                            val tv = TextView(dialogContext).apply {
                                text = opt
                                textSize = 11.5f
                                gravity = android.view.Gravity.CENTER
                                setPadding(6.dp(), 7.dp(), 6.dp(), 7.dp())
                                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                                    if (idx > 0) marginStart = 6.dp()
                                }
                                setOnClickListener {
                                    picked = opt
                                    refreshPills()
                                }
                            }
                            pills.add(opt to tv)
                            row.addView(tv)
                        }
                        refreshPills()
                        container.addView(row)
                        customValueGetters[spec.key] = { picked }
                    }
                    "int" -> {
                        val row = LinearLayout(dialogContext).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = android.view.Gravity.CENTER_VERTICAL
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { topMargin = 4.dp(); bottomMargin = 4.dp() }
                        }
                        val lbl = TextView(dialogContext).apply {
                            text = "${spec.label} (${spec.min}〜${spec.max})"
                            textSize = 12f
                            setTextColor(Color.parseColor("#F3EDF7"))
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        }
                        val et = EditText(dialogContext).apply {
                            setText(curVal.ifBlank { spec.defaultValue })
                            inputType = InputType.TYPE_CLASS_NUMBER
                            textSize = 13f
                            gravity = android.view.Gravity.CENTER
                            setTextColor(Color.WHITE)
                            setPadding(8.dp(), 6.dp(), 8.dp(), 6.dp())
                            background = GradientDrawable().apply {
                                cornerRadius = 8.dp().toFloat()
                                setColor(Color.parseColor("#181224"))
                                setStroke(1.dp(), Color.parseColor("#5A4475"))
                            }
                            layoutParams = LinearLayout.LayoutParams(76.dp(), LinearLayout.LayoutParams.WRAP_CONTENT)
                        }
                        row.addView(lbl)
                        row.addView(et)
                        container.addView(row)
                        customValueGetters[spec.key] = {
                            val parsed = et.text?.toString()?.trim()?.toIntOrNull()
                            (parsed?.coerceIn(spec.min, spec.max) ?: spec.defaultValue.toIntOrNull() ?: spec.min).toString()
                        }
                    }
                    else -> {
                        val lbl = TextView(dialogContext).apply {
                            text = spec.label
                            textSize = 12f
                            setTextColor(Color.parseColor("#F3EDF7"))
                            setPadding(0, 6.dp(), 0, 2.dp())
                        }
                        val et = EditText(dialogContext).apply {
                            setText(curVal)
                            textSize = 12.5f
                            setTextColor(Color.WHITE)
                            setHintTextColor(Color.parseColor("#8C7E96"))
                            setPadding(10.dp(), 7.dp(), 10.dp(), 7.dp())
                            background = GradientDrawable().apply {
                                cornerRadius = 8.dp().toFloat()
                                setColor(Color.parseColor("#181224"))
                                setStroke(1.dp(), Color.parseColor("#5A4475"))
                            }
                        }
                        container.addView(lbl)
                        container.addView(et)
                        customValueGetters[spec.key] = { et.text?.toString()?.trim().orEmpty() }
                    }
                }
                if (spec.description.isNotBlank()) {
                    val desc = TextView(dialogContext).apply {
                        text = spec.description
                        textSize = 10.5f
                        setTextColor(Color.parseColor("#9E98A6"))
                        setPadding(0, 0, 0, 6.dp())
                    }
                    container.addView(desc)
                }
            }
        }

        // 2. このUI個別の演出設定（バナー・封印・保留玉・追加プロンプト）
        val commonTitle = TextView(dialogContext).apply {
            text = "🎛 このUIの演出・表示設定"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#80D8FF"))
            setPadding(0, 12.dp(), 0, 6.dp())
        }
        container.addView(commonTitle)

        fun makeEditRow(label: String, initial: String, numeric: Boolean = false): EditText {
            val lbl = TextView(dialogContext).apply {
                text = label
                textSize = 11.5f
                setTextColor(Color.parseColor("#E6E1E5"))
                setPadding(0, 4.dp(), 0, 2.dp())
            }
            val et = EditText(dialogContext).apply {
                setText(initial)
                if (numeric) inputType = InputType.TYPE_CLASS_NUMBER
                textSize = 12.5f
                setTextColor(Color.WHITE)
                setPadding(10.dp(), 7.dp(), 10.dp(), 7.dp())
                background = GradientDrawable().apply {
                    cornerRadius = 8.dp().toFloat()
                    setColor(Color.parseColor("#181224"))
                    setStroke(1.dp(), Color.parseColor("#5A4475"))
                }
            }
            container.addView(lbl)
            container.addView(et)
            return et
        }

        val etBannerTop = makeEditRow("3Dバナー上部サブタイトル", preset.effects.bannerTopLabel ?: "DOKIDOKI CHANCE")
        val etBannerMain = makeEditRow("3Dバナー中央メイン文字", preset.effects.bannerMainText ?: "激熱突入")
        val etSealHits = makeEditRow("封印シール解放タップ回数 (1〜5)", preset.effects.sealMaxHits.toString(), numeric = true)

        val swSeal = SwitchCompat(dialogContext).apply {
            text = "封印シール演出を有効にする"
            textSize = 12f
            setTextColor(Color.parseColor("#F3EDF7"))
            isChecked = preset.effects.enableFrostedSeal
            setPadding(0, 6.dp(), 0, 2.dp())
        }
        val swOrb = SwitchCompat(dialogContext).apply {
            text = "保留玉変化（待機演出）を有効にする"
            textSize = 12f
            setTextColor(Color.parseColor("#F3EDF7"))
            isChecked = preset.effects.enableReserveOrb
            setPadding(0, 2.dp(), 0, 2.dp())
        }
        val sw3d = SwitchCompat(dialogContext).apply {
            text = "3D確定バナー演出を有効にする"
            textSize = 12f
            setTextColor(Color.parseColor("#F3EDF7"))
            isChecked = preset.effects.enable3dBanner
            setPadding(0, 2.dp(), 0, 4.dp())
        }
        container.addView(swSeal)
        container.addView(swOrb)
        container.addView(sw3d)

        val baseAddonInitial = if (currentOv.has("promptAddon")) currentOv.optString("promptAddon", "") else ""
        val etPromptAddon = makeEditRow("このUI専用の追加演出プロンプト（任意）", baseAddonInitial)

        ApplePopupAlertDialogBuilder(dialogContext)
            .setTitle("⚙ ${preset.name} 専用設定")
            .setView(scroll)
            .setPositiveButton("保存して適用") { _, _ ->
                val ov = org.json.JSONObject().apply {
                    put("bannerTopLabel", etBannerTop.text?.toString()?.trim().orEmpty())
                    put("bannerMainText", etBannerMain.text?.toString()?.trim().orEmpty())
                    put("sealMaxHits", etSealHits.text?.toString()?.trim()?.toIntOrNull()?.coerceIn(1, 5) ?: preset.effects.sealMaxHits)
                    put("enableFrostedSeal", swSeal.isChecked)
                    put("enableReserveOrb", swOrb.isChecked)
                    put("enable3dBanner", sw3d.isChecked)
                    put("promptAddon", etPromptAddon.text?.toString()?.trim().orEmpty())
                    val customObj = org.json.JSONObject()
                    for ((k, getter) in customValueGetters) {
                        customObj.put(k, getter())
                    }
                    put("custom", customObj)
                }
                ChatUiPresetManager.savePresetOverrides(this@ChatOverlayActivity, preset.id, ov)
                onSaved?.invoke()
                Toast.makeText(this@ChatOverlayActivity, "「${preset.name}」の専用設定を保存しました", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("初期値に戻す") { _, _ ->
                ChatUiPresetManager.resetPresetOverrides(this@ChatOverlayActivity, preset.id)
                onSaved?.invoke()
                Toast.makeText(this@ChatOverlayActivity, "「${preset.name}」の設定を初期値に戻しました", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showPachinkoSGameSettingsDialog(
        dialogContext: Context,
        onSaved: (() -> Unit)? = null
    ) {
        val density = resources.displayMetrics.density
        fun Int.dp(): Int = (this * density).toInt()
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val cfg = PachinkoSGamePolicy.loadConfig(prefs)
        val scopeKey = currentPachinkoScopeKey()
        val state = PachinkoSGamePolicy.loadState(prefs, scopeKey)

        val scroll = android.widget.ScrollView(dialogContext)
        val container = LinearLayout(dialogContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16.dp(), 12.dp(), 16.dp(), 8.dp())
        }
        scroll.addView(container)

        // 現在の状態ステータス表示＋リセットボタン
        val statusCard = LinearLayout(dialogContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(12.dp(), 9.dp(), 10.dp(), 9.dp())
            background = GradientDrawable().apply {
                cornerRadius = 10.dp().toFloat()
                setColor(Color.parseColor("#221633"))
                setStroke(1.dp(), Color.parseColor("#7E57C2"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10.dp() }
        }
        fun formatStateSummary(st: PachinkoSGamePolicy.State, ceiling: Int): String {
            return if (st.isInRush) {
                "現在: 🔥 S-RUSH Lv.${st.rushLevel}（残${st.rushRemainingTurns}G）｜ 累計 ${st.totalHits}/${st.totalSpins}回"
            } else {
                val rem = st.remainingToCeiling(ceiling)
                val ceilStr = if (rem > 0) "天井まであと${rem}回" else "天井なし"
                "現在: 通常（連続ハズレ ${st.missStreak}回 / $ceilStr）｜ 累計 ${st.totalHits}/${st.totalSpins}回"
            }
        }
        val stateTv = TextView(dialogContext).apply {
            text = formatStateSummary(state, cfg.ceilingMissCount)
            textSize = 11.5f
            setTextColor(Color.parseColor("#E6D8FA"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val resetStateBtn = TextView(dialogContext).apply {
            text = "状態リセット"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFAB91"))
            setPadding(8.dp(), 4.dp(), 8.dp(), 4.dp())
            background = GradientDrawable().apply {
                cornerRadius = 6.dp().toFloat()
                setColor(Color.parseColor("#33FF7043"))
                setStroke(1.dp(), Color.parseColor("#88FF7043"))
            }
            setOnClickListener {
                val reset = PachinkoSGamePolicy.State()
                PachinkoSGamePolicy.saveState(prefs, reset, scopeKey)
                stateTv.text = formatStateSummary(reset, cfg.ceilingMissCount)
                updatePachinkoRushBadge()
                if (::adapter.isInitialized) adapter.notifyDataSetChanged()
                Toast.makeText(this@ChatOverlayActivity, "RUSH・連続ハズレ状態をリセットしました", Toast.LENGTH_SHORT).show()
            }
        }
        statusCard.addView(stateTv)
        statusCard.addView(resetStateBtn)
        container.addView(statusCard)

        // ON/OFF スイッチ
        val swEnabled = SwitchCompat(dialogContext).apply {
            text = "パチンコUI時に選択肢CのSガチャを有効にする"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFF0FF"))
            isChecked = cfg.enabled
            setPadding(0, 4.dp(), 0, 6.dp())
        }
        container.addView(swEnabled)

        // 選択肢A/B/C「ほのめかし（行動宣言）」切替トグル
        val swActionTeaser = SwitchCompat(dialogContext).apply {
            text = "選択肢A/B/Cを『ほのめかし（行動宣言）』形式にする"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFE082"))
            isChecked = cfg.actionTeaserMode
            setPadding(0, 2.dp(), 0, 2.dp())
        }
        container.addView(swActionTeaser)
        val teaserHintTv = TextView(dialogContext).apply {
            text = "OFF＝通常のセリフ形式 ／ ON＝これから取る行動をほのめかす形式（ハズレ時は空回り・変なことを言った演出に）"
            textSize = 10.5f
            setTextColor(Color.parseColor("#B8AEC4"))
            setPadding(0, 0, 0, 10.dp())
        }
        container.addView(teaserHintTv)

        // RUSH終了後の1ターンクールダウン切替トグル
        val swCooldownAfterRushEnded = SwitchCompat(dialogContext).apply {
            text = "RUSH終了直後は1ターンだけ同じ抽選を送信不可にする"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFCC80"))
            isChecked = cfg.cooldownAfterRushEnded
            setPadding(0, 2.dp(), 0, 10.dp())
        }
        container.addView(swCooldownAfterRushEnded)

        // Driveから最新パチンコ設定を即取得するボタン
        val pullDriveBtn = TextView(dialogContext).apply {
            text = "☁️ Driveから最新パチンコ設定を今すぐ取得"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#80D8FF"))
            gravity = android.view.Gravity.CENTER
            setPadding(10.dp(), 8.dp(), 10.dp(), 8.dp())
            background = GradientDrawable().apply {
                cornerRadius = 8.dp().toFloat()
                setColor(Color.parseColor("#1A2636"))
                setStroke(1.dp(), Color.parseColor("#4FC3F7"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10.dp() }
        }
        container.addView(pullDriveBtn)

        // S-RUSH ランダム抽選プリセット ON/OFF 一覧
        val presetHeaderTv = TextView(dialogContext).apply {
            text = "🎲 S-RUSH ランダム抽選プリセット（ONのルートから当選時にランダム選択）"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFD54F"))
            setPadding(0, 4.dp(), 0, 4.dp())
        }
        container.addView(presetHeaderTv)
        val presetSwitches = mutableListOf<Pair<PachinkoSGamePolicy.SRushPreset, SwitchCompat>>()
        for (preset in cfg.sRushPresets) {
            val swPreset = SwitchCompat(dialogContext).apply {
                text = "・${preset.name}"
                textSize = 12f
                setTextColor(Color.parseColor("#FFF0FF"))
                isChecked = preset.enabled
                setPadding(6.dp(), 2.dp(), 0, 2.dp())
            }
            container.addView(swPreset)
            presetSwitches.add(preset to swPreset)
        }
        val presetHintTv = TextView(dialogContext).apply {
            text = "※複数ONで当選時にランダム抽選され、同じセッションのLv.1〜3はそのルートで一貫して進行します（新ルートはDriveのJSONから追加可能）。"
            textSize = 10.5f
            setTextColor(Color.parseColor("#B8AEC4"))
            setPadding(0, 2.dp(), 0, 10.dp())
        }
        container.addView(presetHintTv)

        val targetCharsHeaderTv = TextView(dialogContext).apply {
            text = "📝 状態別の目標文字数（パチンコ専用・Drive同期）"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#80D8FF"))
            setPadding(0, 4.dp(), 0, 4.dp())
        }
        container.addView(targetCharsHeaderTv)

        val swDynamicTargetChars = SwitchCompat(dialogContext).apply {
            text = "通常・ハズレ・当たりで目標文字数を自動切替する"
            textSize = 12f
            setTextColor(Color.parseColor("#FFF0FF"))
            isChecked = cfg.dynamicTargetCharsEnabled
            setPadding(0, 2.dp(), 0, 6.dp())
        }
        container.addView(swDynamicTargetChars)

        fun addNumberField(label: String, initialValue: Int, hintText: String): EditText {
            val row = LinearLayout(dialogContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 8.dp() }
            }
            val tv = TextView(dialogContext).apply {
                text = label
                textSize = 12f
                setTextColor(Color.parseColor("#E6E1E5"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val et = EditText(dialogContext).apply {
                setText(initialValue.toString())
                hint = hintText
                inputType = InputType.TYPE_CLASS_NUMBER
                textSize = 13f
                gravity = android.view.Gravity.CENTER
                setTextColor(Color.parseColor("#FFFDF0"))
                setHintTextColor(Color.parseColor("#8C7E96"))
                setPadding(10.dp(), 6.dp(), 10.dp(), 6.dp())
                background = GradientDrawable().apply {
                    cornerRadius = 8.dp().toFloat()
                    setColor(Color.parseColor("#181224"))
                    setStroke(1.dp(), Color.parseColor("#5A4475"))
                }
                layoutParams = LinearLayout.LayoutParams(82.dp(), LinearLayout.LayoutParams.WRAP_CONTENT)
            }
            row.addView(tv)
            row.addView(et)
            container.addView(row)
            return et
        }

        val etNormalTargetChars = addNumberField("初回・通常入力の目標文字数", cfg.normalTargetChars, "1000")
        val etMissTargetChars = addNumberField("選択肢A/B/C ハズレ時の目標文字数", cfg.missTargetChars, "500")
        val etHitTargetChars = addNumberField("選択肢A/B/C 当たり・RUSH中の目標文字数", cfg.hitTargetChars, "2000")

        val etAHitRate = addNumberField("💖 A枠(甘々) 大当たり確率 (% / 1〜100)", cfg.aHitRatePercent, "45")
        val etAContinueRate = addNumberField("💖 A枠(甘々) RUSH継続＆昇格率 (%)", cfg.aRushContinueRatePercent, "65")
        val etACeiling = addNumberField("💖 A枠(甘々) 天井回数 (0=なし)", cfg.aCeilingMissCount, "5")
        val etYHitRate = addNumberField("🔥 B枠(独占欲) 大当たり確率 (% / 1〜100)", cfg.yHitRatePercent, "40")
        val etYContinueRate = addNumberField("🔥 B枠(独占欲) RUSH継続＆昇格率 (%)", cfg.yRushContinueRatePercent, "65")
        val etYCeiling = addNumberField("🔥 B枠(独占欲) 天井回数 (0=なし)", cfg.yCeilingMissCount, "5")
        val etHitRate = addNumberField("👑 C枠(ドS) 大当たり確率 (% / 1〜100)", cfg.hitRatePercent, "35")
        val etContinueRate = addNumberField("👑 C枠(ドS) RUSH継続＆昇格率 (%)", cfg.rushContinueRatePercent, "65")
        val etCeiling = addNumberField("👑 C枠(ドS) 天井回数 (0=なし)", cfg.ceilingMissCount, "5")
        val etMissBoost = addNumberField("★ 共通：ハズレ毎の期待度UP (+% / 0〜100)", cfg.missBoostPercent, "20")
        val etSuperRate = addNumberField("★ 共通：初当たりSSR直行率 (% / 0〜100)", cfg.superHitRatePercent, "20")
        val etDuration = addNumberField("★ 共通：RUSH継続ターン数 (1〜20)", cfg.rushDurationTurns, "3")

        fun addDirectiveField(label: String, initialText: String): EditText {
            val tv = TextView(dialogContext).apply {
                text = label
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#FFE082"))
                setPadding(0, 8.dp(), 0, 4.dp())
            }
            val et = EditText(dialogContext).apply {
                setText(initialText)
                textSize = 11.5f
                setTextColor(Color.parseColor("#F5F0FA"))
                setHintTextColor(Color.parseColor("#8C7E96"))
                minLines = 3
                maxLines = 6
                gravity = android.view.Gravity.TOP or android.view.Gravity.START
                setPadding(10.dp(), 8.dp(), 10.dp(), 8.dp())
                background = GradientDrawable().apply {
                    cornerRadius = 8.dp().toFloat()
                    setColor(Color.parseColor("#140D18"))
                    setStroke(1.dp(), Color.parseColor("#4D3554"))
                }
            }
            container.addView(tv)
            container.addView(et)
            return et
        }

        val etChoiceCRule = addDirectiveField("🎰 3属性ルーレット（A/B/C）サジェスト生成ルール", cfg.choiceCSuggestRule)
        val etAMissDir = addDirectiveField("✧ A枠(甘々) ハズレ時の指示書（スルー・告白失敗）", cfg.aMissDirective)
        val etALv1Dir = addDirectiveField("💕 A枠 甘々RUSH Lv.1（SR・脇の匂い嗅ぎ等）の指示書", cfg.aRushDirectiveLv1)
        val etALv2Dir = addDirectiveField("💖 A枠 甘々RUSH Lv.2（SSR・脇舐め等）の指示書", cfg.aRushDirectiveLv2)
        val etALv3Dir = addDirectiveField("💞 A枠 甘々RUSH Lv.3（UR・鼻ホールド脇舐め等）の指示書", cfg.aRushDirectiveLv3)
        val etYMissDir = addDirectiveField("✧ B枠(独占欲) ハズレ時の指示書", cfg.yMissDirective)
        val etYLv1Dir = addDirectiveField("💗 B枠 独占欲RUSH Lv.1（SR・ヤキモチ）の指示書", cfg.yRushDirectiveLv1)
        val etYLv2Dir = addDirectiveField("🔥 B枠 独占欲RUSH Lv.2（SSR・重め束縛）の指示書", cfg.yRushDirectiveLv2)
        val etYLv3Dir = addDirectiveField("🌹 B枠 独占欲RUSH Lv.3（UR・完全執着）の指示書", cfg.yRushDirectiveLv3)
        val etMissDir = addDirectiveField("✧ C枠(ドS) ハズレ時の指示書", cfg.missDirective)
        val etLv1Dir = addDirectiveField("✨ C枠 S-RUSH Lv.1（SR・小悪魔からかい）の指示書", cfg.rushDirectiveLv1)
        val etLv2Dir = addDirectiveField("🔥 C枠 S-RUSH Lv.2（SSR・強気ドS覚醒）の指示書", cfg.rushDirectiveLv2)
        val etLv3Dir = addDirectiveField("👑 C枠 S-RUSH Lv.3（UR・完全ドS支配）の指示書", cfg.rushDirectiveLv3)

        val syncHintTv = TextView(dialogContext).apply {
            text = "※「保存してDrive同期」を押すと chat_config_latest.json に即時反映され、他端末やGeminiからも同じ設定を参照・編集できます。"
            textSize = 11f
            setTextColor(Color.parseColor("#B8AEC4"))
            setPadding(0, 10.dp(), 0, 4.dp())
        }
        container.addView(syncHintTv)

        val dialog = ApplePopupAlertDialogBuilder(dialogContext)
            .setTitle("🎰 パチンコ 3属性性格ルーレット設定")
            .setView(scroll)
            .setNeutralButton("初期値に戻す") { _, _ ->
                val def = PachinkoSGamePolicy.defaultConfig()
                PachinkoSGamePolicy.saveConfig(prefs, def)
                ChatRealtimeCloudSync.schedulePushConfig(
                    this@ChatOverlayActivity,
                    immediate = true,
                    changedKey = PachinkoSGamePolicy.CONFIG_SYNC_KEY
                )
                updatePachinkoRushBadge()
                if (::adapter.isInitialized) adapter.notifyDataSetChanged()
                onSaved?.invoke()
                Toast.makeText(this@ChatOverlayActivity, "Sガチャ設定を初期値に戻してDrive同期しました", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("保存してDrive同期") { _, _ ->
                val def = PachinkoSGamePolicy.defaultConfig()
                val newConfig = PachinkoSGamePolicy.Config(
                    enabled = swEnabled.isChecked,
                    hitRatePercent = (etHitRate.text?.toString()?.trim()?.toIntOrNull() ?: cfg.hitRatePercent).coerceIn(1, 100),
                    superHitRatePercent = (etSuperRate.text?.toString()?.trim()?.toIntOrNull() ?: cfg.superHitRatePercent).coerceIn(0, 100),
                    missBoostPercent = (etMissBoost.text?.toString()?.trim()?.toIntOrNull() ?: cfg.missBoostPercent).coerceIn(0, 100),
                    rushContinueRatePercent = (etContinueRate.text?.toString()?.trim()?.toIntOrNull() ?: cfg.rushContinueRatePercent).coerceIn(1, 100),
                    ceilingMissCount = (etCeiling.text?.toString()?.trim()?.toIntOrNull() ?: cfg.ceilingMissCount).coerceIn(0, 99),
                    rushDurationTurns = (etDuration.text?.toString()?.trim()?.toIntOrNull() ?: cfg.rushDurationTurns).coerceIn(1, 20),
                    aHitRatePercent = (etAHitRate.text?.toString()?.trim()?.toIntOrNull() ?: cfg.aHitRatePercent).coerceIn(1, 100),
                    aRushContinueRatePercent = (etAContinueRate.text?.toString()?.trim()?.toIntOrNull() ?: cfg.aRushContinueRatePercent).coerceIn(1, 100),
                    aCeilingMissCount = (etACeiling.text?.toString()?.trim()?.toIntOrNull() ?: cfg.aCeilingMissCount).coerceIn(0, 99),
                    yHitRatePercent = (etYHitRate.text?.toString()?.trim()?.toIntOrNull() ?: cfg.yHitRatePercent).coerceIn(1, 100),
                    yRushContinueRatePercent = (etYContinueRate.text?.toString()?.trim()?.toIntOrNull() ?: cfg.yRushContinueRatePercent).coerceIn(1, 100),
                    yCeilingMissCount = (etYCeiling.text?.toString()?.trim()?.toIntOrNull() ?: cfg.yCeilingMissCount).coerceIn(0, 99),
                    choiceCSuggestRule = etChoiceCRule.text?.toString()?.trim()?.ifEmpty { def.choiceCSuggestRule } ?: def.choiceCSuggestRule,
                    affectionateDirective = cfg.affectionateDirective,
                    aMissDirective = etAMissDir.text?.toString()?.trim()?.ifEmpty { def.aMissDirective } ?: def.aMissDirective,
                    aRushDirectiveLv1 = etALv1Dir.text?.toString()?.trim()?.ifEmpty { def.aRushDirectiveLv1 } ?: def.aRushDirectiveLv1,
                    aRushDirectiveLv2 = etALv2Dir.text?.toString()?.trim()?.ifEmpty { def.aRushDirectiveLv2 } ?: def.aRushDirectiveLv2,
                    aRushDirectiveLv3 = etALv3Dir.text?.toString()?.trim()?.ifEmpty { def.aRushDirectiveLv3 } ?: def.aRushDirectiveLv3,
                    missDirective = etMissDir.text?.toString()?.trim()?.ifEmpty { def.missDirective } ?: def.missDirective,
                    rushDirectiveLv1 = etLv1Dir.text?.toString()?.trim()?.ifEmpty { def.rushDirectiveLv1 } ?: def.rushDirectiveLv1,
                    rushDirectiveLv2 = etLv2Dir.text?.toString()?.trim()?.ifEmpty { def.rushDirectiveLv2 } ?: def.rushDirectiveLv2,
                    rushDirectiveLv3 = etLv3Dir.text?.toString()?.trim()?.ifEmpty { def.rushDirectiveLv3 } ?: def.rushDirectiveLv3,
                    yMissDirective = etYMissDir.text?.toString()?.trim()?.ifEmpty { def.yMissDirective } ?: def.yMissDirective,
                    yRushDirectiveLv1 = etYLv1Dir.text?.toString()?.trim()?.ifEmpty { def.yRushDirectiveLv1 } ?: def.yRushDirectiveLv1,
                    yRushDirectiveLv2 = etYLv2Dir.text?.toString()?.trim()?.ifEmpty { def.yRushDirectiveLv2 } ?: def.yRushDirectiveLv2,
                    yRushDirectiveLv3 = etYLv3Dir.text?.toString()?.trim()?.ifEmpty { def.yRushDirectiveLv3 } ?: def.yRushDirectiveLv3,
                    actionTeaserMode = swActionTeaser.isChecked,
                    actionTeaserSuggestRule = cfg.actionTeaserSuggestRule,
                    actionTeaserAMissAddon = cfg.actionTeaserAMissAddon,
                    actionTeaserMissAddon = cfg.actionTeaserMissAddon,
                    actionTeaserYMissAddon = cfg.actionTeaserYMissAddon,
                    preSadisticNoMazoRule = cfg.preSadisticNoMazoRule,
                    postLv3SuggestRule = cfg.postLv3SuggestRule,
                    postLv3AftercareDirective = cfg.postLv3AftercareDirective,
                    sRushPresets = presetSwitches.map { (preset, sw) ->
                        val updatedEnabled = sw.isChecked
                        if (preset.id == "humiliation") {
                            preset.copy(
                                enabled = updatedEnabled,
                                lv1Directive = etLv1Dir.text?.toString()?.trim()?.ifEmpty { preset.lv1Directive } ?: preset.lv1Directive,
                                lv2Directive = etLv2Dir.text?.toString()?.trim()?.ifEmpty { preset.lv2Directive } ?: preset.lv2Directive,
                                lv3Directive = etLv3Dir.text?.toString()?.trim()?.ifEmpty { preset.lv3Directive } ?: preset.lv3Directive
                            )
                        } else {
                            preset.copy(enabled = updatedEnabled)
                        }
                    },
                    cooldownAfterRushEnded = swCooldownAfterRushEnded.isChecked,
                    dynamicTargetCharsEnabled = swDynamicTargetChars.isChecked,
                    normalTargetChars = etNormalTargetChars.text?.toString()?.trim()?.toIntOrNull()?.coerceIn(0, 6000) ?: cfg.normalTargetChars,
                    missTargetChars = etMissTargetChars.text?.toString()?.trim()?.toIntOrNull()?.coerceIn(0, 6000) ?: cfg.missTargetChars,
                    hitTargetChars = etHitTargetChars.text?.toString()?.trim()?.toIntOrNull()?.coerceIn(0, 6000) ?: cfg.hitTargetChars
                )
                PachinkoSGamePolicy.saveConfig(prefs, newConfig)
                ChatRealtimeCloudSync.schedulePushConfig(
                    this@ChatOverlayActivity,
                    immediate = true,
                    changedKey = PachinkoSGamePolicy.CONFIG_SYNC_KEY
                )
                updatePachinkoRushBadge()
                if (::adapter.isInitialized) adapter.notifyDataSetChanged()
                onSaved?.invoke()
                Toast.makeText(this@ChatOverlayActivity, "Sガチャ設定を保存し、Driveへ同期しました", Toast.LENGTH_SHORT).show()
            }
            .create()

        pullDriveBtn.setOnClickListener {
            pullDriveBtn.isEnabled = false
            pullDriveBtn.text = "☁️ Driveから同期中…"
            coroutineScope.launch {
                val res = ChatRealtimeCloudSync.syncNow(this@ChatOverlayActivity, force = true)
                if (res.errorMessage != null) {
                    pullDriveBtn.isEnabled = true
                    pullDriveBtn.text = "☁️ Driveから最新パチンコ設定を今すぐ取得"
                    Toast.makeText(this@ChatOverlayActivity, "Drive取得失敗: ${res.errorMessage}", Toast.LENGTH_SHORT).show()
                } else {
                    updatePachinkoRushBadge()
                    if (::adapter.isInitialized) adapter.notifyDataSetChanged()
                    onSaved?.invoke()
                    Toast.makeText(this@ChatOverlayActivity, "Driveから最新設定を取得しました", Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                    showPachinkoSGameSettingsDialog(dialogContext, onSaved)
                }
            }
        }

        dialog.show()
    }

    private fun showGestureDebugLogDialog(dialogContext: Context) {
        val density = resources.displayMetrics.density
        fun Int.dp(): Int = (this * density).toInt()
        val rawLog = GestureDebugLog.dump(this)
        val displayLog = if (rawLog.isBlank()) {
            "(まだログがありません。封印ガラスをタップした後にここを開くと履歴が表示されます)"
        } else {
            rawLog
        }
        val scroll = android.widget.ScrollView(dialogContext)
        val tv = TextView(dialogContext).apply {
            text = displayLog
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#E6F4F1"))
            setTextIsSelectable(true)
            setPadding(14.dp(), 10.dp(), 14.dp(), 10.dp())
        }
        scroll.addView(tv)
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }

        ApplePopupAlertDialogBuilder(dialogContext)
            .setTitle("📋 タッチ／ジェスチャー診断ログ")
            .setView(scroll)
            .setPositiveButton("📋 全文コピー") { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("gesture_debug_log", displayLog))
                Toast.makeText(this, "診断ログをクリップボードにコピーしました", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("🗑️ クリア") { _, _ ->
                GestureDebugLog.clear(this)
                Toast.makeText(this, "診断ログをクリアしました", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun applyVisualConfigs() {
        ChatRichTextFormatter.loadActiveUiPreset(this)
        ChatRichTextFormatter.loadPachinkoColors(this)
        ChatRichTextFormatter.loadLightweightMode(this)
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        applyChatBackgroundDim()
        if (!::adapter.isInitialized) return
        val bubbleOpacity = prefs.getInt("chat_bubble_opacity", 60)
        adapter.setBubbleOpacity(bubbleOpacity)
        val bubbleWidth = prefs.getInt("chat_bubble_width", 670)
        adapter.setBubbleWidth(bubbleWidth)
        adapter.setTextStylePreset(ChatRichTextFormatter.currentPreset(this))
        val inputOpacity = prefs.getInt("chat_input_opacity", 100)
        findViewById<View>(R.id.input_container).alpha = inputOpacity / 100f

        val fadeEnabled = prefs.getBoolean("chat_fade_enabled", false)
        val fadeLayout = findViewById<FadingLayout>(R.id.fade_layout)
        val recyclerView = findViewById<RecyclerView>(R.id.chat_recycler_view)
        val density = resources.displayMetrics.density
        
        fadeLayout.fadeEnabled = fadeEnabled
        if (fadeEnabled) {
            val fStart = resolveEffectiveFadeStartDp(prefs)
            fadeLayout.fadeStart = fStart.toFloat() * density
            val fHeightProgress = prefs.getInt("chat_fade_height_progress", 40)
            val totalFadeHeight = (fHeightProgress + 10).toFloat() * density
            fadeLayout.fadeHeight = totalFadeHeight

            val extraMargin = (32 * density).toInt()
            val totalPaddingTop = (fadeLayout.fadeStart + totalFadeHeight).toInt() + extraMargin

            recyclerView.setPadding(0, totalPaddingTop, 0, (16 * density).toInt())
            updateFadeHandleVisuals(true, fadeLayout.fadeStart, prefs)
        } else {
            recyclerView.setPadding(0, (64 * density).toInt(), 0, (16 * density).toInt())
            updateFadeHandleVisuals(false, 0f, prefs)
        }
        recyclerView.clipToPadding = false
        fadeLayout.invalidate()
        applyStatusBarVisibility()
        updateRichTextFeverAnimation()
        updatePachinkoRushBadge()
    }

    private var richTextFeverAnimator: android.animation.ValueAnimator? = null
    private var lastFeverInvalidateMs: Long = 0L

    private fun updateRichTextFeverAnimation() {
        val shouldRun = replyChatResumed &&
            !ChatRichTextFormatter.lightweightMode &&
            ChatRichTextFormatter.needsAnimation(ChatRichTextFormatter.currentPreset(this))
        if (!shouldRun) {
            stopRichTextFeverAnimation()
            return
        }
        if (richTextFeverAnimator?.isRunning == true) return
        stopRichTextFeverAnimation()
        richTextFeverAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2400L
            repeatCount = android.animation.ValueAnimator.INFINITE
            repeatMode = android.animation.ValueAnimator.RESTART
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { anim ->
                if (ChatRichTextFormatter.lightweightMode) return@addUpdateListener
                val now = android.os.SystemClock.uptimeMillis()
                // スクロール中・直後は全吹き出し再描画を一時停止してスクロールFPSを最優先する
                if (isChatScrolling || now - lastChatScrollUptimeMs < 140L) return@addUpdateListener
                if (now - lastFeverInvalidateMs < 45L) return@addUpdateListener
                lastFeverInvalidateMs = now
                ChatRichTextFormatter.animationPhase = anim.animatedValue as Float
                if (::recyclerView.isInitialized) {
                    val isPachinko = ChatRichTextFormatter.currentPreset(this@ChatOverlayActivity) == ChatRichTextFormatter.Preset.PACHINKO_FEVER
                    val rvH = recyclerView.height.toFloat().coerceAtLeast(1f)
                    val eyeLineY = rvH * 0.45f
                    val count = recyclerView.childCount
                    for (i in 0 until count) {
                        val child = recyclerView.getChildAt(i) ?: continue
                        child.findViewById<TextView>(R.id.text_message_ai)?.invalidate()
                        child.findViewById<TextView>(R.id.btn_suggest_a)?.takeIf { it.visibility == View.VISIBLE }?.invalidate()
                        child.findViewById<TextView>(R.id.btn_suggest_b)?.takeIf { it.visibility == View.VISIBLE }?.invalidate()
                        child.findViewById<TextView>(R.id.btn_suggest_c)?.takeIf { it.visibility == View.VISIBLE }?.invalidate()
                        if (isPachinko) {
                            child.findViewById<View>(R.id.bubble_ai)?.invalidate()
                            // Feature 4: Subtle reading-line spotlight (center = 1.0f, far edges ease to 0.80f)
                            val childCenterY = (child.top + child.bottom) * 0.5f
                            val distNorm = (kotlin.math.abs(childCenterY - eyeLineY) / (rvH * 0.65f)).coerceIn(0f, 1f)
                            val targetAlpha = 1.0f - 0.20f * distNorm * distNorm
                            if (kotlin.math.abs(child.alpha - targetAlpha) > 0.01f) {
                                child.alpha = targetAlpha
                            }
                        } else if (child.alpha != 1f) {
                            child.alpha = 1f
                        }
                    }
                }
            }
            start()
        }
    }

    private fun stopRichTextFeverAnimation() {
        richTextFeverAnimator?.cancel()
        richTextFeverAnimator = null
        if (::recyclerView.isInitialized) {
            for (i in 0 until recyclerView.childCount) {
                val child = recyclerView.getChildAt(i) ?: continue
                if (child.alpha != 1f) child.alpha = 1f
            }
        }
    }

    // --- パチンコ激アツ演出エンジン（封印PUSH解放・先バレ・プチュン暗転・画面シェイク・RUSHカウンター） ---
    private var pachinkoRushCount: Int = 0
    private var pachinkoBlackoutView: PachinkoCrtPuchunView? = null
    private var pachinkoShatterView: PachinkoGlassShatterView? = null
    private var pachinkoCutinBanner: TextView? = null
    private var pachinkoRushBadge: TextView? = null
    private var pachinkoNeonFrame: View? = null
    private var pachinkoSGachaView: PachinkoSGachaOverlayView? = null

    private fun ensurePachinkoOverlays() {
        val root = findViewById<android.view.ViewGroup>(android.R.id.content) ?: return
        val density = resources.displayMetrics.density
        if (pachinkoNeonFrame == null) {
            pachinkoNeonFrame = View(this).apply {
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                )
                isClickable = false
                isFocusable = false
                alpha = 0f
                visibility = View.GONE
            }
            root.addView(pachinkoNeonFrame)
        }
        if (pachinkoBlackoutView == null) {
            pachinkoBlackoutView = PachinkoCrtPuchunView(this).apply {
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            root.addView(pachinkoBlackoutView)
        }
        if (pachinko3DKakuteiView == null) {
            pachinko3DKakuteiView = Pachinko3DKakuteiBannerView(this).apply {
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            root.addView(pachinko3DKakuteiView)
        }
        if (pachinkoShatterView == null) {
            pachinkoShatterView = PachinkoGlassShatterView(this).apply {
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            root.addView(pachinkoShatterView)
        }
        if (pachinkoCutinBanner == null) {
            pachinkoCutinBanner = TextView(this).apply {
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
                ).apply {
                    topMargin = (92f * density).toInt()
                    marginStart = (18f * density).toInt()
                    marginEnd = (18f * density).toInt()
                }
                gravity = android.view.Gravity.CENTER
                textSize = 18f
                setTypeface(null, Typeface.BOLD_ITALIC)
                setTextColor(Color.parseColor("#FFFDF0"))
                setShadowLayer(8f * density, 0f, 0f, Color.parseColor("#FFFF1744"))
                setPadding((14f * density).toInt(), (10f * density).toInt(), (14f * density).toInt(), (10f * density).toInt())
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(
                        Color.parseColor("#F5FF0000"),
                        Color.parseColor("#F5FFFF00"),
                        Color.parseColor("#F500FF00"),
                        Color.parseColor("#F500FFFF"),
                        Color.parseColor("#F5FF00FF")
                    )
                ).apply {
                    cornerRadius = 14f * density
                    setStroke((2.5f * density).toInt(), Color.parseColor("#FFFFFFFF"))
                }
                isClickable = false
                isFocusable = false
                alpha = 0f
                visibility = View.GONE
            }
            root.addView(pachinkoCutinBanner)
        }
        if (pachinkoRushBadge == null) {
            pachinkoRushBadge = TextView(this).apply {
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.view.Gravity.TOP or android.view.Gravity.END
                ).apply {
                    topMargin = (108f * density).toInt()
                    marginEnd = (12f * density).toInt()
                }
                textSize = 12f
                setTypeface(null, Typeface.BOLD_ITALIC)
                setTextColor(Color.parseColor("#FFFDF0"))
                setPadding((10f * density).toInt(), (5f * density).toInt(), (10f * density).toInt(), (5f * density).toInt())
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(Color.parseColor("#F5FF0000"), Color.parseColor("#F5FFAA00"))
                ).apply {
                    cornerRadius = 12f * density
                    setStroke((2f * density).toInt(), Color.parseColor("#FFFFFF00"))
                }
                isClickable = false
                isFocusable = false
                visibility = View.GONE
            }
            root.addView(pachinkoRushBadge)
            pachinkoRushBadge?.post { positionPachinkoRushBadge() }
        }
        if (pachinkoSGachaView == null) {
            pachinkoSGachaView = PachinkoSGachaOverlayView(this).apply {
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            root.addView(pachinkoSGachaView)
        }
    }

    /** 右上のケバブメニュー・画像ボタンの下に RUSH バッジを配置し重なりを防ぐ */
    private fun positionPachinkoRushBadge() {
        val badge = pachinkoRushBadge ?: return
        val root = findViewById<android.view.ViewGroup>(android.R.id.content) ?: return
        val density = resources.displayMetrics.density
        val rootLoc = IntArray(2)
        root.getLocationInWindow(rootLoc)

        var maxButtonBottom = 0
        val topButtons = listOfNotNull(
            findViewById<View>(R.id.btn_options),
            findViewById<View>(R.id.btn_chat_set_images),
            findViewById<View>(R.id.btn_close_chat)
        )
        for (btn in topButtons) {
            if (btn.visibility != View.VISIBLE || btn.height <= 0) continue
            val loc = IntArray(2)
            btn.getLocationInWindow(loc)
            val bottomInRoot = (loc[1] - rootLoc[1]) + btn.height
            if (bottomInRoot > maxButtonBottom) {
                maxButtonBottom = bottomInRoot
            }
        }
        val safeTopMargin = if (maxButtonBottom > 0) {
            maxButtonBottom + (8f * density).toInt()
        } else {
            (108f * density).toInt()
        }
        val lp = badge.layoutParams as? android.widget.FrameLayout.LayoutParams ?: return
        if (lp.topMargin != safeTopMargin) {
            lp.topMargin = safeTopMargin
            lp.marginEnd = (12f * density).toInt()
            badge.layoutParams = lp
        }
    }

    /** パチンコの当たり・RUSH・連続ハズレ状態を画像／チャット単位で分離するためのスコープキー */
    private fun currentPachinkoScopeKey(): String? {
        val chatId = currentChatId?.trim().orEmpty()
        if (chatId.isNotBlank()) return "chat:$chatId"
        val uri = currentImageEntry?.uri?.toString()?.trim().orEmpty()
        if (uri.isNotBlank()) return "img:${GeneratedImageIdentity.canonicalKey(uri)}"
        return null
    }

    private fun updatePachinkoRushBadge() {
        val isPachinko = ChatRichTextFormatter.currentPreset(this) == ChatRichTextFormatter.Preset.PACHINKO_FEVER
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val scopeKey = currentPachinkoScopeKey()
        val sRushText = if (isPachinko) PachinkoSGamePolicy.rushBadgeText(prefs, scopeKey) else null
        if (!isPachinko || (sRushText == null && pachinkoRushCount <= 0)) {
            pachinkoRushBadge?.visibility = View.GONE
            pachinkoNeonFrame?.visibility = View.GONE
            return
        }
        ensurePachinkoOverlays()
        positionPachinkoRushBadge()
        val density = resources.displayMetrics.density
        val sState = PachinkoSGamePolicy.loadState(prefs, scopeKey)
        pachinkoRushBadge?.apply {
            if (sRushText != null) {
                text = sRushText
                val gradColors = when (sState.activeRushRoute) {
                    PachinkoSGamePolicy.Route.AFFECTIONATE -> when (sState.rushLevel) {
                        3 -> intArrayOf(Color.parseColor("#F5EC407A"), Color.parseColor("#F5FF80AB"), Color.parseColor("#F5FFD600"))
                        2 -> intArrayOf(Color.parseColor("#F5F06292"), Color.parseColor("#F5FFAB91"))
                        else -> intArrayOf(Color.parseColor("#F5FF80AB"), Color.parseColor("#F5FFCCBC"))
                    }
                    PachinkoSGamePolicy.Route.POSSESSIVE -> when (sState.rushLevel) {
                        3 -> intArrayOf(Color.parseColor("#F5B71C1C"), Color.parseColor("#F5FF1744"), Color.parseColor("#F5FFD600"))
                        2 -> intArrayOf(Color.parseColor("#F5C2185B"), Color.parseColor("#F5FF5252"))
                        else -> intArrayOf(Color.parseColor("#F5D81B60"), Color.parseColor("#F5FF8A80"))
                    }
                    PachinkoSGamePolicy.Route.SADISTIC -> when (sState.rushLevel) {
                        3 -> intArrayOf(Color.parseColor("#F59C27B0"), Color.parseColor("#F5FF1744"), Color.parseColor("#F5FFD600"))
                        2 -> intArrayOf(Color.parseColor("#F5D500F9"), Color.parseColor("#F5FF4081"))
                        else -> intArrayOf(Color.parseColor("#F57C4DFF"), Color.parseColor("#F5FF80AB"))
                    }
                }
                background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, gradColors).apply {
                    cornerRadius = 12f * density
                    setStroke((2f * density).toInt(), Color.parseColor("#FFFFE57F"))
                }
            } else {
                text = when {
                    pachinkoRushCount >= 5 -> "🌈 SUPER FEVER ×${pachinkoRushCount}!!"
                    pachinkoRushCount >= 2 -> "🔥 DOKIDOKI RUSH ×${pachinkoRushCount}!"
                    else -> "⚡ FEVER ×1"
                }
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(Color.parseColor("#F5FF0000"), Color.parseColor("#F5FFAA00"))
                ).apply {
                    cornerRadius = 12f * density
                    setStroke((2f * density).toInt(), Color.parseColor("#FFFFFF00"))
                }
            }
            visibility = View.VISIBLE
            scaleX = 1.28f
            scaleY = 1.28f
            animate().scaleX(1f).scaleY(1f).setDuration(240L).start()
        }
        if (sRushText != null || pachinkoRushCount >= 2) {
            pachinkoNeonFrame?.apply {
                val strokeColor = when {
                    sRushText != null && sState.rushLevel >= 3 -> Color.parseColor("#CCEA80FC")
                    sRushText != null && sState.rushLevel == 2 -> Color.parseColor("#CCFF4081")
                    sRushText != null -> Color.parseColor("#CCB388FF")
                    pachinkoRushCount >= 5 -> Color.parseColor("#CC00E5FF")
                    else -> Color.parseColor("#CCFFD700")
                }
                background = GradientDrawable().apply {
                    setColor(Color.TRANSPARENT)
                    setStroke((3.5f * density).toInt(), strokeColor)
                }
                visibility = View.VISIBLE
                alpha = 0.72f
            }
        }
    }

    private fun triggerPachinkoHaptics(heavy: Boolean) {
        try {
            window?.decorView?.performHapticFeedback(
                if (heavy) android.view.HapticFeedbackConstants.LONG_PRESS
                else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) android.view.HapticFeedbackConstants.CONFIRM
                else android.view.HapticFeedbackConstants.VIRTUAL_KEY,
                android.view.HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
            )
        } catch (_: Throwable) {}
        try {
            val vibrator = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? android.os.VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator
            }
            if (vibrator?.hasVibrator() == true) {
                val pattern = if (heavy) longArrayOf(0L, 45L, 40L, 95L) else longArrayOf(0L, 28L, 35L, 38L)
                val amps = if (heavy) intArrayOf(0, 180, 0, 255) else intArrayOf(0, 130, 0, 175)
                vibrator.vibrate(android.os.VibrationEffect.createWaveform(pattern, amps, -1))
            }
        } catch (_: Throwable) {}
    }

    private fun shakeChatScreen(intensityDp: Float = 8f) {
        if (!::recyclerView.isInitialized) return
        val px = intensityDp * resources.displayMetrics.density
        android.animation.ObjectAnimator.ofFloat(
            recyclerView, "translationX",
            0f, -px, px, -px * 0.65f, px * 0.65f, -px * 0.3f, 0f
        ).apply {
            duration = 210L
            start()
        }
    }

    private fun playPachinkoBlackoutAndCutin(bannerText: String, withBlackout: Boolean) {
        ensurePachinkoOverlays()
        // 画面が一瞬暗転するプチュン演出は廃止（カットインバナーのみ表示）
        @Suppress("UNUSED_VARIABLE")
        val unusedBlackout = withBlackout
        pachinkoCutinBanner?.apply {
            animate().cancel()
            text = bannerText
            visibility = View.VISIBLE
            alpha = 0f
            scaleX = 0.72f
            scaleY = 0.72f
            animate()
                .alpha(1f).scaleX(1.04f).scaleY(1.04f)
                .setDuration(160L)
                .withEndAction {
                    animate()
                        .scaleX(1f).scaleY(1f)
                        .setDuration(110L)
                        .withEndAction {
                            postDelayed({
                                animate().alpha(0f).setDuration(260L).withEndAction {
                                    visibility = View.GONE
                                }.start()
                            }, 760L)
                        }.start()
                }.start()
        }
    }

    private fun triggerPachinkoCrackHaptics(stage: Int) {
        try {
            window?.decorView?.performHapticFeedback(
                if (stage >= 3) android.view.HapticFeedbackConstants.LONG_PRESS
                else android.view.HapticFeedbackConstants.VIRTUAL_KEY,
                android.view.HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
            )
        } catch (_: Throwable) {}
        try {
            val vibrator = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? android.os.VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator
            }
            if (vibrator?.hasVibrator() == true) {
                val (pattern, amps) = when (stage) {
                    1 -> longArrayOf(0L, 26L) to intArrayOf(0, 165)
                    2 -> longArrayOf(0L, 34L, 28L, 48L) to intArrayOf(0, 195, 0, 230)
                    else -> longArrayOf(0L, 30L, 22L, 55L, 25L, 110L) to intArrayOf(0, 175, 0, 225, 0, 255)
                }
                vibrator.vibrate(android.os.VibrationEffect.createWaveform(pattern, amps, -1))
            }
        } catch (_: Throwable) {}
    }

    /** Called on each tap (1 -> 2 -> 3) of a Pachinko frosted-glass seal: cracks then shatters like rock/crystal without blackout! */
    private fun triggerPachinkoSealReveal(nodeId: String, hitCount: Int, sealRectInWindow: RectF?) {
        sealRevealDispatchSeq++
        // 封印ガラスを連打したときに壁紙のダブル/トリプルタップ（イメージセット切替等）が誤発火するのを完全に抑止
        cancelWallpaperTapGesture(suppressWindowMs = SEAL_POST_TAP_COOLDOWN_MS)
        GestureDebugLog.log(this, "Chat.SEAL", "trigger node=${nodeId.take(8)} hits=$hitCount seq=$sealRevealDispatchSeq")
        ensurePachinkoOverlays()
        val shatterView = pachinkoShatterView
        val localRect = if (shatterView != null && sealRectInWindow != null) {
            val vLoc = IntArray(2)
            shatterView.getLocationInWindow(vLoc)
            RectF(
                sealRectInWindow.left - vLoc[0],
                sealRectInWindow.top - vLoc[1],
                sealRectInWindow.right - vLoc[0],
                sealRectInWindow.bottom - vLoc[1]
            )
        } else {
            val dm = resources.displayMetrics
            RectF(dm.widthPixels * 0.15f, dm.heightPixels * 0.45f, dm.widthPixels * 0.85f, dm.heightPixels * 0.55f)
        }

        when {
            hitCount <= 1 -> {
                triggerPachinkoCrackHaptics(stage = 1)
                shakeChatScreen(intensityDp = 3.5f)
                shatterView?.playGlassCrack(localRect, stage = 1)
            }
            hitCount == 2 -> {
                triggerPachinkoCrackHaptics(stage = 2)
                shakeChatScreen(intensityDp = 6.5f)
                shatterView?.playGlassCrack(localRect, stage = 2)
            }
            else -> {
                pachinkoRushCount++
                triggerPachinkoCrackHaptics(stage = 3)
                shakeChatScreen(intensityDp = 10.5f)
                shatterView?.playGlassShatter(localRect)
                pachinko3DKakuteiView?.dismissImmediate()
                playPachinkoBlackoutAndCutin("💎 封印粉砕!! FEVER ×${pachinkoRushCount}!! 💎", withBlackout = false)
                updatePachinkoRushBadge()
            }
        }

        val idx = displayMessages.indexOfLast { it.node.id == nodeId }
        if (idx >= 0 && ::adapter.isInitialized) {
            adapter.notifyItemChanged(idx)
        }
    }

    /** Called once when a brand-new AI reply finishes generating (never during scrolling). */
    private fun triggerPachinkoOnNewReply(replyText: String) {
        if (ChatRichTextFormatter.currentPreset(this) != ChatRichTextFormatter.Preset.PACHINKO_FEVER) return
        val heat = ChatRichTextFormatter.scoreHeatLevel(replyText)
        if (heat <= 0) {
            if (pachinkoRushCount > 0) {
                pachinkoRushCount = 0
                updatePachinkoRushBadge()
            }
            return
        }
        pachinkoRushCount++
        updatePachinkoRushBadge()
        when (heat) {
            3 -> {
                triggerPachinkoHaptics(heavy = true)
                shakeChatScreen(intensityDp = 9f)
                playPachinkoBlackoutAndCutin("🌈 超激アツ!! DOKIDOKI RUSH ×${pachinkoRushCount}!! 🌈", withBlackout = false)
            }
            2 -> {
                triggerPachinkoHaptics(heavy = false)
                shakeChatScreen(intensityDp = 6f)
                playPachinkoBlackoutAndCutin("🔥 激アツ!! 先バレ発動 ×${pachinkoRushCount}! 🔥", withBlackout = false)
            }
            else -> {
                triggerPachinkoHaptics(heavy = false)
                shakeChatScreen(intensityDp = 4f)
                playPachinkoBlackoutAndCutin("⚡ チャンス到来!! 封印をPUSH!! ×${pachinkoRushCount} ⚡", withBlackout = false)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        GestureDebugLog.isChatForeground = true
        GestureDebugLog.log(this, "Chat.LIFE", "onResume preset=${ChatRichTextFormatter.currentPreset(this).code}")
        replyChatResumed = true
        ChatReplyNotifications.viewing(this, replyNoticeOwner, currentChatId)

        updateSendButtonForGeneration()
        val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        settingsPrefs.edit().putBoolean("is_chat_active", true).apply()
        updateChatActiveSetLabel()
        currentChatId?.let { chatId ->
            val isGeneratingThisSession = ChatGenerationManager.isGenerating && ChatGenerationManager.activeSessionId == chatId
            if (isGeneratingThisSession) {
                recyclerView.post {
                    chatStick.syncFromDistance(chatDistanceFromBottomPx())
                    followChatIfStuck()
                }
            } else if (chatTree.nodes.isEmpty()) {
                chatTree = ChatSessionManager.loadSessionData(this, chatId)
                buildDisplayList()
                restoreSavedChatViewport(chatId)
            }
        }
        ChatGenerationManager.registerListener(this)
        if (::recyclerView.isInitialized) {
            recyclerView.postDelayed({ checkPachinkoSweetSpotArming() }, 200L)
        }
        applyStatusBarVisibility()
        updateRichTextFeverAnimation()
        startKvFreshnessTicker()
        if (::adapter.isInitialized &&
            ChatRichTextFormatter.currentPreset(this) == ChatRichTextFormatter.Preset.PACHINKO_FEVER
        ) {
            adapter.notifyDataSetChanged()
        }
        triggerCloudSync(force = false, showFeedback = false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(ChatReplyNotifications.EXTRA_SESSION, replySessionPinned)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        GestureDebugLog.isChatForeground = false
        GestureDebugLog.log(this, "Chat.LIFE", "onPause")
        replyChatResumed = false
        ChatReplyNotifications.leave(replyNoticeOwner)
        super.onPause()
        if (!isReplayMode) {
            persistCurrentChatLink()
            saveChatViewport()
            currentChatId?.let { ChatSessionManager.saveSessionData(this, it, chatTree) }
        }
        val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        settingsPrefs.edit().putBoolean("is_chat_active", false).apply()
        ChatGenerationManager.unregisterListener(this)
        stopRemoteHoverScroll()
        stopRichTextFeverAnimation()
        stopKvFreshnessTicker()
        cancelActiveVoiceSession()
        stopLiveWatch()
        ChatRealtimeCloudSync.flushPendingPushesAsync(this)
    }

    override fun onStop() {
        super.onStop()
        // ホーム画面へ戻る・他アプリ／別壁紙へ切り替えたタイミングでパチンコ封印をリセットし、再表示時に同じ場所へ再封印する
        ChatRichTextFormatter.resetAllSeals()
        pachinkoArmedAnnouncedNodeIds.clear()
    }

    override fun onDestroy() {
        stopRemoteHoverScroll()
        stopRichTextFeverAnimation()
        stopKvFreshnessTicker()
        cancelActiveVoiceSession()
        cancelReplayPlaybackJobs()
        clearPendingGrowthCompensation()
        cancelFirstLine()
        ChatReplyNotifications.leave(replyNoticeOwner)
        super.onDestroy()
        ChatGenerationManager.unregisterListener(this)
        val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        settingsPrefs.edit().putBoolean("is_chat_active", false).apply()
        settingsPrefs.unregisterOnSharedPreferenceChangeListener(this)
        personaPrefsListener?.let {
            getSharedPreferences("user_persona_prefs", Context.MODE_PRIVATE)
                .unregisterOnSharedPreferenceChangeListener(it)
        }
        personaPrefsListener = null
        stopLiveWatch()
        try {
            unregisterReceiver(wallpaperChangeReceiver)
        } catch (e: Exception) {
        }
        if (!isReplayMode) {
            persistCurrentChatLink()
            saveChatViewport()
            currentChatId?.let { ChatSessionManager.saveSessionData(this, it, chatTree) }
        }
    }

    override fun onProgress(text: String, isComplete: Boolean, modelName: String?, error: String?, nodeId: String?) {
        runOnUiThread {
            updateSendButtonForGeneration()
            val aiNodeId = nodeId ?: ChatGenerationManager.activeAiNodeId ?: return@runOnUiThread
            val aiNode = chatTree.nodes[aiNodeId] ?: return@runOnUiThread

            if (error != null) {
                if (ChatInterruptPolicy.isPendingPlaceholder(aiNode.text)) {
                    aiNode.text = "【エラー】${error}"
                }
            } else {
                aiNode.text = text
                if (modelName != null) {
                    aiNode.modelName = modelName
                }
            }

            val index = displayMessages.indexOfLast { it.node.id == aiNodeId }
            val move = shouldMoveChatWithGeneration()
            if (index >= 0 && ::adapter.isInitialized) {
                if (isComplete || error != null) {
                    val holder = if (::recyclerView.isInitialized) {
                        recyclerView.findViewHolderForAdapterPosition(index)
                    } else {
                        null
                    }
                    val bind = ChatAutoScrollPolicy.shouldBindStreamingText(
                        itemIsAttached = holder != null,
                        lastVisiblePosition = lastVisibleChatPosition(),
                        changedIndex = index
                    )
                    val anchor = if (!move) captureChatViewport() else null
                    if (bind) {
                        adapter.notifyItemChanged(index)
                    }
                    if (move) {
                        viewportRestoreSeq++
                        scrollChatToBottom(force = true)
                    } else {
                        cancelPendingBottomScroll()
                        if (anchor != null) restoreChatViewportAfterLayout(anchor)
                    }
                } else {
                    applyStreamingItemChange(index)
                }
            } else if (move) {
                buildDisplayList()
                viewportRestoreSeq++
                scrollChatToBottom(force = true)
            } else if (index < 0 && ::adapter.isInitialized) {
                val anchor = captureChatViewport()
                buildDisplayList()
                if (anchor != null) restoreChatViewportAfterLayout(anchor)
            }

            if (isComplete) {
                if (::adapter.isInitialized) adapter.resetPachinkoPendingTimer()
                if (error == null && text.isNotBlank()) {
                    triggerPachinkoOnNewReply(text)
                }
                updateCounter()
                updateKvFreshnessBar()
                val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
                if (ChatSuggestionUiPolicy.shouldToastFailure(
                        enabled = prefs.getBoolean("chat_suggest_reply", true),
                        isComplete = true,
                        isError = error != null,
                        suggestionA = aiNode.suggestionA,
                        suggestionB = aiNode.suggestionB,
                        suggestionC = aiNode.suggestionC
                    )
                ) {
                    val retryModelId = ChatSuggestionRetry.getRetryModelId(prefs)
                    if (retryModelId.isNotEmpty() && autoRetriedSuggestionNodeIds.add(aiNode.id)) {
                        retrySuggestions(aiNode, isAutoRetry = true)
                    } else {
                        Toast.makeText(this, ChatSuggestionUiPolicy.FAILED_TOAST, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if (!ChatRealtimeCloudSync.isApplyingRemote && ChatRealtimeCloudSync.isWatchedSettingsKey(key)) {
            ChatRealtimeCloudSync.schedulePushConfig(this)
        }
        if (key == null) return
        val isVisualKey = key == "chat_wallpaper_opacity" ||
            key == "chat_bubble_opacity" ||
            key == "chat_bubble_width" ||
            key == "chat_input_opacity" ||
            key == "chat_hide_status_bar" ||
            key == ChatRichTextFormatter.PREF_PRESET_KEY ||
            key.startsWith("chat_fade_")
        val isCounterKey = key == "chat_llm_engine" ||
            key == "chat_cloud_provider" ||
            key == "chat_openrouter_model" ||
            key == "openrouter_api_key" ||
            key == "cached_openrouter_models" ||
            key.startsWith("openrouter_")
        if (isVisualKey || isCounterKey) {
            runOnUiThread {
                if (isVisualKey) applyVisualConfigs()
                if (isCounterKey) updateCounter()
            }
        }
    }

    private fun isDraftGeneratedImage(entry: ImageEntry?): Boolean {
        val uri = entry?.uri?.toString() ?: return false
        return DataManager.findImageByUri(uri) == null
    }

    private fun persistImageBinding(entry: ImageEntry?, saveLibrary: Boolean = false) {
        val target = entry ?: return
        if (isDraftGeneratedImage(target)) {
            GeneratedImageDraftStore.save(this, target.uri, target)
        } else if (saveLibrary) {
            DataManager.saveData(this, createBackup = false)
        }
    }

    private fun bindChatToImage(entry: ImageEntry?, chatId: String?) {
        if (chatId != currentChatId) {
            replySessionPinned = null
        }
        entry?.linkedChatId = chatId
        val uri = entry?.uri ?: return
        val key = GeneratedImageIdentity.canonicalKey(uri.toString())
        ChatSessionManager.setLinkedChatId(this, key, chatId)
        if (key != uri.toString()) {
            ChatSessionManager.setLinkedChatId(this, uri.toString(), chatId)
        }
    }

    private fun persistCurrentChatLink() {
        val entry = currentImageEntry ?: return
        val chatId = entry.linkedChatId ?: currentChatId
        if (chatId.isNullOrBlank()) return
        entry.linkedChatId = chatId
        bindChatToImage(entry, chatId)
                    persistImageBinding(entry, saveLibrary = true)
    }

    private fun createNewSessionFromTags(isAutoGenerated: Boolean = false) {
        val tags = currentImageEntry?.tags?.take(3) ?: emptyList()
        val sessionName = if (tags.isNotEmpty()) {
            tags.joinToString(" ") { "#$it" }
        } else {
            "Untitled Session"
        }
        val prefix = if (isAutoGenerated) "⏳ " else ""
        val newId = ChatSessionManager.createNewSession(this, prefix + sessionName)
        
        bindChatToImage(currentImageEntry, newId)
        currentChatId = newId
        
        persistImageBinding(currentImageEntry)
    }

    private fun getMemoriesPrompt(): String {
        if (MemoryManager.memories.isEmpty()) return ""
        val builder = StringBuilder("\n過去の記憶:\n")
        MemoryManager.memories.forEach { builder.append("- $it\n") }
        return builder.toString()
    }

    private var lastLoadedImageUri: String? = null

    private fun loadCurrentSession() {
        cancelFirstLine()
        val notifiedSession = replySessionPinned
        lastLoadScheduledViewportRestore = false
        persistCurrentChatLink()
        saveChatViewport()
        currentChatId?.let { ChatSessionManager.saveSessionData(this, it, chatTree) }

        replySessionPinned = notifiedSession
        intent.removeExtra(ChatReplyNotifications.EXTRA_SESSION)
        if (notifiedSession != null) {
            if (ChatSessionManager.getSessionName(this, notifiedSession) == null) {
                replySessionPinned = null
                Toast.makeText(this, "このチャットは削除されています。", Toast.LENGTH_LONG).show()
                return
            }
            val imageUri = intent.getStringExtra("IMAGE_URI")
            val image = DataManager.allImages.find { it.uri.toString() == imageUri }
                ?: imageUri?.let { GeneratedImageDraftStore.entryFor(this, android.net.Uri.parse(it)) }
            // 結びつけが変わった画像へ古い会話を再保存しない。
            currentImageEntry = image?.takeIf {
                val link = it.linkedChatId
                    ?: ChatSessionManager.getLinkedChatId(this, GeneratedImageIdentity.canonicalKey(it.uri.toString()))
                    ?: ChatSessionManager.getLinkedChatId(this, it.uri.toString())
                link == notifiedSession
            }
            lastLoadedImageUri = currentImageEntry?.uri?.toString()
            currentChatId = notifiedSession
            chatTree = ChatGenerationManager.currentTree(notifiedSession)
                ?: ChatSessionManager.loadSessionData(this, notifiedSession)
            val background = findViewById<ImageView>(R.id.chat_background_image)
            background.setImageDrawable(null)
            if (currentImageEntry == null) {
                currentPinnedCropRect = null
                background.visibility = View.GONE
            } else {
                loadPinnedBackgroundImage(background, currentImageEntry!!, useThumbnail = false)
            }
            buildDisplayList()
            restoreSavedChatViewport(notifiedSession)
            updateIntegrityWarnings()
            return
        }

        val intentUri = intent.getStringExtra("IMAGE_URI")
        if (intentUri == null) {
            findViewById<ImageView>(R.id.chat_background_image)?.apply {
                visibility = View.GONE
                setImageDrawable(null)
            }
        }
        updateChatActiveSetLabel()

        val entry = if (intentUri != null) {
            DataManager.allImages.find { it.uri.toString() == intentUri }
                ?: GeneratedImageDraftStore.entryFor(this, android.net.Uri.parse(intentUri))
        } else {
            val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            val activeSetName = currentChatSetName() ?: return
            val activeIndex = settingsPrefs.getInt("last_index_for_album_$activeSetName", 0)
            val set = DataManager.imageSetList.find { it.name == activeSetName } ?: return
            val filtered = set.filterImages(DataManager.allImages).filter { it.isActive }
            if (filtered.isEmpty()) return
            filtered[activeIndex.coerceIn(0, filtered.size - 1)]
        }

        if (entry != null) {
            val entryUri = entry.uri.toString()
            val imageChanged = entryUri != lastLoadedImageUri
            lastLoadedImageUri = entryUri

            val bgView = findViewById<ImageView>(R.id.chat_background_image)
            if (intentUri != null) {
                loadPinnedBackgroundImage(bgView, entry, useThumbnail = true)
            } else {
                currentPinnedCropRect = null
                bgView.visibility = View.GONE
                bgView.setImageDrawable(null)
            }
            applyChatBackgroundDim()

            currentImageEntry = entry
            val storedLink = ChatSessionManager.getLinkedChatId(this, GeneratedImageIdentity.canonicalKey(entryUri))
                ?: ChatSessionManager.getLinkedChatId(this, entryUri)
            val resolvedChatId = entry.linkedChatId ?: storedLink
            if (!resolvedChatId.isNullOrBlank() && entry.linkedChatId != resolvedChatId) {
                entry.linkedChatId = resolvedChatId
            }
            if (!entry.linkedChatId.isNullOrBlank() && storedLink != entry.linkedChatId) {
                ChatSessionManager.setLinkedChatId(this, entryUri, entry.linkedChatId)
            }

            val decision = ChatRestorePolicy.decide(
                imageChanged = imageChanged,
                resolvedChatId = resolvedChatId,
                currentChatId = currentChatId,
                memoryHasMessages = chatTree.nodes.isNotEmpty()
            )
            when (decision.action) {
                ChatRestorePolicy.Action.KEEP_MEMORY -> { }
                ChatRestorePolicy.Action.LOAD_DISK -> {
                    val sessionId = decision.sessionId
                    if (!sessionId.isNullOrBlank()) {
                        currentChatId = sessionId
                        chatTree = ChatGenerationManager.currentTree(sessionId)
                            ?: ChatSessionManager.loadSessionData(this, sessionId)
                        checkAndInitializeGreeting()
                        buildDisplayList()
                        restoreSavedChatViewport(sessionId)
                    }
                }
                ChatRestorePolicy.Action.RELINK_MEMORY -> {
                    bindChatToImage(entry, currentChatId)
                    DataManager.saveData(this, createBackup = false)
                }
                ChatRestorePolicy.Action.START_FRESH -> {
                    currentChatId = null
                    chatTree = ChatTree(mutableMapOf(), null)
                    checkAndInitializeGreeting()
                    buildDisplayList()
                }
            }
            
            if (imageChanged || decision.action == ChatRestorePolicy.Action.START_FRESH || decision.action == ChatRestorePolicy.Action.LOAD_DISK) {
                pachinkoRushCount = 0
                updatePachinkoRushBadge()
            }
            applyVisualConfigs()
            updateIntegrityWarnings()
            scheduleTagVariantPicker()
        }
    }

    /**
     * チャットがまだ始まっていない状態なら、複数の文章（性格）を持つタグの
     * 選択UIを画面の最初に表示する。ビュー構築が終わってから表示するため一旦postする。
     */
    private fun scheduleTagVariantPicker(force: Boolean = false) {
        findViewById<View>(R.id.root_layout).post {
            maybeShowTagVariantPicker(force)
        }
    }

    /**
     * 複数の文章を持つタグがあれば性格選択UIを出す。
     * @return 実際にUIを表示したかどうか
     */
    private fun maybeShowTagVariantPicker(force: Boolean = false): Boolean {
        val entry = currentImageEntry ?: return false
        val imageKey = GeneratedImageIdentity.canonicalKey(entry.uri.toString())

        if (!force) {
            // 同じ画像で一度出したら、同じ起動中は出し直さない
            if (variantPickerShownForImage == imageKey) return false
            // チャットがひとつも存在していない（ユーザーの発言がまだ無い）時だけ出す
            if (chatTree.nodes.values.any { it.isUser }) return false
        }

        val priorityMap = TagManager.categories.flatMap { it.tags }
            .withIndex().associate { it.value to it.index }
        val effective = TagManager.getEffectiveTags(entry.tags)
        val multiTags = effective
            .filter { TagManager.getTagPromptVariants(it).size >= 2 }
            .sortedBy { priorityMap[it] ?: Int.MAX_VALUE }

        variantPickerShownForImage = imageKey
        if (multiTags.isEmpty()) return false

        activeTagVariants.clear()
        activeTagVariants.putAll(TagVariantPolicy.loadSelection(this, imageKey))
        showTagVariantPickerDialog(imageKey, multiTags)
        return true
    }

    /**
     * Material Design 3 の選択画面：タグごとに「どの性格を発動させるか」を選ぶ。
     */
    private fun showTagVariantPickerDialog(imageKey: String, multiTags: List<String>) {
        val (_, view) = AppleMusicSettingsUi.inflatePopupLayout(this, R.layout.dialog_tag_variant_picker)
        val sections = view.findViewById<LinearLayout>(R.id.ll_variant_picker_sections)

        val selections = mutableMapOf<String, String>()
        selections.putAll(activeTagVariants)

        multiTags.forEach { tag ->
            val variants = TagManager.getTagPromptVariants(tag)

            val label = MaterialTextView(md3Context).apply {
                text = "#$tag（${variants.size}通り）"
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
                setTextColor(md3Color(com.google.android.material.R.attr.colorPrimary))
                val params = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 16.dp() }
                layoutParams = params
            }
            sections.addView(label)

            val preview = MaterialTextView(md3Context).apply {
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                setTextColor(md3Color(com.google.android.material.R.attr.colorOnSurfaceVariant))
                val params = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 4.dp() }
                layoutParams = params
            }

            fun refreshPreview() {
                val name = selections[tag]
                val text = TagVariantPolicy.resolveText(variants, name)
                val firstLine = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                preview.text = firstLine.ifEmpty { "（まだ文章が書かれていない）" }
            }
            refreshPreview()
            sections.addView(preview)

            val group = com.google.android.material.button.MaterialButtonToggleGroup(md3Context).apply {
                isSingleSelection = true
                isSelectionRequired = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 8.dp() }
            }

            val defaultName = TagVariantPolicy.defaultVariantName(variants)
            val storedName = selections[tag]?.takeIf { saved -> variants.any { it.name == saved } }
            val selectedName = storedName ?: defaultName
            selections[tag] = selectedName

            variants.forEach { variant ->
                val btn = MaterialButton(md3Context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    id = View.generateViewId()
                    text = variant.name
                    isCheckable = true
                    isChecked = variant.name == selectedName
                }
                group.addView(btn)
            }
            group.addOnButtonCheckedListener { _, checkedId, isChecked ->
                if (!isChecked) return@addOnButtonCheckedListener
                val checkedIndex = group.indexOfChild(view.findViewById<View>(checkedId))
                if (checkedIndex in variants.indices) {
                    selections[tag] = variants[checkedIndex].name
                    refreshPreview()
                }
            }
            sections.addView(group)
        }

        val dialog = AppleMusicSettingsUi.showInflatedPopup(this, view)

        view.findViewById<View>(R.id.btn_variant_picker_close).setOnClickListener {
            dialog.dismiss()
        }
        view.findViewById<View>(R.id.btn_variant_picker_apply).setOnClickListener {
            activeTagVariants.clear()
            activeTagVariants.putAll(selections)
            TagVariantPolicy.saveSelection(this, imageKey, selections)
            dialog.dismiss()
            Toast.makeText(this, "発動させる性格を設定したわよ！", Toast.LENGTH_SHORT).show()
        }
    }

    /** 現在の画像で、タグに発動させる性格（バリエーション名）を返す。 */
    private fun activeVariantNameFor(tag: String): String {
        return TagVariantPolicy.resolveName(TagManager.getTagPromptVariants(tag), activeTagVariants[tag])
    }

    /** 現在の画像で、タグが実際に発動させる文章を返す。 */
    private fun activePromptFor(tag: String): String {
        return TagVariantPolicy.resolveText(TagManager.getTagPromptVariants(tag), activeTagVariants[tag])
    }

    private fun checkAndInitializeGreeting() {
        val entry = currentImageEntry ?: return
        if (chatTree.nodes.isEmpty()) {
            val meta = TavernCardParser.getTavernMeta(entry.description)
            val greeting = meta?.optString("first_mes")
            if (!greeting.isNullOrBlank()) {
                if (currentChatId == null) {
                    createNewSessionFromTags(isAutoGenerated = true)
                }
                val greetingPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
                val greetingAllowSeal = !(
                    ChatRichTextFormatter.currentPreset(this) == ChatRichTextFormatter.Preset.PACHINKO_FEVER &&
                        PachinkoSGamePolicy.loadConfig(greetingPrefs).enabled
                )
                val firstNode = ChatNode(
                    id = java.util.UUID.randomUUID().toString(),
                    text = greeting,
                    isUser = false,
                    parentId = null,
                    allowPachinkoSeal = greetingAllowSeal
                )
                chatTree.nodes[firstNode.id] = firstNode
                chatTree.currentNodeId = firstNode.id
                currentChatId?.let { ChatSessionManager.saveSessionData(this, it, chatTree) }
            }
        }
    }

    private fun updateIntegrityWarnings() {
        val container = findViewById<LinearLayout>(R.id.warning_container) ?: return
        container.removeAllViews()

        val entry = currentImageEntry ?: return
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val monitoredCats = prefs.getStringSet("integrity_monitored_categories", emptySet()) ?: emptySet()
        val monitorImageDesc = prefs.getBoolean("integrity_monitor_image_description", false)
        
        if (monitoredCats.isEmpty() && !monitorImageDesc) return

        if (monitorImageDesc && entry.description.isNullOrBlank()) {
            val warningView = TextView(this).apply {
                text = "⚠️ 個別プロンプトが未設定です"
                setTextColor(android.graphics.Color.parseColor("#FFCC00"))
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setPadding(16, 8, 16, 8)
                background = GradientDrawable().apply {
                    setColor(android.graphics.Color.parseColor("#33FFCC00"))
                    cornerRadius = 8f
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, 8, 0, 8)
                }
            }
            container.addView(warningView)
        }

        val imageTags = entry.tags
        monitoredCats.forEach { catName ->
            val category = TagManager.categories.find { it.name == catName } ?: return@forEach
            val hasTagInCategory = imageTags.any { tag -> category.tags.contains(tag) }
            
            if (!hasTagInCategory) {
                val warningView = TextView(this).apply {
                    text = "⚠️ $catName タグが入っていません"
                    setTextColor(android.graphics.Color.parseColor("#FFCC00"))
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    setPadding(16, 8, 16, 8)
                    background = GradientDrawable().apply {
                        setColor(android.graphics.Color.parseColor("#33FFCC00"))
                        cornerRadius = 8f
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        setMargins(0, 8, 0, 8)
                    }
                }
                container.addView(warningView)
            }
        }
    }

    private fun showOptionsMenu(view: View) {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val localName = LlmInferenceEngine.loadedModelName
            ?: LocalModelManager.getSelectedModel(this)?.file?.nameWithoutExtension
            ?: LocalModelManager.getFirstAvailableModel(this)?.file?.nameWithoutExtension
        val supportsReasoning = ChatReasoningPolicy.isCurrentTargetSupported(
            prefs,
            DEFAULT_OPENROUTER_MODEL,
            localName
        )
        val retryShort = ChatGenerationManager.formatAutoRetriesShort(this)
        val voiceCfg = ChatGeminiVoiceManager.loadConfig(this)
        val voiceStateLabel = if (voiceCfg.apiKey.isNotBlank()) "設定済 · ${voiceCfg.mode.label}" else "APIキー未設定"
        val entries = buildList<Pair<String, () -> Unit>> {
            add("ビジュアル設定" to { showVisualConfigDialog() })
            add("Gemini 音声入力設定（$voiceStateLabel）" to { showGeminiVoiceSettingsDialog() })
            add("チャットの結びつけ" to { showSessionSelectionDialog() })
            add("性格を選択" to {
                if (!maybeShowTagVariantPicker(force = true)) {
                    Toast.makeText(this@ChatOverlayActivity, "この画像には性格を選べるタグ（複数の文章を持つタグ）がないわよ！", Toast.LENGTH_SHORT).show()
                }
            })
            add("新しいチャットを開始" to {
                if (currentChatId != null) {
                    showStartNewChatDialog()
                } else {
                    if (chatTree.nodes.isNotEmpty()) {
                        handleResetChat()
                    } else {
                        Toast.makeText(this@ChatOverlayActivity, "現在、新しいチャットセッションが開始されています。", Toast.LENGTH_SHORT).show()
                    }
                }
            })
            add("返信通知のON / OFF" to { showReplyNoticeOptions() })
            add("エラー時の自動再試行回数（現在: $retryShort）" to {
                ChatGenerationManager.showAutoRetryCountDialog(md3Context)
            })
            val lengthSummary = ChatReplyLengthPolicy.summary(prefs)
            add("返信の目標文字数（現在: $lengthSummary）" to {
                showReplyLengthSliderDialog()
            })
            if (supportsReasoning) {
                val reasoningSummary = ChatReasoningPolicy.currentSummary(prefs)
                add("推論・エフォート設定（現在: $reasoningSummary）" to { showReasoningOptions() })
            }
        }
        ApplePopupAlertDialogBuilder(md3Context)
            .setTitle("チャットオプション")
            .setItems(entries.map { it.first }.toTypedArray()) { _, which ->
                entries.getOrNull(which)?.second?.invoke()
            }
            .show()
    }

    private fun showReasoningOptions(onUpdated: (() -> Unit)? = null) {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val efforts = ChatReasoningPolicy.Effort.values()
        val isEnabled = ChatReasoningPolicy.Mode.fromPrefs(prefs) == ChatReasoningPolicy.Mode.ENABLED
        val currentEffort = ChatReasoningPolicy.Effort.fromPrefs(prefs)
        val labels = Array(efforts.size + 1) { idx ->
            if (idx == 0) "OFF（推論せず即答）" else "ON · ${efforts[idx - 1].label}"
        }
        val current = if (!isEnabled) {
            0
        } else {
            efforts.indexOf(currentEffort).let { if (it >= 0) it + 1 else 2 }
        }
        ApplePopupAlertDialogBuilder(md3Context)
            .setTitle("推論（思考）とエフォート設定")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                dialog.dismiss()
                if (which == 0) {
                    ChatReasoningPolicy.save(prefs, ChatReasoningPolicy.Mode.DISABLED)
                    Toast.makeText(this, "推論をOFFにしました。", Toast.LENGTH_SHORT).show()
                } else {
                    val selected = efforts.getOrElse(which - 1) { ChatReasoningPolicy.Effort.DEFAULT }
                    ChatReasoningPolicy.save(prefs, ChatReasoningPolicy.Mode.ENABLED)
                    ChatReasoningPolicy.saveEffort(prefs, selected)
                    Toast.makeText(this, "推論をON（${selected.label}）にしました。", Toast.LENGTH_SHORT).show()
                }
                onUpdated?.invoke()
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun showReplyLengthSliderDialog(onUpdated: (() -> Unit)? = null) {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        var selectedChars = ChatReplyLengthPolicy.fromPrefs(prefs)
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val container = LinearLayout(md3Context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(8))
        }

        val tvValue = TextView(md3Context).apply {
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(android.graphics.Color.parseColor("#FA2D48"))
        }
        val tvDetail = TextView(md3Context).apply {
            textSize = 12f
            setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
            setPadding(0, dp(4), 0, dp(16))
        }

        val seekBar = SeekBar(md3Context).apply {
            max = ChatReplyLengthPolicy.MAX_PROGRESS
            progress = ChatReplyLengthPolicy.progressFromChars(selectedChars)
        }

        val rangeRow = LinearLayout(md3Context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(12))
            addView(TextView(md3Context).apply {
                text = "OFF"
                textSize = 11f
                setTextColor(android.graphics.Color.parseColor("#938F99"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(md3Context).apply {
                text = "3,000字"
                textSize = 11f
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                setTextColor(android.graphics.Color.parseColor("#938F99"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(md3Context).apply {
                text = "6,000字"
                textSize = 11f
                gravity = android.view.Gravity.END
                setTextColor(android.graphics.Color.parseColor("#938F99"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
        }

        fun updateLabels(chars: Int) {
            selectedChars = ChatReplyLengthPolicy.normalize(chars)
            if (selectedChars <= 0) {
                tvValue.text = "OFF（モデルにお任せ）"
                tvDetail.text = "文字数指定を注入しません（OpenRouter max_tokens: ${ChatReplyLengthPolicy.OPENROUTER_MAX_TOKENS}）"
            } else {
                val parts = ChatReplyLengthPolicy.partCountFor(selectedChars)
                tvValue.text = "目標：約 ${String.format("%,d", selectedChars)} 文字"
                tvDetail.text = if (parts <= 1) {
                    "1クエリ内で簡潔に生成（OpenRouter max_tokens: ${ChatReplyLengthPolicy.OPENROUTER_MAX_TOKENS}）"
                } else {
                    "1クエリ内で全${parts}パート構成を自動指示（OpenRouter max_tokens: ${ChatReplyLengthPolicy.OPENROUTER_MAX_TOKENS}）"
                }
            }
        }

        updateLabels(selectedChars)

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                updateLabels(ChatReplyLengthPolicy.charsFromProgress(progress))
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        val presetRow = LinearLayout(md3Context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val presets = listOf(0 to "OFF", 1000 to "1000", 2000 to "2000", 3000 to "3000", 4000 to "4000")
        for ((presetChars, presetLabel) in presets) {
            val btn = MaterialButton(md3Context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = presetLabel
                textSize = 11f
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(6), dp(4), dp(6), dp(4))
                insetTop = 0
                insetBottom = 0
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(4)
                }
                setOnClickListener {
                    seekBar.progress = ChatReplyLengthPolicy.progressFromChars(presetChars)
                    updateLabels(presetChars)
                }
            }
            presetRow.addView(btn)
        }

        container.addView(tvValue)
        container.addView(tvDetail)
        container.addView(seekBar)
        container.addView(rangeRow)
        container.addView(presetRow)

        ApplePopupAlertDialogBuilder(md3Context)
            .setTitle("返信の目標文字数")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                val saved = ChatReplyLengthPolicy.save(prefs, selectedChars)
                val msg = if (saved <= 0) {
                    "返信の目標文字数をOFFにしました。"
                } else {
                    "返信の目標文字数を約${saved}文字に設定しました。"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                onUpdated?.invoke()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showReplyNoticeOptions() {
        ApplePopupAlertDialogBuilder(md3Context)
            .setTitle("返信通知（開始・完了）")
            .setSingleChoiceItems(arrayOf("OFF", "ON"), if (ChatReplyNotifications.enabled(this)) { 1 } else { 0 }) { dialog, which ->
                dialog.dismiss()
                if (which == 0) {
                    ChatReplyNotifications.configure(this, ChatReplyNoticePolicy.Setting.OFF)
                } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
                    androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    replyPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    ChatReplyNotifications.configure(this, ChatReplyNoticePolicy.Setting.ON)
                }
            }
            .setNeutralButton("Androidの通知設定") { _, _ ->
                startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName))
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun showStartNewChatDialog() {
        val cbDelete = android.widget.CheckBox(md3Context).apply {
            text = "現在のチャット履歴を完全に削除する"
            setPadding(8.dp(), 8.dp(), 8.dp(), 8.dp())
        }
        val cbApplyToOthers = android.widget.CheckBox(md3Context).apply {
            text = "このチャットを結びつけている他の全画像も、一斉に新しいチャットへ切り替える"
            setPadding(8.dp(), 8.dp(), 8.dp(), 8.dp())
        }
        val content = LinearLayout(md3Context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24.dp(), 8.dp(), 24.dp(), 8.dp())
            addView(cbDelete)
            addView(cbApplyToOthers)
        }
        ApplePopupAlertDialogBuilder(md3Context)
            .setTitle("新しいチャットを開始")
            .setView(content)
            .setPositiveButton("開始") { _, _ ->
                processStartNewChat(cbDelete.isChecked, cbApplyToOthers.isChecked)
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun processStartNewChat(deleteOld: Boolean, applyToOthers: Boolean) {
        val oldChatId = currentChatId ?: return
        saveChatViewport()
        
        var newChatId: String? = null
        
        if (applyToOthers) {
            val tags = currentImageEntry?.tags?.take(3) ?: emptyList()
            val sessionName = if (tags.isNotEmpty()) tags.joinToString(" ") { "#$it" } else "Untitled Session"
            newChatId = ChatSessionManager.createNewSession(this, sessionName)
            
            val updates = mutableMapOf<String, String?>()
            DataManager.allImages.forEach { img ->
                if (img.linkedChatId == oldChatId) {
                    img.linkedChatId = newChatId
                    updates[img.uri.toString()] = newChatId
                }
            }
            ChatSessionManager.setLinkedChatIds(this, updates)
        } else {
            bindChatToImage(currentImageEntry, null)
        }
        
        currentChatId = newChatId
        
        if (deleteOld) {
            ChatSessionManager.deleteSession(this, oldChatId)
            if (!applyToOthers) {
                val updates = mutableMapOf<String, String?>()
                DataManager.allImages.forEach { img ->
                    if (img.linkedChatId == oldChatId) {
                        img.linkedChatId = null
                        updates[img.uri.toString()] = null
                    }
                }
                ChatSessionManager.setLinkedChatIds(this, updates)
            }
        }
        
        persistImageBinding(currentImageEntry, saveLibrary = true)
        
        chatTree = ChatTree(mutableMapOf(), null)
        buildDisplayList()
        Toast.makeText(this, "新規セッションの準備が完了しました。", Toast.LENGTH_SHORT).show()

        // 新しいチャットになるので、性格の選択UIをもう一度出す
        variantPickerShownForImage = null
        scheduleTagVariantPicker()
    }

    private fun showVisualConfigDialog() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_visual_config, null)
        
        val sbWallpaper = dialogView.findViewById<SeekBar>(R.id.sb_wallpaper_opacity)
        val tvWallpaper = dialogView.findViewById<TextView>(R.id.tv_wallpaper_opacity_val)
        val sbBubble = dialogView.findViewById<SeekBar>(R.id.sb_bubble_opacity)
        val tvBubble = dialogView.findViewById<TextView>(R.id.tv_bubble_opacity_val)
        val sbWidth = dialogView.findViewById<SeekBar>(R.id.sb_bubble_width)
        val tvWidth = dialogView.findViewById<TextView>(R.id.tv_bubble_width_val)
        val sbInput = dialogView.findViewById<SeekBar>(R.id.sb_input_opacity)
        val tvInput = dialogView.findViewById<TextView>(R.id.tv_input_opacity_val)

        val swFade = dialogView.findViewById<SwitchCompat>(R.id.sw_fade_effect)
        val layoutFade = dialogView.findViewById<LinearLayout>(R.id.layout_fade_controls)
        val sbFadeStart = dialogView.findViewById<SeekBar>(R.id.sb_fade_start)
        val tvFadeStart = dialogView.findViewById<TextView>(R.id.tv_fade_start_val)
        val sbFadeHeight = dialogView.findViewById<SeekBar>(R.id.sb_fade_height)
        val tvFadeHeight = dialogView.findViewById<TextView>(R.id.tv_fade_height_val)

        val wOpacity = prefs.getInt("chat_wallpaper_opacity", 100)
        sbWallpaper.progress = wOpacity
        tvWallpaper.text = "$wOpacity%"

        val bOpacity = prefs.getInt("chat_bubble_opacity", 60)
        sbBubble.progress = bOpacity
        tvBubble.text = "$bOpacity%"

        val bWidth = prefs.getInt("chat_bubble_width", 670)
        sbWidth.progress = bWidth
        tvWidth.text = "${bWidth}px"

        val iOpacity = prefs.getInt("chat_input_opacity", 100)
        sbInput.progress = iOpacity
        tvInput.text = "$iOpacity%"

        val fEnabled = prefs.getBoolean("chat_fade_enabled", false)
        swFade.isChecked = fEnabled
        layoutFade.visibility = if (fEnabled) View.VISIBLE else View.GONE

        val hasPerImageFade = currentFadeImageKey()?.let { getSavedFadeStartForImage(prefs, it) != null } == true
        val fStart = resolveEffectiveFadeStartDp(prefs)
        if (sbFadeStart.max < fStart) sbFadeStart.max = fStart
        sbFadeStart.progress = fStart
        tvFadeStart.text = if (hasPerImageFade) "${fStart}dp (個別)" else "${fStart}dp"

        val fHeightProgress = prefs.getInt("chat_fade_height_progress", 40)
        sbFadeHeight.max = 90
        sbFadeHeight.progress = fHeightProgress
        tvFadeHeight.text = "${fHeightProgress + 10}px"

        sbWallpaper.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, b: Boolean) {
                tvWallpaper.text = "$p%"
                prefs.edit().putInt("chat_wallpaper_opacity", p).apply()
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        sbBubble.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, b: Boolean) {
                tvBubble.text = "$p%"
                prefs.edit().putInt("chat_bubble_opacity", p).apply()
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        sbWidth.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, b: Boolean) {
                tvWidth.text = "${p}px"
                prefs.edit().putInt("chat_bubble_width", p).apply()
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        sbInput.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, b: Boolean) {
                tvInput.text = "$p%"
                prefs.edit().putInt("chat_input_opacity", p).apply()
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        swFade.setOnCheckedChangeListener { _, isChecked ->
            layoutFade.visibility = if (isChecked) View.VISIBLE else View.GONE
            prefs.edit().putBoolean("chat_fade_enabled", isChecked).apply()
        }

        sbFadeStart.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                val hasImg = currentFadeImageKey() != null
                tvFadeStart.text = if (hasImg) "${p}dp (個別)" else "${p}dp"
                saveFadeStartForCurrentImage(prefs, p)
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        sbFadeHeight.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, b: Boolean) {
                val realValue = p + 10
                tvFadeHeight.text = "${realValue}px"
                prefs.edit().putInt("chat_fade_height_progress", p).apply()
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        // スライドバーの配置位置（左端・中央・右端）をこの端末ごとに設定
        val handlePosTitle = TextView(md3Context).apply {
            text = "フェード調整バーの位置"
            textSize = 13f
            setTextColor(Color.parseColor("#E6E1E5"))
            setPadding(0, 14.dp(), 0, 6.dp())
        }
        layoutFade.addView(handlePosTitle)

        val handlePosRow = LinearLayout(md3Context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val posOptions = listOf(
            "left" to "左端",
            "center" to "中央",
            "right" to "右端"
        )
        var selectedPos = prefs.getString("chat_fade_handle_position", "center") ?: "center"
        val posButtons = mutableListOf<Pair<String, TextView>>()

        fun refreshPosButtonStyles() {
            for ((code, btn) in posButtons) {
                val active = code == selectedPos
                btn.background = GradientDrawable().apply {
                    cornerRadius = 10.dp().toFloat()
                    setColor(if (active) Color.parseColor("#FA2D48") else Color.parseColor("#2A2A30"))
                }
                btn.setTextColor(if (active) Color.WHITE else Color.parseColor("#CAC4D0"))
                btn.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
            }
        }

        for ((idx, pair) in posOptions.withIndex()) {
            val (code, label) = pair
            val btn = TextView(md3Context).apply {
                text = label
                textSize = 13f
                gravity = android.view.Gravity.CENTER
                setPadding(0, 9.dp(), 0, 9.dp())
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = 8.dp()
                }
                setOnClickListener {
                    selectedPos = code
                    prefs.edit().putString("chat_fade_handle_position", code).apply()
                    refreshPosButtonStyles()
                    applyVisualConfigs()
                }
            }
            posButtons.add(code to btn)
            handlePosRow.addView(btn)
        }
        refreshPosButtonStyles()
        layoutFade.addView(handlePosRow)

        val handleHint = TextView(md3Context).apply {
            text = "チャット画面の細いバーを上下にドラッグしてイラストごとに保存できます（ダブルタップで初期値に戻す）"
            textSize = 11.5f
            setTextColor(Color.parseColor("#9E98A6"))
            setPadding(0, 6.dp(), 0, 4.dp())
        }
        layoutFade.addView(handleHint)

        // テキスト表現・色分けプリセット設定
        (layoutFade.parent as? LinearLayout)?.let { rootContainer ->
            val styleTitle = TextView(md3Context).apply {
                text = "テキスト表現・色分け"
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#E6E1E5"))
                setPadding(0, 18.dp(), 0, 8.dp())
            }
            rootContainer.addView(styleTitle)

            val presetRow1 = LinearLayout(md3Context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            val presetRow2 = LinearLayout(md3Context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 8.dp() }
            }

            var selectedPreset = ChatRichTextFormatter.currentPreset(this)
            var onDrivePresetListRefresh: (() -> Unit)? = null
            val presetButtons = mutableListOf<Pair<ChatRichTextFormatter.Preset, TextView>>()

            val presetRow3 = LinearLayout(md3Context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 8.dp() }
            }

            fun refreshPresetButtons() {
                val activeDriveId = ChatUiPresetManager.getActivePresetId(this@ChatOverlayActivity)
                for ((preset, btn) in presetButtons) {
                    val active = activeDriveId.isEmpty() && preset == selectedPreset
                    val isCasino = preset == ChatRichTextFormatter.Preset.CASINO_FEVER
                    val isPachinko = preset == ChatRichTextFormatter.Preset.PACHINKO_FEVER
                    btn.background = when {
                        isPachinko && active -> GradientDrawable(
                            GradientDrawable.Orientation.LEFT_RIGHT,
                            intArrayOf(
                                Color.parseColor("#FF1744"),
                                Color.parseColor("#FFB800"),
                                Color.parseColor("#00E5FF"),
                                Color.parseColor("#D500F9")
                            )
                        ).apply {
                            cornerRadius = 10.dp().toFloat()
                            setStroke((1.5f * resources.displayMetrics.density).toInt(), Color.parseColor("#FFFFF59D"))
                        }
                        isCasino && active -> GradientDrawable(
                            GradientDrawable.Orientation.LEFT_RIGHT,
                            intArrayOf(
                                Color.parseColor("#FF2A6D"),
                                Color.parseColor("#FFB800"),
                                Color.parseColor("#00D4FF"),
                                Color.parseColor("#B84DFF")
                            )
                        ).apply {
                            cornerRadius = 10.dp().toFloat()
                        }
                        else -> GradientDrawable().apply {
                            cornerRadius = 10.dp().toFloat()
                            setColor(if (active) Color.parseColor("#FA2D48") else Color.parseColor("#2A2A30"))
                            if (isPachinko) {
                                setStroke(1.dp(), Color.parseColor("#EEFF3B6B"))
                            } else if (isCasino) {
                                setStroke(1.dp(), Color.parseColor("#CCFFD700"))
                            }
                        }
                    }
                    btn.setTextColor(
                        when {
                            active -> Color.WHITE
                            isPachinko -> Color.parseColor("#FFD54F")
                            isCasino -> Color.parseColor("#FFE27A")
                            else -> Color.parseColor("#CAC4D0")
                        }
                    )
                    btn.setTypeface(null, if (active || isCasino || isPachinko) Typeface.BOLD else Typeface.NORMAL)
                }
            }

            val allPresets = ChatRichTextFormatter.Preset.entries
            allPresets.forEachIndexed { idx, preset ->
                val isPachinkoPreset = (preset == ChatRichTextFormatter.Preset.PACHINKO_FEVER)
                val btn = TextView(md3Context).apply {
                    text = preset.label
                    textSize = 12.5f
                    gravity = android.view.Gravity.CENTER
                    setPadding(6.dp(), 9.dp(), 6.dp(), 9.dp())
                    layoutParams = if (isPachinkoPreset) {
                        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    } else {
                        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (idx % 2 == 1) marginStart = 8.dp()
                        }
                    }
                    setOnClickListener {
                        selectedPreset = preset
                        ChatUiPresetManager.selectPreset(this@ChatOverlayActivity, null)
                        prefs.edit().putString(ChatRichTextFormatter.PREF_PRESET_KEY, preset.code).apply()
                        refreshPresetButtons()
                        onDrivePresetListRefresh?.invoke()
                        applyVisualConfigs()
                    }
                }
                presetButtons.add(preset to btn)
                val itemView: View = if (isPachinkoPreset) {
                    LinearLayout(md3Context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (idx % 2 == 1) marginStart = 8.dp()
                        }
                        addView(btn)
                        val gearSize = 34.dp()
                        val gearBtn = TextView(md3Context).apply {
                            text = "⚙"
                            textSize = 15f
                            gravity = android.view.Gravity.CENTER
                            setTextColor(Color.parseColor("#FFFF00"))
                            background = GradientDrawable().apply {
                                cornerRadius = 8.dp().toFloat()
                                setColor(Color.parseColor("#2A2230"))
                                setStroke(1.dp(), Color.parseColor("#FFFF0066"))
                            }
                            layoutParams = LinearLayout.LayoutParams(gearSize, gearSize).apply {
                                marginStart = 4.dp()
                            }
                            setOnClickListener {
                                showPachinkoColorSettingsDialog(md3Context)
                            }
                        }
                        addView(gearBtn)
                    }
                } else {
                    btn
                }
                when {
                    idx < 2 -> presetRow1.addView(itemView)
                    idx < 4 -> presetRow2.addView(itemView)
                    else -> presetRow3.addView(itemView)
                }
            }
            refreshPresetButtons()
            rootContainer.addView(presetRow1)
            rootContainer.addView(presetRow2)
            if (presetRow3.childCount > 0) rootContainer.addView(presetRow3)

            // ☁️ Drive同期 UIプリセットの器（APK再インストール不要で何個でも保存・切替可能）
            val driveUiTitle = TextView(md3Context).apply {
                text = "☁️ Drive同期 UIプリセット（インストール不要・無制限保存）"
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#80D8FF"))
                setPadding(0, 16.dp(), 0, 6.dp())
            }
            rootContainer.addView(driveUiTitle)

            val driveUiActionRow = LinearLayout(md3Context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 8.dp() }
            }

            val drivePresetListContainer = LinearLayout(md3Context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            fun rebuildDrivePresetList() {
                drivePresetListContainer.removeAllViews()
                val localList = ChatUiPresetManager.listLocalPresets(this@ChatOverlayActivity, forceReload = true)
                val activeId = ChatUiPresetManager.getActivePresetId(this@ChatOverlayActivity)
                if (localList.isEmpty()) {
                    val emptyView = TextView(md3Context).apply {
                        text = "保存済みのDrive UIプリセットはまだありません。「Drive一括同期」または「Drive一覧から選択」でダウンロードできます。"
                        textSize = 11.5f
                        setTextColor(Color.parseColor("#9E98A6"))
                        setPadding(8.dp(), 6.dp(), 8.dp(), 6.dp())
                    }
                    drivePresetListContainer.addView(emptyView)
                    return
                }
                for (dpPreset in localList) {
                    val isSelected = dpPreset.id == activeId
                    val row = LinearLayout(md3Context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        setPadding(10.dp(), 8.dp(), 8.dp(), 8.dp())
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = 6.dp() }
                        val gradColors = dpPreset.buttonGradientColors
                            .mapNotNull { ChatUiPresetManager.parseColorOrNull(it) }
                            .takeIf { it.size >= 2 }
                            ?.toIntArray()
                        background = if (isSelected && gradColors != null) {
                            GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, gradColors).apply {
                                cornerRadius = 10.dp().toFloat()
                                setStroke(
                                    (1.5f * resources.displayMetrics.density).toInt(),
                                    ChatUiPresetManager.parseColorOrNull(dpPreset.buttonStrokeColor)
                                        ?: Color.parseColor("#FFFFF59D")
                                )
                            }
                        } else {
                            GradientDrawable().apply {
                                cornerRadius = 10.dp().toFloat()
                                setColor(if (isSelected) Color.parseColor("#FA2D48") else Color.parseColor("#24242D"))
                                setStroke(
                                    1.dp(),
                                    ChatUiPresetManager.parseColorOrNull(dpPreset.buttonStrokeColor)
                                        ?: Color.parseColor("#6680D8FF")
                                )
                            }
                        }
                        setOnClickListener {
                            ChatUiPresetManager.selectPreset(this@ChatOverlayActivity, dpPreset.id)
                            selectedPreset = ChatRichTextFormatter.currentPreset(this@ChatOverlayActivity)
                            refreshPresetButtons()
                            rebuildDrivePresetList()
                            applyVisualConfigs()
                            if (::adapter.isInitialized) adapter.notifyDataSetChanged()
                            Toast.makeText(
                                this@ChatOverlayActivity,
                                "UIプリセット適用: ${dpPreset.displayTitle}",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }

                    val textCol = LinearLayout(md3Context).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    val titleTv = TextView(md3Context).apply {
                        text = buildString {
                            if (isSelected) append("✓ ")
                            append(dpPreset.displayTitle)
                            append("  v${dpPreset.version}")
                        }
                        textSize = 12.5f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(
                            if (isSelected) Color.WHITE
                            else ChatUiPresetManager.parseColorOrNull(dpPreset.buttonTextColor)
                                ?: Color.parseColor("#E6E1E5")
                        )
                    }
                    textCol.addView(titleTv)
                    if (dpPreset.description.isNotBlank()) {
                        val descTv = TextView(md3Context).apply {
                            text = dpPreset.description
                            textSize = 10.5f
                            setTextColor(if (isSelected) Color.parseColor("#F5F5F5") else Color.parseColor("#ACA6B5"))
                            maxLines = 2
                        }
                        textCol.addView(descTv)
                    }
                    row.addView(textCol)

                    val presetGearBtn = TextView(md3Context).apply {
                        text = "⚙"
                        textSize = 15f
                        gravity = android.view.Gravity.CENTER
                        setTextColor(Color.parseColor("#80D8FF"))
                        setPadding(8.dp(), 6.dp(), 8.dp(), 6.dp())
                        setOnClickListener {
                            showDriveUiPresetSettingsDialog(md3Context, dpPreset) {
                                rebuildDrivePresetList()
                                refreshPresetButtons()
                                applyVisualConfigs()
                                if (::adapter.isInitialized) adapter.notifyDataSetChanged()
                            }
                        }
                    }
                    row.addView(presetGearBtn)

                    val delBtn = TextView(md3Context).apply {
                        text = "🗑"
                        textSize = 14f
                        gravity = android.view.Gravity.CENTER
                        setPadding(8.dp(), 6.dp(), 8.dp(), 6.dp())
                        setOnClickListener {
                            ApplePopupAlertDialogBuilder(md3Context)
                                .setTitle("ローカルから削除")
                                .setMessage("「${dpPreset.displayTitle}」をこの端末から削除しますか？（Googleドライブ上のファイルは残ります）")
                                .setPositiveButton("削除") { _, _ ->
                                    ChatUiPresetManager.deleteLocalPreset(this@ChatOverlayActivity, dpPreset.id)
                                    selectedPreset = ChatRichTextFormatter.currentPreset(this@ChatOverlayActivity)
                                    refreshPresetButtons()
                                    rebuildDrivePresetList()
                                    applyVisualConfigs()
                                    if (::adapter.isInitialized) adapter.notifyDataSetChanged()
                                }
                                .setNegativeButton("キャンセル", null)
                                .show()
                        }
                    }
                    row.addView(delBtn)
                    drivePresetListContainer.addView(row)
                }
            }

            val btnSyncAllDriveUi = TextView(md3Context).apply {
                text = "🔄 Drive一括同期"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                gravity = android.view.Gravity.CENTER
                setTextColor(Color.WHITE)
                setPadding(8.dp(), 9.dp(), 8.dp(), 9.dp())
                background = GradientDrawable().apply {
                    cornerRadius = 9.dp().toFloat()
                    setColor(Color.parseColor("#1D4E89"))
                    setStroke(1.dp(), Color.parseColor("#80D8FF"))
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    text = "同期中..."
                    isEnabled = false
                    coroutineScope.launch {
                        val res = ChatUiPresetManager.syncAllFromDrive(this@ChatOverlayActivity, force = true)
                        text = "🔄 Drive一括同期"
                        isEnabled = true
                        if (res.ok) {
                            rebuildDrivePresetList()
                            refreshPresetButtons()
                            applyVisualConfigs()
                            if (::adapter.isInitialized) adapter.notifyDataSetChanged()
                            Toast.makeText(
                                this@ChatOverlayActivity,
                                "UIプリセット同期完了（新規${res.downloadedCount} / 更新${res.updatedCount} / 全${res.totalRemote}件）",
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            Toast.makeText(
                                this@ChatOverlayActivity,
                                "同期エラー: ${res.errorMessage}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }

            val btnBrowseDriveUi = TextView(md3Context).apply {
                text = "📥 Drive一覧から選択"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                gravity = android.view.Gravity.CENTER
                setTextColor(Color.parseColor("#E6E1E5"))
                setPadding(8.dp(), 9.dp(), 8.dp(), 9.dp())
                background = GradientDrawable().apply {
                    cornerRadius = 9.dp().toFloat()
                    setColor(Color.parseColor("#2A2A35"))
                    setStroke(1.dp(), Color.parseColor("#66EA80FC"))
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = 8.dp()
                }
                setOnClickListener {
                    text = "取得中..."
                    isEnabled = false
                    coroutineScope.launch {
                        val listRes = ChatUiPresetManager.listRemotePresets(this@ChatOverlayActivity)
                        text = "📥 Drive一覧から選択"
                        isEnabled = true
                        listRes.onFailure { err ->
                            Toast.makeText(
                                this@ChatOverlayActivity,
                                "一覧取得エラー: ${err.message}",
                                Toast.LENGTH_LONG
                            ).show()
                        }.onSuccess { entries ->
                            if (entries.isEmpty()) {
                                Toast.makeText(
                                    this@ChatOverlayActivity,
                                    "Driveの user data/chat/ui_presets/ にプリセットJSONがありません",
                                    Toast.LENGTH_LONG
                                ).show()
                                return@onSuccess
                            }
                            val labels = entries.map { e ->
                                val status = when {
                                    e.hasUpdate -> "【更新あり】"
                                    e.isDownloaded -> "【保存済】"
                                    else -> "【未DL】"
                                }
                                val title = e.localPreset?.displayTitle ?: e.meta.name.removeSuffix(".json")
                                "$status $title (${e.meta.name})"
                            }.toTypedArray()
                            ApplePopupAlertDialogBuilder(md3Context)
                                .setTitle("DriveのUIプリセットを選択してDL")
                                .setItems(labels) { _, which ->
                                    val picked = entries[which]
                                    coroutineScope.launch {
                                        val dlRes = ChatUiPresetManager.downloadPreset(this@ChatOverlayActivity, picked.meta)
                                        dlRes.onSuccess { downloaded ->
                                            ChatUiPresetManager.selectPreset(this@ChatOverlayActivity, downloaded.id)
                                            selectedPreset = ChatRichTextFormatter.currentPreset(this@ChatOverlayActivity)
                                            refreshPresetButtons()
                                            rebuildDrivePresetList()
                                            applyVisualConfigs()
                                            if (::adapter.isInitialized) adapter.notifyDataSetChanged()
                                            Toast.makeText(
                                                this@ChatOverlayActivity,
                                                "ダウンロード＆適用完了: ${downloaded.displayTitle}",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }.onFailure { err ->
                                            Toast.makeText(
                                                this@ChatOverlayActivity,
                                                "DL失敗: ${err.message}",
                                                Toast.LENGTH_LONG
                                            ).show()
                                        }
                                    }
                                }
                                .setNegativeButton("閉じる", null)
                                .show()
                        }
                    }
                }
            }

            driveUiActionRow.addView(btnSyncAllDriveUi)
            driveUiActionRow.addView(btnBrowseDriveUi)
            rootContainer.addView(driveUiActionRow)
            onDrivePresetListRefresh = { rebuildDrivePresetList() }
            rebuildDrivePresetList()
            rootContainer.addView(drivePresetListContainer)

            val swMarkup = SwitchCompat(md3Context).apply {
                text = "AIに強調・囁きタグを使わせる"
                textSize = 13f
                setTextColor(Color.parseColor("#E6E1E5"))
                isChecked = prefs.getBoolean(ChatRichTextFormatter.PREF_MARKUP_PROMPT_KEY, true)
                setPadding(0, 12.dp(), 0, 4.dp())
                setOnCheckedChangeListener { _, checked ->
                    prefs.edit().putBoolean(ChatRichTextFormatter.PREF_MARKUP_PROMPT_KEY, checked).apply()
                }
            }
            rootContainer.addView(swMarkup)

            val swLightweight = SwitchCompat(md3Context).apply {
                text = "⚡ 軽量描画モード（タブレット・動作改善向け）"
                textSize = 13f
                setTextColor(Color.parseColor("#E6E1E5"))
                isChecked = ChatRichTextFormatter.loadLightweightMode(this@ChatOverlayActivity)
                setPadding(0, 6.dp(), 0, 4.dp())
                setOnCheckedChangeListener { _, checked ->
                    ChatRichTextFormatter.setLightweightMode(this@ChatOverlayActivity, checked)
                    applyVisualConfigs()
                    if (::adapter.isInitialized) {
                        adapter.notifyDataSetChanged()
                    }
                }
            }
            rootContainer.addView(swLightweight)

            val lightweightHint = TextView(md3Context).apply {
                text = "虹色アニメ・文字発光シャドウ・背景パーティクル等を軽量化し、廉価タブレットでも滑らかにスクロールできるようにします。"
                textSize = 11f
                setTextColor(Color.parseColor("#9E98A6"))
                setPadding(0, 0, 0, 6.dp())
            }
            rootContainer.addView(lightweightHint)

            val styleHint = TextView(md3Context).apply {
                text = "セリフ・地の文・心の声・ハートを自動色分け。⚡パチンコ激アツでは保留変化・虎柄バッジ・震える虹文字に加え、核心や官能的シーンが封印シールで隠されタップでプチュン＆シェイク解放されます。"
                textSize = 11.5f
                setTextColor(Color.parseColor("#9E98A6"))
                setPadding(0, 2.dp(), 0, 6.dp())
            }
            rootContainer.addView(styleHint)

            val btnPachinkoSGame = TextView(md3Context).apply {
                fun refreshLabel() {
                    val sc = PachinkoSGamePolicy.loadConfig(prefs)
                    val onOff = if (sc.enabled) "ON" else "OFF"
                    text = "🎰 パチンコ 3属性性格ルーレット設定（$onOff・甘々${sc.aHitRatePercent}% / 独占欲${sc.yHitRatePercent}% / ドS${sc.hitRatePercent}% / Drive同期）"
                }
                refreshLabel()
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#F5E1FF"))
                setPadding(12.dp(), 10.dp(), 12.dp(), 10.dp())
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(Color.parseColor("#337C4DFF"), Color.parseColor("#33FF4081"))
                ).apply {
                    cornerRadius = 10.dp().toFloat()
                    setStroke(1.dp(), Color.parseColor("#AAEA80FC"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = 4.dp()
                    bottomMargin = 4.dp()
                }
                setOnClickListener {
                    showPachinkoSGameSettingsDialog(md3Context) {
                        refreshLabel()
                    }
                }
            }
            rootContainer.addView(btnPachinkoSGame)

            val statusDivider = View(md3Context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 1.dp()
                ).apply {
                    topMargin = 10.dp()
                    bottomMargin = 10.dp()
                }
                setBackgroundColor(Color.parseColor("#33FFFFFF"))
            }
            rootContainer.addView(statusDivider)

            val swHideStatusBar = SwitchCompat(md3Context).apply {
                text = "通知バーを隠す（全画面・上端スクロール対応）"
                textSize = 13f
                setTextColor(Color.parseColor("#E6E1E5"))
                isChecked = prefs.getBoolean("chat_hide_status_bar", true)
                setPadding(0, 4.dp(), 0, 4.dp())
                setOnCheckedChangeListener { _, checked ->
                    prefs.edit().putBoolean("chat_hide_status_bar", checked).apply()
                    applyStatusBarVisibility()
                }
            }
            rootContainer.addView(swHideStatusBar)

            val statusHint = TextView(md3Context).apply {
                text = "ONにすると画面最上部までチャットが広がり、コントローラー上端でもスティックを離した瞬間にピタッと止まります（通知は上からスワイプで一時表示）。"
                textSize = 11.5f
                setTextColor(Color.parseColor("#9E98A6"))
                setPadding(0, 2.dp(), 0, 6.dp())
            }
            rootContainer.addView(statusHint)

            val remoteTitle = TextView(md3Context).apply {
                text = "Bluetooth リモコン操作"
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#E6E1E5"))
                setPadding(0, 14.dp(), 0, 6.dp())
            }
            rootContainer.addView(remoteTitle)

            val btnRemoteConfig = TextView(md3Context).apply {
                val enabledLabel = if (ChatRemoteController.isEnabled(this@ChatOverlayActivity)) "ON" else "OFF"
                val profName = ChatRemoteController.activeProfile(this@ChatOverlayActivity).name
                text = "リモコン設定を開く（現在: $enabledLabel / $profName）"
                textSize = 13f
                gravity = android.view.Gravity.CENTER
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                setPadding(12.dp(), 11.dp(), 12.dp(), 11.dp())
                background = GradientDrawable().apply {
                    cornerRadius = 12.dp().toFloat()
                    setColor(Color.parseColor("#2A2A34"))
                    setStroke(1.dp(), Color.parseColor("#55FFFFFF"))
                }
                setOnClickListener { showRemoteControllerDialog() }
            }
            rootContainer.addView(btnRemoteConfig)

            val voiceTitle = TextView(md3Context).apply {
                text = "Gemini 音声入力（リアルタイム＆スタイル変換）"
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                setPadding(0, 14.dp(), 0, 6.dp())
            }
            rootContainer.addView(voiceTitle)

            val btnVoiceConfig = TextView(md3Context).apply {
                val vCfg = ChatGeminiVoiceManager.loadConfig(this@ChatOverlayActivity)
                val keyState = if (vCfg.apiKey.isNotBlank()) "キー設定済" else "キー未設定"
                text = "🎙 音声入力設定を開く（$keyState / ${vCfg.mode.label}）"
                textSize = 13f
                gravity = android.view.Gravity.CENTER
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                setPadding(12.dp(), 11.dp(), 12.dp(), 11.dp())
                background = GradientDrawable().apply {
                    cornerRadius = 12.dp().toFloat()
                    setColor(Color.parseColor("#2A2A34"))
                    setStroke(1.dp(), Color.parseColor("#55FFFFFF"))
                }
                setOnClickListener { showGeminiVoiceSettingsDialog() }
            }
            rootContainer.addView(btnVoiceConfig)
        }

        ApplePopupAlertDialogBuilder(md3Context)
            .setView(dialogView)
            .setPositiveButton("閉じる", null)
            .show()
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (ChatRemoteController.isEnabled(this) && !remoteUiHidden) {
            val profile = ChatRemoteController.activeProfile(this)
            val scrollAxis = profile.scrollAxis()
            val useHorizontal = scrollAxis == ChatRemoteController.HoverScrollAxis.HORIZONTAL
            val useBoth = scrollAxis == ChatRemoteController.HoverScrollAxis.BOTH

            // ゲームパッド等の純粋なアナログスティック入力（SOURCE_JOYSTICK）にも対応
            if (profile.hoverMode() != ChatRemoteController.HoverScrollMode.OFF &&
                ev.actionMasked == MotionEvent.ACTION_MOVE &&
                ev.isFromSource(android.view.InputDevice.SOURCE_JOYSTICK)
            ) {
                val ax = ev.getAxisValue(MotionEvent.AXIS_X)
                val ay = ev.getAxisValue(MotionEvent.AXIS_Y)
                val axisVal = when (scrollAxis) {
                    ChatRemoteController.HoverScrollAxis.HORIZONTAL -> ax
                    ChatRemoteController.HoverScrollAxis.BOTH -> if (kotlin.math.abs(ax) >= kotlin.math.abs(ay)) ax else ay
                    ChatRemoteController.HoverScrollAxis.VERTICAL -> ay
                }
                val deadZone = 0.22f
                when {
                    axisVal < -deadZone -> updateRemoteHoverScroll(-1)
                    axisVal > deadZone -> updateRemoteHoverScroll(1)
                    else -> updateRemoteHoverScroll(0)
                }
                return true
            }

            when (profile.hoverMode()) {
                ChatRemoteController.HoverScrollMode.FOLLOW -> {
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_HOVER_ENTER -> {
                            remoteTopExitAutoScrollUntilMs = 0L
                            if (remoteHoverScrollDir != 0) {
                                remoteHoverScrollDir = 0
                                remoteHoverHandler.removeCallbacks(remoteHoverRunnable)
                            }
                            remoteLastHoverX = ev.rawX
                            remoteLastHoverY = ev.rawY
                            remoteLastHoverDy = 0f
                            remoteLastHoverTimeMs = ev.eventTime
                        }
                        MotionEvent.ACTION_HOVER_MOVE -> {
                            remoteTopExitAutoScrollUntilMs = 0L
                            if (remoteHoverScrollDir != 0) {
                                remoteHoverScrollDir = 0
                                remoteHoverHandler.removeCallbacks(remoteHoverRunnable)
                            }
                            val now = ev.eventTime
                            val x = ev.rawX
                            val y = ev.rawY
                            val topSafeEdge = getTopStatusInsetPx() + 28f * resources.displayMetrics.density
                            if (remoteLastHoverY.isNaN() || (now - remoteLastHoverTimeMs) > 350L) {
                                remoteLastHoverX = x
                                remoteLastHoverY = y
                                remoteLastHoverDy = 0f
                                remoteLastHoverTimeMs = now
                            } else {
                                val relX = ev.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
                                val relY = ev.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
                                val dx = if (kotlin.math.abs(relX) > 0.01f) relX else (x - remoteLastHoverX)
                                val dy = if (kotlin.math.abs(relY) > 0.01f) relY else (y - remoteLastHoverY)
                                val primary = when (scrollAxis) {
                                    ChatRemoteController.HoverScrollAxis.HORIZONTAL -> dx
                                    ChatRemoteController.HoverScrollAxis.BOTH -> if (kotlin.math.abs(dx) >= kotlin.math.abs(dy)) dx else dy
                                    ChatRemoteController.HoverScrollAxis.VERTICAL -> dy
                                }
                                val secondary = if (useHorizontal) dy else dx
                                remoteLastHoverX = x
                                remoteLastHoverY = y
                                remoteLastHoverDy = primary
                                remoteLastHoverTimeMs = now

                                val sign = if (profile.hoverInvertDirection) -1f else 1f
                                val multiplier = (profile.hoverSpeedDp / 10f).coerceIn(0.4f, 3.2f)
                                if (kotlin.math.abs(primary) >= 0.5f) {
                                    // 非主軸メインの移動（ボタン選択など）ではブレを抑える（両方モードは常に許可）
                                    val allowAxis = useBoth || kotlin.math.abs(secondary) <= kotlin.math.abs(primary) * 1.6f
                                    if (allowAxis && ::recyclerView.isInitialized) {
                                        val scrollPx = (primary * multiplier * sign).toInt()
                                        if (scrollPx != 0) {
                                            recyclerView.scrollBy(0, scrollPx)
                                        }
                                    }
                                } else {
                                    // カーソルが画面端に張り付いた状態でスティックを倒し続けた場合もそのまま送る
                                    val edgePx = (24f * resources.displayMetrics.density).coerceAtLeast(20f)
                                    val edgeStep = (profile.hoverSpeedDp * resources.displayMetrics.density * 0.9f).toInt().coerceAtLeast(6)
                                    if ((useBoth || kotlin.math.abs(secondary) < edgePx) && ::recyclerView.isInitialized) {
                                        val rootW = window.decorView.width.toFloat().coerceAtLeast(1f)
                                        val rootH = window.decorView.height.toFloat().coerceAtLeast(1f)
                                        when {
                                            useBoth -> when {
                                                y <= topSafeEdge || x <= edgePx -> recyclerView.scrollBy(0, (-edgeStep * sign).toInt())
                                                y >= rootH - edgePx || x >= rootW - edgePx -> recyclerView.scrollBy(0, (edgeStep * sign).toInt())
                                            }
                                            useHorizontal -> when {
                                                x <= edgePx -> recyclerView.scrollBy(0, (-edgeStep * sign).toInt())
                                                x >= rootW - edgePx -> recyclerView.scrollBy(0, (edgeStep * sign).toInt())
                                            }
                                            else -> when {
                                                y <= topSafeEdge -> recyclerView.scrollBy(0, (-edgeStep * sign).toInt())
                                                y >= rootH - edgePx -> recyclerView.scrollBy(0, (edgeStep * sign).toInt())
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        MotionEvent.ACTION_HOVER_EXIT -> {
                            // 通知バー非表示時または左右軸モード時は離した瞬間に即停止
                            if (isStatusBarHidden() || useHorizontal) {
                                stopRemoteHoverScroll()
                            } else {
                                // 通知バー表示時のみ、上端突き抜け直後の継続スクロールフォールバックを使用
                                val topExitZone = getTopStatusInsetPx() + 72f * resources.displayMetrics.density
                                if (!remoteLastHoverY.isNaN() && remoteLastHoverY <= topExitZone && remoteLastHoverDy <= 0f) {
                                    remoteTopExitAutoScrollUntilMs = System.currentTimeMillis() + 5000L
                                    updateRemoteHoverScroll(-1)
                                } else {
                                    stopRemoteHoverScroll()
                                }
                            }
                        }
                    }
                }
                ChatRemoteController.HoverScrollMode.EDGE -> {
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_HOVER_ENTER -> {
                            val rootW = window.decorView.width.toFloat().coerceAtLeast(1f)
                            val rootH = window.decorView.height.toFloat().coerceAtLeast(1f)
                            val ratioX = ev.rawX / rootW
                            val ratioY = ev.rawY / rootH
                            when (scrollAxis) {
                                ChatRemoteController.HoverScrollAxis.BOTH -> when {
                                    ratioY < 0.20f || ratioX < 0.20f -> updateRemoteHoverScroll(-1)
                                    ratioY > 0.80f || ratioX > 0.80f -> updateRemoteHoverScroll(1)
                                    else -> updateRemoteHoverScroll(0)
                                }
                                ChatRemoteController.HoverScrollAxis.HORIZONTAL -> when {
                                    ratioX < 0.20f -> updateRemoteHoverScroll(-1)
                                    ratioX > 0.80f -> updateRemoteHoverScroll(1)
                                    else -> updateRemoteHoverScroll(0)
                                }
                                ChatRemoteController.HoverScrollAxis.VERTICAL -> when {
                                    ratioY < 0.20f -> updateRemoteHoverScroll(-1)
                                    ratioY > 0.80f -> updateRemoteHoverScroll(1)
                                    else -> updateRemoteHoverScroll(0)
                                }
                            }
                        }
                        MotionEvent.ACTION_HOVER_EXIT -> stopRemoteHoverScroll()
                    }
                }
                ChatRemoteController.HoverScrollMode.OFF -> stopRemoteHoverScroll()
            }
        } else {
            stopRemoteHoverScroll()
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (ChatRemoteController.isEnabled(this)) {
            val profile = ChatRemoteController.activeProfile(this)
            val action = profile.actionForKeyCode(event.keyCode)
            if (action != null) {
                val typingInInput = currentFocus is EditText &&
                    event.keyCode != KeyEvent.KEYCODE_VOLUME_UP &&
                    event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN &&
                    !KeyEvent.isGamepadButton(event.keyCode) &&
                    !(event.keyCode in setOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.KEYCODE_HEADSETHOOK))
                if (!typingInInput) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        val allowRepeat = action == ChatRemoteController.Action.SCROLL_UP ||
                            action == ChatRemoteController.Action.SCROLL_DOWN
                        if (event.repeatCount == 0 || allowRepeat) {
                            executeRemoteAction(action, profile)
                        }
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun executeRemoteAction(
        action: ChatRemoteController.Action,
        profile: ChatRemoteController.Profile
    ) {
        when (action) {
            ChatRemoteController.Action.SCROLL_UP -> {
                if (::recyclerView.isInitialized) {
                    val delta = (recyclerView.height * (profile.scrollStepPercent / 100f)).toInt().coerceAtLeast(120)
                    recyclerView.smoothScrollBy(0, -delta)
                }
            }
            ChatRemoteController.Action.SCROLL_DOWN -> {
                if (::recyclerView.isInitialized) {
                    val delta = (recyclerView.height * (profile.scrollStepPercent / 100f)).toInt().coerceAtLeast(120)
                    recyclerView.smoothScrollBy(0, delta)
                }
            }
            ChatRemoteController.Action.SUGGEST_NEXT -> {
                val available = buildRemoteSelectableTargets()
                if (available.isNotEmpty()) {
                    val curPos = available.indexOf(remoteFocusedSuggestionIndex)
                    val nextIdx = if (curPos < 0) available.first() else available[(curPos + 1) % available.size]
                    setRemoteFocusTarget(nextIdx)
                    scrollChatToBottom(force = true)
                }
            }
            ChatRemoteController.Action.SUGGEST_PREV -> {
                val available = buildRemoteSelectableTargets()
                if (available.isNotEmpty()) {
                    val curPos = available.indexOf(remoteFocusedSuggestionIndex)
                    val prevIdx = if (curPos < 0) available.last() else available[(curPos - 1 + available.size) % available.size]
                    setRemoteFocusTarget(prevIdx)
                    scrollChatToBottom(force = true)
                }
            }
            ChatRemoteController.Action.SUGGEST_CONFIRM -> {
                if (isReplayMode) {
                    setRemoteFocusTarget(-1)
                    playNextReplayTurn()
                    return
                }
                val typedText = if (::chatInput.isInitialized) chatInput.text?.toString()?.trim().orEmpty() else ""
                if (remoteFocusedSuggestionIndex == REMOTE_FOCUS_INPUT_BOX && typedText.isNotBlank()) {
                    setRemoteFocusTarget(-1)
                    chatInput.setText("")
                    submitOutgoingUserMessage(typedText)
                    return
                }
                if (displayMessages.none { it.node.isUser }) {
                    if (typedText.isNotBlank()) {
                        setRemoteFocusTarget(-1)
                        chatInput.setText("")
                        submitOutgoingUserMessage(typedText)
                    } else {
                        generateFirstLine("")
                    }
                    return
                }
                val lastAi = displayMessages.lastOrNull { !it.node.isUser }?.node
                if (remoteFocusedSuggestionIndex == -1 && typedText.isNotBlank()) {
                    setRemoteFocusTarget(-1)
                    chatInput.setText("")
                    submitOutgoingUserMessage(typedText)
                    return
                }
                if (lastAi == null) return
                val idx = if (remoteFocusedSuggestionIndex in 0..2) remoteFocusedSuggestionIndex else 0
                val text = when (idx) {
                    0 -> lastAi.suggestionA
                    1 -> lastAi.suggestionB
                    2 -> lastAi.suggestionC
                    else -> null
                }?.takeIf { it.isNotBlank() }
                    ?: lastAi.suggestionA?.takeIf { it.isNotBlank() }
                    ?: lastAi.suggestionB?.takeIf { it.isNotBlank() }
                    ?: lastAi.suggestionC?.takeIf { it.isNotBlank() }
                if (!text.isNullOrBlank()) {
                    setRemoteFocusTarget(-1)
                    val isPachinko = ChatRichTextFormatter.currentPreset(this) == ChatRichTextFormatter.Preset.PACHINKO_FEVER
                    when {
                        isPachinko && idx == 0 && text == lastAi.suggestionA -> triggerChoiceAPachinkoAffectionateSend(text)
                        isPachinko && idx == 1 && text == lastAi.suggestionB -> triggerChoiceBPachinkoGachaAndSend(text)
                        isPachinko && idx == 2 && text == lastAi.suggestionC -> triggerChoiceCPachinkoGachaAndSend(text)
                        else -> submitOutgoingUserMessage(text)
                    }
                }
            }
            ChatRemoteController.Action.SUGGEST_A -> {
                if (isReplayMode) {
                    setRemoteFocusTarget(-1)
                    val text = displayMessages.lastOrNull { !it.node.isUser }?.node?.suggestionA
                    if (!text.isNullOrBlank()) handleReplayChoiceTap(text) else playNextReplayTurn()
                    return
                }
                val text = displayMessages.lastOrNull { !it.node.isUser }?.node?.suggestionA
                if (!text.isNullOrBlank()) {
                    setRemoteFocusTarget(-1)
                    val isPachinko = ChatRichTextFormatter.currentPreset(this) == ChatRichTextFormatter.Preset.PACHINKO_FEVER
                    if (isPachinko) {
                        triggerChoiceAPachinkoAffectionateSend(text)
                    } else {
                        submitOutgoingUserMessage(text)
                    }
                } else if (displayMessages.none { it.node.isUser }) {
                    generateFirstLine(chatInput.text?.toString().orEmpty())
                }
            }
            ChatRemoteController.Action.SUGGEST_B -> {
                if (isReplayMode) {
                    setRemoteFocusTarget(-1)
                    val text = displayMessages.lastOrNull { !it.node.isUser }?.node?.suggestionB
                    if (!text.isNullOrBlank()) handleReplayChoiceTap(text) else playNextReplayTurn()
                    return
                }
                val text = displayMessages.lastOrNull { !it.node.isUser }?.node?.suggestionB
                if (!text.isNullOrBlank()) {
                    setRemoteFocusTarget(-1)
                    val isPachinko = ChatRichTextFormatter.currentPreset(this) == ChatRichTextFormatter.Preset.PACHINKO_FEVER
                    if (isPachinko) {
                        triggerChoiceBPachinkoGachaAndSend(text)
                    } else {
                        submitOutgoingUserMessage(text)
                    }
                }
            }
            ChatRemoteController.Action.SUGGEST_C -> {
                if (isReplayMode) {
                    setRemoteFocusTarget(-1)
                    val text = displayMessages.lastOrNull { !it.node.isUser }?.node?.suggestionC
                    if (!text.isNullOrBlank()) handleReplayChoiceTap(text) else playNextReplayTurn()
                    return
                }
                val text = displayMessages.lastOrNull { !it.node.isUser }?.node?.suggestionC
                if (!text.isNullOrBlank()) {
                    setRemoteFocusTarget(-1)
                    val isPachinko = ChatRichTextFormatter.currentPreset(this) == ChatRichTextFormatter.Preset.PACHINKO_FEVER
                    if (isPachinko) {
                        triggerChoiceCPachinkoGachaAndSend(text)
                    } else {
                        submitOutgoingUserMessage(text)
                    }
                }
            }
            ChatRemoteController.Action.REGENERATE -> {
                if (isReplayMode) {
                    Toast.makeText(this, "リプレイ再生中はAPIを使わず記録済みの展開を再生します", Toast.LENGTH_SHORT).show()
                    return
                }
                val lastAi = displayMessages.lastOrNull { !it.node.isUser }?.node
                if (lastAi != null && !ChatGenerationManager.isGenerating && ::recyclerView.isInitialized) {
                    regenerateResponse(lastAi, recyclerView)
                }
            }
            ChatRemoteController.Action.BRANCH_PREV -> {
                val lastItem = displayMessages.lastOrNull() ?: return
                if (lastItem.siblingIndex > 0) {
                    navigateBranch(lastItem.node, lastItem.siblingIndex - 1)
                }
            }
            ChatRemoteController.Action.BRANCH_NEXT -> {
                val lastItem = displayMessages.lastOrNull() ?: return
                if (lastItem.siblingIndex + 1 < lastItem.siblingCount) {
                    navigateBranch(lastItem.node, lastItem.siblingIndex + 1)
                }
            }
            ChatRemoteController.Action.TOGGLE_UI_HIDE -> {
                remoteUiHidden = !remoteUiHidden
                val vis = if (remoteUiHidden) View.INVISIBLE else View.VISIBLE
                findViewById<View>(R.id.fade_layout)?.visibility = vis
                findViewById<View>(R.id.bottom_controls_container)?.visibility = vis
                if (remoteUiHidden) {
                    stopRemoteHoverScroll()
                    activeSealTouchTarget = null
                    suppressWallpaperTapUntilMs = 0L
                    GestureDebugLog.clearWallpaperGestureSuppression()
                }
            }
            ChatRemoteController.Action.VOICE_INPUT_TOGGLE -> {
                toggleGeminiVoiceInput()
            }
        }
    }

    private fun showRemoteControllerDialog() {
        val rootScroll = ScrollView(md3Context)
        val container = LinearLayout(md3Context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18.dp(), 14.dp(), 18.dp(), 14.dp())
        }
        rootScroll.addView(container)

        val swEnabled = SwitchCompat(md3Context).apply {
            text = "Bluetooth リモコン操作を有効にする"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            isChecked = ChatRemoteController.isEnabled(this@ChatOverlayActivity)
            setOnCheckedChangeListener { _, checked ->
                ChatRemoteController.setEnabled(this@ChatOverlayActivity, checked)
                if (!checked) stopRemoteHoverScroll()
            }
        }
        container.addView(swEnabled)

        val profHeader = TextView(md3Context).apply {
            text = "コントローラー・プリセット"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E6E1E5"))
            setPadding(0, 14.dp(), 0, 6.dp())
        }
        container.addView(profHeader)

        val chipScroll = HorizontalScrollView(md3Context).apply {
            isHorizontalScrollBarEnabled = false
        }
        val chipRow = LinearLayout(md3Context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        chipScroll.addView(chipRow)
        container.addView(chipScroll)

        val profActionRow = LinearLayout(md3Context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 8.dp(), 0, 4.dp())
        }
        container.addView(profActionRow)

        val hoverHeader = TextView(md3Context).apply {
            text = "スティック／カーソル スクロール方式"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E6E1E5"))
            setPadding(0, 12.dp(), 0, 6.dp())
        }
        container.addView(hoverHeader)

        val hoverModeRow = LinearLayout(md3Context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 6.dp())
        }
        container.addView(hoverModeRow)

        val hoverAxisLabel = TextView(md3Context).apply {
            text = "スクロールに使うスティック方向"
            textSize = 12f
            setTextColor(Color.parseColor("#CAC4D0"))
            setPadding(0, 4.dp(), 0, 5.dp())
        }
        container.addView(hoverAxisLabel)

        val hoverAxisRow = LinearLayout(md3Context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 6.dp())
        }
        container.addView(hoverAxisRow)

        val hoverHint = TextView(md3Context).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#9E98A6"))
            setPadding(0, 0, 0, 6.dp())
        }
        container.addView(hoverHint)

        val tvSpeed = TextView(md3Context).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#CAC4D0"))
        }
        container.addView(tvSpeed)

        val sbSpeed = SeekBar(md3Context).apply { max = 28 }
        container.addView(sbSpeed)

        val swInvertHover = SwitchCompat(md3Context).apply {
            text = "スクロール方向を反転（上下／左右）"
            textSize = 12.5f
            setTextColor(Color.parseColor("#CAC4D0"))
            setPadding(0, 4.dp(), 0, 4.dp())
        }
        container.addView(swInvertHover)

        val swPointerCapture = SwitchCompat(md3Context).apply {
            text = "カーソルを画面内にロック（通知バー貫通防止・無限スクロール）"
            textSize = 12.5f
            setTextColor(Color.parseColor("#CAC4D0"))
            setPadding(0, 2.dp(), 0, 6.dp())
        }
        container.addView(swPointerCapture)

        val bindHeader = TextView(md3Context).apply {
            text = "キー割り当て（タップして実機ボタンを学習）"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E6E1E5"))
            setPadding(0, 14.dp(), 0, 6.dp())
        }
        container.addView(bindHeader)

        val bindingListContainer = LinearLayout(md3Context).apply {
            orientation = LinearLayout.VERTICAL
        }
        container.addView(bindingListContainer)

        var rebuildUi: (() -> Unit)? = null

        fun showKeyLearnDialog(profile: ChatRemoteController.Profile, action: ChatRemoteController.Action) {
            val currentLabel = ChatRemoteController.keyCodeLabel(profile.keyCodeFor(action))
            val msg = TextView(md3Context).apply {
                text = "「${action.label}」に割り当てたいリモコンのボタンを押してください。\n\n現在の設定: $currentLabel"
                textSize = 13.5f
                setTextColor(Color.parseColor("#E6E1E5"))
                setPadding(20.dp(), 16.dp(), 20.dp(), 10.dp())
            }
            val learnDialog = ApplePopupAlertDialogBuilder(md3Context)
                .setTitle("ボタンを学習中…")
                .setView(msg)
                .setNeutralButton("割り当て解除") { _, _ ->
                    ChatRemoteController.setBinding(this, profile.id, action, null)
                    rebuildUi?.invoke()
                }
                .setNegativeButton("キャンセル", null)
                .create()
            learnDialog.setOnKeyListener { _, keyCode, keyEvent ->
                if (keyEvent.action == KeyEvent.ACTION_DOWN && keyCode != KeyEvent.KEYCODE_UNKNOWN) {
                    ChatRemoteController.setBinding(this, profile.id, action, keyCode)
                    Toast.makeText(
                        this,
                        "「${action.label}」に ${ChatRemoteController.keyCodeLabel(keyCode)} を登録しました。",
                        Toast.LENGTH_SHORT
                    ).show()
                    learnDialog.dismiss()
                    rebuildUi?.invoke()
                    true
                } else {
                    true
                }
            }
            learnDialog.show()
        }

        fun makeMiniButton(label: String, onClick: () -> Unit): TextView = TextView(md3Context).apply {
            text = label
            textSize = 12f
            setTextColor(Color.parseColor("#E6E1E5"))
            setPadding(12.dp(), 7.dp(), 12.dp(), 7.dp())
            background = GradientDrawable().apply {
                cornerRadius = 8.dp().toFloat()
                setColor(Color.parseColor("#2A2A32"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = 8.dp() }
            setOnClickListener { onClick() }
        }

        rebuildUi = {
            val profiles = ChatRemoteController.loadProfiles(this)
            val active = ChatRemoteController.activeProfile(this)

            chipRow.removeAllViews()
            for (p in profiles) {
                val selected = p.id == active.id
                val chip = TextView(md3Context).apply {
                    text = p.name
                    textSize = 12.5f
                    setTextColor(if (selected) Color.WHITE else Color.parseColor("#CAC4D0"))
                    setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
                    setPadding(12.dp(), 8.dp(), 12.dp(), 8.dp())
                    background = GradientDrawable().apply {
                        cornerRadius = 16.dp().toFloat()
                        setColor(if (selected) Color.parseColor("#FA2D48") else Color.parseColor("#2A2A32"))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = 8.dp() }
                    setOnClickListener {
                        ChatRemoteController.setActiveProfile(this@ChatOverlayActivity, p.id)
                        rebuildUi?.invoke()
                    }
                }
                chipRow.addView(chip)
            }

            profActionRow.removeAllViews()
            profActionRow.addView(makeMiniButton("＋ プリセット追加") {
                val input = EditText(md3Context).apply {
                    hint = "例: 8BitDo Micro / Joy-Con"
                    setTextColor(Color.WHITE)
                    setHintTextColor(Color.parseColor("#888896"))
                }
                ApplePopupAlertDialogBuilder(md3Context)
                    .setTitle("新しいコントローラーを追加")
                    .setView(input)
                    .setPositiveButton("追加") { _, _ ->
                        ChatRemoteController.addProfile(this, input.text.toString())
                        rebuildUi?.invoke()
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            })
            profActionRow.addView(makeMiniButton("名前変更") {
                val input = EditText(md3Context).apply {
                    setText(active.name)
                    setTextColor(Color.WHITE)
                }
                ApplePopupAlertDialogBuilder(md3Context)
                    .setTitle("プリセット名を変更")
                    .setView(input)
                    .setPositiveButton("保存") { _, _ ->
                        val newName = input.text.toString().trim()
                        if (newName.isNotEmpty()) {
                            ChatRemoteController.updateProfile(this, active.copy(name = newName))
                            rebuildUi?.invoke()
                        }
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            })
            if (profiles.size > 1) {
                profActionRow.addView(makeMiniButton("削除") {
                    ChatRemoteController.deleteProfile(this, active.id)
                    rebuildUi?.invoke()
                })
            }

            val curMode = active.hoverMode()
            hoverModeRow.removeAllViews()
            for (m in ChatRemoteController.HoverScrollMode.entries) {
                val isSel = m == curMode
                val modeChip = TextView(md3Context).apply {
                    text = m.label
                    textSize = 12f
                    setTextColor(if (isSel) Color.WHITE else Color.parseColor("#CAC4D0"))
                    setTypeface(null, if (isSel) Typeface.BOLD else Typeface.NORMAL)
                    setPadding(11.dp(), 7.dp(), 11.dp(), 7.dp())
                    background = GradientDrawable().apply {
                        cornerRadius = 14.dp().toFloat()
                        setColor(if (isSel) Color.parseColor("#FA2D48") else Color.parseColor("#2A2A32"))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = 8.dp() }
                    setOnClickListener {
                        val cur = ChatRemoteController.activeProfile(this@ChatOverlayActivity)
                        ChatRemoteController.updateProfile(
                            this@ChatOverlayActivity,
                            cur.copy(
                                hoverScrollMode = m.id,
                                hoverScrollEnabled = m != ChatRemoteController.HoverScrollMode.OFF
                            )
                        )
                        stopRemoteHoverScroll()
                        rebuildUi?.invoke()
                    }
                }
                hoverModeRow.addView(modeChip)
            }

            val curAxis = active.scrollAxis()
            val isHoverActive = curMode != ChatRemoteController.HoverScrollMode.OFF
            hoverAxisLabel.alpha = if (isHoverActive) 1f else 0.45f
            hoverAxisRow.removeAllViews()
            for (ax in ChatRemoteController.HoverScrollAxis.entries) {
                val isSel = ax == curAxis
                val axisChip = TextView(md3Context).apply {
                    text = ax.label
                    textSize = 12f
                    setTextColor(if (isSel) Color.WHITE else Color.parseColor("#CAC4D0"))
                    setTypeface(null, if (isSel) Typeface.BOLD else Typeface.NORMAL)
                    setPadding(11.dp(), 7.dp(), 11.dp(), 7.dp())
                    background = GradientDrawable().apply {
                        cornerRadius = 14.dp().toFloat()
                        setColor(if (isSel) Color.parseColor("#FA2D48") else Color.parseColor("#2A2A32"))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = 8.dp() }
                    isEnabled = isHoverActive
                    alpha = if (isHoverActive) 1f else 0.45f
                    setOnClickListener {
                        if (!isHoverActive) return@setOnClickListener
                        val cur = ChatRemoteController.activeProfile(this@ChatOverlayActivity)
                        ChatRemoteController.updateProfile(
                            this@ChatOverlayActivity,
                            cur.copy(hoverScrollAxis = ax.id)
                        )
                        stopRemoteHoverScroll()
                        rebuildUi?.invoke()
                    }
                }
                hoverAxisRow.addView(axisChip)
            }

            hoverHint.text = when (curMode) {
                ChatRemoteController.HoverScrollMode.FOLLOW -> when (curAxis) {
                    ChatRemoteController.HoverScrollAxis.BOTH ->
                        "スティック／カーソルを上・左に動かすとチャットが上へ、下・右に動かすと下へスクロールします（上下左右どちらでも操作可）"
                    ChatRemoteController.HoverScrollAxis.HORIZONTAL ->
                        "スティック／カーソルを左に動かすとチャットが上へ、右に動かすと下へスクロールします（離すと即停止／左右端でも継続）"
                    ChatRemoteController.HoverScrollAxis.VERTICAL ->
                        "カーソルを上に動かすと上へ、下に動かすと下へそのままスクロールします（スティックを離すと即停止／上下端でも継続）"
                }
                ChatRemoteController.HoverScrollMode.EDGE -> when (curAxis) {
                    ChatRemoteController.HoverScrollAxis.BOTH ->
                        "カーソルを画面の上端・左端 20% へ寄せると上へ、下端・右端 20% へ寄せると下へ自動スクロールします（中央で停止）"
                    ChatRemoteController.HoverScrollAxis.HORIZONTAL ->
                        "カーソルを画面の左端／右端 20% へ寄せている間だけ上／下へ自動スクロールします（中央で停止）"
                    ChatRemoteController.HoverScrollAxis.VERTICAL ->
                        "カーソルを画面の上端／下端 20% へ寄せている間だけ上／下へ自動スクロールします（中央で停止）"
                }
                ChatRemoteController.HoverScrollMode.OFF ->
                    "カーソル／スティックによる自動スクロールは無効です（ボタン割り当てのみ使用）"
            }

            sbSpeed.isEnabled = isHoverActive
            swInvertHover.isEnabled = isHoverActive
            tvSpeed.alpha = if (isHoverActive) 1f else 0.45f
            sbSpeed.alpha = if (isHoverActive) 1f else 0.45f
            swInvertHover.alpha = if (isHoverActive) 1f else 0.45f

            fun speedLabel(speedVal: Int): String = when (curMode) {
                ChatRemoteController.HoverScrollMode.FOLLOW ->
                    String.format(java.util.Locale.US, "スクロール感度: %.1fx", speedVal / 10f)
                else ->
                    "ホバースクロール速度: $speedVal"
            }

            sbSpeed.setOnSeekBarChangeListener(null)
            sbSpeed.progress = (active.hoverSpeedDp - 4).coerceIn(0, 28)
            tvSpeed.text = speedLabel(active.hoverSpeedDp)
            sbSpeed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    val speed = p + 4
                    tvSpeed.text = speedLabel(speed)
                    if (fromUser) {
                        val cur = ChatRemoteController.activeProfile(this@ChatOverlayActivity)
                        ChatRemoteController.updateProfile(this@ChatOverlayActivity, cur.copy(hoverSpeedDp = speed))
                    }
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })

            swInvertHover.setOnCheckedChangeListener(null)
            swInvertHover.isChecked = active.hoverInvertDirection
            swInvertHover.setOnCheckedChangeListener { _, checked ->
                val cur = ChatRemoteController.activeProfile(this@ChatOverlayActivity)
                ChatRemoteController.updateProfile(this@ChatOverlayActivity, cur.copy(hoverInvertDirection = checked))
            }

            val isFollowMode = curMode == ChatRemoteController.HoverScrollMode.FOLLOW
            swPointerCapture.isEnabled = isFollowMode
            swPointerCapture.alpha = if (isFollowMode) 1f else 0.45f
            swPointerCapture.setOnCheckedChangeListener(null)
            swPointerCapture.isChecked = active.pointerCaptureEnabled
            swPointerCapture.setOnCheckedChangeListener { _, checked ->
                val cur = ChatRemoteController.activeProfile(this@ChatOverlayActivity)
                ChatRemoteController.updateProfile(this@ChatOverlayActivity, cur.copy(pointerCaptureEnabled = checked))
                updateRemotePointerCapture()
            }

            bindingListContainer.removeAllViews()
            for (action in ChatRemoteController.Action.entries) {
                val row = LinearLayout(md3Context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(10.dp(), 10.dp(), 10.dp(), 10.dp())
                    background = GradientDrawable().apply {
                        cornerRadius = 10.dp().toFloat()
                        setColor(Color.parseColor("#1E1E26"))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = 6.dp() }
                    setOnClickListener { showKeyLearnDialog(active, action) }
                }
                val labelView = TextView(md3Context).apply {
                    text = action.label
                    textSize = 13f
                    setTextColor(Color.parseColor("#E6E1E5"))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val keyCode = active.keyCodeFor(action)
                val keyBadge = TextView(md3Context).apply {
                    text = ChatRemoteController.keyCodeLabel(keyCode)
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(if (keyCode != null) Color.WHITE else Color.parseColor("#888896"))
                    setPadding(10.dp(), 5.dp(), 10.dp(), 5.dp())
                    background = GradientDrawable().apply {
                        cornerRadius = 8.dp().toFloat()
                        setColor(if (keyCode != null) Color.parseColor("#44FA2D48") else Color.parseColor("#2A2A32"))
                    }
                }
                row.addView(labelView)
                row.addView(keyBadge)
                bindingListContainer.addView(row)
            }
        }

        rebuildUi.invoke()

        ApplePopupAlertDialogBuilder(md3Context)
            .setTitle("Bluetooth リモコン設定")
            .setView(rootScroll)
            .setPositiveButton("閉じる", null)
            .show()
    }

    private inner class AppleMusicVoiceButton(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private var animPhase: Float = 0f
        private var animator: ValueAnimator? = null
        private var currentState: Int = 0 // 0=idle, 1=recording, 2=processing

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val glyphFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#F5F5F7")
        }
        private val glyphStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.parseColor("#F5F5F7")
        }
        private val tmpRect = android.graphics.RectF()

        init {
            isClickable = true
            isFocusable = true
        }

        fun setVoiceState(recording: Boolean, processing: Boolean) {
            val next = when {
                recording -> 1
                processing -> 2
                else -> 0
            }
            if (next == currentState) {
                invalidate()
                return
            }
            currentState = next
            animator?.cancel()
            animator = null
            if (currentState != 0) {
                animator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = if (currentState == 1) 950L else 1050L
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = android.view.animation.LinearInterpolator()
                    addUpdateListener {
                        animPhase = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            } else {
                animPhase = 0f
            }
            invalidate()
        }

        override fun drawableStateChanged() {
            super.drawableStateChanged()
            alpha = if (isPressed) 0.72f else 1f
        }

        override fun onDetachedFromWindow() {
            animator?.cancel()
            animator = null
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w * 0.5f
            val cy = h * 0.5f
            val r = minOf(w, h) * 0.5f - 1f * density

            when (currentState) {
                1 -> {
                    // Apple Music vibrant pink-red gradient pill + animated 5-bar waveform
                    bgPaint.shader = LinearGradient(
                        cx, cy - r, cx, cy + r,
                        intArrayOf(
                            Color.parseColor("#FF4265"),
                            Color.parseColor("#FA2D48"),
                            Color.parseColor("#D81B3E")
                        ),
                        floatArrayOf(0f, 0.55f, 1f),
                        Shader.TileMode.CLAMP
                    )
                    canvas.drawCircle(cx, cy, r, bgPaint)
                    bgPaint.shader = null

                    val pulse = (0.5 + 0.5 * kotlin.math.sin(animPhase * 2.0 * Math.PI)).toFloat()
                    ringPaint.strokeWidth = 1.25f * density
                    ringPaint.color = Color.argb((130 + (100 * pulse).toInt()).coerceIn(0, 255), 255, 255, 255)
                    canvas.drawCircle(cx, cy, r - 0.6f * density, ringPaint)

                    glyphStrokePaint.color = Color.WHITE
                    glyphStrokePaint.strokeWidth = 2.05f * density
                    val barSpacing = 3.5f * density
                    val maxHalfH = 7.0f * density
                    val minHalfH = 2.0f * density
                    val offsets = floatArrayOf(0.0f, 0.22f, 0.45f, 0.68f, 0.88f)
                    val weights = floatArrayOf(0.62f, 0.92f, 1.0f, 0.88f, 0.58f)
                    for (i in 0 until 5) {
                        val bx = cx + (i - 2) * barSpacing
                        val wave = (0.5 + 0.5 * kotlin.math.sin((animPhase + offsets[i]) * 2.0 * Math.PI)).toFloat()
                        val halfH = minHalfH + (maxHalfH - minHalfH) * (0.25f + 0.75f * wave) * weights[i]
                        canvas.drawLine(bx, cy - halfH, bx, cy + halfH, glyphStrokePaint)
                    }
                }
                2 -> {
                    // Apple Intelligence-inspired violet-to-rose gradient + sleek rotating arc
                    bgPaint.shader = LinearGradient(
                        cx - r, cy - r, cx + r, cy + r,
                        Color.parseColor("#7B61FF"),
                        Color.parseColor("#FA2D48"),
                        Shader.TileMode.CLAMP
                    )
                    canvas.drawCircle(cx, cy, r, bgPaint)
                    bgPaint.shader = null

                    ringPaint.strokeWidth = 1f * density
                    ringPaint.color = Color.parseColor("#55FFFFFF")
                    canvas.drawCircle(cx, cy, r - 0.5f * density, ringPaint)

                    val arcR = 6.5f * density
                    tmpRect.set(cx - arcR, cy - arcR, cx + arcR, cy + arcR)
                    glyphStrokePaint.color = Color.WHITE
                    glyphStrokePaint.strokeWidth = 2.0f * density
                    canvas.drawArc(tmpRect, animPhase * 360f - 90f, 250f, false, glyphStrokePaint)
                }
                else -> {
                    // Apple Music frosted dark-glass circular pill + crisp SF-Symbols microphone glyph
                    bgPaint.shader = LinearGradient(
                        cx, cy - r, cx, cy + r,
                        Color.parseColor("#38FFFFFF"),
                        Color.parseColor("#16FFFFFF"),
                        Shader.TileMode.CLAMP
                    )
                    canvas.drawCircle(cx, cy, r, bgPaint)
                    bgPaint.shader = null

                    ringPaint.strokeWidth = 0.9f * density
                    ringPaint.color = Color.parseColor("#42FFFFFF")
                    canvas.drawCircle(cx, cy, r - 0.45f * density, ringPaint)

                    // Sleek capsule mic head
                    val capW = 2.75f * density
                    val capTop = cy - 7.1f * density
                    val capBot = cy + 0.8f * density
                    tmpRect.set(cx - capW, capTop, cx + capW, capBot)
                    glyphFillPaint.color = Color.parseColor("#F5F5F7")
                    canvas.drawRoundRect(tmpRect, capW, capW, glyphFillPaint)

                    // Delicate open U-cradle arc
                    val cradleR = 5.05f * density
                    tmpRect.set(cx - cradleR, cy - 4.3f * density, cx + cradleR, cy + 3.4f * density)
                    glyphStrokePaint.color = Color.parseColor("#F5F5F7")
                    glyphStrokePaint.strokeWidth = 1.55f * density
                    canvas.drawArc(tmpRect, 10f, 160f, false, glyphStrokePaint)

                    // Stem & base
                    val stemTop = cy + 3.4f * density
                    val stemBot = cy + 6.4f * density
                    canvas.drawLine(cx, stemTop, cx, stemBot, glyphStrokePaint)
                    canvas.drawLine(cx - 2.5f * density, stemBot, cx + 2.5f * density, stemBot, glyphStrokePaint)
                }
            }
        }
    }

    private fun buildRemoteSelectableTargets(): List<Int> {
        val lastAi = displayMessages.lastOrNull { !it.node.isUser }?.node
        return buildList {
            if (!lastAi?.suggestionA.isNullOrBlank()) add(0)
            if (!lastAi?.suggestionB.isNullOrBlank()) add(1)
            if (!lastAi?.suggestionC.isNullOrBlank()) add(2)
            if (::chatInput.isInitialized && !chatInput.text.isNullOrBlank()) add(REMOTE_FOCUS_INPUT_BOX)
        }
    }

    private fun setRemoteFocusTarget(index: Int) {
        remoteFocusedSuggestionIndex = index
        if (::adapter.isInitialized) {
            adapter.setRemoteFocusedSuggestionIndex(if (index in 0..2) index else -1)
        }
        updateInputBoxRemoteFocusVisual()
    }

    private fun updateInputBoxRemoteFocusVisual() {
        if (!::chatInput.isInitialized) return
        if (!defaultChatInputBgSaved) {
            defaultChatInputBg = chatInput.background
            defaultChatInputBgSaved = true
        }
        val focused = remoteFocusedSuggestionIndex == REMOTE_FOCUS_INPUT_BOX &&
            (!chatInput.text.isNullOrBlank() || isVoiceRecording || isVoiceProcessing)
        if (focused) {
            chatInput.background = GradientDrawable().apply {
                cornerRadius = 14.dp().toFloat()
                setColor(Color.parseColor("#33FA2D48"))
                setStroke(2.dp().coerceAtLeast(3), Color.parseColor("#FA2D48"))
            }
        } else {
            chatInput.background = defaultChatInputBg
        }
    }

    private fun setupKvFreshnessBar() {
        if (kvFreshnessContainer != null) return
        val inputContainer = findViewById<View>(R.id.input_container) ?: return
        val targetParent = (inputContainer.parent as? LinearLayout)?.takeIf { it.orientation == LinearLayout.VERTICAL }
            ?: (tvOpenRouterCounter.parent as? LinearLayout)?.takeIf { it.orientation == LinearLayout.VERTICAL }
            ?: return
        val insertIndex = targetParent.indexOfChild(inputContainer).let { idx ->
            if (idx >= 0) idx else targetParent.indexOfChild(tvOpenRouterCounter).coerceAtLeast(0)
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(10.dp(), 4.dp(), 10.dp(), 4.dp())
            background = GradientDrawable().apply {
                cornerRadius = 10.dp().toFloat()
                setColor(Color.parseColor("#B8141222"))
                setStroke(1.dp(), Color.parseColor("#44FFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(8.dp(), 2.dp(), 8.dp(), 3.dp())
            }
            setOnClickListener { showKvCacheDetailDialog() }
        }

        val label = TextView(this).apply {
            textSize = 10.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E6F4EA"))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }

        val track = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                4.dp()
            ).apply {
                topMargin = 3.dp()
            }
            background = GradientDrawable().apply {
                cornerRadius = 2.dp().toFloat()
                setColor(Color.parseColor("#33FFFFFF"))
            }
        }

        val fill = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            background = GradientDrawable().apply {
                cornerRadius = 2.dp().toFloat()
                setColor(Color.parseColor("#4ADE80"))
            }
        }
        track.addView(fill)
        container.addView(label)
        container.addView(track)

        targetParent.addView(container, insertIndex)
        kvFreshnessContainer = container
        kvFreshnessLabel = label
        kvFreshnessProgressFill = fill
        updateKvFreshnessBar()
    }

    private fun startKvFreshnessTicker() {
        kvFreshnessHandler.removeCallbacks(kvFreshnessTicker)
        updateKvFreshnessBar()
        kvFreshnessHandler.postDelayed(kvFreshnessTicker, 1000L)
    }

    private fun stopKvFreshnessTicker() {
        kvFreshnessHandler.removeCallbacks(kvFreshnessTicker)
    }

    private fun isFreeChatModel(modelId: String?): Boolean {
        val id = modelId?.trim().orEmpty()
        if (id.isEmpty()) return false
        if (id.endsWith(":free", ignoreCase = true) ||
            id.equals("openrouter/free", ignoreCase = true) ||
            id.endsWith("/free", ignoreCase = true)
        ) {
            return true
        }
        return openRouterModels.any { it.id.equals(id, ignoreCase = true) && it.isFree }
    }

    private fun isUsingFreeModelForKvMeter(lastAi: ChatNode?): Boolean {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val engine = prefs.getString("chat_llm_engine", "CLOUD") ?: "CLOUD"
        if (engine == "LOCAL") return true
        val provider = prefs.getString("chat_cloud_provider", "GROK") ?: "GROK"
        if (provider == "OPENROUTER") {
            val selectedModel = prefs.getString("chat_openrouter_model", DEFAULT_OPENROUTER_MODEL)
                ?: DEFAULT_OPENROUTER_MODEL
            if (isFreeChatModel(selectedModel)) return true
        }
        return isFreeChatModel(lastAi?.modelName)
    }

    private fun updateKvFreshnessBar() {
        val container = kvFreshnessContainer ?: return
        val label = kvFreshnessLabel ?: return
        val fill = kvFreshnessProgressFill ?: return
        if (isReplayMode) {
            container.visibility = View.GONE
            return
        }

        val nodes = displayMessages.map { it.node }
        val lastNode = nodes.lastOrNull()
        val isGeneratingThisSession =
            (ChatGenerationManager.isGenerating && ChatGenerationManager.activeSessionId == currentChatId) ||
                (lastNode != null && (lastNode.isUser ||
                    lastNode.text.startsWith("推論中") ||
                    lastNode.text.startsWith("思考中") ||
                    ChatPendingBubble.isPending(lastNode.text)))
        if (lastNode == null || isGeneratingThisSession) {
            container.visibility = View.GONE
            return
        }

        val summary = ChatKvCacheMonitor.computeSessionSummary(nodes)
        val lastAi = summary.lastAiNode
        val completedMs = lastAi?.completedAtMs
        if (lastAi == null || completedMs == null || isUsingFreeModelForKvMeter(lastAi)) {
            container.visibility = View.GONE
            return
        }

        val provKey = ChatKvCacheMonitor.normalizeProviderKey(lastAi.cacheProvider, lastAi.modelName)
        val (ttlSec, isLearned) = ChatKvCacheMonitor.effectiveTtlSec(this, provKey)
        val elapsedSec = ((System.currentTimeMillis() - completedMs) / 1000L).toInt().coerceAtLeast(0)
        // 完全にキャッシュ消滅目安を過ぎた古い会話（TTL＋2分超）はバーを自動非表示にして画面をスッキリ保つ
        if (elapsedSec >= ttlSec + 120) {
            container.visibility = View.GONE
            return
        }
        container.visibility = View.VISIBLE

        val ttlTag = if (isLearned) "実測目安" else "目安"
        val cumPart = if (summary.turnCount > 0) " · 累計${summary.cumulativeHitPct}%" else ""
        val freshness = ChatKvCacheMonitor.computeFreshness(elapsedSec, ttlSec)
        val elapsedStr = ChatKvCacheMonitor.formatMmSs(freshness.elapsedSec)
        val ttlStr = ChatKvCacheMonitor.formatMmSs(freshness.ttlSec)
        val remStr = ChatKvCacheMonitor.formatMmSs(freshness.remainingSec)

        label.text = if (freshness.isExpired) {
            "${freshness.emoji} ${freshness.stageLabel}（経過$elapsedStr / ${ttlTag}$ttlStr · $provKey$cumPart）"
        } else {
            "${freshness.emoji} ${freshness.stageLabel} 残$remStr（経過$elapsedStr / ${ttlTag}$ttlStr · $provKey$cumPart）"
        }
        label.setTextColor(freshness.colorInt)
        (fill.background as? GradientDrawable)?.setColor(freshness.colorInt)
        fill.pivotX = 0f
        fill.scaleX = if (freshness.isExpired) 1f else freshness.remainingFraction.coerceIn(0.02f, 1f)
    }

    private fun showKvCacheDetailDialog() {
        val nodes = displayMessages.map { it.node }
        val summary = ChatKvCacheMonitor.computeSessionSummary(nodes)
        val lastAi = summary.lastAiNode
        val provKey = ChatKvCacheMonitor.normalizeProviderKey(lastAi?.cacheProvider, lastAi?.modelName)
        val obs = ChatKvCacheMonitor.getObservation(this, provKey)
        val (ttlSec, isLearned) = ChatKvCacheMonitor.effectiveTtlSec(this, provKey)
        val customTtl = ChatKvCacheMonitor.getCustomTtlSec(this)

        val sb = StringBuilder()
        sb.append("■ このセッションのKV累積統計\n")
        sb.append("・累計KVヒット率：${summary.cumulativeHitPct}%（${summary.totalCachedTokens} / ${summary.totalPromptTokens} tok・${summary.turnCount}ターン）\n")
        if (summary.totalCostUsd > 0.0) {
            sb.append(String.format(java.util.Locale.US, "・合計コスト：\$%.5f\n", summary.totalCostUsd))
        }
        sb.append("\n■ プロバイダ実測TTL（$provKey）\n")
        val modeDesc = when {
            customTtl != null -> "手動設定（${ChatKvCacheMonitor.formatMmSs(customTtl)}）"
            isLearned -> "実測から自動推定（${ChatKvCacheMonitor.formatMmSs(ttlSec)}）"
            else -> "標準目安（${ChatKvCacheMonitor.formatMmSs(ttlSec)}）"
        }
        sb.append("・現在の目安寿命：$modeDesc\n")
        sb.append("・最長ヒット観測：${obs.maxHitSec?.let { ChatKvCacheMonitor.formatMmSs(it) + "（${obs.hitSamples}回）" } ?: "データ収集中"}\n")
        sb.append("・最短切れ観測：${obs.minDropSec?.let { ChatKvCacheMonitor.formatMmSs(it) + "（${obs.dropSamples}回）" } ?: "データ収集中"}\n")

        val aiTurns = nodes.filter { !it.isUser && (it.promptTokens ?: 0) > 0 }
        if (aiTurns.isNotEmpty()) {
            sb.append("\n■ ターン別「経過時間 → KVヒット率」\n")
            aiTurns.takeLast(8).forEachIndexed { idx, n ->
                val p = n.promptTokens ?: 0
                val c = (n.cachedTokens ?: 0).coerceIn(0, p)
                val pct = if (p > 0) ((c * 100.0) / p).toInt() else 0
                val el = n.elapsedSincePrevTurnSec?.let { "⏱+${ChatKvCacheMonitor.formatCompactElapsed(it)}" } ?: "初回"
                val prov = n.cacheProvider?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                val turnNum = aiTurns.size - aiTurns.takeLast(8).size + idx + 1
                sb.append("・T$turnNum: $el → ${pct}% (${c}/${p})$prov\n")
            }
        }

        val dialogContext = ContextThemeWrapper(this, com.google.android.material.R.style.Theme_Material3_Dark_NoActionBar)
        ApplePopupAlertDialogBuilder(dialogContext)
            .setTitle("⚡ KVキャッシュ鮮度・TTLモニター")
            .setMessage(sb.toString().trim())
            .setPositiveButton("閉じる", null)
            .setNeutralButton("目安TTLを変更") { _, _ ->
                val labels = arrayOf(
                    "自動（実測学習 / 標準5分）",
                    "3分（180秒・短めプロバイダ向け）",
                    "5分（300秒・標準）",
                    "10分（600秒・長め）"
                )
                val values = arrayOf<Int?>(null, 180, 300, 600)
                ApplePopupAlertDialogBuilder(dialogContext)
                    .setTitle("KVキャッシュ目安寿命（TTL）")
                    .setItems(labels) { _, which ->
                        ChatKvCacheMonitor.setCustomTtlSec(this, values[which])
                        updateKvFreshnessBar()
                        Toast.makeText(this, "KV目安TTLを「${labels[which]}」に設定しました", Toast.LENGTH_SHORT).show()
                    }
                    .show()
            }
            .show()
    }

    private fun setupVoiceMicButton() {
        val inputContainer = findViewById<LinearLayout>(R.id.input_container) ?: return
        if (btnVoiceMic != null) return
        val micBtn = AppleMusicVoiceButton(this).apply {
            contentDescription = "Gemini音声入力（長押しで設定）"
            layoutParams = LinearLayout.LayoutParams(38.dp(), 38.dp()).apply {
                marginEnd = 5.dp()
            }
            setOnClickListener { toggleGeminiVoiceInput() }
            setOnLongClickListener {
                showGeminiVoiceSettingsDialog()
                true
            }
        }
        val sendIdx = inputContainer.indexOfChild(btnSend)
        if (sendIdx >= 0) {
            inputContainer.addView(micBtn, sendIdx)
        } else {
            inputContainer.addView(micBtn)
        }
        btnVoiceMic = micBtn
        chatInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (s.isNullOrBlank() && remoteFocusedSuggestionIndex == REMOTE_FOCUS_INPUT_BOX && !isVoiceRecording && !isVoiceProcessing) {
                    setRemoteFocusTarget(-1)
                } else {
                    updateInputBoxRemoteFocusVisual()
                }
            }
        })
        updateVoiceMicVisual()
    }

    private fun updateVoiceMicVisual() {
        btnVoiceMic?.setVoiceState(isVoiceRecording, isVoiceProcessing)
    }

    private fun toggleGeminiVoiceInput() {
        if (isVoiceProcessing) {
            Toast.makeText(this, "音声を変換中です…", Toast.LENGTH_SHORT).show()
            return
        }
        if (isVoiceRecording) {
            isVoiceRecording = false
            isVoiceProcessing = true
            updateVoiceMicVisual()
            activeVoiceSession?.stopAndProcess()
            return
        }
        val cfg = ChatGeminiVoiceManager.loadConfig(this)
        if (cfg.apiKey.isBlank()) {
            Toast.makeText(this, "先に Gemini API キーを設定してください。", Toast.LENGTH_SHORT).show()
            showGeminiVoiceSettingsDialog()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_CODE_VOICE_AUDIO)
            return
        }
        startGeminiVoiceSession(cfg)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE_VOICE_AUDIO) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                val cfg = ChatGeminiVoiceManager.loadConfig(this)
                if (cfg.apiKey.isNotBlank()) {
                    startGeminiVoiceSession(cfg)
                }
            } else {
                Toast.makeText(this, "音声入力にはマイク権限が必要です。", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun startGeminiVoiceSession(cfg: ChatGeminiVoiceManager.VoiceConfig) {
        cancelActiveVoiceSession()
        val preset = ChatGeminiVoiceManager.activePreset(this)
        val extraVocab = mutableListOf<String>()
        val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        settingsPrefs.getString("chat_character_name", null)?.takeIf { it.isNotBlank() }?.let { extraVocab.add(it) }
        val personaPrefs = getSharedPreferences("user_persona_prefs", Context.MODE_PRIVATE)
        personaPrefs.getString("user_name", null)?.takeIf { it.isNotBlank() }?.let { extraVocab.add(it) }

        voiceBaseInputText = chatInput.text?.toString().orEmpty()
        isVoiceRecording = true
        isVoiceProcessing = false
        setRemoteFocusTarget(REMOTE_FOCUS_INPUT_BOX)
        updateVoiceMicVisual()

        val session = ChatGeminiVoiceManager.VoiceSession(
            config = cfg,
            preset = preset,
            extraVocab = extraVocab,
            callbacks = object : ChatGeminiVoiceManager.SessionCallbacks {
                override fun onStatusChanged(status: String) {
                    if (isFinishing || isDestroyed) return
                    chatInput.hint = status
                }

                override fun onInterimText(text: String) {
                    if (isFinishing || isDestroyed) return
                    val merged = if (voiceBaseInputText.isBlank()) text else "$voiceBaseInputText $text"
                    chatInput.setText(merged)
                    chatInput.setSelection(chatInput.text?.length ?: 0)
                    if (merged.isNotBlank()) {
                        setRemoteFocusTarget(REMOTE_FOCUS_INPUT_BOX)
                    }
                }

                override fun onFinalResult(text: String, usedFallback: Boolean) {
                    if (isFinishing || isDestroyed) return
                    isVoiceRecording = false
                    isVoiceProcessing = false
                    activeVoiceSession = null
                    chatInput.hint = defaultChatInputHint
                    updateVoiceMicVisual()

                    val finalMerged = if (voiceBaseInputText.isBlank()) text else "$voiceBaseInputText $text"
                    chatInput.setText(finalMerged)
                    chatInput.setSelection(chatInput.text?.length ?: 0)
                    if (finalMerged.isNotBlank()) {
                        setRemoteFocusTarget(REMOTE_FOCUS_INPUT_BOX)
                    }

                    if (usedFallback) {
                        Toast.makeText(this@ChatOverlayActivity, "ローカル♡辞書フォールバックで反映しました", Toast.LENGTH_SHORT).show()
                    }
                    if (cfg.autoSend && finalMerged.isNotBlank()) {
                        submitOutgoingUserMessage(finalMerged)
                        chatInput.setText("")
                    }
                }

                override fun onError(message: String) {
                    if (isFinishing || isDestroyed) return
                    isVoiceRecording = false
                    isVoiceProcessing = false
                    activeVoiceSession = null
                    chatInput.hint = defaultChatInputHint
                    updateVoiceMicVisual()
                    Toast.makeText(this@ChatOverlayActivity, message, Toast.LENGTH_LONG).show()
                }

                override fun onAutoStopTriggered(reason: String) {
                    if (isFinishing || isDestroyed || !isVoiceRecording) return
                    isVoiceRecording = false
                    isVoiceProcessing = true
                    updateVoiceMicVisual()
                    chatInput.hint = "変換中…"
                    Toast.makeText(this@ChatOverlayActivity, reason, Toast.LENGTH_SHORT).show()
                    activeVoiceSession?.stopAndProcess()
                }

                override fun onAutoCancelled(reason: String) {
                    if (isFinishing || isDestroyed) return
                    isVoiceRecording = false
                    isVoiceProcessing = false
                    activeVoiceSession = null
                    chatInput.hint = defaultChatInputHint
                    updateVoiceMicVisual()
                    updateInputBoxRemoteFocusVisual()
                    Toast.makeText(this@ChatOverlayActivity, reason, Toast.LENGTH_SHORT).show()
                }
            }
        )
        activeVoiceSession = session
        session.start()
    }

    private fun cancelActiveVoiceSession() {
        activeVoiceSession?.cancel()
        activeVoiceSession = null
        isVoiceRecording = false
        isVoiceProcessing = false
        if (::chatInput.isInitialized) {
            chatInput.hint = defaultChatInputHint
        }
        updateVoiceMicVisual()
    }

    private fun showGeminiVoiceSettingsDialog() {
        val rootScroll = ScrollView(md3Context)
        val container = LinearLayout(md3Context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18.dp(), 14.dp(), 18.dp(), 14.dp())
        }
        rootScroll.addView(container)

        fun sectionTitle(label: String): TextView = TextView(md3Context).apply {
            text = label
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E6E1E5"))
            setPadding(0, 12.dp(), 0, 5.dp())
        }

        fun styledEditText(hintStr: String, multiLine: Boolean = false, minLinesCount: Int = 1): EditText =
            EditText(md3Context).apply {
                hint = hintStr
                textSize = 13f
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#7E7A8A"))
                setPadding(12.dp(), 10.dp(), 12.dp(), 10.dp())
                background = GradientDrawable().apply {
                    cornerRadius = 10.dp().toFloat()
                    setColor(Color.parseColor("#1E1E26"))
                    setStroke(1.dp(), Color.parseColor("#33FFFFFF"))
                }
                if (multiLine) {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    minLines = minLinesCount
                    gravity = android.view.Gravity.TOP or android.view.Gravity.START
                } else {
                    isSingleLine = true
                }
            }

        fun miniBtn(label: String, onClick: () -> Unit): TextView = TextView(md3Context).apply {
            text = label
            textSize = 12f
            setTextColor(Color.parseColor("#E6E1E5"))
            setPadding(11.dp(), 7.dp(), 11.dp(), 7.dp())
            background = GradientDrawable().apply {
                cornerRadius = 8.dp().toFloat()
                setColor(Color.parseColor("#2A2A32"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = 8.dp() }
            setOnClickListener { onClick() }
        }

        var cfg = ChatGeminiVoiceManager.loadConfig(this)

        // 1. Gemini API Key
        container.addView(sectionTitle("Gemini API キー（Google AI Studio）"))
        val etApiKey = styledEditText("AIza...").apply {
            setText(cfg.apiKey)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        container.addView(etApiKey)

        var keyVisible = false
        val tvToggleKey = TextView(md3Context).apply {
            text = "APIキーを表示"
            textSize = 11.5f
            setTextColor(Color.parseColor("#FA2D48"))
            setPadding(2.dp(), 5.dp(), 0, 4.dp())
            setOnClickListener {
                keyVisible = !keyVisible
                etApiKey.inputType = if (keyVisible) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                etApiKey.setSelection(etApiKey.text?.length ?: 0)
                text = if (keyVisible) "APIキーを隠す" else "APIキーを表示"
            }
        }
        container.addView(tvToggleKey)

        // 2. Mode selector (案1 / 案2 / 素文字起こし)
        container.addView(sectionTitle("音声入力モード（案1・案2 切替）"))
        val modeScroll = HorizontalScrollView(md3Context).apply { isHorizontalScrollBarEnabled = false }
        val modeRow = LinearLayout(md3Context).apply { orientation = LinearLayout.HORIZONTAL }
        modeScroll.addView(modeRow)
        container.addView(modeScroll)

        val tvModeDesc = TextView(md3Context).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#9E98A6"))
            setPadding(0, 6.dp(), 0, 4.dp())
        }
        container.addView(tvModeDesc)

        // 3. Model selector
        container.addView(sectionTitle("スタイル変換／音声解析モデル"))
        val modelChipScroll = HorizontalScrollView(md3Context).apply { isHorizontalScrollBarEnabled = false }
        val modelChipRow = LinearLayout(md3Context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 6.dp())
        }
        modelChipScroll.addView(modelChipRow)
        container.addView(modelChipScroll)

        val etStyleModel = styledEditText(ChatGeminiVoiceManager.DEFAULT_STYLE_MODEL).apply {
            setText(cfg.styleModel)
        }
        container.addView(etStyleModel)

        val swAutoSend = SwitchCompat(md3Context).apply {
            text = "変換完了後にそのまま自動送信する"
            textSize = 13f
            setTextColor(Color.parseColor("#E6E1E5"))
            setPadding(0, 10.dp(), 0, 4.dp())
            isChecked = cfg.autoSend
        }
        container.addView(swAutoSend)

        // Safety timer section (prevents accidental billing on idle recording)
        container.addView(sectionTitle("安全タイマー（無音・放置課金防止）"))
        val swSilenceAutoStop = SwitchCompat(md3Context).apply {
            text = "無音オートストップを有効にする（案1・案2共通）"
            textSize = 12.5f
            setTextColor(Color.parseColor("#E6E1E5"))
            setPadding(0, 4.dp(), 0, 6.dp())
            isChecked = cfg.silenceAutoStopEnabled
        }
        container.addView(swSilenceAutoStop)

        val timerRow = LinearLayout(md3Context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 6.dp())
        }
        val etSilenceSec = styledEditText("8").apply {
            setText(cfg.silenceTimeoutSec.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 8.dp()
            }
        }
        val etMaxRecordSec = styledEditText("60").apply {
            setText(cfg.maxRecordSec.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val timerCol1 = LinearLayout(md3Context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 8.dp()
            }
            addView(TextView(md3Context).apply {
                text = "無音停止（秒: 3〜30）"
                textSize = 11f
                setTextColor(Color.parseColor("#9E98A6"))
                setPadding(2.dp(), 0, 0, 3.dp())
            })
            addView(etSilenceSec.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            })
        }
        val timerCol2 = LinearLayout(md3Context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(md3Context).apply {
                text = "最大録音上限（秒: 15〜180）"
                textSize = 11f
                setTextColor(Color.parseColor("#9E98A6"))
                setPadding(2.dp(), 0, 0, 3.dp())
            })
            addView(etMaxRecordSec.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            })
        }
        timerRow.addView(timerCol1)
        timerRow.addView(timerCol2)
        container.addView(timerRow)

        // 4. Style / Few-shot Presets
        container.addView(sectionTitle("スタイル・事前例文プリセット"))
        val presetScroll = HorizontalScrollView(md3Context).apply { isHorizontalScrollBarEnabled = false }
        val presetChipRow = LinearLayout(md3Context).apply { orientation = LinearLayout.HORIZONTAL }
        presetScroll.addView(presetChipRow)
        container.addView(presetScroll)

        val presetActionRow = LinearLayout(md3Context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 8.dp(), 0, 4.dp())
        }
        container.addView(presetActionRow)

        val swRichMarkup = SwitchCompat(md3Context).apply {
            text = "リッチ表示記法（♡・~ささやき~・**強調**）の使用を許可"
            textSize = 12.5f
            setTextColor(Color.parseColor("#CAC4D0"))
            setPadding(0, 4.dp(), 0, 4.dp())
        }
        container.addView(swRichMarkup)

        container.addView(sectionTitle("スタイル指示（変換ルール）"))
        val etSystemInst = styledEditText("例: 支離滅裂な言い淀みを残し、甘い言葉の後に♡を付ける", multiLine = true, minLinesCount = 3)
        container.addView(etSystemInst)

        container.addView(sectionTitle("事前例文（Before → After）"))
        val etExamples = styledEditText("入力: ...\n出力: ...", multiLine = true, minLinesCount = 5)
        container.addView(etExamples)

        // 5. Custom vocabulary & Local Heart fallback
        container.addView(sectionTitle("固有名詞ヒント（カンマ区切り・キャラ名は自動追加）"))
        val etVocab = styledEditText("ケニー, キャラ名, 世界観の用語").apply {
            setText(cfg.customVocabulary)
        }
        container.addView(etVocab)

        val swHeartFallback = SwitchCompat(md3Context).apply {
            text = "安全フィルター回避時のローカル♡辞書フォールバック"
            textSize = 12.5f
            setTextColor(Color.parseColor("#E6E1E5"))
            setPadding(0, 10.dp(), 0, 4.dp())
            isChecked = cfg.localHeartFallbackEnabled
        }
        container.addView(swHeartFallback)

        val etHeartKeywords = styledEditText("可愛い,好き,えっち,触って...", multiLine = true, minLinesCount = 2).apply {
            setText(cfg.localHeartKeywords)
        }
        container.addView(etHeartKeywords)

        var currentPresetId = cfg.activePresetId

        fun persistCurrentPresetEdits() {
            val presets = ChatGeminiVoiceManager.loadPresets(this)
            val target = presets.firstOrNull { it.id == currentPresetId } ?: return
            ChatGeminiVoiceManager.updatePreset(
                this,
                target.copy(
                    systemInstruction = etSystemInst.text?.toString().orEmpty(),
                    examplesText = etExamples.text?.toString().orEmpty(),
                    enableRichMarkup = swRichMarkup.isChecked
                )
            )
        }

        var rebuildVoiceUi: (() -> Unit)? = null
        rebuildVoiceUi = {
            modeRow.removeAllViews()
            for (m in ChatGeminiVoiceManager.VoiceMode.entries) {
                val sel = m == cfg.mode
                val chip = TextView(md3Context).apply {
                    text = m.label
                    textSize = 12f
                    setTextColor(if (sel) Color.WHITE else Color.parseColor("#CAC4D0"))
                    setTypeface(null, if (sel) Typeface.BOLD else Typeface.NORMAL)
                    setPadding(11.dp(), 7.dp(), 11.dp(), 7.dp())
                    background = GradientDrawable().apply {
                        cornerRadius = 14.dp().toFloat()
                        setColor(if (sel) Color.parseColor("#FA2D48") else Color.parseColor("#2A2A32"))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = 8.dp() }
                    setOnClickListener {
                        cfg = cfg.copy(mode = m)
                        rebuildVoiceUi?.invoke()
                    }
                }
                modeRow.addView(chip)
            }
            tvModeDesc.text = cfg.mode.desc

            modelChipRow.removeAllViews()
            val quickModels = listOf(
                ChatGeminiVoiceManager.DEFAULT_STYLE_MODEL to "3.5 Flash-Lite（最速・最安）",
                ChatGeminiVoiceManager.ALT_STYLE_MODEL to "3.8 Flash（高精度）",
                "gemini-4-hydrogen" to "4 Hydrogen（最新Gemini 4）"
            )
            val currentModelStr = etStyleModel.text?.toString()?.trim().orEmpty()
            for ((modelId, label) in quickModels) {
                val sel = currentModelStr == modelId
                val chip = TextView(md3Context).apply {
                    text = label
                    textSize = 11.5f
                    setTextColor(if (sel) Color.WHITE else Color.parseColor("#CAC4D0"))
                    setPadding(10.dp(), 6.dp(), 10.dp(), 6.dp())
                    background = GradientDrawable().apply {
                        cornerRadius = 12.dp().toFloat()
                        setColor(if (sel) Color.parseColor("#6B4EFF") else Color.parseColor("#2A2A32"))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = 8.dp() }
                    setOnClickListener {
                        etStyleModel.setText(modelId)
                        rebuildVoiceUi?.invoke()
                    }
                }
                modelChipRow.addView(chip)
            }

            val presets = ChatGeminiVoiceManager.loadPresets(this)
            val active = presets.firstOrNull { it.id == currentPresetId } ?: presets.first()
            currentPresetId = active.id
            cfg = cfg.copy(activePresetId = active.id)

            presetChipRow.removeAllViews()
            for (p in presets) {
                val sel = p.id == active.id
                val chip = TextView(md3Context).apply {
                    text = p.name
                    textSize = 12f
                    setTextColor(if (sel) Color.WHITE else Color.parseColor("#CAC4D0"))
                    setTypeface(null, if (sel) Typeface.BOLD else Typeface.NORMAL)
                    setPadding(11.dp(), 7.dp(), 11.dp(), 7.dp())
                    background = GradientDrawable().apply {
                        cornerRadius = 14.dp().toFloat()
                        setColor(if (sel) Color.parseColor("#FA2D48") else Color.parseColor("#2A2A32"))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = 8.dp() }
                    setOnClickListener {
                        persistCurrentPresetEdits()
                        currentPresetId = p.id
                        cfg = cfg.copy(activePresetId = p.id)
                        rebuildVoiceUi?.invoke()
                    }
                }
                presetChipRow.addView(chip)
            }

            presetActionRow.removeAllViews()
            presetActionRow.addView(miniBtn("＋ 追加") {
                persistCurrentPresetEdits()
                val input = EditText(md3Context).apply {
                    hint = "例: ツンデレ照れ隠し"
                    setTextColor(Color.WHITE)
                    setHintTextColor(Color.parseColor("#888896"))
                }
                ApplePopupAlertDialogBuilder(md3Context)
                    .setTitle("スタイルプリセットを追加")
                    .setView(input)
                    .setPositiveButton("追加") { _, _ ->
                        val created = ChatGeminiVoiceManager.addPreset(this, input.text.toString())
                        currentPresetId = created.id
                        cfg = cfg.copy(activePresetId = created.id)
                        rebuildVoiceUi?.invoke()
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            })
            presetActionRow.addView(miniBtn("名前変更") {
                persistCurrentPresetEdits()
                val input = EditText(md3Context).apply {
                    setText(active.name)
                    setTextColor(Color.WHITE)
                }
                ApplePopupAlertDialogBuilder(md3Context)
                    .setTitle("プリセット名を変更")
                    .setView(input)
                    .setPositiveButton("保存") { _, _ ->
                        val nn = input.text.toString().trim()
                        if (nn.isNotEmpty()) {
                            ChatGeminiVoiceManager.updatePreset(this, active.copy(name = nn))
                            rebuildVoiceUi?.invoke()
                        }
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            })
            if (presets.size > 1) {
                presetActionRow.addView(miniBtn("削除") {
                    ChatGeminiVoiceManager.deletePreset(this, active.id)
                    currentPresetId = ChatGeminiVoiceManager.loadPresets(this).first().id
                    cfg = cfg.copy(activePresetId = currentPresetId)
                    rebuildVoiceUi?.invoke()
                })
            }

            swRichMarkup.isChecked = active.enableRichMarkup
            etSystemInst.setText(active.systemInstruction)
            etExamples.setText(active.examplesText)
        }

        rebuildVoiceUi.invoke()

        ApplePopupAlertDialogBuilder(md3Context)
            .setTitle("Gemini 音声入力設定")
            .setView(rootScroll)
            .setPositiveButton("保存") { _, _ ->
                persistCurrentPresetEdits()
                val updatedCfg = cfg.copy(
                    apiKey = etApiKey.text?.toString().orEmpty().trim(),
                    styleModel = etStyleModel.text?.toString().orEmpty().trim()
                        .ifBlank { ChatGeminiVoiceManager.DEFAULT_STYLE_MODEL },
                    autoSend = swAutoSend.isChecked,
                    localHeartFallbackEnabled = swHeartFallback.isChecked,
                    localHeartKeywords = etHeartKeywords.text?.toString().orEmpty(),
                    customVocabulary = etVocab.text?.toString().orEmpty(),
                    activePresetId = currentPresetId,
                    silenceAutoStopEnabled = swSilenceAutoStop.isChecked,
                    silenceTimeoutSec = etSilenceSec.text?.toString()?.trim()?.toIntOrNull()
                        ?.coerceIn(3, 30) ?: ChatGeminiVoiceManager.DEFAULT_SILENCE_TIMEOUT_SEC,
                    maxRecordSec = etMaxRecordSec.text?.toString()?.trim()?.toIntOrNull()
                        ?.coerceIn(15, 180) ?: ChatGeminiVoiceManager.DEFAULT_MAX_RECORD_SEC
                )
                ChatGeminiVoiceManager.saveConfig(this, updatedCfg)
                Toast.makeText(this, "Gemini 音声入力設定を保存しました。", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }


    private fun showSessionSelectionDialog() {
        val allSessions = ChatSessionManager.getAllSessions(this)
        val savedSessions = allSessions.filter { !it.second.startsWith("⏳ ") }.toMutableList()
        
        if (savedSessions.isEmpty()) {
            ApplePopupAlertDialogBuilder(md3Context)
                .setTitle("保存されたチャットはまだありません")
                .setMessage("名前付きの通常チャットはまだありませんが、いまの会話をワンタップで「🎬 神回リプレイ」に保存して、演出つきで何度でも無料で再生できます！")
                .setPositiveButton("🎬 神回リプレイを開く") { _, _ -> showReplayTheaterDialog() }
                .setNegativeButton("閉じる", null)
                .show()
            return
        }

        val rv = RecyclerView(md3Context).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 800)
            layoutManager = LinearLayoutManager(this@ChatOverlayActivity)
        }

        val dialog = ApplePopupAlertDialogBuilder(md3Context)
            .setTitle("どのチャットを呼び出す？")
            .setView(rv)
            .setNeutralButton("🎬 神回リプレイ") { _, _ -> showReplayTheaterDialog() }
            .setNegativeButton("キャンセル", null)
            .create()

        val sessionAdapter = ChatSessionAdapter(
            savedSessions,
            onSelect = { id, name ->
                showSessionPreviewDialog(id, name, dialog)
            },
            onMenuClick = { id, name, anchor ->
                showSessionContextMenu(id, name, anchor, dialog) {
                    dialog.dismiss()
                    showSessionSelectionDialog()
                }
            }
        )
        rv.adapter = sessionAdapter
        dialog.show()
    }

    private fun showSessionPreviewDialog(sessionId: String, sessionName: String, parentDialog: AlertDialog) {
        val previewTree = ChatSessionManager.loadSessionData(this, sessionId)
        
        val path = mutableListOf<ChatNode>()
        var trace = previewTree.currentNodeId
        while (trace != null) {
            val node = previewTree.nodes[trace]
            if (node != null) {
                path.add(0, node)
                trace = node.parentId
            } else break
        }
        
        val recentMessages = path.takeLast(10)
        val previewText = StringBuilder()
        if (recentMessages.isEmpty()) {
            previewText.append("メッセージはありません。")
        } else {
            recentMessages.forEach { msg ->
                val speaker = if (msg.isUser) "あなた" else "AI"
                previewText.append("[$speaker]\n${msg.text}\n\n")
            }
        }
        
        val dialog = ApplePopupAlertDialogBuilder(md3Context).create()
        
        val dialogView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 64, 64, 64)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#141418"))
                setStroke(3, android.graphics.Color.parseColor("#49454F"))
                cornerRadius = 48f
            }
            
            addView(TextView(this@ChatOverlayActivity).apply {
                text = "PREVIEW: $sessionName"
                setTextColor(android.graphics.Color.parseColor("#FA2D48"))
                textSize = 14f
                letterSpacing = 0.1f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setPadding(0, 0, 0, 24)
            })
            
            val scrollView = ScrollView(this@ChatOverlayActivity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (resources.displayMetrics.density * 250).toInt()
                )
            }
            val tvPreview = TextView(this@ChatOverlayActivity).apply {
                text = previewText.toString().trim()
                setTextColor(android.graphics.Color.parseColor("#E6E1E5"))
                textSize = 13f
            }
            scrollView.addView(tvPreview)
            addView(scrollView)
            
            addView(View(this@ChatOverlayActivity).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 2).apply {
                    setMargins(0, 32, 0, 32)
                }
                setBackgroundColor(android.graphics.Color.parseColor("#1C1C1E"))
            })
            
            val btnLayout = LinearLayout(this@ChatOverlayActivity).apply {
                orientation = LinearLayout.VERTICAL
                
                val btnLinkSingle = TextView(this@ChatOverlayActivity).apply {
                    text = "この画像だけに結びつける"
                    setTextColor(android.graphics.Color.WHITE)
                    setPadding(32, 24, 32, 24)
                    gravity = android.view.Gravity.CENTER
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(android.graphics.Color.parseColor("#141418"))
                        setStroke(2, android.graphics.Color.parseColor("#FA2D48"))
                        cornerRadius = 16f
                    }
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setOnClickListener {
                        bindChatToImage(currentImageEntry, sessionId)
                        DataManager.saveData(this@ChatOverlayActivity, createBackup = false)
                        loadCurrentSession()
                        dialog.dismiss()
                        parentDialog.dismiss()
                        Toast.makeText(this@ChatOverlayActivity, "この画像にセッションを紐付けました。", Toast.LENGTH_SHORT).show()
                    }
                }
                
                val btnLinkSet = TextView(this@ChatOverlayActivity).apply {
                    text = "今のセット全体に結びつける"
                    setTextColor(android.graphics.Color.BLACK)
                    setPadding(32, 24, 32, 24)
                    gravity = android.view.Gravity.CENTER
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(android.graphics.Color.parseColor("#6750A4"))
                        cornerRadius = 16f
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        setMargins(0, 16, 0, 16)
                    }
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setOnClickListener {
                        linkSessionToSet(sessionId)
                        dialog.dismiss()
                        parentDialog.dismiss()
                        Toast.makeText(this@ChatOverlayActivity, "アルバム内の全画像にセッションを紐付けました。", Toast.LENGTH_SHORT).show()
                    }
                }

                val btnDelete = TextView(this@ChatOverlayActivity).apply {
                    text = "このチャットを削除する"
                    setTextColor(android.graphics.Color.parseColor("#F2B8B5")) 
                    setPadding(32, 24, 32, 24)
                    gravity = android.view.Gravity.CENTER
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(android.graphics.Color.parseColor("#1C1C1E"))
                        setStroke(2, android.graphics.Color.parseColor("#F2B8B5"))
                        cornerRadius = 16f
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        setMargins(0, 0, 0, 16)
                    }
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setOnClickListener {
                        ApplePopupAlertDialogBuilder(md3Context)
                            .setTitle("最終確認")
                            .setMessage("『$sessionName』を完全に削除してもいい？\n結びついている画像の履歴も消えてしまうわ。")
                            .setPositiveButton("削除する") { _, _ ->
                                ChatSessionManager.deleteSession(this@ChatOverlayActivity, sessionId)
                                Toast.makeText(this@ChatOverlayActivity, "セッションを削除しました。", Toast.LENGTH_SHORT).show()
                                dialog.dismiss()
                                parentDialog.dismiss()
                                
                                if (currentChatId == sessionId) {
                                    bindChatToImage(currentImageEntry, null)
                                    DataManager.saveData(this@ChatOverlayActivity, createBackup = false)
                                    loadCurrentSession()
                                }
                                
                                showSessionSelectionDialog()
                            }
                            .setNegativeButton("やめる", null)
                            .show()
                    }
                }

                val btnCancel = TextView(this@ChatOverlayActivity).apply {
                    text = "キャンセル"
                    setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
                    setPadding(32, 24, 32, 24)
                    gravity = android.view.Gravity.CENTER
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setOnClickListener { dialog.dismiss() }
                }
                
                addView(btnLinkSet)
                addView(btnLinkSingle)
                addView(btnDelete)
                addView(btnCancel)
            }
            addView(btnLayout)
        }
        
        dialog.setView(dialogView)
        dialog.show()
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.9).toInt(),
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun linkSessionToSet(sessionId: String) {
        replySessionPinned = null
        val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val activeSetName = settingsPrefs.getString("active_album_name_chat", null)
            ?: settingsPrefs.getString("active_album_name", null)
            ?: return
        val set = DataManager.imageSetList.find { it.name == activeSetName } ?: return
        
        val images = set.filterImages(DataManager.allImages)
        images.forEach { it.linkedChatId = sessionId }
        
        DataManager.saveData(this)
        loadCurrentSession()
    }

    private fun showSessionContextMenu(sessionId: String, currentName: String, anchor: View, parentDialog: AlertDialog, onUpdate: () -> Unit) {
        ApplePopupAlertDialogBuilder(md3Context)
            .setTitle(currentName)
            .setItems(arrayOf("名前を変更", "このチャットを削除")) { _, which ->
                when (which) {
                    0 -> showRenameInputDialog(sessionId, currentName, onUpdate)
                    1 -> ApplePopupAlertDialogBuilder(md3Context)
                        .setTitle("削除の確認")
                        .setMessage("『$currentName』を削除しますか？この操作は取り消せません。")
                        .setPositiveButton("削除") { _, _ ->
                            ChatSessionManager.deleteSession(this, sessionId)
                            Toast.makeText(this, "削除しました。", Toast.LENGTH_SHORT).show()
                            onUpdate()
                        }
                        .setNegativeButton("キャンセル", null)
                        .show()
                }
            }
            .show()
    }

    private fun showRenameInputDialog(sessionId: String, currentName: String, onUpdate: () -> Unit) {
        val input = EditText(md3Context).apply {
            setText(currentName)
        }
        ApplePopupAlertDialogBuilder(md3Context)
            .setTitle("セッション名の変更")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotEmpty()) {
                    ChatSessionManager.renameSession(this, sessionId, newName)
                    Toast.makeText(this, "名称を変更しました。", Toast.LENGTH_SHORT).show()
                    onUpdate()
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun sendSuggestedMessage(text: String) {
        submitOutgoingUserMessage(text)
    }

    /** パチンコUI装備時に選択肢A（💖 ラブラブ・甘々ガチャ枠）を押した際の抽選＋送信 */
    private fun triggerChoiceAPachinkoAffectionateSend(text: String) {
        triggerRoutePachinkoGachaAndSend(text, PachinkoSGamePolicy.Route.AFFECTIONATE)
    }

    /** パチンコUI装備時に選択肢B（🔥 独占欲・束縛ガチャ枠）を押した際の抽選＋送信 */
    private fun triggerChoiceBPachinkoGachaAndSend(text: String) {
        triggerRoutePachinkoGachaAndSend(text, PachinkoSGamePolicy.Route.POSSESSIVE)
    }

    /** パチンコUI装備時に選択肢C（👑 ドSガチャ枠／Lv.3完走後は🌙ピロートーク枠）を押した際の送信 */
    private fun triggerChoiceCPachinkoGachaAndSend(text: String) {
        if (text.isBlank()) return
        val isPachinko = ChatRichTextFormatter.currentPreset(this) == ChatRichTextFormatter.Preset.PACHINKO_FEVER
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val config = PachinkoSGamePolicy.loadConfig(prefs)
        if (isPachinko && config.enabled) {
            if (currentChatId == null) {
                createNewSessionFromTags(isAutoGenerated = true)
            }
            val scopeKey = currentPachinkoScopeKey()
            val state = PachinkoSGamePolicy.loadState(prefs, scopeKey)
            if (state.hasCompletedLv3Climax) {
                // Lv.3クライマックス完結済みのセッションでは抽選を行わず、ピロートーク（振り返り）として直接送信（特別演出として封印シール適用）
                PachinkoSGamePolicy.markPillowTalkEntered(prefs, scopeKey)
                updatePachinkoRushBadge()
                val targetCharsPillow = PachinkoSGamePolicy.resolveTargetCharsForState(
                    config = config,
                    isLotteryAttempt = false,
                    isHitOrRush = true
                )
                submitOutgoingUserMessage(
                    text,
                    extraTurnDirective = config.postLv3AftercareDirective,
                    allowMazoAddress = true,
                    allowPachinkoSeal = true,
                    targetReplyCharsOverride = targetCharsPillow
                )
                return
            }
        }
        triggerRoutePachinkoGachaAndSend(text, PachinkoSGamePolicy.Route.SADISTIC)
    }

    private fun triggerRoutePachinkoGachaAndSend(text: String, route: PachinkoSGamePolicy.Route) {
        if (text.isBlank()) return
        val isPachinko = ChatRichTextFormatter.currentPreset(this) == ChatRichTextFormatter.Preset.PACHINKO_FEVER
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val config = PachinkoSGamePolicy.loadConfig(prefs)
        if (!isPachinko || !config.enabled) {
            submitOutgoingUserMessage(text)
            return
        }
        if (currentChatId == null) {
            createNewSessionFromTags(isAutoGenerated = true)
        }
        val scopeKey = currentPachinkoScopeKey()
        if (PachinkoSGamePolicy.isRouteOnCooldown(prefs, route, scopeKey)) {
            Toast.makeText(
                this,
                "RUSH終了直後のため、この抽選はあと1ターン待機してください（別枠または手入力で進行できます）",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val result = PachinkoSGamePolicy.rollForRoute(prefs, route, scopeKey = scopeKey)
        ensurePachinkoOverlays()
        triggerPachinkoHaptics(false)
        pachinkoSGachaView?.play(result) { isHit ->
            triggerPachinkoHaptics(isHit)
            if (isHit) {
                pachinkoRushCount = (pachinkoRushCount + 1).coerceAtLeast(1)
            }
            updatePachinkoRushBadge()
        }
        val allowMazo = route == PachinkoSGamePolicy.Route.SADISTIC && result.isHit
        val allowSeal = result.isHit
        val targetCharsLottery = PachinkoSGamePolicy.resolveTargetCharsForState(
            config = config,
            isLotteryAttempt = true,
            isHitOrRush = result.isHit
        )
        // ガチャ演出を再生しつつ、裏でAI返信の生成を即座にスタートして待ち時間を短縮
        submitOutgoingUserMessage(
            text,
            extraTurnDirective = result.directiveForThisTurn,
            allowMazoAddress = allowMazo,
            allowPachinkoSeal = allowSeal,
            targetReplyCharsOverride = targetCharsLottery,
            pachinkoRollJson = ChatReplayManager.serializeRollResult(result)
        )
    }

    /** サジェストだけを作り直す。会話履歴を渡し、返信本文は触らない。 */
    private fun retrySuggestions(node: ChatNode, isAutoRetry: Boolean = false) {
        if (adapter.retryingSuggestionNodeId != null) {
            return
        }
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (isAutoRetry) {
            Toast.makeText(
                this,
                "サジェスト未生成のため ${ChatSuggestionRetry.formatRetryModelSummary(prefs)} で自動生成中…",
                Toast.LENGTH_SHORT
            ).show()
        }
        val history = ChatGenerationManager.recentHistory(chatTree, node.id)
        val baseRules = ChatInstructionPolicy.generationSuggestRules(
            prefs.getString(ChatInstructionPolicy.SUGGEST_KEY, null),
            prefs.getString("chat_suggest_custom_instructions", "") ?: ""
        )
        val isPachinko = ChatRichTextFormatter.currentPreset(this) == ChatRichTextFormatter.Preset.PACHINKO_FEVER
        val sConfig = PachinkoSGamePolicy.loadConfig(prefs)
        val rules = if (isPachinko && sConfig.enabled) {
            "$baseRules\n\n${PachinkoSGamePolicy.effectiveSuggestRule(sConfig, PachinkoSGamePolicy.loadState(prefs, currentPachinkoScopeKey()))}"
        } else {
            baseRules
        }
        val systemPrompt = ChatInstructionPolicy.roleText(prefs.getString(ChatInstructionPolicy.ROLE_KEY, null)) +
            "\n" + getUserPersonaPrompt()

        adapter.retryingSuggestionNodeId = node.id
        adapter.retryingSuggestionStatus = null
        refreshSuggestionRow(node.id)

        coroutineScope.launch {
            try {
                val raw = ChatSuggestionRetry.generate(
                    context = this@ChatOverlayActivity,
                    systemPrompt = systemPrompt,
                    history = history,
                    rules = rules,
                    onRetryProgress = { reason, nextAttempt, maxRetries ->
                        runOnUiThread {
                            if (adapter.retryingSuggestionNodeId == node.id) {
                                adapter.retryingSuggestionStatus = "$reason のため自動再試行中 ($nextAttempt/$maxRetries)…"
                                refreshSuggestionRow(node.id)
                            }
                        }
                    }
                )
                updateCounter()
                val parsed = ChatSuggestionRetry.parse(raw)
                if (parsed != null) {
                    node.suggestionA = parsed.suggestionA
                    node.suggestionB = parsed.suggestionB
                    node.suggestionC = parsed.suggestionC
                    currentChatId?.let { ChatSessionManager.saveSessionData(this@ChatOverlayActivity, it, chatTree) }
                } else {
                    val retryId = ChatSuggestionRetry.getRetryModelId(prefs)
                    val reason = ChatSuggestionRetry.lastFailureReason?.takeIf { it.isNotBlank() }
                    val baseFailMsg = if (retryId.isNotEmpty()) {
                        "${ChatSuggestionUiPolicy.FAILED_TOAST}（${ChatSuggestionRetry.formatRetryModelSummary(prefs)}）"
                    } else {
                        ChatSuggestionUiPolicy.FAILED_TOAST
                    }
                    val failMsg = if (reason != null) "$baseFailMsg（$reason）" else baseFailMsg
                    Toast.makeText(this@ChatOverlayActivity, failMsg, Toast.LENGTH_LONG).show()
                }
            } finally {
                adapter.retryingSuggestionNodeId = null
                adapter.retryingSuggestionStatus = null
                refreshSuggestionRow(node.id)
            }
        }
    }

    private fun refreshSuggestionRow(nodeId: String) {
        val index = displayMessages.indexOfLast { it.node.id == nodeId }
        if (index >= 0) {
            adapter.notifyItemChanged(index)
        }
    }

    private fun submitOutgoingUserMessage(
        text: String,
        extraTurnDirective: String? = null,
        allowMazoAddress: Boolean? = null,
        allowPachinkoSeal: Boolean? = null,
        targetReplyCharsOverride: Int? = null,
        pachinkoRollJson: String? = null
    ) {
        if (text.isEmpty()) return
        cancelFirstLine()

        hideKeyboard()
        if (findViewById<View>(R.id.extra_menu_scroll).visibility == View.VISIBLE) {
            toggleExtraMenu()
        }
        if (currentChatId == null) {
            createNewSessionFromTags(isAutoGenerated = true)
        }
        val scopeKey = currentPachinkoScopeKey()
        val prefsForSend = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val isPachinkoSend = ChatRichTextFormatter.currentPreset(this) == ChatRichTextFormatter.Preset.PACHINKO_FEVER
        val sConfigSend = PachinkoSGamePolicy.loadConfig(prefsForSend)
        val preStateSend = if (isPachinkoSend && sConfigSend.enabled) {
            PachinkoSGamePolicy.loadState(prefsForSend, scopeKey)
        } else {
            null
        }
        var resolvedAllowMazo = allowMazoAddress ?: false
        val resolvedAllowSeal = allowPachinkoSeal ?: if (isPachinkoSend && sConfigSend.enabled) {
            preStateSend?.isInRush == true
        } else {
            true
        }
        val resolvedDirective = extraTurnDirective ?: run {
            if (isPachinkoSend) {
                if (preStateSend?.isInRouteRush(PachinkoSGamePolicy.Route.SADISTIC) == true) {
                    resolvedAllowMazo = true
                }
                val dir = PachinkoSGamePolicy.consumeOngoingRushDirective(prefsForSend, scopeKey)
                updatePachinkoRushBadge()
                dir
            } else {
                ""
            }
        }
        val validParentId = chatTree.currentNodeId?.takeIf { chatTree.nodes.containsKey(it) }
        val newNode = ChatNode(text = text, isUser = true, parentId = validParentId)
        addNodeToTree(newNode)
        val resolvedTargetChars = targetReplyCharsOverride ?: if (isPachinkoSend && sConfigSend.enabled) {
            PachinkoSGamePolicy.resolveTargetCharsForState(
                config = sConfigSend,
                isLotteryAttempt = false,
                isHitOrRush = preStateSend?.isInRush == true
            )
        } else {
            null
        }
        sendToLlm(
            newNode,
            recyclerView,
            resolvedDirective,
            allowMazoAddress = resolvedAllowMazo,
            allowPachinkoSeal = resolvedAllowSeal,
            targetReplyCharsOverride = resolvedTargetChars,
            pachinkoRollJson = pachinkoRollJson
        )
        chatInput.text.clear()
    }

    private fun sendToLlm(
        userNode: ChatNode,
        recyclerView: RecyclerView,
        extraTurnDirective: String = "",
        allowMazoAddress: Boolean = false,
        allowPachinkoSeal: Boolean = true,
        targetReplyCharsOverride: Int? = null,
        pachinkoRollJson: String? = null
    ) {
        val aiNode = ChatNode(
            text = ChatPendingBubble.text(0),
            isUser = false,
            parentId = userNode.id,
            allowPachinkoSeal = allowPachinkoSeal,
            pachinkoRollJson = pachinkoRollJson
        )
        addNodeToTree(aiNode)
        chatStick.stickForNewContent()
        scrollChatToBottom(force = true)

        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val engine = prefs.getString("chat_llm_engine", "CLOUD") ?: "CLOUD"

        val (systemPrompt, combinedTurnDirective) = buildKvOptimizedSystemAndTurnDirectives(
            prefs = prefs,
            allowPachinkoSeal = allowPachinkoSeal,
            allowMazoAddress = allowMazoAddress,
            baseExtraTurnDirective = extraTurnDirective
        )

        val sessionId = currentChatId ?: ""
        ChatGenerationManager.startGeneration(
            this,
            engine,
            sessionId,
            systemPrompt,
            chatTree,
            userNode,
            aiNode,
            currentImageEntry?.uri?.toString(),
            extraTurnDirective = combinedTurnDirective,
            targetReplyCharsOverride = targetReplyCharsOverride
        )
        updateSendButtonForGeneration()
    }

    /**
     * KVプレフィックスキャッシュを最大限ヒットさせるため、
     * 1) systemPrompt にはセッション中ずっと変化しない静的ブロック（基本ロール→ユーザーペルソナ→画像・タグ→固定マークアップ→固定UI演出→固定サジェスト→記憶）のみを固定順序で配置し、
     * 2) ターンごとに変動する条件付き指示（封印シール可否・激アツクライマックス構成・非演出時のスパイシー/マゾ禁止・Lv.3達成後サジェスト切替・抽選演出）はすべて最新ユーザー発言末尾（extraTurnDirective）へ完全分離する。
     */
    private fun buildKvOptimizedSystemAndTurnDirectives(
        prefs: SharedPreferences,
        allowPachinkoSeal: Boolean,
        allowMazoAddress: Boolean,
        baseExtraTurnDirective: String
    ): Pair<String, String> {
        val isPachinko = ChatRichTextFormatter.currentPreset(this) == ChatRichTextFormatter.Preset.PACHINKO_FEVER
        val sGameConfig = PachinkoSGamePolicy.loadConfig(prefs)
        val sGameState = PachinkoSGamePolicy.loadState(prefs, currentPachinkoScopeKey())
        val isSuggestEnabled = prefs.getBoolean("chat_suggest_reply", true)
        val markupEnabled = ChatRichTextFormatter.isMarkupPromptEnabled(this)

        // 1. 静的 systemPrompt（変わらない要素を先頭から固定順に積む）
        val systemBuilder = StringBuilder()
        systemBuilder.append(ChatInstructionPolicy.roleText(prefs.getString(ChatInstructionPolicy.ROLE_KEY, null)))
        val personaBlock = getUserPersonaPrompt()
        if (personaBlock.isNotBlank()) {
            systemBuilder.append("\n").append(personaBlock)
        }
        val imageTagsBlock = getActiveImageTagsPrompt()
        if (imageTagsBlock.isNotBlank()) {
            systemBuilder.append(imageTagsBlock)
        }
        if (markupEnabled) {
            systemBuilder.append(ChatRichTextFormatter.markupPromptBaseInstruction())
        }
        val uiAddon = ChatRichTextFormatter.driveUiPresetAddonInstruction(this)
        if (uiAddon.isNotBlank()) {
            systemBuilder.append(uiAddon)
        }
        if (isSuggestEnabled) {
            systemBuilder.append("\n\n").append(
                ChatInstructionPolicy.generationSuggestRules(
                    prefs.getString(ChatInstructionPolicy.SUGGEST_KEY, null),
                    prefs.getString("chat_suggest_custom_instructions", "") ?: ""
                )
            )
            if (isPachinko && sGameConfig.enabled) {
                val basePachinkoSuggest = if (sGameConfig.actionTeaserMode) {
                    sGameConfig.actionTeaserSuggestRule
                } else {
                    sGameConfig.choiceCSuggestRule
                }
                if (basePachinkoSuggest.isNotBlank()) {
                    systemBuilder.append("\n\n").append(basePachinkoSuggest)
                }
            }
        }
        // 記憶は会話途中で増える可能性があるため systemPrompt の最後尾に配置（前半のKVキャッシュを維持）
        val memoriesBlock = getMemoriesPrompt()
        if (memoriesBlock.isNotBlank()) {
            systemBuilder.append(memoriesBlock)
        }

        // 2. 毎ターン変動する動的指示（最新ユーザーメッセージ末尾へ分離）
        val turnParts = mutableListOf<String>()
        if (markupEnabled) {
            turnParts.add(ChatRichTextFormatter.sealTurnDirective(allowPachinkoSeal))
        }
        val climaxTurn = ChatRichTextFormatter.pachinkoClimaxTurnDirective(this, allowPachinkoSeal)
        if (climaxTurn.isNotBlank()) {
            turnParts.add(climaxTurn)
        }
        if (isPachinko && sGameConfig.enabled && !allowMazoAddress) {
            val isAffectionateTurn = sGameState.isInRouteRush(PachinkoSGamePolicy.Route.AFFECTIONATE) ||
                baseExtraTurnDirective.contains("甘々RUSH") ||
                baseExtraTurnDirective.contains("甘々アピール")
            if (isAffectionateTurn) {
                if (!baseExtraTurnDirective.contains("純愛ラブラブ・甘々専用ガード")) {
                    turnParts.add(PachinkoSGamePolicy.AFFECTIONATE_PURE_LOVE_GUARD)
                }
            } else if (!sGameState.hasCompletedLv3Climax) {
                turnParts.add(PachinkoSGamePolicy.effectivePreSadisticNoMazoRule(sGameConfig))
            }
        }
        if (isPachinko && sGameConfig.enabled && isSuggestEnabled && sGameState.hasCompletedLv3Climax) {
            val postLv3Suggest = sGameConfig.postLv3SuggestRule.trim()
            if (postLv3Suggest.isNotEmpty()) {
                turnParts.add("■【今回のサジェスト特別上書き（Lv.3達成後）】\n$postLv3Suggest")
            }
        }
        if (baseExtraTurnDirective.isNotBlank()) {
            turnParts.add(baseExtraTurnDirective.trim())
        }

        return systemBuilder.toString().trim() to turnParts.joinToString("\n\n")
    }

    private fun showOpenRouterKeySelector() {
        val entries = OpenRouterManager.getApiKeys(this)
        if (entries.isEmpty()) {
            showOpenRouterKeyManagerDialog()
            return
        }

        val activeKey = OpenRouterManager.getActiveApiKey(this)
        val manualKey = OpenRouterManager.getManualSelectedKey(this)

        val dialog = ApplePopupAlertDialogBuilder(md3Context).create()
        
        val dialogView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 64, 64, 64)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#141418"))
                setStroke(3, android.graphics.Color.parseColor("#49454F")) 
                cornerRadius = 48f
            }
        }

        dialogView.addView(TextView(this).apply {
            text = "SELECT ACCOUNT"
            setTextColor(android.graphics.Color.parseColor("#FA2D48"))
            textSize = 14f
            letterSpacing = 0.2f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, 32)
        })

        entries.forEachIndexed { index, entry ->
            val count = OpenRouterManager.getUsageCount(this, entry.key)
            val max = entry.dailyMax
            val chargedMark = if (entry.charged) " [課金済み]" else ""
            val isManual = (entry.key == manualKey)
            val isActive = (entry.key == activeKey && manualKey == null)

            val btn = Button(this).apply {
                val breakdown = OpenRouterUsageCloudSync.getDeviceBreakdown(this@ChatOverlayActivity, entry.key)
                val breakdownText = if (breakdown.size >= 2) {
                    " · " + breakdown.joinToString(" / ") { (dev, cnt) -> "$dev:$cnt" }
                } else {
                    ""
                }
                var btnText = "${index + 1}. ${entry.label}$chargedMark ($count/$max$breakdownText)"
                if (isManual) btnText = "● $btnText (手動選択中)"
                else if (isActive) btnText = "○ $btnText (自動選択中)"
                text = btnText
                
                setTextColor(if (isManual || isActive) android.graphics.Color.parseColor("#FA2D48") else Color.WHITE)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(if (isManual || isActive) android.graphics.Color.parseColor("#1C1C1E") else android.graphics.Color.parseColor("#1C1C1E"))
                    setStroke(2, if (isManual || isActive) android.graphics.Color.parseColor("#FA2D48") else android.graphics.Color.TRANSPARENT)
                    cornerRadius = 24f
                }
                
                val params = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                params.bottomMargin = 16
                layoutParams = params
                
                setOnClickListener {
                    if (count >= max) {
                        Toast.makeText(this@ChatOverlayActivity, "そのアカウントは使い切ってるわよ！別のを選んでね。", Toast.LENGTH_SHORT).show()
                    } else {
                        OpenRouterManager.setManualSelectedKey(this@ChatOverlayActivity, entry.key)
                        updateCounter()
                        dialog.dismiss()
                        Toast.makeText(this@ChatOverlayActivity, "アカウント『${entry.label}』に切り替えたわよ！☆", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            dialogView.addView(btn)
        }

        dialogView.addView(View(this).apply { 
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 32) 
        })

        val btnAuto = Button(this).apply {
            text = "自動ローテーションに戻す"
            setTextColor(Color.WHITE)
            background = ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                OpenRouterManager.setManualSelectedKey(this@ChatOverlayActivity, null)
                updateCounter()
                dialog.dismiss()
                Toast.makeText(this@ChatOverlayActivity, "自動ローテーションに戻したわ！", Toast.LENGTH_SHORT).show()
            }
        }
        dialogView.addView(btnAuto)

        val btnManage = Button(this).apply {
            text = "管理画面を開く"
            setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
            background = ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            params.topMargin = 16
            layoutParams = params
            setOnClickListener {
                dialog.dismiss()
                showOpenRouterKeyManagerDialog()
            }
        }
        dialogView.addView(btnManage)

        dialog.setView(dialogView)
        dialog.show()
    }

    private fun showOpenRouterKeyManagerDialog() {
        val entries = OpenRouterManager.getApiKeys(this)
        val dialog = ApplePopupAlertDialogBuilder(md3Context).create()
        
        val dialogView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 64, 64, 64)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#141418"))
                setStroke(3, android.graphics.Color.parseColor("#49454F")) 
                cornerRadius = 48f
            }
        }

        dialogView.addView(TextView(this).apply {
            text = "OPENROUTER API KEYS"
            setTextColor(android.graphics.Color.parseColor("#FA2D48"))
            textSize = 14f
            letterSpacing = 0.2f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, 16)
        })

        dialogView.addView(TextView(this).apply {
            text = "ドラッグして優先順位を変更できるわよ！"
            setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
            textSize = 10f
            setPadding(0, 0, 0, 32)
        })

        val rvKeys = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@ChatOverlayActivity)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0, 1f
            )
        }

        var orderAdapter: ApiKeyOrderAdapter? = null
        val touchHelper = ItemTouchHelper(object : ItemTouchHelper.Callback() {
            override fun getMovementFlags(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int {
                return makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0)
            }
            override fun onMove(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                val list = OpenRouterManager.getApiKeys(this@ChatOverlayActivity).toMutableList()
                val from = viewHolder.adapterPosition
                val to = target.adapterPosition
                val moved = list.removeAt(from)
                list.add(to, moved)
                OpenRouterManager.saveApiKeys(this@ChatOverlayActivity, list)
                orderAdapter?.moveItem(from, to)
                return true
            }
            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
            override fun isLongPressDragEnabled(): Boolean = false 
            
            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                    viewHolder?.itemView?.alpha = 0.7f
                    viewHolder?.itemView?.scaleX = 1.02f
                    viewHolder?.itemView?.scaleY = 1.02f
                }
                super.onSelectedChanged(viewHolder, actionState)
            }
            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                viewHolder.itemView.alpha = 1.0f
                viewHolder.itemView.scaleX = 1.0f
                viewHolder.itemView.scaleY = 1.0f
                updateCounter()
            }
        })

        orderAdapter = ApiKeyOrderAdapter(
            entries.toMutableList(), 
            this,
            onStartDrag = { vh -> touchHelper.startDrag(vh) },
            onItemClick = { pos -> 
                val currentEntries = OpenRouterManager.getApiKeys(this)
                showEditLabelDialog(currentEntries[pos], pos) {
                    showOpenRouterKeyManagerDialog()
                    dialog.dismiss()
                }
            },
            onDelete = { pos ->
                val list = OpenRouterManager.getApiKeys(this).toMutableList()
                list.removeAt(pos)
                OpenRouterManager.saveApiKeys(this@ChatOverlayActivity, list)
                showOpenRouterKeyManagerDialog()
                dialog.dismiss()
                updateCounter()
            }
        )
        rvKeys.adapter = orderAdapter
        touchHelper.attachToRecyclerView(rvKeys)
        dialogView.addView(rvKeys)

        val btnAdd = Button(this).apply {
            text = "+ 新しいアカウントを追加"
            setTextColor(Color.WHITE)
            background = ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            params.topMargin = 32
            layoutParams = params
            setOnClickListener {
                val container = LinearLayout(this@ChatOverlayActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(48, 32, 48, 32)
                }
                val inputLabel = EditText(this@ChatOverlayActivity).apply {
                    hint = "アカウント名 (例: メイン)"
                    setTextColor(Color.WHITE)
                    setHintTextColor(Color.GRAY)
                }
                val inputKey = EditText(this@ChatOverlayActivity).apply {
                    hint = "APIキー (sk-or-v1-...)"
                    setTextColor(Color.WHITE)
                    setHintTextColor(Color.GRAY)
                }
                container.addView(inputLabel)
                container.addView(inputKey)

                ApplePopupAlertDialogBuilder(md3Context)
                    .setTitle("アカウントの追加")
                    .setView(container)
                    .setPositiveButton("追加") { _, _ ->
                        val newLabel = inputLabel.text.toString().trim().ifEmpty { "Account #${entries.size + 1}" }
                        val newKey = inputKey.text.toString().trim()
                        if (newKey.isNotEmpty()) {
                            val list = OpenRouterManager.getApiKeys(this@ChatOverlayActivity).toMutableList()
                            list.add(OpenRouterManager.ApiKeyEntry(newKey, newLabel))
                            OpenRouterManager.saveApiKeys(this@ChatOverlayActivity, list)
                            
                            showOpenRouterKeyManagerDialog() 
                            dialog.dismiss()
                            
                            updateCounter()
                        }
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            }
        }
        dialogView.addView(btnAdd)

        val btnDone = Button(this).apply {
            text = "完了"
            setTextColor(android.graphics.Color.parseColor("#FA2D48"))
            background = ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            params.topMargin = 16
            layoutParams = params
            setOnClickListener { dialog.dismiss() }
        }
        dialogView.addView(btnDone)

        dialog.setView(dialogView)
        dialog.show()
    }

    private fun showEditLabelDialog(entry: OpenRouterManager.ApiKeyEntry, position: Int, onComplete: () -> Unit) {
        val density = resources.displayMetrics.density
        val dp24 = (24 * density).toInt()
        val dp16 = (16 * density).toInt()
        val dp12 = (12 * density).toInt()
        val dp48 = (48 * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp24, dp24, dp24, dp24)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#141418"))
                setStroke(2, android.graphics.Color.parseColor("#49454F"))
                cornerRadius = 48f
            }
        }

        // 最上部: 課金済みアカウントかどうかのトグル＋クレジット残高表示
        val switchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val chargedTitle = TextView(this).apply {
            text = "CHARGED (課金済みアカウント)"
            setTextColor(android.graphics.Color.parseColor("#FA2D48"))
            textSize = 11f
            letterSpacing = 0.1f
            setTypeface(null, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        val swCharged = SwitchCompat(this).apply { isChecked = entry.charged }
        switchRow.addView(chargedTitle)
        switchRow.addView(swCharged)
        container.addView(switchRow)

        val tvBalance = TextView(this).apply {
            visibility = View.GONE
            setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
            textSize = 12f
            setPadding(dp12, dp12, 0, dp12)
        }
        container.addView(tvBalance)

        val inputLabel = EditText(this).apply {
            setText(entry.label)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            hint = "Account Name"
            background = ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
            setPadding(dp16, dp12, dp16, dp12)
            minHeight = dp48
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val inputApiKey = EditText(this).apply {
            setText(entry.key)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            hint = "sk-or-v1-..."
            background = ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
            setPadding(dp16, dp12, dp16, dp12)
            minHeight = dp48
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val currentCount = OpenRouterManager.getUsageCount(this, entry.key)
        val inputCount = EditText(this).apply {
            setText(currentCount.toString())
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            hint = "0 - max"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            background = ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
            setPadding(dp16, dp12, dp16, dp12)
            minHeight = dp48
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val inputMax = EditText(this).apply {
            setText(entry.dailyMax.toString())
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            hint = "Default 50, Charged 1000"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            background = ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
            setPadding(dp16, dp12, dp16, dp12)
            minHeight = dp48
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        fun addLabel(text: String) {
            container.addView(TextView(this).apply {
                this.text = text
                setTextColor(android.graphics.Color.parseColor("#FA2D48"))
                textSize = 11f
                letterSpacing = 0.1f
                setPadding(dp12, 0, 0, dp12 / 2)
            })
        }

        addLabel("ACCOUNT LABEL")
        container.addView(inputLabel)

        container.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp16) })

        addLabel("API KEY")
        container.addView(inputApiKey)

        container.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp16) })

        addLabel("DAILY USAGE COUNT")
        container.addView(inputCount)

        container.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp16) })

        addLabel("DAILY USAGE MAX")
        container.addView(inputMax)

        val scrollView = android.widget.ScrollView(this).apply {
            addView(container)
        }

        var balanceJob: Job? = null
        val balanceDebounce = Handler(Looper.getMainLooper())
        var balancePending: Runnable? = null
        var dialog: androidx.appcompat.app.AlertDialog? = null

        fun hideBalance() {
            balanceJob?.cancel()
            balancePending?.let { balanceDebounce.removeCallbacks(it) }
            balancePending = null
            tvBalance.visibility = View.GONE
        }

        fun fetchBalance() {
            tvBalance.visibility = View.VISIBLE
            val key = inputApiKey.text.toString().trim()
            if (key.isEmpty()) {
                tvBalance.text = "APIキーを入力してください"
                return
            }
            tvBalance.text = "残高確認中..."
            balanceJob?.cancel()
            balanceJob = coroutineScope.launch {
                val info = withContext(Dispatchers.IO) { OpenRouterManager.fetchCreditInfo(key) }
                if (dialog?.isShowing != true) {
                    return@launch
                }
                tvBalance.text = if (info == null) {
                    "残高の確認に失敗しました"
                } else {
                    String.format(
                        "クレジット残高: $%.2f (購入 $%.2f / 使用 $%.2f)",
                        info.remaining, info.totalCredits, info.totalUsage
                    )
                }
            }
        }

        fun scheduleBalance() {
            if (!swCharged.isChecked) {
                return
            }
            balancePending?.let { balanceDebounce.removeCallbacks(it) }
            balancePending = Runnable { fetchBalance() }
                .also { balanceDebounce.postDelayed(it, 700L) }
        }

        dialog = ApplePopupAlertDialogBuilder(md3Context)
            .setTitle("ACCOUNT CONFIG")
            .setView(scrollView)
            .setPositiveButton("SAVE") { _, _ ->
                val newKey = inputApiKey.text.toString().trim().ifEmpty { entry.key }
                val newLabel = inputLabel.text.toString().trim().ifEmpty { entry.label }
                val newCharged = swCharged.isChecked
                val newMax = inputMax.text.toString().trim().toIntOrNull()?.coerceAtLeast(1)
                    ?: if (newCharged) OpenRouterManager.CHARGED_DAILY_MAX else OpenRouterManager.DEFAULT_DAILY_MAX

                val list = OpenRouterManager.getApiKeys(this).toMutableList()
                list[position] = OpenRouterManager.ApiKeyEntry(newKey, newLabel, newCharged, newMax)
                OpenRouterManager.saveApiKeys(this, list)

                val newCountStr = inputCount.text.toString().trim()
                val newCount = newCountStr.toIntOrNull()?.coerceIn(0, newMax) ?: currentCount
                OpenRouterManager.setUsageCount(this, newKey, newCount)

                hideBalance()
                onComplete()
                updateCounter()
                Toast.makeText(this, "情報を同期したわよ！☆", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("CANCEL", null)
            .create()

        swCharged.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                inputMax.setText(OpenRouterManager.CHARGED_DAILY_MAX.toString())
                fetchBalance()
            } else {
                inputMax.setText(OpenRouterManager.DEFAULT_DAILY_MAX.toString())
                hideBalance()
            }
        }

        inputApiKey.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                scheduleBalance()
            }
        })

        dialog.show()
        if (entry.charged) fetchBalance()
    }

    private fun showApiKeyInputDialog(provider: String) {
        if (provider == "OPENROUTER") {
            showOpenRouterKeyManagerDialog()
            return
        }
        val input = EditText(this).apply {
            hint = "xai-..."
            setTextColor(Color.WHITE)
        }
        val keyName = "xai_api_key"
        
        ApplePopupAlertDialogBuilder(md3Context)
            .setTitle("${provider} API Key")
            .setMessage("APIキーを入力してください。")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val key = input.text.toString().trim()
                if (key.isNotEmpty()) {
                    getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString(keyName, key).apply()
                    Toast.makeText(this, "APIキーを保存しました。再度リクエストを試行してください。", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun getUserPersonaPrompt() = UserPersonaManager.activePersona?.let { 
        "\nユーザー設定（『${it.name}』モード）:\n${it.mergedPrompt}\n" 
    } ?: ""

    private fun getActiveImageTagsPrompt(): String {
        val entry = currentImageEntry ?: return ""
        val tags = entry.tags
        
        val builder = StringBuilder()
        
        val cleanDesc = TavernCardParser.cleanDescriptionText(entry.description)
        if (cleanDesc.isNotBlank()) {
            builder.append("\n【現在の画像の個別詳細設定】:\n$cleanDesc\n")
        }

        if (tags.isNotEmpty()) {
            val effectiveTags = TagManager.getEffectiveTags(tags)
            builder.append("\n【現在の画像属性（タグ）】:\n")
            effectiveTags.forEach { builder.append("- $it: ${activePromptFor(it)}\n") }
        }
        
        return builder.toString()
    }

    private fun showAllPromptsDialog() {
        val snapshot = buildInstructionSnapshot()
        val categories = ChatInstructionPolicy.categories(snapshot)
        val expanded = mutableSetOf<ChatInstructionPolicy.Kind>()
        val (_, view) = AppleMusicSettingsUi.inflatePopupLayout(this, R.layout.dialog_chat_instructions)
        view.findViewById<TextView>(R.id.tv_instruction_title).text = ChatInstructionCopy.TITLE
        val countView = view.findViewById<TextView>(R.id.tv_instruction_count)
        countView.text = ChatInstructionPolicy.countLine(categories)
        val rv = view.findViewById<RecyclerView>(R.id.rv_instruction_sections)
        rv.layoutManager = LinearLayoutManager(view.context)
        val dialog = AppleMusicSettingsUi.showInflatedPopup(this, view)
        lateinit var adapter: ChatInstructionAdapter
        fun paint() {
            val latest = ChatInstructionPolicy.categories(buildInstructionSnapshot())
            countView.text = ChatInstructionPolicy.countLine(latest)
            adapter.submit(ChatInstructionPolicy.visibleRows(latest, expanded))
        }
        adapter = ChatInstructionAdapter(
            onCategory = { category ->
                val next = if (category.kind in expanded) {
                    emptySet()
                } else {
                    setOf(category.kind)
                }
                expanded.clear()
                expanded.addAll(next)
                paint()
            },
            onLeaf = { leaf -> showInstructionDetail(leaf) { paint() } }
        )
        rv.adapter = adapter
        paint()
        view.findViewById<View>(R.id.btn_instruction_close).setOnClickListener { dialog.dismiss() }
    }

    private fun buildInstructionSnapshot(): ChatInstructionPolicy.Snapshot {
        UserPersonaManager.loadPersonas(this)
        MemoryManager.loadMemories(this)
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val persona = UserPersonaManager.activePersona
        val entry = currentImageEntry
        val tags = if (entry == null) {
            emptyList()
        } else {
            TagManager.getEffectiveTags(entry.tags).map { tag -> tag to activePromptFor(tag) }
        }
        val personaItems = persona?.items
            ?.filter { it.isEnabled && it.content.isNotBlank() }
            ?.map {
                ChatInstructionPolicy.PersonaLine(
                    it.id,
                    it.content,
                    PersonaCategories.nameOf(PersonaPool.byId(it.id)?.categoryId.orEmpty())
                )
            }
            .orEmpty()
            .ifEmpty {
                listOfNotNull(
                    persona?.mergedPrompt
                        ?.takeIf { it.isNotBlank() }
                        ?.let { ChatInstructionPolicy.PersonaLine(persona.id, it) }
                )
            }
        return ChatInstructionPolicy.Snapshot(
            roleText = ChatInstructionPolicy.roleText(prefs.getString(ChatInstructionPolicy.ROLE_KEY, null)),
            personaName = persona?.name,
            personaItems = personaItems,
            imageDescription = entry?.let { TavernCardParser.cleanDescriptionText(it.description) },
            tags = tags,
            memories = MemoryManager.memories.toList(),
            suggestEnabled = prefs.getBoolean("chat_suggest_reply", true),
            suggestBody = ChatInstructionPolicy.suggestText(prefs.getString(ChatInstructionPolicy.SUGGEST_KEY, null)),
            suggestExtra = prefs.getString("chat_suggest_custom_instructions", "") ?: ""
        )
    }

    private fun showInstructionDetail(leaf: ChatInstructionPolicy.Leaf, onSaved: () -> Unit) {
        val (_, view) = AppleMusicSettingsUi.inflatePopupLayout(this, R.layout.dialog_chat_instruction_detail)
        view.findViewById<TextView>(R.id.tv_instruction_detail_title).text = leaf.title
        view.findViewById<TextView>(R.id.tv_instruction_detail_sub).text = leaf.subtitle
        val editor = view.findViewById<EditText>(R.id.et_instruction_detail_body)
        editor.setText(if (leaf.empty) "" else leaf.body)
        editor.setSelection(editor.text?.length ?: 0)
        val dialog = AppleMusicSettingsUi.showInflatedPopup(this, view)
        view.findViewById<View>(R.id.btn_instruction_detail_back).setOnClickListener { dialog.dismiss() }
        view.findViewById<View>(R.id.btn_instruction_detail_save).setOnClickListener {
            if (saveInstructionLeaf(leaf.target, editor.text?.toString().orEmpty())) {
                Toast.makeText(this, ChatInstructionCopy.SAVED, Toast.LENGTH_SHORT).show()
                onSaved()
                dialog.dismiss()
            } else {
                Toast.makeText(this, "保存できなかった。", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun saveInstructionLeaf(target: ChatInstructionPolicy.Target, raw: String): Boolean {
        val body = raw.trim()
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        return when (target.kind) {
            ChatInstructionPolicy.Kind.ROLE -> {
                prefs.edit().putString(ChatInstructionPolicy.ROLE_KEY, body).apply()
                true
            }
            ChatInstructionPolicy.Kind.USER -> saveUserInstruction(target.key, body)
            ChatInstructionPolicy.Kind.IMAGE -> saveImageInstruction(body)
            ChatInstructionPolicy.Kind.TAG -> {
                if (target.key.isBlank()) return false
                // いま発動中の性格（バリエーション）の文章だけを書き換える
                TagManager.setTagPromptVariant(this, target.key, activeVariantNameFor(target.key), body)
                true
            }
            ChatInstructionPolicy.Kind.MEMORY -> {
                MemoryManager.loadMemories(this)
                val index = target.key.toIntOrNull() ?: return false
                if (index in MemoryManager.memories.indices) {
                    if (body.isEmpty()) MemoryManager.removeMemory(this, index)
                    else MemoryManager.editMemory(this, index, body)
                } else if (body.isNotEmpty()) {
                    MemoryManager.addMemory(this, body)
                }
                true
            }
            ChatInstructionPolicy.Kind.SUGGEST -> {
                prefs.edit().putString(ChatInstructionPolicy.SUGGEST_KEY, body).apply()
                true
            }
            ChatInstructionPolicy.Kind.SUGGEST_EXTRA -> {
                ChatSuggestProfileStore.updateActiveInstructions(this, body)
                true
            }
        }
    }

    /**
     * 指示書ブラウザからの保存。文そのものは全ペルソナ共通なので、ここでの編集も共有される。
     * 空欄にしたときは「消す」のではなく、このペルソナでだけ消す（=off）。
     */
    private fun saveUserInstruction(key: String, body: String): Boolean {
        UserPersonaManager.loadPersonas(this)
        val persona = UserPersonaManager.activePersona
        val line = PersonaPool.byId(key)
        if (persona == null) {
            if (body.isEmpty()) {
                return false
            }
            UserPersonaManager.addPersona(this, "メイン", "", listOf(PersonaItem(content = body)))
            return true
        }
        when {
            body.isEmpty() && line != null ->
                UserPersonaManager.setInstructionEnabled(this, persona.id, line.id, on = false)
            body.isEmpty() -> return false
            line == null -> PersonaPool.add(this, body)
            else -> PersonaPool.update(this, line.id, body)
        }
        UserPersonaManager.syncWithRegistry(this)
        return true
    }

    private fun saveImageInstruction(body: String): Boolean {
        val entry = currentImageEntry ?: return false
        val live = DataManager.findImageByUri(entry.uri.toString()) ?: entry
        val meta = TavernCardParser.getTavernMeta(live.description)
        live.description = when {
            body.isEmpty() && meta != null -> "\n\n<TavernMeta>\n$meta\n</TavernMeta>"
            body.isEmpty() -> null
            meta != null -> "$body\n\n<TavernMeta>\n$meta\n</TavernMeta>"
            else -> body
        }
        currentImageEntry = live
        persistImageBinding(live, saveLibrary = true)
        return true
    }

    private fun showChatSettingsDialog() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val currentEngine = prefs.getString("chat_llm_engine", "CLOUD") ?: "CLOUD"
        val isTemporary = ChatSessionManager.getSessionName(this, currentChatId ?: "")?.startsWith("⏳ ") ?: true
        val sessionName = ChatSessionManager.getSessionName(this, currentChatId ?: "")?.replace("⏳ ", "") ?: "新規チャット"

        val dialog = ApplePopupAlertDialogBuilder(md3Context).create()
        
        val dialogView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 64, 64, 64)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#141418"))
                setStroke(3, android.graphics.Color.parseColor("#49454F")) 
                cornerRadius = 48f
            }

            addView(TextView(this@ChatOverlayActivity).apply {
                text = "CHAT SETTINGS"
                setTextColor(android.graphics.Color.parseColor("#FA2D48"))
                textSize = 14f; letterSpacing = 0.2f; setTypeface(null, android.graphics.Typeface.BOLD)
                setPadding(0, 0, 0, 8)
            })
            
            addView(TextView(this@ChatOverlayActivity).apply {
                text = if (isTemporary) "STATUS: TEMPORARY (UNSAVED)" else "STATUS: LINKED SESSION"
                setTextColor(if (isTemporary) android.graphics.Color.parseColor("#FFCC00") else android.graphics.Color.parseColor("#FA2D48"))
                textSize = 10f; setPadding(0, 0, 0, 32)
            })

            addView(TextView(this@ChatOverlayActivity).apply {
                text = "SESSION NAME"
                setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
                textSize = 10f; setPadding(0, 0, 0, 8)
            })
            val etName = EditText(this@ChatOverlayActivity).apply {
                setText(sessionName)
                setTextColor(android.graphics.Color.WHITE)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(android.graphics.Color.parseColor("#1C1C1E"))
                    cornerRadius = 12f
                }
                setPadding(24, 16, 24, 16)
                textSize = 14f
            }
            addView(etName)

            val btnContainer = LinearLayout(this@ChatOverlayActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 32, 0, 32)
                
                val btnSave = createStyledButton(if (isTemporary) "💾 名前を付けて保存" else "📝 名前を更新") {
                    val newName = etName.text.toString().trim()
                    if (newName.isNotEmpty()) {
                        currentChatId?.let { id ->
                            ChatSessionManager.renameSession(this@ChatOverlayActivity, id, newName)
                            Toast.makeText(this@ChatOverlayActivity, "保存しました。", Toast.LENGTH_SHORT).show()
                            dialog.dismiss()
                        }
                    }
                }
                addView(btnSave)

                addView(android.widget.Space(this@ChatOverlayActivity).apply { layoutParams = LinearLayout.LayoutParams(1, 16) })
                val btnApplySet = createStyledButton("🔗 今のセット全体に結びつける", "#FA2D48") {
                    currentChatId?.let { id ->
                        linkSessionToSet(id)
                        dialog.dismiss()
                    }
                }
                addView(btnApplySet)

                addView(android.widget.Space(this@ChatOverlayActivity).apply { layoutParams = LinearLayout.LayoutParams(1, 16) })
                val btnDiscard = createStyledButton("🗑️ この会話を破棄する", "#F2B8B5") {
                    handleResetChat()
                    dialog.dismiss()
                }
                addView(btnDiscard)
            }
            addView(btnContainer)

            addView(View(this@ChatOverlayActivity).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 2).apply { setMargins(0, 0, 0, 32) }
                setBackgroundColor(android.graphics.Color.parseColor("#1C1C1E"))
            })
            
            val engineBtn = createStyledButton("🧠 エンジン: ${if (currentEngine == "CLOUD") "クラウド" else "ローカル"}") {
                dialog.dismiss()
                showEngineSelectionDialog()
            }
            addView(engineBtn)

            val btnClose = TextView(this@ChatOverlayActivity).apply {
                text = "CLOSE"
                setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
                gravity = android.view.Gravity.CENTER; setPadding(0, 48, 0, 0)
                setTypeface(null, android.graphics.Typeface.BOLD)
                setOnClickListener { dialog.dismiss() }
            }
            addView(btnClose)
        }
        
        dialog.setView(dialogView)
        dialog.show()
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.9).toInt(),
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun createStyledButton(txt: String, colorStr: String = "#FFFFFF", onClick: () -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            setPadding(32, 24, 32, 24)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#1C1C1E"))
                setStroke(2, android.graphics.Color.parseColor(colorStr))
                cornerRadius = 16f
            }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            addView(TextView(this@ChatOverlayActivity).apply {
                text = txt
                setTextColor(android.graphics.Color.parseColor(colorStr))
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
            })
            setOnClickListener { onClick() }
        }
    }

    private fun createChatPopup(view: View): androidx.appcompat.app.AppCompatDialog {
        AppleMusicSettingsUi.applyAppleThemeToViewTree(view)
        val dialog = androidx.appcompat.app.AppCompatDialog(view.context, R.style.ThemeOverlay_Kennys_ApplePopup)
        dialog.supportRequestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val container = FrameLayout(view.context).apply {
            background = AppleMusicSettingsUi.roundedBg(
                view.context,
                AppleMusicSettingsUi.COLOR_SURFACE,
                22f,
                AppleMusicSettingsUi.COLOR_BORDER,
                1f
            )
            clipToOutline = true
        }
        (view.parent as? ViewGroup)?.removeView(view)
        container.addView(
            view,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        dialog.setContentView(
            container,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        dialog.setOnShowListener {
            val metrics = resources.displayMetrics
            dialog.window?.setLayout(
                Md3PopupDialog.popupWidth(metrics.widthPixels),
                Md3PopupDialog.popupHeight(metrics.heightPixels)
            )
            dialog.window?.setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            )
        }
        return dialog
    }

    private fun showPersonaDialog() {
        UserPersonaManager.loadPersonas(this)
        val (_, dialogView) = AppleMusicSettingsUi.inflatePopupLayout(this, R.layout.dialog_user_persona)
        val rvPersonas = dialogView.findViewById<RecyclerView>(R.id.rv_personas)
        val btnAdd = dialogView.findViewById<View>(R.id.btn_add_persona)
        val btnClear = dialogView.findViewById<View>(R.id.btn_clear_persona)
        
        val status = dialogView.findViewById<TextView>(R.id.tv_persona_status)
        val empty = dialogView.findViewById<View>(R.id.tv_personas_empty)
        val dialog = createChatPopup(dialogView)
        dialog.show()
        dialogView.findViewById<View>(R.id.btn_close_persona).setOnClickListener { dialog.dismiss() }
        rvPersonas.layoutManager = LinearLayoutManager(dialogView.context)

        fun refreshList() {
            val active = UserPersonaManager.activePersona
            status.text = active?.let { getString(R.string.persona_current, it.name) }
                ?: getString(R.string.persona_none)
            btnClear.isEnabled = active != null
            empty.visibility = if (UserPersonaManager.personas.isEmpty()) View.VISIBLE else View.GONE
            rvPersonas.adapter = UserPersonaAdapter(
                UserPersonaManager.personas.toList(),
                UserPersonaManager.activePersonaId,
                { persona ->
                    val previousPersonaId = UserPersonaManager.activePersonaId
                    UserPersonaManager.setActivePersona(this, persona.id)
                    ChatSuggestProfileStore.activateForPersonaChange(
                        this,
                        previousPersonaId,
                        UserPersonaManager.activePersonaId
                    )
                    refreshList()
                },
                { persona, anchor -> showPersonaOptionsDialog(persona, anchor) { refreshList() } }
            )
        }

        btnAdd.setOnClickListener {
            showEditPersonaDialog(null) { refreshList() }
        }

        btnClear.setOnClickListener {
            val previousPersonaId = UserPersonaManager.activePersonaId
            UserPersonaManager.setActivePersona(this, null)
            ChatSuggestProfileStore.activateForPersonaChange(
                this,
                previousPersonaId,
                UserPersonaManager.activePersonaId
            )
            refreshList()
        }

        refreshList()
    }

    private fun showEditActiveImageSetDialog() {
        val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val activeSetName = settingsPrefs.getString("active_album_name_chat", null)
            ?: settingsPrefs.getString("active_album_name", null)
            ?: return
        
        val intent = Intent(this, ImageTagEditorActivity::class.java).apply {
            putExtra("SET_NAME", activeSetName)
            putExtra("CREATE_NEW_SET", false)
        }
        startActivity(intent)
    }

    private fun currentChatSetName(): String? =
        DataManager.resolveActiveSetName(this, forChat = true)

    private fun updateChatActiveSetLabel() {
        val labelView = findViewById<TextView>(R.id.tv_chat_active_set) ?: return
        val activeSet = DataManager.resolveActiveSet(this, forChat = true)
        val text = ChatActiveSetPolicy.formatBottomSetLabel(
            sets = DataManager.imageSetList,
            allImages = DataManager.allImages,
            activeSet = activeSet,
            isChat = true,
            threeJsCount = ThreeJsWorkStore.workCount(this),
            musicCount = MusicLibraryStore.snapshot.value.tracks.size
        )
        if (text.isNullOrBlank()) {
            labelView.visibility = View.GONE
        } else {
            labelView.text = text
            labelView.visibility = View.VISIBLE
        }
    }

    private fun showChatSetImagePicker() {
        DataManager.loadData(this)
        val setName = currentChatSetName()
        val images = ChatSetImagePicker.imagesForActiveSet(
            DataManager.allImages,
            DataManager.imageSetList,
            setName
        )
        if (images.isEmpty()) {
            Toast.makeText(this, "今のセットに表示できる画像がない。", Toast.LENGTH_SHORT).show()
            return
        }

        val currentUri = currentImageEntry?.uri?.toString()
        val dialog = ApplePopupAlertDialogBuilder(md3Context).create()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 36, 36, 36)
            background = GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#141418"))
                setStroke(3, Color.parseColor("#49454F"))
                cornerRadius = 40f
            }
        }
        root.addView(TextView(this).apply {
            text = "SET IMAGES"
            setTextColor(android.graphics.Color.parseColor("#FA2D48"))
            textSize = 14f
            letterSpacing = 0.15f
            setTypeface(null, Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "${setName ?: ""}  ・  ${images.size}枚  ・  1列3枚"
            setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
            textSize = 11f
            setPadding(0, 8, 0, 16)
        })

        val rv = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@ChatOverlayActivity, ChatSetImagePicker.GRID_COLUMNS)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.62).toInt()
            )
            adapter = ChatSetImageAdapter(images, currentUri) { index, entry ->
                switchToChatSetImage(index, entry)
                dialog.dismiss()
            }
            setHasFixedSize(true)
        }
        root.addView(rv)
        root.addView(TextView(this).apply {
            text = "閉じる"
            setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
            gravity = android.view.Gravity.CENTER
            setPadding(0, 24, 0, 0)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { dialog.dismiss() }
        })

        dialog.setView(root)
        dialog.show()
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.94).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        val currentIndex = ChatSetImagePicker.indexOfUri(images, currentUri)
        if (currentIndex >= 0) {
            rv.post { rv.scrollToPosition(currentIndex) }
        }
    }

    private fun switchToChatSetImage(index: Int, entry: ImageEntry) {
        val setName = currentChatSetName() ?: return
        if (!ChatSetImagePicker.canSelect(
                ChatSetImagePicker.imagesForActiveSet(
                    DataManager.allImages,
                    DataManager.imageSetList,
                    setName
                ).size,
                index
            )
        ) return

        persistCurrentChatLink()
        currentChatId?.let { ChatSessionManager.saveSessionData(this, it, chatTree) }

        getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putInt("last_index_for_album_$setName", index)
            .putInt("active_image_index", index)
            .apply()

        if (intent.hasExtra("IMAGE_URI")) {
            intent.putExtra("IMAGE_URI", entry.uri.toString())
            setIntent(intent)
        }

        val broadcast = Intent("com.example.kennys_dokidoki_wallpaper.ACTION_WALLPAPER_CHANGED")
        broadcast.setPackage(packageName)
        sendBroadcast(broadcast)
    }

    private fun showPersonaOptionsDialog(persona: UserPersona, anchor: View, onUpdate: () -> Unit) {
        val popup = PopupMenu(anchor.context, anchor)
        popup.menu.add("名前と設定を編集")
        popup.menu.add("このペルソナを複製")
        popup.menu.add("このペルソナを削除")
        
        popup.setOnMenuItemClickListener { item ->
            when (item.title) {
                "名前と設定を編集" -> showEditPersonaDialog(persona, onUpdate)
                "このペルソナを複製" -> {
                    val newName = "${persona.name} (コピー)"
                    // 行のidは共通の一覧を指しているので、複製でもそのまま引き継ぐ
                    val newItems = persona.items.map { it.copy() }
                    UserPersonaManager.addPersona(this, newName, persona.description, newItems)
                    onUpdate()
                }
                "このペルソナを削除" -> {
                    ApplePopupAlertDialogBuilder(md3Context)
                        .setTitle("削除の確認")
                        .setMessage("『${persona.name}』を削除しますか？")
                        .setPositiveButton("削除") { _, _ ->
                            val previousPersonaId = UserPersonaManager.activePersonaId
                            UserPersonaManager.removePersona(this, persona.id)
                            ChatSuggestProfileStore.activateForPersonaChange(
                                this,
                                previousPersonaId,
                                UserPersonaManager.activePersonaId
                            )
                            onUpdate()
                        }
                        .setNegativeButton("キャンセル", null)
                        .show()
                }
                else -> {}
            }
            true
        }
        popup.show()
    }

    /** 共通の行を1本文だけ直す。ここでの編集は、その文を使っている全ペルソナへ返る。 */
    private fun showDetailEditDialog(
        line: PersonaPoolEntry,
        onSave: (String) -> Unit,
        onDelete: () -> Unit
    ) {
        val (_, detailView) = AppleMusicSettingsUi.inflatePopupLayout(this, R.layout.dialog_edit_instruction)
        val etDetail = detailView.findViewById<EditText>(R.id.et_instruction_detail)
        val btnCancel = detailView.findViewById<View>(R.id.btn_cancel_instruction)
        val btnSave = detailView.findViewById<View>(R.id.btn_save_instruction)
        val btnDelete = detailView.findViewById<View>(R.id.btn_delete_instruction)

        detailView.findViewById<TextView>(R.id.tv_dialog_title).setText(R.string.persona_pool_entry_edit)
        detailView.findViewById<TextView>(R.id.tv_detail_hint).setText(R.string.persona_pool_entry_hint)
        etDetail.setText(line.body)

        val detailDialog = createChatPopup(detailView)

        btnCancel.setOnClickListener {
            detailDialog.dismiss()
        }

        btnSave.setOnClickListener {
            val content = etDetail.text.toString()
            onSave(content)
            detailDialog.dismiss()
        }

        btnDelete.setOnClickListener {
            ApplePopupAlertDialogBuilder(md3Context)
                .setTitle("共通指示書を削除")
                .setMessage("この指示書を共有一覧と、すべてのペルソナから削除します。よろしいですか？")
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("削除") { _, _ ->
                    onDelete()
                    detailDialog.dismiss()
                }
                .show()
        }

        detailDialog.show()
    }

    /**
     * ペルソナの編集。指示書は全ペルソナで同じ一覧を枠ごとに並べたもので、
     * ここで変えた文・枠・並びはそのまま他のペルソナに返る。
     * このペルソナ固有なのは、各行を点けるか消すかだけ。
     */
    private fun showEditPersonaDialog(persona: UserPersona?, onUpdate: () -> Unit) {
        val (_, dialogView) = AppleMusicSettingsUi.inflatePopupLayout(this, R.layout.dialog_edit_persona)
        val etName = dialogView.findViewById<EditText>(R.id.et_persona_name)
        val nameInput = dialogView.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.til_persona_name)
        etName.doAfterTextChanged { nameInput.error = null }

        dialogView.findViewById<TextView>(R.id.tv_edit_persona_title)
            .setText(if (persona == null) R.string.persona_new else R.string.persona_edit)
        etName.setText(persona?.name ?: "")

        val list = dialogView.findViewById<RecyclerView>(R.id.rv_instructions)
        list.layoutManager = LinearLayoutManager(dialogView.context)
        // on/off だけがこのペルソナの情報。保存するまで他のペルソナには触らない
        val off = persona?.items
            ?.filterNot { it.isEnabled }
            ?.mapTo(mutableSetOf()) { it.id }
            ?: mutableSetOf()

        lateinit var adapter: PersonaInstructionsAdapter
        val sync = {
            UserPersonaManager.syncWithRegistry(this)
            adapter.paint()
        }

        var touchHelper: ItemTouchHelper? = null
        adapter = PersonaInstructionsAdapter(
            lines = { PersonaPool.all().map { entry -> PersonaGroupPolicy.Line(entry, entry.id !in off) } },
            categories = { PersonaCategories.all() },
            onStartDrag = { viewHolder -> touchHelper?.startDrag(viewHolder) },
            onToggle = { entry, on ->
                if (on) {
                    off.remove(entry.id)
                } else {
                    off.add(entry.id)
                }
                adapter.paint()
            },
            onEdit = { line ->
                showDetailEditDialog(
                    line = line,
                    onSave = { body ->
                        if (!PersonaPool.update(this, line.id, body)) {
                            toastPersonaDuplicate()
                        }
                        sync()
                    },
                    onDelete = {
                        UserPersonaManager.removeSharedInstruction(this, line.id)
                        off.remove(line.id)
                        sync()
                    }
                )
            },
            onAddTo = { group -> addSharedLine(group, sync) },
            onArrange = { order ->
                PersonaPool.arrange(this, order)
                sync()
            }
        )
        list.adapter = adapter
        adapter.paint()
        touchHelper = ItemTouchHelper(PersonaTouchHelperCallback(adapter)).apply {
            attachToRecyclerView(list)
        }

        dialogView.findViewById<View>(R.id.btn_persona_categories).setOnClickListener {
            PersonaCategoryDialog.show(this) {
                // 枠の並びが結合順なので、一覧側の並びもそれに合わせて揃える
                PersonaPool.applyCategoryOrder(this, PersonaCategories.all())
                sync()
            }
        }
        dialogView.findViewById<View>(R.id.btn_persona_pool).setOnClickListener {
            PersonaPoolDialog.show(this, sync)
        }

        val dialog = createChatPopup(dialogView)
        dialogView.findViewById<View>(R.id.btn_cancel_persona).setOnClickListener { dialog.dismiss() }
        dialogView.findViewById<View>(R.id.btn_save_persona).setOnClickListener {
            commitPersona(persona, etName.text.toString(), nameInput, off, onUpdate, dialog)
        }
        dialog.show()
    }

    /** 枠の ＋ から、全ペルソナ共通の行を1本作る。同じ文が既にあってもそのままその行を使う。 */
    private fun addSharedLine(group: PersonaGroupPolicy.Group, onDone: () -> Unit) {
        PersonaTextInputDialog.show(
            this,
            getString(R.string.persona_line_new_title, group.name),
            getString(R.string.persona_line_new_hint),
            "",
            PersonaTextInputDialog.Mode.BODY
        ) { body ->
            val added = PersonaPool.add(this, body, group.id)
            if (added == null) {
                // 同じ文が既にあれば、その行をこの枠へ移す（一覧は全ペルソナ共通）
                PersonaPool.arrange(this, sharedOrder(group, body))
                Toast.makeText(this, R.string.persona_line_reused, Toast.LENGTH_SHORT).show()
            }
            onDone()
        }
    }

    /** 同じ文の行を、指定の枠の先頭へ移した一覧。 */
    private fun sharedOrder(group: PersonaGroupPolicy.Group, body: String): List<Pair<String, String>> {
        val hit = PersonaPool.all().firstOrNull { it.body.trim() == body.trim() } ?: return emptyList()
        return listOf(hit.id to group.id) + PersonaPool.all()
            .filter { it.id != hit.id }
            .map { it.id to it.categoryId }
    }

    private fun toastPersonaDuplicate() {
        Toast.makeText(this, R.string.persona_duplicate, Toast.LENGTH_SHORT).show()
    }

    /** 名前と on/off だけをこのペルソナに保存する。文と枠は共通の一覧が持ち続ける。 */
    private fun commitPersona(
        persona: UserPersona?,
        rawName: String,
        nameInput: com.google.android.material.textfield.TextInputLayout,
        off: Set<String>,
        onUpdate: () -> Unit,
        dialog: androidx.appcompat.app.AppCompatDialog
    ) {
        val name = rawName.trim()
        if (name.isEmpty()) {
            nameInput.error = getString(R.string.persona_name_required)
            return
        }
        val items = PersonaPool.all().map { entry ->
            PersonaItem(id = entry.id, content = entry.body, isEnabled = entry.id !in off)
        }
        if (persona == null) {
            UserPersonaManager.addPersona(this, name, "", items)
        } else {
            UserPersonaManager.editPersona(this, persona.id, name, persona.description, items)
        }
        onUpdate()
        dialog.dismiss()
    }


    // -------------------------------------------------------------------------
    // トップフェード開始位置の直接スライド調整バー＆端末ローカル・イラスト別保存
    // -------------------------------------------------------------------------

    private fun currentFadeImageKey(): String? {
        val entry = currentImageEntry ?: return null
        val uriStr = entry.uri.toString()
        return GeneratedImageIdentity.canonicalKey(uriStr).takeIf { it.isNotBlank() }
            ?: ChatRealtimeCloudSync.canonicalImageFileName(uriStr).takeIf { it.isNotBlank() }
            ?: uriStr.takeIf { it.isNotBlank() }
    }

    private fun getSavedFadeStartForImage(prefs: SharedPreferences, imageKey: String): Int? {
        val raw = prefs.getString("chat_fade_start_by_image", null) ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            if (obj.has(imageKey) && !obj.isNull(imageKey)) obj.optInt(imageKey, -1).takeIf { it >= 0 } else null
        }.getOrNull()
    }

    private fun resolveEffectiveFadeStartDp(prefs: SharedPreferences): Int {
        val key = currentFadeImageKey()
        if (key != null) {
            getSavedFadeStartForImage(prefs, key)?.let { return it }
        }
        return prefs.getInt("chat_fade_start", 300)
    }

    private fun saveFadeStartForCurrentImage(prefs: SharedPreferences, dpValue: Int) {
        val clamped = dpValue.coerceIn(0, 900)
        val key = currentFadeImageKey()
        if (key == null) {
            prefs.edit().putInt("chat_fade_start", clamped).apply()
            return
        }
        val obj = runCatching {
            val raw = prefs.getString("chat_fade_start_by_image", null)
            if (!raw.isNullOrBlank()) JSONObject(raw) else JSONObject()
        }.getOrDefault(JSONObject())
        obj.put(key, clamped)
        prefs.edit().putString("chat_fade_start_by_image", obj.toString()).apply()
    }

    private fun clearFadeStartForCurrentImage(prefs: SharedPreferences): Boolean {
        val key = currentFadeImageKey() ?: return false
        val raw = prefs.getString("chat_fade_start_by_image", null) ?: return false
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        if (!obj.has(key)) return false
        obj.remove(key)
        prefs.edit().putString("chat_fade_start_by_image", obj.toString()).apply()
        return true
    }

    private fun setupFadeStartDragHandle() {
        val root = findViewById<ConstraintLayout>(R.id.root_layout) ?: return
        val fadeLayout = findViewById<FadingLayout>(R.id.fade_layout) ?: return

        // ドラッグ中だけ表示する極細の水平ガイドライン
        val guideLine = View(this).apply {
            id = View.generateViewId()
            setBackgroundColor(Color.parseColor("#66FFFFFF"))
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        root.addView(
            guideLine,
            ConstraintLayout.LayoutParams(
                ConstraintLayout.LayoutParams.MATCH_PARENT,
                (1.5f * resources.displayMetrics.density).toInt().coerceAtLeast(1)
            ).apply {
                topToTop = R.id.fade_layout
                startToStart = R.id.fade_layout
                endToEnd = R.id.fade_layout
            }
        )
        fadeGuideLine = guideLine

        // ドラッグ中だけ表示する数値チップ
        val badge = TextView(this).apply {
            id = View.generateViewId()
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(10.dp(), 4.dp(), 10.dp(), 4.dp())
            background = GradientDrawable().apply {
                cornerRadius = 12.dp().toFloat()
                setColor(Color.parseColor("#CC1C1C1E"))
                setStroke(1.dp(), Color.parseColor("#44FFFFFF"))
            }
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        root.addView(
            badge,
            ConstraintLayout.LayoutParams(
                ConstraintLayout.LayoutParams.WRAP_CONTENT,
                ConstraintLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topToTop = R.id.fade_layout
                startToStart = R.id.fade_layout
                endToEnd = R.id.fade_layout
            }
        )
        fadeValueBadge = badge

        // 存在感の薄い極細ピルバー（当たり判定は広めの 72dp x 36dp）
        val pill = View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(Color.WHITE)
                setStroke(1, Color.parseColor("#38000000"))
            }
            alpha = 0.28f
        }
        val handleContainer = FrameLayout(this).apply {
            id = View.generateViewId()
            contentDescription = "トップフェード開始位置の調整バー"
            visibility = View.GONE
            addView(
                pill,
                FrameLayout.LayoutParams(44.dp(), 4.dp(), android.view.Gravity.CENTER)
            )
        }
        root.addView(
            handleContainer,
            ConstraintLayout.LayoutParams(72.dp(), 36.dp()).apply {
                topToTop = R.id.fade_layout
                startToStart = R.id.fade_layout
                endToEnd = R.id.fade_layout
            }
        )
        fadeHandlePill = pill
        fadeHandleContainer = handleContainer

        var downRawY = 0f
        var startFadePx = 0f
        var dragging = false
        var lastDraggedDp = 300
        val touchSlopPx = 4.dp().toFloat()
        val handleHalfHeight = 18.dp().toFloat()

        handleContainer.setOnTouchListener { v, event ->
            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("chat_fade_enabled", false)) return@setOnTouchListener false
            val density = resources.displayMetrics.density
            val rv = findViewById<RecyclerView>(R.id.chat_recycler_view)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawY = event.rawY
                    startFadePx = fadeLayout.fadeStart
                    lastDraggedDp = Math.round(startFadePx / density)
                    dragging = false
                    pill.animate().alpha(0.65f).setDuration(100L).start()
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = event.rawY - downRawY
                    if (!dragging && kotlin.math.abs(dy) >= touchSlopPx) {
                        dragging = true
                        v.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                        pill.animate().alpha(0.92f).scaleY(1.3f).setDuration(100L).start()
                        guideLine.visibility = View.VISIBLE
                        guideLine.alpha = 1f
                        badge.visibility = View.VISIBLE
                        badge.alpha = 1f
                    }
                    if (dragging) {
                        val maxPx = (fadeLayout.height - fadeLayout.fadeHeight - 100.dp())
                            .coerceAtLeast(80.dp().toFloat())
                        val newFadePx = (startFadePx + dy).coerceIn(0f, maxPx)
                        val newDp = Math.round(newFadePx / density)
                        lastDraggedDp = newDp

                        fadeLayout.fadeStart = newFadePx
                        val extraMargin = (32 * density).toInt()
                        val totalPaddingTop = (newFadePx + fadeLayout.fadeHeight).toInt() + extraMargin
                        rv.setPadding(0, totalPaddingTop, 0, (16 * density).toInt())
                        fadeLayout.invalidate()

                        handleContainer.translationY = (newFadePx - handleHalfHeight).coerceAtLeast(0f)
                        guideLine.translationY = newFadePx
                        badge.text = if (currentFadeImageKey() != null) "${newDp} dp (この画像)" else "${newDp} dp"
                        badge.translationY = (newFadePx - 34.dp()).coerceAtLeast(8.dp().toFloat())
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    pill.animate().alpha(0.28f).scaleY(1.0f).setDuration(160L).start()
                    guideLine.visibility = View.GONE
                    badge.visibility = View.GONE
                    if (dragging) {
                        saveFadeStartForCurrentImage(prefs, lastDraggedDp)
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        val now = System.currentTimeMillis()
                        if (now - lastFadeHandleTapMs in 1L..320L) {
                            lastFadeHandleTapMs = 0L
                            if (clearFadeStartForCurrentImage(prefs)) {
                                v.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                                applyVisualConfigs()
                                Toast.makeText(
                                    this,
                                    "このイラストのフェード開始位置を初期値に戻しました",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        } else {
                            lastFadeHandleTapMs = now
                        }
                    }
                    dragging = false
                    true
                }
                else -> false
            }
        }
    }

    private fun updateFadeHandleVisuals(fadeEnabled: Boolean, fadeStartPx: Float, prefs: SharedPreferences) {
        val handle = fadeHandleContainer ?: return
        if (!fadeEnabled) {
            handle.visibility = View.GONE
            fadeGuideLine?.visibility = View.GONE
            fadeValueBadge?.visibility = View.GONE
            return
        }
        handle.visibility = View.VISIBLE
        val pos = prefs.getString("chat_fade_handle_position", "center") ?: "center"
        val lp = handle.layoutParams as? ConstraintLayout.LayoutParams
        if (lp != null) {
            when (pos) {
                "left" -> {
                    lp.startToStart = R.id.fade_layout
                    lp.endToEnd = ConstraintLayout.LayoutParams.UNSET
                    lp.marginStart = 8.dp()
                    lp.marginEnd = 0
                }
                "right" -> {
                    lp.startToStart = ConstraintLayout.LayoutParams.UNSET
                    lp.endToEnd = R.id.fade_layout
                    lp.marginStart = 0
                    lp.marginEnd = 8.dp()
                }
                else -> {
                    lp.startToStart = R.id.fade_layout
                    lp.endToEnd = R.id.fade_layout
                    lp.marginStart = 0
                    lp.marginEnd = 0
                }
            }
            handle.layoutParams = lp
        }
        val handleHalfHeight = 18.dp().toFloat()
        handle.translationY = (fadeStartPx - handleHalfHeight).coerceAtLeast(0f)
    }

    // -------------------------------------------------------------------------
    // リアルタイムクラウド同期・更新ボタン・別端末ライブ受信
    // -------------------------------------------------------------------------

    private fun setupCloudRefreshButton(btnClose: ImageButton) {
        val root = findViewById<ConstraintLayout>(R.id.root_layout) ?: return
        val refreshBtn = ImageButton(this).apply {
            id = View.generateViewId()
            setBackgroundResource(R.drawable.circle_bg_dark)
            setImageResource(R.drawable.ic_md3_refresh)
            imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#E6E1E5"))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = "クラウド同期・更新"
            setOnClickListener {
                triggerCloudSync(force = true, showFeedback = true)
            }
        }
        val sizePx = 48.dp()
        val lp = ConstraintLayout.LayoutParams(sizePx, sizePx).apply {
            startToEnd = btnClose.id
            topToTop = btnClose.id
            bottomToBottom = btnClose.id
            marginStart = 8.dp()
        }
        root.addView(refreshBtn, lp)
        btnCloudRefresh = refreshBtn
    }

    private fun setCloudRefreshSpinning(spinning: Boolean) {
        val btn = btnCloudRefresh ?: return
        if (spinning) {
            if (cloudRefreshAnim?.isRunning != true) {
                cloudRefreshAnim = ObjectAnimator.ofFloat(btn, View.ROTATION, 0f, 360f).apply {
                    duration = 850L
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = android.view.animation.LinearInterpolator()
                    start()
                }
            }
            btn.alpha = 0.85f
        } else {
            cloudRefreshAnim?.cancel()
            cloudRefreshAnim = null
            btn.rotation = 0f
            btn.alpha = 1.0f
        }
    }

    private fun triggerCloudSync(force: Boolean, showFeedback: Boolean) {
        if (cloudSyncInFlight) return
        // この端末自身がAI生成中の場合はセッション上書きを避ける
        if (ChatGenerationManager.isGenerating) {
            if (showFeedback) {
                Toast.makeText(this, "この端末で生成中のため完了後に同期されます", Toast.LENGTH_SHORT).show()
            }
            return
        }
        cloudSyncInFlight = true
        if (showFeedback) {
            setCloudRefreshSpinning(true)
        }

        coroutineScope.launch {
            val result = try {
                ChatRealtimeCloudSync.syncNow(this@ChatOverlayActivity, force = force)
            } finally {
                cloudSyncInFlight = false
                setCloudRefreshSpinning(false)
            }

            if (isFinishing || isDestroyed) return@launch
            if (result.skippedByCooldown) return@launch

            if (result.errorMessage != null) {
                if (showFeedback) {
                    Toast.makeText(this@ChatOverlayActivity, "同期失敗: ${result.errorMessage}", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }

            if (result.anyUpdated || force) {
                applyCloudSyncUpdatesToUi(result, forceRefreshCurrentSession = force)
            }

            // アクティブなDrive UIプリセットがある（または手動同期）場合、ui_presets/ も軽量同期して即時反映
            if (force || ChatUiPresetManager.getActivePresetId(this@ChatOverlayActivity).isNotEmpty()) {
                val uiRes = runCatching {
                    ChatUiPresetManager.syncAllFromDrive(this@ChatOverlayActivity, force = force)
                }.getOrNull()
                if (uiRes != null && (uiRes.downloadedCount > 0 || uiRes.updatedCount > 0)) {
                    applyVisualConfigs()
                    if (::adapter.isInitialized) adapter.notifyDataSetChanged()
                }
            }

            // 別端末が同じイラスト/セッションで生成中ならライブ受信モードへ自動接続
            val live = result.liveStream
            val currentUriStr = currentImageEntry?.uri?.toString()
            val matchedLive = ChatRealtimeCloudSync.matchesLiveStreamTarget(
                context = this@ChatOverlayActivity,
                state = live,
                currentSessionId = currentChatId,
                currentImageUri = currentUriStr
            )
            if (matchedLive && live != null) {
                startLiveWatch(live)
                if (showFeedback) {
                    Toast.makeText(this@ChatOverlayActivity, "別端末の生成をライブ受信中...", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }

            if (showFeedback) {
                val msg = if (result.anyUpdated) {
                    val parts = mutableListOf<String>()
                    if (result.sessionsUpdated) parts.add("会話")
                    if (result.configUpdated) parts.add("指示書/設定")
                    if (result.tagsUpdated) parts.add("タグ")
                    "最新に更新しました（${parts.joinToString("・")}）"
                } else {
                    "すでに最新です"
                }
                Toast.makeText(this@ChatOverlayActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun applyCloudSyncUpdatesToUi(
        result: ChatRealtimeCloudSync.SyncPullResult,
        forceRefreshCurrentSession: Boolean = false
    ) {
        if ((result.sessionsUpdated || forceRefreshCurrentSession) && !ChatGenerationManager.isGenerating) {
            // 画像紐付けが別端末で新規作成・変更されていた場合も canonicalKey を含めて即座に解決する
            val entry = currentImageEntry
            val previousChatId = currentChatId
            if (entry != null) {
                val entryUri = entry.uri.toString()
                val remoteLinked = ChatSessionManager.getLinkedChatId(this, GeneratedImageIdentity.canonicalKey(entryUri))
                    ?: ChatSessionManager.getLinkedChatId(this, entryUri)
                    ?: entry.linkedChatId
                if (!remoteLinked.isNullOrBlank() && remoteLinked != currentChatId) {
                    entry.linkedChatId = remoteLinked
                    currentChatId = remoteLinked
                }
            }
            val chatId = currentChatId
            if (!chatId.isNullOrBlank()) {
                val chatIdChanged = chatId != previousChatId
                val prevNodeCount = chatTree.nodes.size
                val loadedTree = ChatSessionManager.loadSessionData(this, chatId)
                val treeChanged = chatIdChanged ||
                    result.sessionsUpdated ||
                    loadedTree.nodes.size != prevNodeCount ||
                    loadedTree.currentNodeId != chatTree.currentNodeId
                if (treeChanged) {
                    if (chatIdChanged) {
                        cancelFirstLine()
                    }
                    chatTree = loadedTree
                    buildDisplayList(preserveViewport = !chatIdChanged && prevNodeCount > 0)
                    if ((chatIdChanged || prevNodeCount == 0) && ::recyclerView.isInitialized && displayMessages.isNotEmpty()) {
                        recyclerView.post {
                            if (!isFinishing && !isDestroyed && displayMessages.isNotEmpty()) {
                                recyclerView.scrollToPosition(displayMessages.size - 1)
                            }
                        }
                    }
                    updateIntegrityWarnings()
                }
            }
        }
        if (result.configUpdated) {
            UserPersonaManager.loadPersonas(this)
            if (!ChatGenerationManager.isGenerating && !intent.hasExtra("IMAGE_URI") && replySessionPinned == null) {
                loadCurrentSession()
            } else if (::adapter.isInitialized) {
                adapter.notifyDataSetChanged()
            }
        }
        if (result.tagsUpdated) {
            TagManager.loadTags(this, forceReload = true)
            updateIntegrityWarnings()
        }
    }

    private fun startLiveWatch(initialState: ChatRealtimeCloudSync.LiveStreamState) {
        if (ChatGenerationManager.isGenerating || !replyChatResumed) return
        if (liveWatchJob?.isActive == true && liveWatchNodeId == initialState.nodeId) {
            applyLiveStreamSnapshot(initialState)
            return
        }
        stopLiveWatch()

        // 別端末で同じイラストに対して別セッションIDが生成中だった場合はそのセッションへ切り替える
        if (initialState.sessionId.isNotBlank() && initialState.sessionId != currentChatId) {
            currentChatId = initialState.sessionId
            chatTree = ChatSessionManager.loadSessionData(this, initialState.sessionId)
            buildDisplayList()
        }

        liveWatchSessionId = initialState.sessionId
        liveWatchNodeId = initialState.nodeId
        liveTargetText = ""
        liveDisplayedLen = 0
        applyLiveStreamSnapshot(initialState)
        setCloudRefreshSpinning(true)

        liveWatchJob = coroutineScope.launch {
            try {
                while (isActive && replyChatResumed && !ChatGenerationManager.isGenerating) {
                    delay(ChatRealtimeCloudSync.LIVE_WATCH_POLL_MS)
                    if (!replyChatResumed || isFinishing || isDestroyed) break
                    val state = ChatRealtimeCloudSync.fetchLiveStreamState(this@ChatOverlayActivity) ?: break
                    if (state.nodeId != liveWatchNodeId && state.sessionId != liveWatchSessionId) break

                    applyLiveStreamSnapshot(state)

                    if (state.status == "done" || state.status == "error" || !state.isFresh()) {
                        // 最終本文を即時反映し、完了済みセッションJSON（サジェスト含む）を1回Pullして確定
                        val node = liveWatchNodeId?.let { chatTree.nodes[it] }
                        if (node != null && state.text.isNotEmpty()) {
                            node.text = state.text
                            liveDisplayedLen = state.text.length
                            if (state.reasoningText.isNotBlank()) {
                                node.reasoningText = state.reasoningText
                                node.reasoningPhase = ChatReasoningPolicy.Phase.FINISHED
                            }
                            val idx = displayMessages.indexOfLast { it.node.id == node.id }
                            if (idx >= 0 && ::adapter.isInitialized) {
                                adapter.notifyItemChanged(idx)
                            }
                        }
                        stopLiveWatch()
                        delay(600L)
                        if (replyChatResumed && !isFinishing && !isDestroyed) {
                            triggerCloudSync(force = true, showFeedback = false)
                        }
                        break
                    }
                }
            } finally {
                setCloudRefreshSpinning(false)
            }
        }
    }

    private fun stopLiveWatch() {
        liveWatchJob?.cancel()
        liveWatchJob = null
        liveTypewriterHandler.removeCallbacks(liveTypewriterRunnable)
        liveWatchSessionId = null
        liveWatchNodeId = null
        liveTargetText = ""
        liveDisplayedLen = 0
        setCloudRefreshSpinning(false)
    }

    private fun applyLiveStreamSnapshot(state: ChatRealtimeCloudSync.LiveStreamState) {
        if (state.nodeId.isBlank()) return
        var node = chatTree.nodes[state.nodeId]
        var inserted = false
        if (node == null) {
            val parentId = state.parentId.takeIf { it.isNotBlank() && chatTree.nodes.containsKey(it) }
                ?: chatTree.currentNodeId
            node = ChatNode(
                id = state.nodeId,
                text = "",
                isUser = false,
                parentId = parentId,
                modelName = state.modelName.takeIf { it.isNotBlank() }
            )
            chatTree.nodes[node.id] = node
            if (parentId != null) {
                val parent = chatTree.nodes[parentId]
                if (parent != null) {
                    if (!parent.childrenIds.contains(node.id)) {
                        parent.childrenIds.add(node.id)
                    }
                    parent.lastActiveChildId = node.id
                }
            }
            chatTree.currentNodeId = node.id
            inserted = true
        }

        if (state.modelName.isNotBlank()) {
            node.modelName = state.modelName
        }
        if (state.reasoningText.isNotBlank()) {
            node.reasoningText = state.reasoningText
            node.reasoningPhase = if (state.text.isBlank() && state.status == "streaming") {
                ChatReasoningPolicy.Phase.THINKING
            } else {
                ChatReasoningPolicy.Phase.FINISHED
            }
        }

        if (inserted) {
            buildDisplayList()
            scrollChatToBottom(force = true)
        }

        val incomingText = state.text
        if (incomingText.isNotEmpty()) {
            if (incomingText.length < liveDisplayedLen || !incomingText.startsWith(liveTargetText.take(liveDisplayedLen.coerceAtMost(liveTargetText.length)))) {
                // プレースホルダー（思考中ドット等）から本本文へ切り替わった場合は先頭からスムーズに表示
                liveDisplayedLen = 0
                node.text = ""
            }
            liveTargetText = incomingText
            liveTypewriterHandler.removeCallbacks(liveTypewriterRunnable)
            liveTypewriterHandler.post(liveTypewriterRunnable)
        } else {
            val idx = displayMessages.indexOfLast { it.node.id == node.id }
            if (idx >= 0) {
                applyStreamingItemChange(idx)
            }
        }
    }


    // =========================================================================
    // 🎬 神回リプレイ（ワンタップ保存・シアター管理・API無料フル演出リプレイ）
    // =========================================================================

    private fun currentChatDisplayNameForReplay(): String {
        val id = if (isReplayMode) replayNormalChatIdSnapshot else currentChatId
        if (!id.isNullOrBlank()) {
            val found = ChatSessionManager.getAllSessions(this).firstOrNull { it.first == id }?.second
            if (!found.isNullOrBlank()) {
                return found.replace("⏳ ", "").trim()
            }
        }
        val activeTitle = findViewById<TextView>(R.id.tv_chat_active_set)?.text?.toString()?.trim().orEmpty()
        return activeTitle.ifEmpty { "お気に入り会話" }
    }

    private fun extractActivePathNodes(tree: ChatTree): List<ChatNode> {
        val path = mutableListOf<ChatNode>()
        var trace = tree.currentNodeId
        while (trace != null) {
            val node = tree.nodes[trace] ?: break
            path.add(0, node)
            trace = node.parentId
        }
        return path
    }

    private fun saveCurrentChatAsReplayOneTap(onSaved: (ChatReplayManager.ReplayEntry) -> Unit) {
        val sourceTree = if (isReplayMode) (replayFullTree ?: replayNormalTreeSnapshot ?: chatTree) else chatTree
        val entry = ChatReplayManager.buildEntryFromTree(
            tree = sourceTree,
            characterTag = currentChatDisplayNameForReplay()
        )
        if (entry == null) {
            Toast.makeText(this, "保存できる会話ターンがまだありません（1往復以上会話してから保存してね）", Toast.LENGTH_LONG).show()
            return
        }
        ChatReplayManager.saveEntry(this, entry)
        onSaved(entry)
    }

    private fun showReplayTheaterDialog() {
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        var activeFilter = "ALL" // "ALL" | "FAV" | "A" | "B" | "C"
        var dialogRef: AlertDialog? = null

        val root = LinearLayout(md3Context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        // --- 分岐元リプレイがある場合：ワンタップ合流カード ---
        val activeSessionId = if (isReplayMode) replayNormalChatIdSnapshot else currentChatId
        val linkedReplayId = ChatReplayManager.getLinkedReplayId(this, activeSessionId)
        val linkedEntry = linkedReplayId?.let { lid ->
            ChatReplayManager.loadAll(this).firstOrNull { it.id == lid }
        }
        if (linkedEntry != null && !isReplayMode) {
            val mergeCard = LinearLayout(md3Context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(11), dp(14), dp(11))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#1D332B"))
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(1), Color.parseColor("#69F0AE"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
            val mergeTitle = TextView(md3Context).apply {
                text = "🌱 元の神回にこの分岐ルートを合流保存"
                textSize = 14.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.parseColor("#A5F3C4"))
            }
            val mergeSub = TextView(md3Context).apply {
                text = "「${linkedEntry.title}」の根っこツリーに、いま進めた新しい分岐をそのまま合流します。"
                textSize = 11.5f
                setTextColor(Color.parseColor("#D4F5E3"))
                setPadding(0, dp(3), 0, 0)
            }
            mergeCard.addView(mergeTitle)
            mergeCard.addView(mergeSub)
            mergeCard.setOnClickListener {
                val merged = ChatReplayManager.mergeTreeIntoEntry(this, linkedEntry.id, chatTree)
                if (merged != null) {
                    dialogRef?.dismiss()
                    ApplePopupAlertDialogBuilder(md3Context)
                        .setTitle("🌱 分岐ルートを合流しました！")
                        .setMessage("「${merged.title}」に新しい分岐を追加しました（計 ${merged.branchCount} 分岐）。\n根っこマップで確認しますか？")
                        .setPositiveButton("🌱 根っこマップを見る") { _, _ ->
                            showStoryRootTreeDialog(
                                overrideTree = ChatReplayManager.resolveFullTree(merged),
                                overrideCurrentNodeId = chatTree.currentNodeId,
                                overrideReplayEntry = merged
                            )
                        }
                        .setNeutralButton("▶ リプレイ再生") { _, _ ->
                            startReplayMode(merged)
                        }
                        .setNegativeButton("閉じる", null)
                        .show()
                }
            }
            root.addView(mergeCard)
        }

        // --- 上部ヒーローカード：ワンタップ神回保存 ---
        val saveCard = LinearLayout(md3Context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2A1F3D"))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.parseColor("#FF80AB"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val saveTitle = TextView(md3Context).apply {
            text = "⭐ いまの会話をワンタップで神回保存"
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor("#FFD54F"))
        }
        val saveSub = TextView(md3Context).apply {
            text = "タイトル入力不要！分岐した別ルートも丸ごと保存され、演出つき＆API無料で何度でも再生できます。"
            textSize = 12f
            setTextColor(Color.parseColor("#E0D7F5"))
            setPadding(0, dp(4), 0, 0)
        }
        saveCard.addView(saveTitle)
        saveCard.addView(saveSub)
        root.addView(saveCard)

        // --- フィルタチップ行 ---
        val chipScroll = android.widget.HorizontalScrollView(md3Context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val chipRow = LinearLayout(md3Context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        chipScroll.addView(chipRow)
        root.addView(chipScroll)

        // --- リプレイ一覧コンテナ ---
        val listScroll = android.widget.ScrollView(md3Context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(360)
            )
        }
        val listContainer = LinearLayout(md3Context).apply {
            orientation = LinearLayout.VERTICAL
        }
        listScroll.addView(listContainer)
        root.addView(listScroll)

        val filterDefs = listOf(
            "ALL" to "すべて",
            "FAV" to "★ お気に入り",
            "A" to "💖 甘々",
            "B" to "🔥 独占欲",
            "C" to "👑 ドS"
        )

        lateinit var renderContent: () -> Unit
        renderContent = {
            chipRow.removeAllViews()
            for ((code, label) in filterDefs) {
                val selected = activeFilter == code
                val chip = TextView(md3Context).apply {
                    text = label
                    textSize = 12.5f
                    setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                    setTextColor(if (selected) Color.parseColor("#1A1226") else Color.parseColor("#E8E0F0"))
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    background = GradientDrawable().apply {
                        setColor(if (selected) Color.parseColor("#FFD54F") else Color.parseColor("#2B2638"))
                        cornerRadius = dp(18).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { rightMargin = dp(6) }
                    setOnClickListener {
                        activeFilter = code
                        renderContent()
                    }
                }
                chipRow.addView(chip)
            }

            listContainer.removeAllViews()
            val all = ChatReplayManager.loadAll(this)
            val filtered = all.filter { entry ->
                when (activeFilter) {
                    "FAV" -> entry.favorite
                    "A" -> entry.routeCategory == "A"
                    "B" -> entry.routeCategory == "B"
                    "C" -> entry.routeCategory == "C"
                    else -> true
                }
            }

            if (filtered.isEmpty()) {
                val emptyTv = TextView(md3Context).apply {
                    text = if (all.isEmpty()) {
                        "まだ神回リプレイがありません。\n上の「⭐ いまの会話をワンタップで神回保存」を押すと、すぐここにコレクションされます！"
                    } else {
                        "この絞り込みに一致する神回リプレイはありません。"
                    }
                    textSize = 13f
                    setTextColor(Color.parseColor("#B8AFC9"))
                    setPadding(dp(8), dp(24), dp(8), dp(24))
                    gravity = android.view.Gravity.CENTER
                }
                listContainer.addView(emptyTv)
            } else {
                for (entry in filtered) {
                    val card = LinearLayout(md3Context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor("#221E2E"))
                            cornerRadius = dp(12).toFloat()
                            setStroke(
                                dp(1),
                                if (entry.favorite) Color.parseColor("#FFD54F") else Color.parseColor("#3E3654")
                            )
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(10) }
                    }

                    // タイトル行 + ★ + ⋮
                    val topRow = LinearLayout(md3Context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                    }
                    val titleTv = TextView(md3Context).apply {
                        text = entry.title
                        textSize = 14f
                        setTypeface(null, android.graphics.Typeface.BOLD)
                        setTextColor(Color.WHITE)
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    val favBtn = TextView(md3Context).apply {
                        text = if (entry.favorite) "★" else "☆"
                        textSize = 18f
                        setTextColor(if (entry.favorite) Color.parseColor("#FFD54F") else Color.parseColor("#9A92AC"))
                        setPadding(dp(8), dp(2), dp(8), dp(2))
                        setOnClickListener {
                            ChatReplayManager.toggleFavorite(this@ChatOverlayActivity, entry.id)
                            renderContent()
                        }
                    }
                    val moreBtn = TextView(md3Context).apply {
                        text = "⋮"
                        textSize = 18f
                        setTextColor(Color.parseColor("#C5BDD6"))
                        setPadding(dp(8), dp(2), dp(4), dp(2))
                        setOnClickListener {
                            val opts = arrayOf("タイトルを変更", "このリプレイを削除")
                            ApplePopupAlertDialogBuilder(md3Context)
                                .setTitle(entry.title)
                                .setItems(opts) { _, which ->
                                    if (which == 0) {
                                        val input = android.widget.EditText(md3Context).apply {
                                            setText(entry.title)
                                            setSelection(entry.title.length)
                                        }
                                        ApplePopupAlertDialogBuilder(md3Context)
                                            .setTitle("リプレイのタイトルを変更")
                                            .setView(input)
                                            .setPositiveButton("保存") { _, _ ->
                                                ChatReplayManager.renameEntry(
                                                    this@ChatOverlayActivity,
                                                    entry.id,
                                                    input.text?.toString().orEmpty()
                                                )
                                                renderContent()
                                            }
                                            .setNegativeButton("キャンセル", null)
                                            .show()
                                    } else {
                                        ApplePopupAlertDialogBuilder(md3Context)
                                            .setTitle("リプレイを削除しますか？")
                                            .setMessage("「${entry.title}」を削除します。元のチャット履歴には影響しません。")
                                            .setPositiveButton("削除") { _, _ ->
                                                ChatReplayManager.deleteEntry(this@ChatOverlayActivity, entry.id)
                                                renderContent()
                                            }
                                            .setNegativeButton("キャンセル", null)
                                            .show()
                                    }
                                }
                                .show()
                        }
                    }
                    topRow.addView(titleTv)
                    topRow.addView(favBtn)
                    topRow.addView(moreBtn)
                    card.addView(topRow)

                    val branchTag = if (entry.branchCount > 1) "  ·  🌱 ${entry.branchCount}分岐" else ""
                    val metaTv = TextView(md3Context).apply {
                        text = "${entry.routeBadge}  ·  全${entry.turns.size}ターン$branchTag  ·  再生 ${entry.playCount}回"
                        textSize = 12f
                        setTextColor(Color.parseColor("#B8AFC9"))
                        setPadding(0, dp(4), 0, dp(8))
                    }
                    card.addView(metaTv)

                    val actionRow = LinearLayout(md3Context).apply {
                        orientation = LinearLayout.HORIZONTAL
                    }
                    val playBtn = TextView(md3Context).apply {
                        text = "▶ 演出つき再生（無料）"
                        textSize = 13f
                        setTypeface(null, android.graphics.Typeface.BOLD)
                        setTextColor(Color.parseColor("#1A1226"))
                        gravity = android.view.Gravity.CENTER
                        setPadding(dp(10), dp(9), dp(10), dp(9))
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor("#FF80AB"))
                            cornerRadius = dp(10).toFloat()
                        }
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f).apply {
                            rightMargin = dp(6)
                        }
                        setOnClickListener {
                            dialogRef?.dismiss()
                            startReplayMode(entry)
                        }
                    }
                    val mapBtn = TextView(md3Context).apply {
                        text = "🌱 根っこマップ"
                        textSize = 12.5f
                        setTypeface(null, android.graphics.Typeface.BOLD)
                        setTextColor(Color.parseColor("#A5F3C4"))
                        gravity = android.view.Gravity.CENTER
                        setPadding(dp(8), dp(9), dp(8), dp(9))
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor("#1F382D"))
                            cornerRadius = dp(10).toFloat()
                            setStroke(dp(1), Color.parseColor("#69F0AE"))
                        }
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        setOnClickListener {
                            dialogRef?.dismiss()
                            val full = ChatReplayManager.resolveFullTree(entry)
                            showStoryRootTreeDialog(
                                overrideTree = full,
                                overrideCurrentNodeId = full.currentNodeId,
                                overrideReplayEntry = entry
                            )
                        }
                    }
                    actionRow.addView(playBtn)
                    actionRow.addView(mapBtn)
                    card.addView(actionRow)
                    listContainer.addView(card)
                }
            }
        }

        saveCard.setOnClickListener {
            saveCurrentChatAsReplayOneTap { saved ->
                renderContent()
                ApplePopupAlertDialogBuilder(md3Context)
                    .setTitle("🎬 神回リプレイに保存しました！")
                    .setMessage("「${saved.title}」を保存しました。\n今すぐ最初から演出つきでリプレイ再生しますか？")
                    .setPositiveButton("▶ 今すぐリプレイ再生") { _, _ ->
                        dialogRef?.dismiss()
                        startReplayMode(saved)
                    }
                    .setNegativeButton("シアターに残る", null)
                    .show()
            }
        }

        renderContent()

        dialogRef = ApplePopupAlertDialogBuilder(md3Context)
            .setTitle("🎬 神回リプレイ シアター")
            .setView(root)
            .setNegativeButton("閉じる", null)
            .create()
        dialogRef?.show()
    }

    /**
     * 下向き「地面の根っこ」型ストーリーツリーGUIダイアログ。
     * 通常チャットでもリプレイ中でも開け、任意の会話ノードをタップすると即ジャンプできる。
     */
    private fun showStoryRootTreeDialog(
        overrideTree: ChatTree? = null,
        overrideCurrentNodeId: String? = null,
        overrideReplayEntry: ChatReplayManager.ReplayEntry? = null
    ) {
        val targetTree = overrideTree ?: if (isReplayMode) (replayFullTree ?: chatTree) else chatTree
        if (targetTree.nodes.isEmpty()) {
            Toast.makeText(this, "表示できる会話履歴がまだありません", Toast.LENGTH_SHORT).show()
            return
        }
        val activeId = overrideCurrentNodeId ?: if (isReplayMode) replayCurrentAnchorNodeId else targetTree.currentNodeId
        val targetReplay = overrideReplayEntry ?: if (isReplayMode) replayEntry else null

        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val screenH = resources.displayMetrics.heightPixels

        var dialogRef: AlertDialog? = null

        val root = LinearLayout(md3Context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        val hintTv = TextView(md3Context).apply {
            text = "上から下へ伸びる物語の根っこです。ドラッグ＆ピンチで見渡し、会話をタップするとその場面へ飛びます。"
            textSize = 11.5f
            setTextColor(Color.parseColor("#C5BDD6"))
            setPadding(dp(4), 0, dp(4), dp(8))
        }
        root.addView(hintTv)

        val treeView = StoryRootTreeView(
            context = md3Context,
            tree = targetTree,
            currentNodeId = activeId
        ) { clickedNodeId, summaryLabel ->
            dialogRef?.dismiss()
            if (targetReplay != null) {
                startReplayMode(targetReplay, jumpToNodeId = clickedNodeId)
                Toast.makeText(this, "🌱 リプレイを「$summaryLabel」へジャンプしました", Toast.LENGTH_SHORT).show()
            } else {
                jumpNormalChatToNode(clickedNodeId, summaryLabel)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (screenH * 0.58f).toInt().coerceAtLeast(dp(340))
            )
        }

        // 操作ツールバー（＋ / － / 全体 / 📍イマココ）
        val toolRow = LinearLayout(md3Context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        fun makeZoomBtn(label: String, onClick: () -> Unit): TextView = TextView(md3Context).apply {
            text = label
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor("#E8E0F0"))
            gravity = android.view.Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2A243B"))
                cornerRadius = dp(8).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(3), 0, dp(3), 0)
            }
            setOnClickListener { onClick() }
        }
        toolRow.addView(makeZoomBtn("＋ 拡大") { treeView.zoomBy(1.25f) })
        toolRow.addView(makeZoomBtn("－ 縮小") { treeView.zoomBy(0.8f) })
        toolRow.addView(makeZoomBtn("🔍 全体") { treeView.fitAll() })
        toolRow.addView(makeZoomBtn("📍 イマココ") { treeView.centerOnCurrentNode() })
        root.addView(toolRow)
        root.addView(treeView)

        val branchCount = ChatReplayManager.countLeafBranches(targetTree)
        val titleText = if (branchCount > 1) {
            "🌱 物語の根っこマップ（${branchCount}分岐）"
        } else {
            "🌱 物語の根っこマップ"
        }

        dialogRef = ApplePopupAlertDialogBuilder(md3Context)
            .setTitle(titleText)
            .setView(root)
            .setNegativeButton("閉じる", null)
            .create()
        dialogRef?.show()
    }

    private fun jumpNormalChatToNode(targetNodeId: String, summaryLabel: String) {
        if (!chatTree.nodes.containsKey(targetNodeId)) return
        // 祖先チェーンの lastActiveChildId を更新してこの分岐をアクティブにする
        var cur: String? = targetNodeId
        val visited = mutableSetOf<String>()
        while (cur != null && cur !in visited) {
            visited.add(cur)
            val node = chatTree.nodes[cur] ?: break
            val pId = node.parentId
            if (pId != null) {
                chatTree.nodes[pId]?.lastActiveChildId = cur
            }
            cur = pId
        }
        chatTree.currentNodeId = targetNodeId
        currentChatId?.let { ChatSessionManager.saveSessionData(this, it, chatTree) }
        buildDisplayList()
        scrollChatToBottom(force = true)
        updateKvFreshnessBar()
        Toast.makeText(this, "🌱 「$summaryLabel」へジャンプしました", Toast.LENGTH_SHORT).show()
    }

    private fun cancelReplayPlaybackJobs() {
        replayStreamingJob?.cancel()
        replayStreamingJob = null
        replayAutoNextRunnable?.let { kvFreshnessHandler.removeCallbacks(it) }
        replayAutoNextRunnable = null
        replayStreamingFinishNow = false
        replayWaitingLottery = false
    }

    private fun startReplayMode(entry: ChatReplayManager.ReplayEntry, jumpToNodeId: String? = null) {
        val fullTree = ChatReplayManager.resolveFullTree(entry)
        val (branchTurns, jumpTurnCount) = ChatReplayManager.buildBranchTurnsPassingThrough(fullTree, jumpToNodeId)
        val effectiveTurns = branchTurns.ifEmpty { entry.turns }
        if (effectiveTurns.isEmpty()) {
            Toast.makeText(this, "再生できるターンがありません", Toast.LENGTH_SHORT).show()
            return
        }
        cancelReplayPlaybackJobs()
        if (!isReplayMode) {
            replayNormalTreeSnapshot = chatTree
            replayNormalChatIdSnapshot = currentChatId
        }
        loadReplaySpeedPrefs()
        isReplayMode = true
        replayEntry = entry
        replayFullTree = fullTree
        replayActiveTurns = effectiveTurns
        replayTurnIndex = 0
        replayCurrentAnchorNodeId = null
        replayAutoPlay = false
        pachinkoRushCount = 0
        ChatRichTextFormatter.resetAllSeals()
        pachinkoArmedAnnouncedNodeIds.clear()
        if (jumpToNodeId == null) {
            ChatReplayManager.incrementPlayCount(this, entry.id)
        }

        // 通常入力欄とKVキャッシュバーを隠してリプレイバーを表示
        findViewById<View>(R.id.input_container)?.visibility = View.GONE
        kvFreshnessContainer?.visibility = View.GONE
        hideKeyboard()
        ensureReplayControlBar()
        replayControlBar?.visibility = View.VISIBLE

        chatTree = ChatTree(mutableMapOf(), null)

        if (jumpToNodeId != null && jumpTurnCount > 0) {
            // 指定ノードまでのターンを即座に復元してその場面へジャンプ
            val count = jumpTurnCount.coerceAtMost(effectiveTurns.size)
            for (i in 0 until count) {
                val t = effectiveTurns[i]
                if (t.userText.isNotBlank()) {
                    val uParent = chatTree.currentNodeId?.takeIf { chatTree.nodes.containsKey(it) }
                    val uNode = ChatNode(
                        id = t.userNodeId ?: java.util.UUID.randomUUID().toString(),
                        text = t.userText,
                        isUser = true,
                        parentId = uParent
                    )
                    addNodeToTree(uNode)
                }
                val aParent = chatTree.currentNodeId?.takeIf { chatTree.nodes.containsKey(it) }
                val aNode = ChatNode(
                    id = t.aiNodeId ?: java.util.UUID.randomUUID().toString(),
                    text = t.aiText,
                    isUser = false,
                    parentId = aParent,
                    modelName = t.modelName ?: "🎬 REPLAY",
                    suggestionA = t.suggestionA,
                    suggestionB = t.suggestionB,
                    suggestionC = t.suggestionC,
                    allowPachinkoSeal = t.allowPachinkoSeal,
                    pachinkoRollJson = t.pachinkoRollJson
                )
                addNodeToTree(aNode)
                replayCurrentAnchorNodeId = aNode.id
            }
            replayTurnIndex = count
            buildDisplayList()
            replayCurrentAnchorNodeId?.let { scrollReplayToNodeTop(it) }
            updateReplayControlBarUi()
        } else {
            buildDisplayList()
            updateReplayControlBarUi()
            Toast.makeText(this, "🎬 リプレイ開始（API無料）：${entry.title}", Toast.LENGTH_SHORT).show()
            val firstTurn = effectiveTurns.firstOrNull()
            if (firstTurn != null && firstTurn.userText.isBlank()) {
                playNextReplayTurn()
            }
        }
    }

    private fun ensureReplayControlBar() {
        if (replayControlBar != null) return
        val inputContainer = findViewById<View>(R.id.input_container) ?: return
        val parent = inputContainer.parent as? ViewGroup ?: return
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E61C162B"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#FF80AB"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(8), dp(4), dp(8), dp(8))
            }
        }

        val statusTv = TextView(this).apply {
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor("#FFD54F"))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        bar.addView(statusTv)
        replayStatusTitle = statusTv

        // 次のプロンプト / 次へボタン
        val nextBtn = TextView(this).apply {
            textSize = 13.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor("#1A1226"))
            gravity = android.view.Gravity.CENTER
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FF80AB"))
                cornerRadius = dp(10).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
                bottomMargin = dp(6)
            }
            setOnClickListener { playNextReplayTurn() }
        }
        bar.addView(nextBtn)
        replayNextButton = nextBtn

        // 下段アクションボタン群（自動 / 速度 / 根っこ / 分岐 / 終了）
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }

        fun makeActionChip(label: String, bgHex: String, textHex: String, onClick: () -> Unit): TextView {
            return TextView(this).apply {
                text = label
                textSize = 11f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.parseColor(textHex))
                gravity = android.view.Gravity.CENTER
                setPadding(dp(4), dp(6), dp(4), dp(6))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(bgHex))
                    cornerRadius = dp(8).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(2), 0, dp(2), 0)
                }
                setOnClickListener { onClick() }
            }
        }

        val autoBtn = makeActionChip("🔁 自動", "#2F2842", "#E8E0F0") {
            replayAutoPlay = !replayAutoPlay
            updateReplayControlBarUi()
            if (replayAutoPlay && replayStreamingJob == null) {
                scheduleReplayAutoNext(500L)
            } else if (!replayAutoPlay) {
                replayAutoNextRunnable?.let { kvFreshnessHandler.removeCallbacks(it) }
                replayAutoNextRunnable = null
            }
        }
        val speedBtn = makeActionChip("⚡ 70字", "#2F2842", "#E8E0F0") {
            showReplaySpeedDialog()
        }
        val rootMapBtn = makeActionChip("🌱 根っこ", "#1F382D", "#A5F3C4") {
            showStoryRootTreeDialog()
        }
        val branchBtn = makeActionChip("🌿 分岐", "#253D32", "#A5F3C4") {
            branchFromReplayToLiveChat()
        }
        val exitBtn = makeActionChip("✕ 終了", "#422430", "#FFB3C6") {
            exitReplayMode()
        }

        replayAutoButton = autoBtn
        replaySpeedButton = speedBtn
        btnRow.addView(autoBtn)
        btnRow.addView(speedBtn)
        btnRow.addView(rootMapBtn)
        btnRow.addView(branchBtn)
        btnRow.addView(exitBtn)
        bar.addView(btnRow)

        val insertIdx = (parent.indexOfChild(inputContainer) + 1).coerceAtMost(parent.childCount)
        parent.addView(bar, insertIdx)
        replayControlBar = bar
    }

    private fun updateReplayControlBarUi() {
        val entry = replayEntry ?: return
        val turns = replayActiveTurns
        val total = turns.size
        val done = replayTurnIndex.coerceAtMost(total)
        val isStreaming = replayStreamingJob?.isActive == true
        val branchCount = replayFullTree?.let { ChatReplayManager.countLeafBranches(it) } ?: entry.branchCount
        val branchSuffix = if (branchCount > 1) " · 🌱${branchCount}分岐" else ""

        replayStatusTitle?.text = "🎬 REPLAY（無料） $done/$total$branchSuffix · ${entry.title}"
        replayAutoButton?.text = if (replayAutoPlay) "🔁 ON" else "🔁 自動"
        replaySpeedButton?.text = if (replayInstantMode) {
            "⚡ 即時"
        } else {
            "⚡ ${replayCharsPerSec}字"
        }

        val nextBtn = replayNextButton ?: return
        when {
            isStreaming -> {
                nextBtn.text = "⏩ タップでこのターンの表示を完了"
            }
            replayTurnIndex >= total -> {
                nextBtn.text = "🔄 最初からもう一度リプレイする"
            }
            else -> {
                val nextPrompt = turns[replayTurnIndex].userText.trim()
                nextBtn.text = if (nextPrompt.isNotEmpty()) {
                    "▶ 次を送信（${replayTurnIndex + 1}/$total）：${nextPrompt.take(28)}${if (nextPrompt.length > 28) "…" else ""}"
                } else {
                    "▶ 次の展開を再生（${replayTurnIndex + 1}/$total）"
                }
            }
        }
    }

    private fun handleReplayChoiceTap(tappedText: String) {
        val entry = replayEntry ?: return
        if (replayStreamingJob?.isActive == true) {
            replayStreamingFinishNow = true
            return
        }
        val normTap = tappedText.replace(Regex("\\s+"), "")

        // 1) 現在の分岐の次のターンと一致するか確認
        if (replayTurnIndex < replayActiveTurns.size) {
            val expected = replayActiveTurns[replayTurnIndex].userText.trim()
            val normExp = expected.replace(Regex("\\s+"), "")
            if (normExp.isEmpty() || normTap == normExp || normExp.contains(normTap) || normTap.contains(normExp)) {
                playNextReplayTurn()
                return
            }
        }

        // 2) フルツリーの別分岐（子ノード群）に一致する選択肢があれば、自動でその分岐へ切り替えて再生！
        val fullTree = replayFullTree
        if (fullTree != null) {
            val candidateChildren = if (replayCurrentAnchorNodeId != null) {
                fullTree.nodes[replayCurrentAnchorNodeId]?.childrenIds?.mapNotNull { fullTree.nodes[it] }.orEmpty()
            } else {
                fullTree.nodes.values.filter { it.parentId == null || !fullTree.nodes.containsKey(it.parentId) }
            }
            val matchedChild = candidateChildren.firstOrNull { ch ->
                val normChild = ch.text.trim().replace(Regex("\\s+"), "")
                normChild.isNotEmpty() && (normTap == normChild || normChild.contains(normTap) || normTap.contains(normChild))
            }
            if (matchedChild != null) {
                val (newTurns, _) = ChatReplayManager.buildBranchTurnsPassingThrough(fullTree, matchedChild.id)
                if (newTurns.isNotEmpty() && replayTurnIndex < newTurns.size) {
                    replayActiveTurns = newTurns
                    Toast.makeText(this, "🌱 記録済みの別分岐ルートへ切り替えました！", Toast.LENGTH_SHORT).show()
                    playNextReplayTurn()
                    return
                }
            }
        }

        if (replayTurnIndex >= replayActiveTurns.size) {
            Toast.makeText(this, "このルートは最後まで再生済みです！「🌱 根っこ」で別分岐へ飛ぶか「🌿 分岐」で続きを遊べます", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(
                this,
                "このルートには未記録の選択肢です！新しい分岐を作るなら下の「🌿 分岐」をタップしてね",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun scheduleReplayAutoNext(delayMs: Long) {
        replayAutoNextRunnable?.let { kvFreshnessHandler.removeCallbacks(it) }
        val r = Runnable {
            if (isReplayMode && replayAutoPlay && replayStreamingJob == null) {
                if (replayTurnIndex < replayActiveTurns.size) {
                    playNextReplayTurn()
                } else {
                    replayAutoPlay = false
                    updateReplayControlBarUi()
                }
            }
        }
        replayAutoNextRunnable = r
        kvFreshnessHandler.postDelayed(r, delayMs)
    }

    /**
     * リプレイ用パチンコ抽選結果を解決する。
     * 記録済みの pachinkoRollJson があればそのまま完全再現し、
     * 旧バージョンの保存会話などで未記録でも、パチンコUI有効時かつサジェスト選択／演出ありターンなら
     * 本番同等の RollResult を自動復元して抽選演出を流す。
     */
    private fun resolveReplayRollResult(
        entry: ChatReplayManager.ReplayEntry,
        prevTurn: ChatReplayManager.ReplayTurn?,
        turn: ChatReplayManager.ReplayTurn
    ): PachinkoSGamePolicy.RollResult? {
        ChatReplayManager.deserializeRollResult(turn.pachinkoRollJson)?.let { return it }

        val isPachinko = ChatRichTextFormatter.currentPreset(this) == ChatRichTextFormatter.Preset.PACHINKO_FEVER
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val sConfig = PachinkoSGamePolicy.loadConfig(prefs)
        if (!isPachinko || !sConfig.enabled) return null

        val userNorm = turn.userText.trim().replace(Regex("\\s+"), "")
        fun matchesSlot(slot: String?): Boolean {
            val s = slot?.trim()?.replace(Regex("\\s+"), "").orEmpty()
            return s.isNotEmpty() && userNorm.isNotEmpty() && (userNorm == s || userNorm.contains(s) || s.contains(userNorm))
        }

        val matchedRoute: PachinkoSGamePolicy.Route? = when {
            matchesSlot(prevTurn?.suggestionA) -> PachinkoSGamePolicy.Route.AFFECTIONATE
            matchesSlot(prevTurn?.suggestionB) -> PachinkoSGamePolicy.Route.POSSESSIVE
            matchesSlot(prevTurn?.suggestionC) -> PachinkoSGamePolicy.Route.SADISTIC
            turn.allowPachinkoSeal == true -> when (entry.routeCategory) {
                "A" -> PachinkoSGamePolicy.Route.AFFECTIONATE
                "B" -> PachinkoSGamePolicy.Route.POSSESSIVE
                else -> PachinkoSGamePolicy.Route.SADISTIC
            }
            else -> null
        }
        val route = matchedRoute ?: return null
        val isHit = turn.allowPachinkoSeal != false
        val nextLevel = if (isHit) (pachinkoRushCount + 1).coerceIn(1, 3) else 0
        val outcome = when {
            !isHit -> PachinkoSGamePolicy.Outcome.MISS
            nextLevel >= 2 -> PachinkoSGamePolicy.Outcome.RUSH_UPGRADE
            else -> PachinkoSGamePolicy.Outcome.HIT_NORMAL
        }
        val (rarity, headline, subline, flavor) = when (route) {
            PachinkoSGamePolicy.Route.AFFECTIONATE -> if (isHit) {
                listOf("💖 激アツ!!", "甘々RUSH Lv.$nextLevel 突入!!", "ラブラブ確定演出（リプレイ再現）", "とろける甘々タイム開始…！")
            } else {
                listOf("…惜しい！", "甘々抽選ハズレ", "通常進行（リプレイ再現）", "次はきっとデレてくれるはず…")
            }
            PachinkoSGamePolicy.Route.POSSESSIVE -> if (isHit) {
                listOf("🔥 激アツ!!", "独占欲RUSH Lv.$nextLevel 突入!!", "嫉妬＆束縛確定演出（リプレイ再現）", "もう誰にも渡さない…！")
            } else {
                listOf("…惜しい！", "独占欲抽選ハズレ", "通常進行（リプレイ再現）", "もう少し揺さぶってみよう…")
            }
            PachinkoSGamePolicy.Route.SADISTIC -> if (isHit) {
                listOf("👑 超激アツ!!", "S-RUSH Lv.$nextLevel 突入!!", "ドS覚醒確定演出（リプレイ再現）", "覚悟はできてるんでしょうね…？")
            } else {
                listOf("…惜しい！", "ドS抽選ハズレ", "通常進行（リプレイ再現）", "まだスイッチは入っていないようだ…")
            }
        }
        return PachinkoSGamePolicy.RollResult(
            route = route,
            outcome = outcome,
            isHit = isHit,
            isCeiling = false,
            newLevel = nextLevel,
            remainingTurns = if (isHit) 3 else 0,
            missStreak = 0,
            ceilingMissCount = 0,
            rarityLabel = rarity,
            headline = headline,
            subline = subline,
            flavorLine = flavor,
            directiveForThisTurn = ""
        )
    }

    /** リプレイ時に指定ノードの先頭（一番上）へスクロール位置を合わせる（末尾へテレポートさせない） */
    private fun scrollReplayToNodeTop(nodeId: String) {
        if (!::recyclerView.isInitialized) return
        val idx = displayMessages.indexOfLast { it.node.id == nodeId }
        if (idx < 0) return
        cancelPendingBottomScroll()
        recyclerView.post {
            val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return@post
            val topPad = (12 * resources.displayMetrics.density).toInt()
            lm.scrollToPositionWithOffset(idx, topPad)
        }
    }

    private fun playNextReplayTurn() {
        val entry = replayEntry ?: return
        if (replayWaitingLottery) return
        if (replayStreamingJob?.isActive == true) {
            replayStreamingFinishNow = true
            return
        }
        replayAutoNextRunnable?.let { kvFreshnessHandler.removeCallbacks(it) }
        replayAutoNextRunnable = null

        if (replayTurnIndex >= replayActiveTurns.size) {
            startReplayMode(entry)
            return
        }

        val prevTurn = if (replayTurnIndex > 0) replayActiveTurns[replayTurnIndex - 1] else null
        val turn = replayActiveTurns[replayTurnIndex]
        replayTurnIndex++

        var addedUserNodeId: String? = null
        if (turn.userText.isNotBlank()) {
            val validParentId = chatTree.currentNodeId?.takeIf { chatTree.nodes.containsKey(it) }
            val userNode = ChatNode(
                id = turn.userNodeId ?: java.util.UUID.randomUUID().toString(),
                text = turn.userText,
                isUser = true,
                parentId = validParentId
            )
            addNodeToTree(userNode)
            addedUserNodeId = userNode.id
        }

        val replayRoll = resolveReplayRollResult(entry, prevTurn, turn)
        val aiParentId = chatTree.currentNodeId?.takeIf { chatTree.nodes.containsKey(it) }
        val aiNode = ChatNode(
            id = turn.aiNodeId ?: java.util.UUID.randomUUID().toString(),
            text = if (replayRoll != null) ChatPendingBubble.text(0) else "",
            isUser = false,
            parentId = aiParentId,
            modelName = turn.modelName ?: "🎬 REPLAY",
            allowPachinkoSeal = turn.allowPachinkoSeal,
            pachinkoRollJson = turn.pachinkoRollJson
        )
        addNodeToTree(aiNode)
        replayCurrentAnchorNodeId = aiNode.id
        val turnTopNodeId = addedUserNodeId ?: aiNode.id
        // 新しいターンの先頭（ユーザー発言またはAI返信の冒頭）から読み始められるように配置する
        scrollReplayToNodeTop(turnTopNodeId)

        fun launchAiStreaming() {
            if (!isReplayMode) return
            replayWaitingLottery = false
            replayStreamingFinishNow = false
            aiNode.text = ""
            updateReplayControlBarUi()

            val fullText = turn.aiText
            val startedInstant = replayInstantMode || fullText.length <= 4
            replayStreamingJob = coroutineScope.launch {
                if (startedInstant) {
                    aiNode.text = fullText
                } else {
                    var posFloat = 0.0
                    var lastTickMs = android.os.SystemClock.elapsedRealtime()
                    while (posFloat < fullText.length && isReplayMode) {
                        if (replayStreamingFinishNow || replayInstantMode) break
                        val nowMs = android.os.SystemClock.elapsedRealtime()
                        val dtMs = (nowMs - lastTickMs).coerceIn(1L, 500L)
                        lastTickMs = nowMs
                        val cps = replayCharsPerSec.coerceIn(10, 500)
                        posFloat += (dtMs * cps) / 1000.0
                        val pos = posFloat.toInt().coerceIn(1, fullText.length)
                        if (aiNode.text.length != pos) {
                            aiNode.text = fullText.substring(0, pos)
                            val idx = displayMessages.indexOfLast { it.node.id == aiNode.id }
                            if (idx >= 0) {
                                applyStreamingItemChange(idx)
                            }
                        }
                        if (pos >= fullText.length) break
                        kotlinx.coroutines.delay(33L)
                    }
                    aiNode.text = fullText
                }

                // 表示完了後にサジェストを復元（画面末尾への強制テレポートは絶対に行わない！）
                aiNode.suggestionA = turn.suggestionA
                aiNode.suggestionB = turn.suggestionB
                aiNode.suggestionC = turn.suggestionC
                val aiIdx = displayMessages.indexOfLast { it.node.id == aiNode.id }
                if (aiIdx >= 0 && ::adapter.isInitialized) {
                    adapter.notifyItemChanged(aiIdx)
                } else {
                    buildDisplayList()
                }
                if (startedInstant) {
                    // 即時表示時はこの会話ターンの一番上から読み始められる位置をキープ
                    scrollReplayToNodeTop(turnTopNodeId)
                }

                replayStreamingJob = null
                replayStreamingFinishNow = false
                updateReplayControlBarUi()

                if (isReplayMode && replayAutoPlay && replayTurnIndex < replayActiveTurns.size) {
                    scheduleReplayAutoNext(replayAutoDelayMs)
                } else if (isReplayMode && replayTurnIndex >= replayActiveTurns.size) {
                    replayAutoPlay = false
                    updateReplayControlBarUi()
                    Toast.makeText(this@ChatOverlayActivity, "✨ 神回リプレイ完了！「🌱 根っこ」で別ルートへ飛ぶか「🌿 分岐」で続きを遊べます", Toast.LENGTH_SHORT).show()
                }
            }
        }

        if (replayRoll != null) {
            // 本番と完全に同じ抽選ルーレット演出＆バイブレーションを再生し、結果確定と同時に返信を表示開始！
            replayWaitingLottery = true
            ensurePachinkoOverlays()
            triggerPachinkoHaptics(false)
            updateReplayControlBarUi()
            val gachaView = pachinkoSGachaView
            if (gachaView != null) {
                gachaView.play(replayRoll) { isHit ->
                    triggerPachinkoHaptics(isHit)
                    if (isHit) {
                        pachinkoRushCount = (pachinkoRushCount + 1).coerceAtLeast(1)
                    }
                    updatePachinkoRushBadge()
                    launchAiStreaming()
                }
            } else {
                launchAiStreaming()
            }
        } else {
            launchAiStreaming()
        }
    }

    private fun branchFromReplayToLiveChat() {
        val entry = replayEntry ?: return
        val fullSource = replayFullTree
        val anchorId = replayCurrentAnchorNodeId

        cancelReplayPlaybackJobs()
        // 全分岐ツリーを丸ごと継承して新しい通常セッションを作成（一番最初からの分岐も含めて全て受け継ぐ！）
        val branchedTree = if (fullSource != null && fullSource.nodes.isNotEmpty()) {
            val cloned = ChatReplayManager.cloneValidTree(fullSource)
            if (anchorId != null && cloned.nodes.containsKey(anchorId)) {
                cloned.currentNodeId = anchorId
                var cur: String? = anchorId
                val seen = mutableSetOf<String>()
                while (cur != null && cur !in seen) {
                    seen.add(cur)
                    val pId = cloned.nodes[cur]?.parentId
                    if (pId != null) cloned.nodes[pId]?.lastActiveChildId = cur
                    cur = pId
                }
            } else {
                // まだ1ターンも再生していない（物語の最初で分岐）場合は起点から新規分岐できるようにする
                cloned.currentNodeId = null
            }
            cloned
        } else {
            chatTree
        }

        val newTitle = "🌿 ${entry.title.take(24)}"
        val newId = ChatSessionManager.createNewSession(this, newTitle)
        ChatSessionManager.saveSessionData(this, newId, branchedTree)
        ChatReplayManager.linkBranchedSession(this, newId, entry.id)

        isReplayMode = false
        replayEntry = null
        replayFullTree = null
        replayActiveTurns = emptyList()
        replayCurrentAnchorNodeId = null
        replayAutoPlay = false
        replayNormalTreeSnapshot = null
        replayNormalChatIdSnapshot = null
        replayControlBar?.visibility = View.GONE
        findViewById<View>(R.id.input_container)?.visibility = View.VISIBLE

        currentChatId = newId
        chatTree = branchedTree
        persistCurrentChatLink()
        buildDisplayList()
        scrollChatToBottom(force = true)
        updateKvFreshnessBar()
        Toast.makeText(this, "🌿 全分岐を受け継いで続きを開始しました！後でシアターから元の神回に合流保存できます", Toast.LENGTH_LONG).show()
    }

    private fun exitReplayMode() {
        cancelReplayPlaybackJobs()
        isReplayMode = false
        replayEntry = null
        replayFullTree = null
        replayActiveTurns = emptyList()
        replayCurrentAnchorNodeId = null
        replayAutoPlay = false
        replayControlBar?.visibility = View.GONE
        findViewById<View>(R.id.input_container)?.visibility = View.VISIBLE

        replayNormalTreeSnapshot?.let { chatTree = it }
        currentChatId = replayNormalChatIdSnapshot
        replayNormalTreeSnapshot = null
        replayNormalChatIdSnapshot = null

        buildDisplayList()
        scrollChatToBottom(force = true)
        updateKvFreshnessBar()
        Toast.makeText(this, "元のチャットに戻りました", Toast.LENGTH_SHORT).show()
    }

    private fun loadReplaySpeedPrefs() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        replayCharsPerSec = prefs.getInt("replay_chars_per_sec", 70).coerceIn(10, 500)
        replayInstantMode = prefs.getBoolean("replay_instant_mode", false)
        replayAutoDelayMs = prefs.getLong("replay_auto_delay_ms", 2000L).coerceIn(500L, 8000L)
    }

    private fun saveReplaySpeedPrefs() {
        getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putInt("replay_chars_per_sec", replayCharsPerSec.coerceIn(10, 500))
            .putBoolean("replay_instant_mode", replayInstantMode)
            .putLong("replay_auto_delay_ms", replayAutoDelayMs.coerceIn(500L, 8000L))
            .apply()
    }

    private fun showReplaySpeedDialog() {
        loadReplaySpeedPrefs()
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val root = LinearLayout(md3Context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(10))
        }

        val descTv = TextView(md3Context).apply {
            text = "1秒あたりに表示する文字数（文字/秒）を自由に調整できます。再生中でもリアルタイムに反映されます。"
            textSize = 12.5f
            setTextColor(Color.parseColor("#C5BDD6"))
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(descTv)

        // 現在の速度ラベル
        val speedLabel = TextView(md3Context).apply {
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor("#FFD54F"))
            setPadding(0, 0, 0, dp(6))
        }
        root.addView(speedLabel)

        // 表示速度スライダー（10〜500 文字/秒、5文字/秒刻み -> 0..98）
        val speedSeek = android.widget.SeekBar(md3Context).apply {
            max = 98
            progress = ((replayCharsPerSec - 10) / 5).coerceIn(0, 98)
        }
        root.addView(speedSeek)

        // 即時表示トグル
        val instantCheck = android.widget.CheckBox(md3Context).apply {
            text = "✨ 即時表示（文字送りなしで一気に全文表示）"
            textSize = 13.5f
            setTextColor(Color.WHITE)
            isChecked = replayInstantMode
            setPadding(0, dp(10), 0, dp(10))
        }
        root.addView(instantCheck)

        // ワンタッププリセット行
        val presetRow = LinearLayout(md3Context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }

        fun refreshUi() {
            speedLabel.text = if (replayInstantMode) {
                "表示速度：✨ 即時表示（待ち時間なし）"
            } else {
                "表示速度：⚡ ${replayCharsPerSec} 文字/秒"
            }
            speedSeek.isEnabled = !replayInstantMode
            speedSeek.alpha = if (replayInstantMode) 0.4f else 1f
            saveReplaySpeedPrefs()
            updateReplayControlBarUi()
        }

        val presets = listOf(
            "🐢 30" to (30 to false),
            "💬 70" to (70 to false),
            "⚡ 160" to (160 to false),
            "🚀 350" to (350 to false),
            "✨ 即時" to (replayCharsPerSec to true)
        )
        for ((label, pair) in presets) {
            val (cps, instant) = pair
            val chip = TextView(md3Context).apply {
                text = label
                textSize = 11.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.parseColor("#E8E0F0"))
                gravity = android.view.Gravity.CENTER
                setPadding(dp(6), dp(7), dp(6), dp(7))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#2F2842"))
                    cornerRadius = dp(8).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(2), 0, dp(2), 0)
                }
                setOnClickListener {
                    replayInstantMode = instant
                    if (!instant) {
                        replayCharsPerSec = cps
                        speedSeek.progress = ((cps - 10) / 5).coerceIn(0, 98)
                    }
                    instantCheck.isChecked = instant
                    refreshUi()
                }
            }
            presetRow.addView(chip)
        }
        root.addView(presetRow)

        // 自動再生のターン間隔スライダー（0.5〜8.0秒、0.5秒刻み -> 0..15）
        val autoLabel = TextView(md3Context).apply {
            text = String.format(java.util.Locale.US, "自動再生の待ち時間：%.1f 秒", replayAutoDelayMs / 1000.0)
            textSize = 13.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor("#E8E0F0"))
            setPadding(0, dp(4), 0, dp(6))
        }
        root.addView(autoLabel)

        val autoSeek = android.widget.SeekBar(md3Context).apply {
            max = 15
            progress = (((replayAutoDelayMs - 500L) / 500L).toInt()).coerceIn(0, 15)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    replayAutoDelayMs = 500L + progress * 500L
                    autoLabel.text = String.format(java.util.Locale.US, "自動再生の待ち時間：%.1f 秒", replayAutoDelayMs / 1000.0)
                    saveReplaySpeedPrefs()
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
            })
        }
        root.addView(autoSeek)

        speedSeek.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    replayCharsPerSec = 10 + progress * 5
                    replayInstantMode = false
                    instantCheck.isChecked = false
                    refreshUi()
                }
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
        })

        instantCheck.setOnCheckedChangeListener { _, isChecked ->
            replayInstantMode = isChecked
            refreshUi()
        }

        refreshUi()

        ApplePopupAlertDialogBuilder(md3Context)
            .setTitle("⚡ リプレイ表示速度のカスタム")
            .setView(root)
            .setPositiveButton("閉じる", null)
            .show()
    }

}
