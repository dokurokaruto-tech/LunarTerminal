package com.example.kennys_dokidoki_wallpaper

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/**
 * 日本の最新パチスロ／スマスロ風・極彩ストロボ＆脳汁ルーレット抽選オーバーレイ。
 *
 * - 全画面外周の筐体LEDランプ帯が高速チェイス＆虹色ストロボ点滅
 * - 上下スクロール警告帯（「⚡ 激アツ抽選中 ⚡」「🔥 777 RUSH CHANCE 🔥」「🌈 確定!! 🌈」）
 * - 中央に12分割の高視認性ネオン円形ルーレット（ハズレ／CHANCE／激アツ／RUSH!!／777確定）
 *   ・高速回転 → ステップアップ昇格（青→緑→赤→金→虹）→ ギリギリ寸止め＆針バウンス
 *   ・セグメント通過ごとに触覚クリック（CLOCK_TICK）でリアルな抽選感
 * - 確定瞬間は多段ストロボフラッシュ＋画面シェイク＋虹色サンバースト＋大量パーティクル
 * - 停止したルーレットを背面に残しつつ、虹色ネオン枠の結果カードを表示（タップで即スキップ可）
 */
internal class PachinkoSGachaOverlayView(context: Context) : View(context) {

    private enum class SegmentKind {
        MISS,
        CHANCE,
        GEKIATSU,
        RUSH,
        RAINBOW_777
    }

    private data class WheelSegment(
        val label: String,
        val kind: SegmentKind,
        val baseColor: Int,
        val highlightColor: Int
    )

    private var result: PachinkoSGamePolicy.RollResult? = null
    private var progress: Float = 0f
    private var animator: ValueAnimator? = null
    private var onRevealHit: ((Boolean) -> Unit)? = null
    private var revealTriggered: Boolean = false

    // 1回の抽選ごとに決定されるルーレット物理パラメータ
    private var segments: List<WheelSegment> = emptyList()
    private var targetSegmentIndex: Int = 0
    private var totalSpinDegrees: Float = 1800f
    private var lastTickSegmentIndex: Int = -1
    private var pointerKickPhase: Float = 0f

    private val density = resources.displayMetrics.density

    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val cardStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val segTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val tickerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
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
        color = Color.argb(200, 255, 255, 255)
        textSize = 11f * density
    }

    private val wheelRect = RectF()
    private val innerWheelRect = RectF()
    private val cardRect = RectF()
    private val pillRect = RectF()
    private val pointerPath = Path()
    private val hsvTmp = FloatArray(3)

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
        lastTickSegmentIndex = -1
        pointerKickPhase = 0f

        setupWheelForResult(rollResult)

        visibility = VISIBLE
        alpha = 1f
        bringToFront()

        val durationMs = if (rollResult.isHit) 3400L else 2600L
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = LinearInterpolator()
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

    private fun setupWheelForResult(res: PachinkoSGamePolicy.RollResult) {
        val rushLabel = when (res.route) {
            PachinkoSGamePolicy.Route.AFFECTIONATE -> "甘々RUSH"
            PachinkoSGamePolicy.Route.POSSESSIVE -> "Y-RUSH"
            PachinkoSGamePolicy.Route.SADISTIC -> "S-RUSH"
        }
        val ultraLabel = if (res.isCeiling) "天井777" else "虹777"

        // 12マスのパチスロ風円形ルーレット構成（当たり枠とハズレ枠を交互に配置し、寸止め感を最大化）
        segments = listOf(
            WheelSegment(ultraLabel, SegmentKind.RAINBOW_777, Color.parseColor("#FF00E5"), Color.parseColor("#FFFF00")),
            WheelSegment("ハズレ", SegmentKind.MISS, Color.parseColor("#18203A"), Color.parseColor("#2E3B66")),
            WheelSegment("CHANCE", SegmentKind.CHANCE, Color.parseColor("#00B0FF"), Color.parseColor("#80D8FF")),
            WheelSegment("ハズレ", SegmentKind.MISS, Color.parseColor("#18203A"), Color.parseColor("#2E3B66")),
            WheelSegment(rushLabel, SegmentKind.RUSH, Color.parseColor("#FFD600"), Color.parseColor("#FFF59D")),
            WheelSegment("ハズレ", SegmentKind.MISS, Color.parseColor("#18203A"), Color.parseColor("#2E3B66")),
            WheelSegment("激アツ", SegmentKind.GEKIATSU, Color.parseColor("#FF1744"), Color.parseColor("#FF80AB")),
            WheelSegment("ハズレ", SegmentKind.MISS, Color.parseColor("#18203A"), Color.parseColor("#2E3B66")),
            WheelSegment(rushLabel, SegmentKind.RUSH, Color.parseColor("#FFAB00"), Color.parseColor("#FFE57F")),
            WheelSegment("ハズレ", SegmentKind.MISS, Color.parseColor("#18203A"), Color.parseColor("#2E3B66")),
            WheelSegment("CHANCE", SegmentKind.CHANCE, Color.parseColor("#00E676"), Color.parseColor("#B9F6CA")),
            WheelSegment("ハズレ", SegmentKind.MISS, Color.parseColor("#18203A"), Color.parseColor("#2E3B66"))
        )

        val candidates = when {
            res.isHit && (res.isCeiling || res.rarityLabel == "UR" || res.newLevel >= 3) -> listOf(0)
            res.isHit && res.rarityLabel == "SSR" -> listOf(4, 6, 8)
            res.isHit -> listOf(4, 8)
            else -> listOf(1, 5, 7, 9) // 虹777・RUSH・激アツのすぐ隣に止まり「惜しい！」感を演出
        }
        targetSegmentIndex = candidates[Random.nextInt(candidates.size)]

        // 枠の中央付近（わずかに攻めたオフセット）にピタッと止まるように総回転角を厳密計算
        val landingOffset = if (res.isHit) {
            (Random.nextFloat() * 12f) - 6f
        } else {
            // ハズレ時は直前の当たり枠をギリギリ通り過ぎた位置（手前寄り）に停止させる
            -7.5f + Random.nextFloat() * 4.5f
        }
        val fullRotations = if (res.isHit) 6 else 5
        totalSpinDegrees = fullRotations * 360f - (targetSegmentIndex * SEGMENT_SWEEP_DEG) + landingOffset
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val res = result ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val isPossessive = res.route == PachinkoSGamePolicy.Route.POSSESSIVE
        val masterAlpha = when {
            progress < 0.05f -> (progress / 0.05f).coerceIn(0f, 1f)
            progress > 0.90f -> ((1f - progress) / 0.10f).coerceIn(0f, 1f)
            else -> 1f
        }

        val spinT = (progress / REVEAL_POINT).coerceIn(0f, 1f)
        val revealT = if (progress >= REVEAL_POINT) {
            ((progress - REVEAL_POINT) / (1f - REVEAL_POINT)).coerceIn(0f, 1f)
        } else {
            0f
        }

        // 画面シェイク（激アツ減速終盤・確定瞬間に筐体が震えるような振動）
        var shakeX = 0f
        var shakeY = 0f
        if (progress < REVEAL_POINT && spinT > 0.72f && (res.isHit || res.isCeiling)) {
            val amp = ((spinT - 0.72f) / 0.28f) * 4.5f * density
            shakeX = sin(progress * 260f) * amp
            shakeY = cos(progress * 310f) * amp
        } else if (progress >= REVEAL_POINT && revealT < 0.22f && res.isHit) {
            val decay = 1f - (revealT / 0.22f)
            val amp = decay * 11f * density
            shakeX = sin(revealT * 210f) * amp
            shakeY = cos(revealT * 245f) * amp
        }

        canvas.save()
        canvas.translate(shakeX, shakeY)

        // 現在の演出カラー（ステップアップ昇格＆虹ストロボ）
        val activeColor = computeDynamicStrobeColor(res, spinT, revealT, isPossessive)

        // 1. 背景暗転＋パチスロ極彩ネオン背景パルス
        drawPachislotBackdrop(canvas, w, h, activeColor, spinT, revealT, masterAlpha, res, isPossessive)

        // 2. 高速集中線（スピン中＆大当たり時に脳汁加速）
        drawSpeedLines(canvas, w, h, activeColor, spinT, revealT, masterAlpha, res)

        // 3. 上下スクロール警戒ストライプ帯
        drawScrollingTickerBars(canvas, w, h, activeColor, masterAlpha, res, isPossessive)

        // 4. 全画面外周の筐体LEDストロボランプ枠
        drawCabinetStrobeFrame(canvas, w, h, activeColor, masterAlpha, res)

        // 5. メイン：12分割パチスロ円形ルーレット（結果フェーズでも背面に残す）
        val cx = w * 0.5f
        val cy = h * 0.47f
        val wheelRadius = min(w, h) * 0.34f
        val wheelAlpha = if (progress < REVEAL_POINT) masterAlpha else masterAlpha * 0.42f
        drawRouletteWheel(canvas, cx, cy, wheelRadius, spinT, revealT, wheelAlpha, activeColor, res, isPossessive)

        // 6. 確定演出＆結果カード
        if (progress < REVEAL_POINT) {
            drawSpinHud(canvas, cx, cy, wheelRadius, spinT, masterAlpha, activeColor, res, isPossessive)
        } else {
            drawResultOverlay(canvas, w, h, cx, cy, wheelRadius, revealT, masterAlpha, activeColor, res, isPossessive)
        }

        canvas.restore()
    }

    private fun computeDynamicStrobeColor(
        res: PachinkoSGamePolicy.RollResult,
        spinT: Float,
        revealT: Float,
        isPossessive: Boolean
    ): Int {
        val rainbowHue = (progress * 1080f) % 360f
        if (res.isCeiling || (res.isHit && (res.rarityLabel == "UR" || res.newLevel >= 3))) {
            // 天井／URは常時レインボーストロボ
            return hsvColor(rainbowHue, 1f, 1f)
        }
        if (progress >= REVEAL_POINT) {
            return if (res.isHit) {
                // 大当たり後は虹色と金色・マゼンタを高速循環
                val hueOffset = when (res.route) {
                    PachinkoSGamePolicy.Route.AFFECTIONATE -> 320f
                    PachinkoSGamePolicy.Route.POSSESSIVE -> 340f
                    PachinkoSGamePolicy.Route.SADISTIC -> 285f
                }
                val hue = ((revealT * 720f) + hueOffset) % 360f
                hsvColor(hue, 0.95f, 1f)
            } else {
                Color.parseColor("#4FC3F7")
            }
        }
        // スピン中のステップアップ色昇格（青 → 緑 → 赤 → 金 → 虹）
        val strobeFlip = ((progress * 42f).toInt() % 2 == 0)
        return when {
            spinT < 0.28f -> if (strobeFlip) Color.parseColor("#00E5FF") else Color.parseColor("#2979FF")
            spinT < 0.54f -> if (strobeFlip) Color.parseColor("#00E676") else Color.parseColor("#76FF03")
            spinT < 0.78f -> if (strobeFlip) Color.parseColor("#FF1744") else Color.parseColor("#FF00E5")
            res.isHit -> if (strobeFlip) Color.parseColor("#FFD600") else hsvColor(rainbowHue, 1f, 1f)
            else -> if (strobeFlip) Color.parseColor("#FF1744") else Color.parseColor("#FF9100")
        }
    }

    private fun drawPachislotBackdrop(
        canvas: Canvas,
        w: Float,
        h: Float,
        activeColor: Int,
        spinT: Float,
        revealT: Float,
        masterAlpha: Float,
        res: PachinkoSGamePolicy.RollResult,
        isPossessive: Boolean
    ) {
        val baseBg = when (res.route) {
            PachinkoSGamePolicy.Route.AFFECTIONATE -> Color.rgb(32, 8, 24)
            PachinkoSGamePolicy.Route.POSSESSIVE -> Color.rgb(24, 4, 18)
            PachinkoSGamePolicy.Route.SADISTIC -> Color.rgb(8, 6, 28)
        }
        scrimPaint.color = Color.argb((226 * masterAlpha).toInt(), Color.red(baseBg), Color.green(baseBg), Color.blue(baseBg))
        canvas.drawRect(0f, 0f, w, h, scrimPaint)

        // ストロボ背景パルス（思考力を奪う高速カラー明滅）
        val strobeFreq = if (progress < REVEAL_POINT) 58f else if (res.isHit) 46f else 12f
        val strobeWave = 0.5f + 0.5f * sin(progress * strobeFreq)
        val pulseStrength = when {
            progress < REVEAL_POINT -> (0.20f + 0.25f * spinT) * strobeWave
            res.isHit -> (0.34f * (1f - revealT * 0.45f)) * strobeWave
            else -> 0.08f * strobeWave
        }
        val glowR = maxOf(w, h) * 0.72f
        glowPaint.shader = RadialGradient(
            w * 0.5f, h * 0.47f, glowR,
            intArrayOf(
                Color.argb((255 * pulseStrength * masterAlpha).toInt().coerceIn(0, 255), Color.red(activeColor), Color.green(activeColor), Color.blue(activeColor)),
                Color.argb(0, Color.red(activeColor), Color.green(activeColor), Color.blue(activeColor))
            ),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, glowPaint)
        glowPaint.shader = null
    }

    private fun drawSpeedLines(
        canvas: Canvas,
        w: Float,
        h: Float,
        activeColor: Int,
        spinT: Float,
        revealT: Float,
        masterAlpha: Float,
        res: PachinkoSGamePolicy.RollResult
    ) {
        val showLines = progress < REVEAL_POINT || res.isHit
        if (!showLines) return

        val cx = w * 0.5f
        val cy = h * 0.47f
        val rayLen = maxOf(w, h) * 0.9f
        val count = if (res.isHit && progress >= REVEAL_POINT) 20 else 14
        val rotSpeed = if (progress < REVEAL_POINT) progress * 320f else revealT * 110f

        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(rotSpeed)
        for (i in 0 until count) {
            val hue = ((i * (360f / count)) + progress * 900f) % 360f
            val lineColor = if (res.isHit || spinT > 0.65f) hsvColor(hue, 1f, 1f) else activeColor
            val alpha = if (progress >= REVEAL_POINT) {
                (92 * masterAlpha * (1f - revealT * 0.35f)).toInt().coerceIn(0, 255)
            } else {
                (55 * masterAlpha * (0.4f + 0.6f * spinT)).toInt().coerceIn(0, 255)
            }
            rayPaint.color = Color.argb(alpha, Color.red(lineColor), Color.green(lineColor), Color.blue(lineColor))
            canvas.rotate(360f / count)
            val halfW = (if (i % 2 == 0) 11f else 5f) * density
            canvas.drawRect(-halfW, -rayLen, halfW, -min(w, h) * 0.24f, rayPaint)
        }
        canvas.restore()
    }

    private fun drawScrollingTickerBars(
        canvas: Canvas,
        w: Float,
        h: Float,
        activeColor: Int,
        masterAlpha: Float,
        res: PachinkoSGamePolicy.RollResult,
        isPossessive: Boolean
    ) {
        val barH = 26f * density
        val topY = 24f * density
        val botY = h - 24f * density - barH

        val tickerText = when {
            progress >= REVEAL_POINT && res.isHit -> "🌈⚡ FEVER!! 大当り確定!! RUSH突入!! 777 ⚡🌈   "
            progress >= REVEAL_POINT && !res.isHit -> "◆ 通常ルート移行 ◆ 次回チャンスに期待 ◆   "
            res.isCeiling -> "🌈⚡ 天井確定!! SUPER FEVER 777 確定!! ⚡🌈   "
            res.route == PachinkoSGamePolicy.Route.AFFECTIONATE -> "💖⚡ 甘々RUSH ラブラブルーレット 激アツ抽選中!! ⚡💖   "
            isPossessive -> "🔥⚡ Y-RUSH 独占欲ルーレット 激アツ抽選中!! ⚡🔥   "
            else -> "⚡🔥 S-RUSH 激アツルーレット 超抽選中!! 777 🔥⚡   "
        }

        // 上下帯の背景＋ネオンボーダー
        val bgAlpha = (210 * masterAlpha).toInt().coerceIn(0, 255)
        fillPaint.color = Color.argb(bgAlpha, 12, 8, 22)
        canvas.drawRect(0f, topY, w, topY + barH, fillPaint)
        canvas.drawRect(0f, botY, w, botY + barH, fillPaint)

        strokePaint.strokeWidth = 2.2f * density
        strokePaint.color = Color.argb((240 * masterAlpha).toInt(), Color.red(activeColor), Color.green(activeColor), Color.blue(activeColor))
        canvas.drawLine(0f, topY, w, topY, strokePaint)
        canvas.drawLine(0f, topY + barH, w, topY + barH, strokePaint)
        canvas.drawLine(0f, botY, w, botY, strokePaint)
        canvas.drawLine(0f, botY + barH, w, botY + barH, strokePaint)

        tickerPaint.textSize = 12.5f * density
        tickerPaint.color = Color.argb((255 * masterAlpha).toInt(), 255, 250, 170)
        tickerPaint.setShadowLayer(6f * density, 0f, 0f, activeColor)
        val unitW = tickerPaint.measureText(tickerText).coerceAtLeast(100f)
        val offsetTop = -((progress * 920f * density) % unitW)
        val offsetBot = ((progress * 920f * density) % unitW) - unitW

        var xTop = offsetTop
        while (xTop < w + unitW) {
            canvas.drawText(tickerText, xTop, topY + barH * 0.72f, tickerPaint)
            xTop += unitW
        }
        var xBot = offsetBot
        while (xBot < w + unitW) {
            canvas.drawText(tickerText, xBot, botY + barH * 0.72f, tickerPaint)
            xBot += unitW
        }
        tickerPaint.clearShadowLayer()
    }

    private fun drawCabinetStrobeFrame(
        canvas: Canvas,
        w: Float,
        h: Float,
        activeColor: Int,
        masterAlpha: Float,
        res: PachinkoSGamePolicy.RollResult
    ) {
        val margin = 10f * density
        val bulbR = 5.2f * density
        val phaseInt = (progress * 72f).toInt()
        val rainbowMode = res.isHit || res.isCeiling || progress < REVEAL_POINT

        fun drawBulb(bx: Float, by: Float, idx: Int) {
            val isLit = if (progress >= REVEAL_POINT && res.isHit) {
                (idx + phaseInt) % 2 == 0
            } else {
                (idx + phaseInt) % 3 != 0
            }
            val color = if (rainbowMode) {
                val hue = ((idx * 28f) + progress * 1440f) % 360f
                hsvColor(hue, 1f, 1f)
            } else {
                activeColor
            }
            val a = ((if (isLit) 255 else 75) * masterAlpha).toInt().coerceIn(0, 255)
            // 外側グロー
            if (isLit) {
                fillPaint.color = Color.argb((110 * masterAlpha).toInt(), Color.red(color), Color.green(color), Color.blue(color))
                canvas.drawCircle(bx, by, bulbR * 2.1f, fillPaint)
            }
            // 電球コア
            fillPaint.color = Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
            canvas.drawCircle(bx, by, bulbR, fillPaint)
            if (isLit) {
                fillPaint.color = Color.argb((220 * masterAlpha).toInt(), 255, 255, 255)
                canvas.drawCircle(bx, by, bulbR * 0.42f, fillPaint)
            }
        }

        val hCount = 12
        val vCount = 16
        for (i in 0 until hCount) {
            val x = margin + (w - margin * 2f) * (i.toFloat() / (hCount - 1))
            drawBulb(x, margin, i)
            drawBulb(x, h - margin, i + hCount)
        }
        for (i in 1 until vCount - 1) {
            val y = margin + (h - margin * 2f) * (i.toFloat() / (vCount - 1))
            drawBulb(margin, y, i + hCount * 2)
            drawBulb(w - margin, y, i + hCount * 2 + vCount)
        }
    }

    private fun drawRouletteWheel(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        spinT: Float,
        revealT: Float,
        wheelAlpha: Float,
        activeColor: Int,
        res: PachinkoSGamePolicy.RollResult,
        isPossessive: Boolean
    ) {
        if (segments.isEmpty()) return

        // 緩急のあるパチスロ減速カーブ（前半超高速 → 後半1コマずつじっくり減速して寸止め）
        val eased = 1f - (1f - spinT).toDouble().pow(3.35).toFloat()
        val wheelAngle = totalSpinDegrees * eased

        // 現在の12時（真上）直下のセグメントインデックスを算出
        val normalizedTopAngle = (((-wheelAngle) % 360f) + 360f) % 360f
        val currentIdx = (floor(((normalizedTopAngle + SEGMENT_SWEEP_DEG * 0.5f) % 360f) / SEGMENT_SWEEP_DEG).toInt())
            .coerceIn(0, segments.size - 1)

        // セグメント境界を通過した瞬間に針を跳ねさせ＆触覚クリック
        if (progress < REVEAL_POINT && currentIdx != lastTickSegmentIndex) {
            if (lastTickSegmentIndex != -1 && spinT in 0.14f..0.995f) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            lastTickSegmentIndex = currentIdx
            pointerKickPhase = 1f
        } else {
            pointerKickPhase = (pointerKickPhase * 0.80f).coerceAtLeast(0f)
        }

        // ルーレット背面の強力ネオンオーラ
        glowPaint.shader = RadialGradient(
            cx, cy, radius * 1.42f,
            intArrayOf(
                Color.argb((210 * wheelAlpha).toInt(), Color.red(activeColor), Color.green(activeColor), Color.blue(activeColor)),
                Color.argb(0, Color.red(activeColor), Color.green(activeColor), Color.blue(activeColor))
            ),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius * 1.42f, glowPaint)
        glowPaint.shader = null

        // 外側クローム＆レインボーベゼル
        val bezelR = radius + 12f * density
        fillPaint.color = Color.argb((245 * wheelAlpha).toInt(), 18, 16, 30)
        canvas.drawCircle(cx, cy, bezelR, fillPaint)

        strokePaint.strokeWidth = 5f * density
        strokePaint.shader = SweepGradient(
            cx, cy,
            intArrayOf(
                Color.parseColor("#FF1744"),
                Color.parseColor("#FFD600"),
                Color.parseColor("#00E676"),
                Color.parseColor("#00E5FF"),
                Color.parseColor("#D500F9"),
                Color.parseColor("#FF1744")
            ),
            null
        )
        canvas.save()
        canvas.rotate(progress * 540f, cx, cy)
        canvas.drawCircle(cx, cy, bezelR, strokePaint)
        canvas.restore()
        strokePaint.shader = null

        // 12セグメント本体を描画
        wheelRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        val segCount = segments.size
        for (i in 0 until segCount) {
            val seg = segments[i]
            val startAngle = wheelAngle + i * SEGMENT_SWEEP_DEG - 90f - (SEGMENT_SWEEP_DEG * 0.5f)
            val isUnderPointer = (i == currentIdx)

            val segColor = when (seg.kind) {
                SegmentKind.RAINBOW_777 -> {
                    val hue = (progress * 1260f + i * 30f) % 360f
                    hsvColor(hue, 1f, 1f)
                }
                else -> if (isUnderPointer) seg.highlightColor else seg.baseColor
            }

            fillPaint.color = Color.argb((248 * wheelAlpha).toInt(), Color.red(segColor), Color.green(segColor), Color.blue(segColor))
            canvas.drawArc(wheelRect, startAngle, SEGMENT_SWEEP_DEG, true, fillPaint)

            // 真上（当選候補）のコマをさらに白フラッシュ強調
            if (isUnderPointer) {
                val boostAlpha = if (progress >= REVEAL_POINT && res.isHit) {
                    val blink = 0.5f + 0.5f * sin(revealT * 60f)
                    (150 * blink * wheelAlpha).toInt()
                } else {
                    (95 * wheelAlpha).toInt()
                }
                fillPaint.color = Color.argb(boostAlpha.coerceIn(0, 255), 255, 255, 255)
                canvas.drawArc(wheelRect, startAngle, SEGMENT_SWEEP_DEG, true, fillPaint)
            }

            // コマ境界線（ゴールドライン）
            strokePaint.strokeWidth = 1.8f * density
            strokePaint.color = Color.argb((210 * wheelAlpha).toInt(), 255, 238, 150)
            canvas.drawArc(wheelRect, startAngle, SEGMENT_SWEEP_DEG, true, strokePaint)

            // セグメントラベル（視認性抜群の放射状テキスト）
            val midAngleDeg = startAngle + SEGMENT_SWEEP_DEG * 0.5f
            canvas.save()
            canvas.translate(cx, cy)
            canvas.rotate(midAngleDeg + 90f)
            segTextPaint.textSize = (if (seg.kind == SegmentKind.MISS) 10.5f else 11.8f) * density
            val textColor = when (seg.kind) {
                SegmentKind.MISS -> Color.argb((210 * wheelAlpha).toInt(), 170, 190, 230)
                SegmentKind.RUSH -> Color.argb((255 * wheelAlpha).toInt(), 30, 14, 0)
                else -> Color.argb((255 * wheelAlpha).toInt(), 255, 255, 255)
            }
            segTextPaint.color = textColor
            if (seg.kind != SegmentKind.MISS) {
                segTextPaint.setShadowLayer(4f * density, 0f, 0f, Color.BLACK)
            } else {
                segTextPaint.clearShadowLayer()
            }
            canvas.drawText(seg.label, 0f, -radius * 0.67f, segTextPaint)
            canvas.restore()
        }
        segTextPaint.clearShadowLayer()

        // ベゼル外周の24連ミニLED電球
        val rimBulbCount = 24
        val rimR = radius + 6f * density
        val rimPhase = (progress * 96f).toInt()
        for (i in 0 until rimBulbCount) {
            val a = (i * (360.0 / rimBulbCount) - 90.0) * PI / 180.0
            val bx = cx + (cos(a) * rimR).toFloat()
            val by = cy + (sin(a) * rimR).toFloat()
            val lit = (i + rimPhase) % 2 == 0
            val hue = ((i * 15f) + progress * 1080f) % 360f
            val c = if (lit) hsvColor(hue, 1f, 1f) else Color.rgb(60, 48, 80)
            fillPaint.color = Color.argb((240 * wheelAlpha).toInt(), Color.red(c), Color.green(c), Color.blue(c))
            canvas.drawCircle(bx, by, (if (lit) 3.4f else 2.2f) * density, fillPaint)
        }

        // 中央デジタルハブ（777／RUSH／激アツ カウンター）
        val hubR = radius * 0.34f
        innerWheelRect.set(cx - hubR, cy - hubR, cx + hubR, cy + hubR)
        fillPaint.shader = RadialGradient(
            cx, cy, hubR,
            intArrayOf(
                Color.argb((255 * wheelAlpha).toInt(), 45, 16, 65),
                Color.argb((255 * wheelAlpha).toInt(), 12, 8, 22)
            ),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, hubR, fillPaint)
        fillPaint.shader = null

        strokePaint.strokeWidth = 3.2f * density
        strokePaint.color = Color.argb((255 * wheelAlpha).toInt(), Color.red(activeColor), Color.green(activeColor), Color.blue(activeColor))
        canvas.drawCircle(cx, cy, hubR, strokePaint)

        val hubText = if (progress < REVEAL_POINT) {
            val slotCycle = when (res.route) {
                PachinkoSGamePolicy.Route.AFFECTIONATE -> listOf("777", "💖甘💖", "激熱", "CHANCE", "LOVE", "RUSH")
                PachinkoSGamePolicy.Route.POSSESSIVE -> listOf("777", "♥Y♥", "激熱", "CHANCE", "999", "RUSH")
                PachinkoSGamePolicy.Route.SADISTIC -> listOf("777", "★S★", "激熱", "CHANCE", "333", "RUSH")
            }
            slotCycle[((progress * 55f).toInt()) % slotCycle.size]
        } else if (res.isHit) {
            if (res.isCeiling || res.rarityLabel == "UR") "777" else "RUSH!"
        } else {
            "MISS"
        }
        rarityPaint.textSize = 18.5f * density
        rarityPaint.color = Color.argb((255 * wheelAlpha).toInt(), 255, 250, 210)
        rarityPaint.setShadowLayer(8f * density, 0f, 0f, activeColor)
        canvas.drawText(hubText, cx, cy + 6.5f * density, rarityPaint)
        rarityPaint.clearShadowLayer()

        // 12時位置の巨大ポインター針（コマ通過時にパチッと跳ねる！）
        val kickDeg = -pointerKickPhase * 18f
        val ptrY = cy - bezelR - 2f * density
        canvas.save()
        canvas.translate(cx, ptrY)
        canvas.rotate(kickDeg)
        pointerPath.reset()
        pointerPath.moveTo(0f, 22f * density)
        pointerPath.lineTo(-14f * density, -8f * density)
        pointerPath.lineTo(14f * density, -8f * density)
        pointerPath.close()

        fillPaint.color = Color.argb((255 * wheelAlpha).toInt(), 255, 23, 68)
        canvas.drawPath(pointerPath, fillPaint)
        strokePaint.strokeWidth = 2.6f * density
        strokePaint.color = Color.argb((255 * wheelAlpha).toInt(), 255, 235, 59)
        canvas.drawPath(pointerPath, strokePaint)
        canvas.restore()
    }

    private fun drawSpinHud(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        wheelRadius: Float,
        spinT: Float,
        masterAlpha: Float,
        activeColor: Int,
        res: PachinkoSGamePolicy.RollResult,
        isPossessive: Boolean
    ) {
        // ルーレット上部のステップアップ熱量バナー
        val heatLabel = when {
            res.isCeiling -> "🌈 天井確定!! レインボー777!! 🌈"
            spinT < 0.28f -> when (res.route) {
                PachinkoSGamePolicy.Route.AFFECTIONATE -> "💗 甘々ルーレット 回転開始!! 💗"
                PachinkoSGamePolicy.Route.POSSESSIVE -> "💙 独占欲ルーレット 回転開始!! 💙"
                PachinkoSGamePolicy.Route.SADISTIC -> "💙 S-RUSH ルーレット 回転開始!! 💙"
            }
            spinT < 0.54f -> "💚 チャンスアップ!! 期待度上昇中… 💚"
            spinT < 0.78f -> "❤️‍🔥 激アツ!! 止まる場所を見届けろ!! ❤️‍🔥"
            res.isHit -> "🌟 黄金リーチ!! 大当り目前!! 🌟"
            else -> "🔥 ギリギリ勝負!! 運命の停止…!! 🔥"
        }

        val pulseScale = 1f + 0.06f * sin(progress * 54f)
        canvas.save()
        canvas.scale(pulseScale, pulseScale, cx, cy - wheelRadius - 36f * density)
        titlePaint.textSize = 16.5f * density
        titlePaint.color = Color.argb((255 * masterAlpha).toInt(), 255, 250, 220)
        titlePaint.setShadowLayer(10f * density, 0f, 0f, activeColor)
        canvas.drawText(heatLabel, cx, cy - wheelRadius - 32f * density, titlePaint)
        titlePaint.clearShadowLayer()
        canvas.restore()

        // 下部ヒント
        canvas.drawText("タップで演出スキップ", cx, cy + wheelRadius + 38f * density, hintPaint)
    }

    private fun drawResultOverlay(
        canvas: Canvas,
        w: Float,
        h: Float,
        cx: Float,
        cy: Float,
        wheelRadius: Float,
        t: Float,
        masterAlpha: Float,
        activeColor: Int,
        res: PachinkoSGamePolicy.RollResult,
        isPossessive: Boolean
    ) {
        // 大量レインボー／ゴールド紙吹雪パーティクル
        val particleCount = if (res.isHit) 44 else 12
        for (i in 0 until particleCount) {
            val angle = (i * (360.0 / particleCount) + t * 55.0) * PI / 180.0
            val dist = wheelRadius * (0.35f + 1.55f * t + (i % 5) * 0.14f)
            val px = cx + (cos(angle) * dist).toFloat()
            val py = cy + (sin(angle) * dist).toFloat()
            val pSize = (3.2f + (i % 4) * 2.1f) * density * (1f - t * 0.35f)
            val pAlpha = (245 * masterAlpha * (1f - t * 0.45f)).toInt().coerceIn(0, 255)
            val pColor = if (res.isHit) {
                hsvColor(((i * 33f) + t * 720f) % 360f, 1f, 1f)
            } else {
                activeColor
            }
            particlePaint.color = Color.argb(pAlpha, Color.red(pColor), Color.green(pColor), Color.blue(pColor))
            if (i % 2 == 0) {
                canvas.drawCircle(px, py, pSize, particlePaint)
            } else {
                canvas.save()
                canvas.translate(px, py)
                canvas.rotate(t * 360f + i * 25f)
                canvas.drawRect(-pSize, -pSize * 0.5f, pSize, pSize * 0.5f, particlePaint)
                canvas.restore()
            }
        }

        // 結果カード本体（パチスロ風・回転ネオン枠付きポップイン）
        val pop = (t / 0.14f).coerceIn(0f, 1f)
        val overshoot = if (pop < 1f) 0.72f + 0.34f * sin(pop * PI * 0.65).toFloat() else 1f
        val cardW = (w - 36f * density).coerceAtMost(366f * density)
        val cardH = 204f * density

        canvas.save()
        canvas.scale(overshoot, overshoot, cx, cy)
        cardRect.set(cx - cardW / 2f, cy - cardH / 2f, cx + cardW / 2f, cy + cardH / 2f)

        val topCardColor = when {
            !res.isHit -> Color.argb((242 * masterAlpha).toInt(), 22, 26, 46)
            res.route == PachinkoSGamePolicy.Route.AFFECTIONATE -> Color.argb((248 * masterAlpha).toInt(), 92, 18, 56)
            isPossessive -> Color.argb((248 * masterAlpha).toInt(), 70, 10, 38)
            else -> Color.argb((248 * masterAlpha).toInt(), 46, 10, 74)
        }
        val botCardColor = when {
            !res.isHit -> Color.argb((242 * masterAlpha).toInt(), 12, 14, 28)
            res.route == PachinkoSGamePolicy.Route.AFFECTIONATE -> Color.argb((248 * masterAlpha).toInt(), 38, 8, 26)
            isPossessive -> Color.argb((248 * masterAlpha).toInt(), 28, 4, 20)
            else -> Color.argb((248 * masterAlpha).toInt(), 16, 8, 40)
        }
        cardPaint.shader = LinearGradient(
            cardRect.left, cardRect.top, cardRect.right, cardRect.bottom,
            topCardColor, botCardColor, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(cardRect, 20f * density, 20f * density, cardPaint)
        cardPaint.shader = null

        // ネオン枠（大当たり時は虹色回転グラデーション）
        cardStrokePaint.strokeWidth = (if (res.isHit) 4.2f else 2.2f) * density
        if (res.isHit) {
            cardStrokePaint.shader = LinearGradient(
                cardRect.left, cardRect.top, cardRect.right, cardRect.bottom,
                intArrayOf(
                    hsvColor((t * 720f) % 360f, 1f, 1f),
                    hsvColor((t * 720f + 120f) % 360f, 1f, 1f),
                    hsvColor((t * 720f + 240f) % 360f, 1f, 1f)
                ),
                null,
                Shader.TileMode.CLAMP
            )
            cardStrokePaint.alpha = (255 * masterAlpha).toInt().coerceIn(0, 255)
        } else {
            cardStrokePaint.shader = null
            cardStrokePaint.color = Color.argb((235 * masterAlpha).toInt(), Color.red(activeColor), Color.green(activeColor), Color.blue(activeColor))
        }
        canvas.drawRoundRect(cardRect, 20f * density, 20f * density, cardStrokePaint)
        cardStrokePaint.shader = null

        // レアリティバッジピル
        val pillW = 96f * density
        val pillH = 29f * density
        pillRect.set(cx - pillW / 2f, cardRect.top + 14f * density, cx + pillW / 2f, cardRect.top + 14f * density + pillH)
        fillPaint.color = Color.argb((245 * masterAlpha).toInt(), Color.red(activeColor), Color.green(activeColor), Color.blue(activeColor))
        canvas.drawRoundRect(pillRect, 14.5f * density, 14.5f * density, fillPaint)

        rarityPaint.textSize = 15.5f * density
        rarityPaint.color = Color.argb((255 * masterAlpha).toInt(), 255, 255, 255)
        rarityPaint.setShadowLayer(4f * density, 0f, 0f, Color.BLACK)
        canvas.drawText(res.rarityLabel, cx, pillRect.centerY() + 5.5f * density, rarityPaint)
        rarityPaint.clearShadowLayer()

        // 見出し
        titlePaint.textSize = 17f * density
        titlePaint.color = Color.argb((255 * masterAlpha).toInt(), 255, 250, 215)
        titlePaint.setShadowLayer(8f * density, 0f, 0f, activeColor)
        canvas.drawText(fitText(res.headline, titlePaint, cardW - 24f * density), cx, cardRect.top + 76f * density, titlePaint)
        titlePaint.clearShadowLayer()

        // サブ見出し（採用指示書＆ターン数／天井ヒント）
        subPaint.textSize = 12.5f * density
        subPaint.color = Color.argb((245 * masterAlpha).toInt(), 255, 230, 120)
        canvas.drawText(fitText(res.subline, subPaint, cardW - 24f * density), cx, cardRect.top + 106f * density, subPaint)

        // フレーバーテキスト（2行折り返し対応）
        flavorPaint.textSize = 12f * density
        flavorPaint.color = Color.argb((240 * masterAlpha).toInt(), 245, 238, 255)
        drawWrappedText(canvas, res.flavorLine, cx, cardRect.top + 136f * density, cardW - 28f * density, 17f * density, flavorPaint)

        canvas.drawText("タップで閉じる（裏でAI返信を生成中…）", cx, cardRect.bottom - 13f * density, hintPaint)
        canvas.restore()

        // 確定瞬間の多段パチスロ・ストロボフラッシュ（白→虹→白の3連閃光！）
        if (t < 0.24f) {
            val flashColor = if (res.isHit) {
                val wave = abs(sin(t * 42f))
                val flashAlpha = ((1f - t / 0.24f) * (150f + 95f * wave) * masterAlpha).toInt().coerceIn(0, 255)
                val base = if (((t * 36f).toInt() % 2) == 0) Color.WHITE else activeColor
                Color.argb(flashAlpha, Color.red(base), Color.green(base), Color.blue(base))
            } else {
                val flashAlpha = ((1f - t / 0.24f) * 95f * masterAlpha).toInt().coerceIn(0, 255)
                Color.argb(flashAlpha, 180, 225, 255)
            }
            scrimPaint.color = flashColor
            canvas.drawRect(0f, 0f, w, h, scrimPaint)
        }
    }

    private fun hsvColor(hue: Float, sat: Float, value: Float): Int {
        hsvTmp[0] = ((hue % 360f) + 360f) % 360f
        hsvTmp[1] = sat
        hsvTmp[2] = value
        return Color.HSVToColor(hsvTmp)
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

    companion object {
        private const val REVEAL_POINT = 0.62f
        private const val SEGMENT_SWEEP_DEG = 30f
    }
}
