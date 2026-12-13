package com.example.kennys_dokidoki_wallpaper

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * 日本の美少女ソシャゲ（召喚ガチャ）風の抽選＆結果発表オーバーレイ。
 *
 * - ルート別にテーマ演出を切り替え:
 *   ・SADISTIC（選択肢C・ドS）: 紫〜マゼンタ〜虹の召喚魔法陣
 *   ・POSSESSIVE（選択肢B・独占欲）: 深紅〜ローズ〜金のハート＆魔法陣
 * - 0.00〜0.48: 魔法陣回転＋レアリティオーブ昇格（R → SR → SSR → UR）
 * - 0.48〜0.56: 確定フラッシュ爆発
 * - 0.56〜0.86: 結果カード（レアリティ・見出し・採用モード・フレーバー）をくっきり表示
 * - 0.86〜1.00: フェードアウト（タップでいつでも即スキップ可能）
 */
internal class PachinkoSGachaOverlayView(context: Context) : View(context) {

    private var result: PachinkoSGamePolicy.RollResult? = null
    private var progress: Float = 0f
    private var animator: ValueAnimator? = null
    private var onRevealHit: ((Boolean) -> Unit)? = null
    private var revealTriggered: Boolean = false

    private val density = resources.displayMetrics.density

    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val cardStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val orbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val rarityPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val flavorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = Color.argb(175, 255, 255, 255)
        textSize = 11f * density
    }

    private val cardRect = RectF()
    private val pillRect = RectF()

    init {
        visibility = GONE
        isClickable = true
        isFocusable = true
    }

    fun play(
        rollResult: PachinkoSGamePolicy.RollResult,
        onReveal: ((isHit: Boolean) -> Unit)? = null
    ) {
        animator?.cancel()
        result = rollResult
        onRevealHit = onReveal
        revealTriggered = false
        progress = 0f
        visibility = VISIBLE
        alpha = 1f
        bringToFront()

        val durationMs = if (rollResult.isHit) 2750L else 2150L
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator(1.05f)
            addUpdateListener { va ->
                progress = va.animatedValue as Float
                if (!revealTriggered && progress >= REVEAL_POINT) {
                    revealTriggered = true
                    onRevealHit?.invoke(rollResult.isHit)
                }
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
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

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_DOWN) {
            dismissImmediate()
            return true
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val res = result ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cx = w * 0.5f
        val cy = h * 0.44f
        val baseRadius = min(w, h) * 0.24f
        val isPossessive = res.route == PachinkoSGamePolicy.Route.POSSESSIVE

        val masterAlpha = when {
            progress < 0.08f -> (progress / 0.08f).coerceIn(0f, 1f)
            progress > 0.86f -> ((1f - progress) / 0.14f).coerceIn(0f, 1f)
            else -> 1f
        }

        // 暗転背景（ルート別に深紅寄り／紫寄り）
        val bgBase = if (isPossessive) Color.rgb(22, 6, 16) else Color.rgb(10, 8, 26)
        scrimPaint.color = Color.argb((212 * masterAlpha).toInt(), Color.red(bgBase), Color.green(bgBase), Color.blue(bgBase))
        canvas.drawRect(0f, 0f, w, h, scrimPaint)

        val accentColor = themeColorForResult(res)

        if (progress < REVEAL_POINT) {
            val spinT = (progress / REVEAL_POINT).coerceIn(0f, 1f)
            drawSummonPhase(canvas, cx, cy, baseRadius, spinT, masterAlpha, res, isPossessive)
        } else {
            val revealT = ((progress - REVEAL_POINT) / (1f - REVEAL_POINT)).coerceIn(0f, 1f)
            drawResultPhase(canvas, w, h, cx, cy, baseRadius, revealT, masterAlpha, res, accentColor, isPossessive)
        }
    }

    private fun drawSummonPhase(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        baseRadius: Float,
        t: Float,
        masterAlpha: Float,
        res: PachinkoSGamePolicy.RollResult,
        isPossessive: Boolean
    ) {
        val stageIndex = ((t * 7.5f).toInt()).coerceAtLeast(0)
        val cycleRarities = if (res.isHit) {
            listOf("R", "SR", "SSR", if (res.newLevel >= 3) "UR" else "SSR")
        } else {
            listOf("R", "SR", "R", "SR")
        }
        val currentRarity = cycleRarities[stageIndex % cycleRarities.size]
        val orbColor = rarityColor(currentRarity, isPossessive)

        // 背景グロー
        glowPaint.shader = RadialGradient(
            cx, cy, baseRadius * (1.8f + 0.5f * t),
            intArrayOf(
                Color.argb((170 * masterAlpha).toInt(), Color.red(orbColor), Color.green(orbColor), Color.blue(orbColor)),
                Color.argb(0, Color.red(orbColor), Color.green(orbColor), Color.blue(orbColor))
            ),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, baseRadius * (1.8f + 0.5f * t), glowPaint)
        glowPaint.shader = null

        // 回転する召喚魔法陣（二重リング＋星芒）
        val angleDeg = t * 540f
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(angleDeg)
        ringPaint.color = Color.argb((220 * masterAlpha).toInt(), Color.red(orbColor), Color.green(orbColor), Color.blue(orbColor))
        ringPaint.strokeWidth = 3f * density
        canvas.drawCircle(0f, 0f, baseRadius * 1.15f, ringPaint)
        ringPaint.strokeWidth = 1.6f * density
        canvas.drawCircle(0f, 0f, baseRadius * 0.92f, ringPaint)

        for (i in 0 until 6) {
            val a1 = (i * 60.0) * PI / 180.0
            val a2 = ((i + 2) * 60.0) * PI / 180.0
            val r = baseRadius * 0.92f
            canvas.drawLine(
                (cos(a1) * r).toFloat(), (sin(a1) * r).toFloat(),
                (cos(a2) * r).toFloat(), (sin(a2) * r).toFloat(),
                ringPaint
            )
        }
        canvas.restore()

        // 中心レアリティオーブ（脈動）
        val pulse = 1f + 0.14f * sin(t * 22f)
        val orbR = baseRadius * 0.44f * pulse
        orbPaint.shader = RadialGradient(
            cx - orbR * 0.25f, cy - orbR * 0.25f, orbR * 1.2f,
            intArrayOf(Color.WHITE, orbColor, Color.argb(230, 30, 10, 40)),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, orbR, orbPaint)
        orbPaint.shader = null

        rarityPaint.textSize = 28f * density
        rarityPaint.color = Color.argb((255 * masterAlpha).toInt(), 255, 255, 255)
        rarityPaint.setShadowLayer(8f * density, 0f, 0f, orbColor)
        canvas.drawText(currentRarity, cx, cy + 10f * density, rarityPaint)

        // 上部の抽選中ラベル
        titlePaint.textSize = 18f * density
        titlePaint.color = Color.argb((245 * masterAlpha).toInt(), 255, 245, 210)
        titlePaint.setShadowLayer(6f * density, 0f, 0f, orbColor)
        val summoningText = when {
            res.isCeiling -> "⚡ 天井確定 召喚中…!! ⚡"
            isPossessive -> "🔥 独占欲スイッチ 抽選中… 🔥"
            else -> "✨ Sスイッチ 召喚抽選中… ✨"
        }
        canvas.drawText(summoningText, cx, cy - baseRadius * 1.38f, titlePaint)

        canvas.drawText("タップでスキップ", cx, cy + baseRadius * 1.55f, hintPaint)
    }

    private fun drawResultPhase(
        canvas: Canvas,
        w: Float,
        h: Float,
        cx: Float,
        cy: Float,
        baseRadius: Float,
        t: Float,
        masterAlpha: Float,
        res: PachinkoSGamePolicy.RollResult,
        accentColor: Int,
        isPossessive: Boolean
    ) {
        // 回転サンバースト光線（大当たり時のみ華やかに）
        if (res.isHit) {
            canvas.save()
            canvas.translate(cx, cy)
            canvas.rotate(t * 48f)
            rayPaint.color = Color.argb((65 * masterAlpha).toInt(), Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
            val rayLen = maxOf(w, h) * 0.85f
            for (i in 0 until 12) {
                canvas.rotate(30f)
                canvas.drawRect(-14f * density, -rayLen, 14f * density, 0f, rayPaint)
            }
            canvas.restore()
        }

        // キラキラパーティクル
        val particleCount = if (res.isHit) 26 else 10
        for (i in 0 until particleCount) {
            val angle = (i * (360.0 / particleCount) + t * 35.0) * PI / 180.0
            val dist = baseRadius * (0.6f + 1.45f * t + (i % 4) * 0.18f)
            val px = cx + (cos(angle) * dist).toFloat()
            val py = cy + (sin(angle) * dist).toFloat()
            val pSize = (3f + (i % 3) * 2.2f) * density * (1f - t * 0.4f)
            val pAlpha = (230 * masterAlpha * (1f - t * 0.5f)).toInt().coerceIn(0, 255)
            particlePaint.color = if (i % 2 == 0) {
                Color.argb(pAlpha, 255, 245, 190)
            } else {
                Color.argb(pAlpha, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
            }
            canvas.drawCircle(px, py, pSize, particlePaint)
        }

        // 結果カード本体（ソシャゲ風ポップイン）
        val pop = (t / 0.16f).coerceIn(0f, 1f)
        val scale = 0.76f + 0.24f * pop
        val cardW = (w - 36f * density).coerceAtMost(360f * density)
        val cardH = 194f * density

        canvas.save()
        canvas.scale(scale, scale, cx, cy)
        cardRect.set(cx - cardW / 2f, cy - cardH / 2f, cx + cardW / 2f, cy + cardH / 2f)

        val topCardColor = when {
            !res.isHit -> Color.argb((238 * masterAlpha).toInt(), 28, 30, 48)
            isPossessive -> Color.argb((244 * masterAlpha).toInt(), 62, 14, 34)
            else -> Color.argb((244 * masterAlpha).toInt(), 42, 16, 66)
        }
        val botCardColor = when {
            !res.isHit -> Color.argb((238 * masterAlpha).toInt(), 18, 20, 34)
            isPossessive -> Color.argb((244 * masterAlpha).toInt(), 30, 8, 22)
            else -> Color.argb((244 * masterAlpha).toInt(), 18, 12, 42)
        }
        cardPaint.shader = LinearGradient(
            cardRect.left, cardRect.top, cardRect.right, cardRect.bottom,
            topCardColor, botCardColor, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(cardRect, 20f * density, 20f * density, cardPaint)
        cardPaint.shader = null

        cardStrokePaint.strokeWidth = (if (res.isHit) 3.2f else 1.8f) * density
        cardStrokePaint.color = Color.argb((245 * masterAlpha).toInt(), Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        canvas.drawRoundRect(cardRect, 20f * density, 20f * density, cardStrokePaint)

        // レアリティバッジピル
        val pillW = 86f * density
        val pillH = 28f * density
        pillRect.set(cx - pillW / 2f, cardRect.top + 14f * density, cx + pillW / 2f, cardRect.top + 14f * density + pillH)
        orbPaint.color = Color.argb((235 * masterAlpha).toInt(), Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        canvas.drawRoundRect(pillRect, 14f * density, 14f * density, orbPaint)

        rarityPaint.textSize = 15f * density
        rarityPaint.color = Color.argb((255 * masterAlpha).toInt(), 255, 255, 255)
        rarityPaint.clearShadowLayer()
        canvas.drawText(res.rarityLabel, cx, pillRect.centerY() + 5.5f * density, rarityPaint)

        // 見出し
        titlePaint.textSize = 16.5f * density
        titlePaint.color = Color.argb((255 * masterAlpha).toInt(), 255, 248, 225)
        titlePaint.setShadowLayer(6f * density, 0f, 0f, accentColor)
        canvas.drawText(fitText(res.headline, titlePaint, cardW - 24f * density), cx, cardRect.top + 74f * density, titlePaint)

        // サブ見出し（採用指示書＆ターン数／天井ヒント）
        subPaint.textSize = 12.5f * density
        subPaint.color = Color.argb((240 * masterAlpha).toInt(), 255, 224, 130)
        canvas.drawText(fitText(res.subline, subPaint, cardW - 24f * density), cx, cardRect.top + 104f * density, subPaint)

        // フレーバーテキスト（2行折り返し対応）
        flavorPaint.textSize = 12f * density
        flavorPaint.color = Color.argb((235 * masterAlpha).toInt(), 240, 232, 250)
        drawWrappedText(canvas, res.flavorLine, cx, cardRect.top + 134f * density, cardW - 28f * density, 17f * density, flavorPaint)

        canvas.drawText("タップで閉じる（裏でAI返信を生成中…）", cx, cardRect.bottom - 12f * density, hintPaint)
        canvas.restore()

        // 確定瞬間のホワイトフラッシュ
        if (t < 0.18f) {
            val flashAlpha = ((1f - t / 0.18f) * (if (res.isHit) 215f else 90f) * masterAlpha).toInt().coerceIn(0, 255)
            scrimPaint.color = Color.argb(flashAlpha, 255, 250, 240)
            canvas.drawRect(0f, 0f, w, h, scrimPaint)
        }
    }

    private fun drawWrappedText(
        canvas: Canvas,
        text: String,
        cx: Float,
        startY: Float,
        maxWidth: Float,
        lineHeight: Float,
        paint: Paint
    ) {
        if (paint.measureText(text) <= maxWidth) {
            canvas.drawText(text, cx, startY, paint)
            return
        }
        val mid = text.length / 2
        var split = mid
        for (offset in 0..8) {
            val idx = mid + offset
            if (idx < text.length && text[idx] in listOf(' ', '　', '、', '。', '？', '！', '…')) {
                split = idx + 1
                break
            }
        }
        val line1 = fitText(text.substring(0, split).trim(), paint, maxWidth)
        val line2 = fitText(text.substring(split).trim(), paint, maxWidth)
        canvas.drawText(line1, cx, startY, paint)
        if (line2.isNotEmpty()) {
            canvas.drawText(line2, cx, startY + lineHeight, paint)
        }
    }

    private fun fitText(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 1 && paint.measureText(text.substring(0, end) + "…") > maxWidth) {
            end--
        }
        return text.substring(0, end) + "…"
    }

    private fun themeColorForResult(res: PachinkoSGamePolicy.RollResult): Int {
        val isPossessive = res.route == PachinkoSGamePolicy.Route.POSSESSIVE
        return if (!res.isHit) {
            Color.parseColor("#64B5F6")
        } else {
            rarityColor(res.rarityLabel, isPossessive)
        }
    }

    private fun rarityColor(rarity: String, isPossessive: Boolean): Int = when (rarity) {
        "UR" -> if (isPossessive) Color.parseColor("#FF1744") else Color.parseColor("#EA80FC")
        "SSR" -> if (isPossessive) Color.parseColor("#FF5252") else Color.parseColor("#FF4081")
        "SR" -> if (isPossessive) Color.parseColor("#FF8A65") else Color.parseColor("#B388FF")
        else -> Color.parseColor("#4FC3F7")
    }

    companion object {
        private const val REVEAL_POINT = 0.48f
    }
}
