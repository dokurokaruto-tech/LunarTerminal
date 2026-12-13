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
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * 日本の美少女ソシャゲ×パチンコ風の「S-CHANCE 抽選＆結果発表」オーバーレイ演出ビュー。
 *
 * - Phase 1 (0.0 .. 0.44): 魔法陣＆期待度オーブが高速回転し、R → SR → SSR → UR へと鼓動しながら抽選
 * - Phase 2 (0.44 .. 0.88): フラッシュ爆発とともにレアリティ（R / SR / SSR / UR）と当たり/ハズレ結果を大きく表示
 * - Phase 3 (0.88 .. 1.00): 滑らかにフェードアウト（タップでいつでも即スキップ可能）
 * - AI の返信生成は裏で同時進行するため、待ち時間ゼロで没入できる。
 */
internal class PachinkoSGachaOverlayView(context: Context) : View(context) {

    private val density = context.resources.displayMetrics.density
    private var result: PachinkoSGamePolicy.RollResult? = null
    private var animator: ValueAnimator? = null
    private var progress: Float = 0f
    private var onRevealHit: ((Boolean) -> Unit)? = null
    private var revealTriggered: Boolean = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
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

        val fadeAlpha = when {
            progress < 0.06f -> (progress / 0.06f).coerceIn(0f, 1f)
            progress > 0.88f -> ((1f - progress) / 0.12f).coerceIn(0f, 1f)
            else -> 1f
        }

        // 1. 夜空・ソシャゲ召喚風バックドロップ
        val bgAlpha = (210 * fadeAlpha).toInt()
        bgPaint.color = Color.argb(bgAlpha, 12, 6, 26)
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val cx = w * 0.5f
        val cy = h * 0.46f
        val isReveal = progress >= REVEAL_POINT

        val themeColor = if (!isReveal) {
            spinningColor(progress, res.isCeiling)
        } else {
            resultThemeColor(res)
        }

        // 2. 放射光線 & 魔法陣リング
        val ringRadius = min(w, h) * 0.34f
        drawMagicCircle(canvas, cx, cy, ringRadius, themeColor, fadeAlpha, isReveal && res.isHit)

        // 3. 結果発表の瞬間のフラッシュ演出
        if (isReveal && progress < REVEAL_POINT + 0.14f) {
            val flashT = 1f - ((progress - REVEAL_POINT) / 0.14f).coerceIn(0f, 1f)
            val flashAlpha = (if (res.isHit) 195 else 95) * flashT
            bgPaint.color = Color.argb(flashAlpha.toInt(), Color.red(themeColor), Color.green(themeColor), Color.blue(themeColor))
            canvas.drawRect(0f, 0f, w, h, bgPaint)
        }

        // 4. 中央の美少女ソシャゲ風カード
        val cardW = min(w - 40f * density, 356f * density)
        val cardH = 264f * density
        val popScale = if (!isReveal) {
            0.94f + 0.04f * sin(progress * 26f)
        } else {
            val t = ((progress - REVEAL_POINT) / 0.12f).coerceIn(0f, 1f)
            0.88f + 0.12f * t + 0.05f * sin(t * Math.PI).toFloat()
        }

        canvas.save()
        canvas.scale(popScale, popScale, cx, cy)
        cardRect.set(cx - cardW / 2f, cy - cardH / 2f, cx + cardW / 2f, cy + cardH / 2f)

        // カード背景（濃紫〜ダークピンクグラデーション）
        cardPaint.shader = LinearGradient(
            cardRect.left, cardRect.top, cardRect.right, cardRect.bottom,
            intArrayOf(
                Color.argb((242 * fadeAlpha).toInt(), 28, 16, 52),
                Color.argb((242 * fadeAlpha).toInt(), 46, 18, 68),
                Color.argb((242 * fadeAlpha).toInt(), 22, 12, 40)
            ),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(cardRect, 24f * density, 24f * density, cardPaint)
        cardPaint.shader = null

        // カード縁取り（当たり時は虹／ゴールド、ハズレ時はパステルブルー）
        cardStrokePaint.strokeWidth = (if (isReveal && res.isHit) 3.5f else 2.2f) * density
        if (isReveal && res.newLevel >= 3) {
            cardStrokePaint.shader = LinearGradient(
                cardRect.left, cardRect.top, cardRect.right, cardRect.bottom,
                intArrayOf(
                    Color.parseColor("#FFFF4081"),
                    Color.parseColor("#FFFFD54F"),
                    Color.parseColor("#FF69F0AE"),
                    Color.parseColor("#FF40C4FF"),
                    Color.parseColor("#FFE040FB")
                ),
                null,
                Shader.TileMode.CLAMP
            )
        } else {
            cardStrokePaint.shader = null
            cardStrokePaint.color = Color.argb((245 * fadeAlpha).toInt(), Color.red(themeColor), Color.green(themeColor), Color.blue(themeColor))
        }
        canvas.drawRoundRect(cardRect, 24f * density, 24f * density, cardStrokePaint)

        // 上部ピル（フェーズ見出し）
        val headerLabel = if (!isReveal) {
            when {
                res.isCeiling -> "⚡ 天井到達!! 確定演出 ⚡"
                res.outcome == PachinkoSGamePolicy.Outcome.RUSH_UPGRADE ||
                    res.outcome == PachinkoSGamePolicy.Outcome.RUSH_EXTEND ||
                    res.outcome == PachinkoSGamePolicy.Outcome.RUSH_ENDED -> "🔥 S-RUSH 継続＆昇格ジャッジ 🔥"
                else -> "✦ S-CHANCE 抽選中... ✦"
            }
        } else {
            res.headline
        }

        val pillW = cardW - 32f * density
        val pillH = 34f * density
        pillRect.set(cx - pillW / 2f, cardRect.top + 18f * density, cx + pillW / 2f, cardRect.top + 18f * density + pillH)
        orbPaint.color = Color.argb((68 * fadeAlpha).toInt(), Color.red(themeColor), Color.green(themeColor), Color.blue(themeColor))
        canvas.drawRoundRect(pillRect, 17f * density, 17f * density, orbPaint)

        titlePaint.textSize = 13.5f * density
        titlePaint.color = Color.argb((255 * fadeAlpha).toInt(), 255, 255, 255)
        canvas.drawText(headerLabel, cx, pillRect.centerY() + 5f * density, titlePaint)

        // 中央のレアリティオーブ（抽選中は高速回転、確定時は大きく輝いて表示）
        val orbCy = cardRect.top + 114f * density
        val orbR = (if (isReveal && res.isHit) 46f else 40f) * density
        orbPaint.shader = RadialGradient(
            cx, orbCy, orbR * 1.45f,
            intArrayOf(
                Color.argb((235 * fadeAlpha).toInt(), Color.red(themeColor), Color.green(themeColor), Color.blue(themeColor)),
                Color.argb((90 * fadeAlpha).toInt(), Color.red(themeColor), Color.green(themeColor), Color.blue(themeColor)),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.58f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, orbCy, orbR * 1.45f, orbPaint)
        orbPaint.shader = null

        val displayRarity = if (!isReveal) {
            val cycle = arrayOf("R", "SR", "SSR", "UR")
            val idx = ((progress / REVEAL_POINT) * 14f).toInt() % cycle.size
            if (res.isCeiling) "SSR" else cycle[idx]
        } else {
            res.rarityLabel
        }

        rarityPaint.textSize = (if (displayRarity.length >= 3) 26f else 30f) * density
        rarityPaint.color = Color.argb((255 * fadeAlpha).toInt(), 255, 255, 255)
        rarityPaint.setShadowLayer(10f * density, 0f, 0f, themeColor)
        canvas.drawText(displayRarity, cx, orbCy + 11f * density, rarityPaint)
        rarityPaint.clearShadowLayer()

        // 下部サブタイトル & キャラ風セリフ
        val subText = if (!isReveal) {
            if (res.isCeiling) "運命のゲージがMAXに到達！" else "運命のスイッチが回り始めた……"
        } else {
            res.subline
        }
        subPaint.textSize = 13f * density
        subPaint.color = Color.argb((250 * fadeAlpha).toInt(), Color.red(themeColor), Color.green(themeColor), Color.blue(themeColor))
        canvas.drawText(subText, cx, cardRect.top + 188f * density, subPaint)

        val flavorText = if (!isReveal) {
            "キャラクターの瞳の奥が揺らいでいる……"
        } else {
            res.flavorLine
        }
        flavorPaint.textSize = 12f * density
        flavorPaint.color = Color.argb((235 * fadeAlpha).toInt(), 245, 238, 255)
        drawWrappedCentered(canvas, flavorText, cx, cardRect.top + 214f * density, cardW - 36f * density, flavorPaint)

        canvas.restore()

        // キラキラ星パーティクル
        drawSparkles(canvas, cx, cy, cardW * 0.58f, themeColor, fadeAlpha, isReveal && res.isHit)

        // スキップヒント
        hintPaint.alpha = (175 * fadeAlpha).toInt()
        canvas.drawText("タップでスキップ（AI返信は裏で生成中）", cx, cardRect.bottom + 26f * density, hintPaint)
    }

    private fun drawMagicCircle(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        color: Int,
        fadeAlpha: Float,
        intense: Boolean
    ) {
        val rot = progress * (if (intense) 220f else 130f)
        canvas.save()
        canvas.rotate(rot, cx, cy)
        ringPaint.color = Color.argb(((if (intense) 165 else 95) * fadeAlpha).toInt(), Color.red(color), Color.green(color), Color.blue(color))
        ringPaint.strokeWidth = (if (intense) 2.6f else 1.6f) * density
        canvas.drawCircle(cx, cy, radius, ringPaint)
        canvas.drawCircle(cx, cy, radius * 0.84f, ringPaint)

        // 8方向スター光線
        val rays = if (intense) 12 else 8
        rayPaint.color = Color.argb(((if (intense) 58 else 26) * fadeAlpha).toInt(), Color.red(color), Color.green(color), Color.blue(color))
        for (i in 0 until rays) {
            val angle = Math.toRadians((i * (360.0 / rays)))
            val x1 = cx + (cos(angle) * radius * 0.55f).toFloat()
            val y1 = cy + (sin(angle) * radius * 0.55f).toFloat()
            val x2 = cx + (cos(angle) * radius * 1.18f).toFloat()
            val y2 = cy + (sin(angle) * radius * 1.18f).toFloat()
            canvas.drawLine(x1, y1, x2, y2, ringPaint)
        }
        canvas.restore()
    }

    private fun drawSparkles(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        spread: Float,
        color: Int,
        fadeAlpha: Float,
        intense: Boolean
    ) {
        val count = if (intense) 18 else 8
        for (i in 0 until count) {
            val angle = i * (2.0 * Math.PI / count) + progress * 2.4
            val dist = spread * (0.65f + 0.38f * ((i * 37) % 10) / 10f) * (0.85f + 0.25f * progress)
            val px = cx + (cos(angle) * dist).toFloat()
            val py = cy + (sin(angle) * dist * 0.82f).toFloat()
            val r = (2.2f + (i % 3) * 1.4f) * density
            val twinkle = (0.45f + 0.55f * sin(progress * 18f + i).toFloat()).coerceIn(0f, 1f)
            particlePaint.color = if (intense && i % 2 == 0) {
                Color.argb((235 * fadeAlpha * twinkle).toInt(), 255, 245, 180)
            } else {
                Color.argb((220 * fadeAlpha * twinkle).toInt(), Color.red(color), Color.green(color), Color.blue(color))
            }
            canvas.drawCircle(px, py, r, particlePaint)
        }
    }

    private fun drawWrappedCentered(
        canvas: Canvas,
        text: String,
        cx: Float,
        startY: Float,
        maxWidth: Float,
        paint: Paint
    ) {
        if (paint.measureText(text) <= maxWidth) {
            canvas.drawText(text, cx, startY, paint)
            return
        }
        val mid = text.length / 2
        val line1 = text.substring(0, mid)
        val line2 = text.substring(mid)
        canvas.drawText(line1, cx, startY, paint)
        canvas.drawText(line2, cx, startY + 17f * density, paint)
    }

    private fun spinningColor(p: Float, isCeiling: Boolean): Int {
        if (isCeiling) return Color.parseColor("#FFFFD54F")
        val palette = intArrayOf(
            Color.parseColor("#FF4FC3F7"), // R Blue
            Color.parseColor("#FFFFD54F"), // SR Gold
            Color.parseColor("#FFFF4081"), // SSR Pink
            Color.parseColor("#FFE040FB")  // UR Violet
        )
        val idx = ((p / REVEAL_POINT) * 12f).toInt() % palette.size
        return palette[idx]
    }

    private fun resultThemeColor(res: PachinkoSGamePolicy.RollResult): Int = when {
        !res.isHit -> Color.parseColor("#FF80D8FF")
        res.newLevel >= 3 -> Color.parseColor("#FFFF4081")
        res.newLevel == 2 -> Color.parseColor("#FFFF80AB")
        else -> Color.parseColor("#FFFFD54F")
    }

    private companion object {
        const val REVEAL_POINT = 0.44f
    }
}
