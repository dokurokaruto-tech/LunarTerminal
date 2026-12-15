package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 物語の分岐を「地面の根っこ」のように上から下へ伸ばして可視化するインタラクティブGUIビュー。
 * パン（ドラッグ移動）・ピンチズーム・ノードタップ（その会話へジャンプ）に対応。
 */
internal class StoryRootTreeView(
    context: Context,
    private val tree: ChatTree,
    private val currentNodeId: String?,
    private val onNodeSelected: (targetNodeId: String, summaryLabel: String) -> Unit
) : View(context) {

    data class VisualNode(
        val id: String,
        val targetNodeId: String?, // null = 仮想の「物語の始まり」ルートノード
        val depth: Int,
        val turnNumber: Int,
        val userPreview: String,
        val aiPreview: String,
        val routeBadge: String,
        val routeColor: Int,
        val isOnActivePath: Boolean,
        val isCurrent: Boolean,
        val isVirtualRoot: Boolean = false,
        val children: MutableList<VisualNode> = mutableListOf(),
        var x: Float = 0f,
        var y: Float = 0f,
        var subtreeWidth: Float = 0f
    )

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val nodeW = dp(176f)
    private val nodeH = dp(86f)
    private val virtualRootW = dp(148f)
    private val virtualRootH = dp(44f)
    private val hGap = dp(24f)
    private val vGap = dp(46f)
    private val canvasPad = dp(48f)

    private var rootVisual: VisualNode? = null
    private val allVisualNodes = mutableListOf<VisualNode>()
    private var worldMinX = 0f
    private var worldMaxX = 0f
    private var worldMinY = 0f
    private var worldMaxY = 0f

    // カメラ変換（ワールド座標 -> 画面座標: screen = world * scale + offset）
    private var scaleFactor = 1f
    private var offsetX = 0f
    private var offsetY = 0f
    private var hasInitializedCamera = false

    // タッチ操作状態
    private var downX = 0f
    private var downY = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var isDragging = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val oldScale = scaleFactor
                val newScale = (scaleFactor * detector.scaleFactor).coerceIn(0.32f, 1.8f)
                val fx = detector.focusX
                val fy = detector.focusY
                offsetX = fx - (fx - offsetX) * (newScale / oldScale)
                offsetY = fy - (fy - offsetY) * (newScale / oldScale)
                scaleFactor = newScale
                invalidate()
                return true
            }
        }
    )

    // ペイント群
    private val bgPaint = Paint()
    private val strataPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#18FFFFFF")
        strokeWidth = dp(1f)
    }
    private val rootLineInactivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.5f)
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#5A6E63")
    }
    private val rootLineActiveGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(8f)
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#44FFD54F")
    }
    private val rootLineActivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(3.5f)
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#FFD54F")
    }
    private val junctionDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val cardFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val cardStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val badgeTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(10f)
        typeface = Typeface.DEFAULT_BOLD
        color = Color.parseColor("#161122")
    }
    private val turnTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(10f)
        typeface = Typeface.DEFAULT_BOLD
        color = Color.parseColor("#B8AFC9")
    }
    private val userTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(11f)
        typeface = Typeface.DEFAULT_BOLD
        color = Color.parseColor("#FFE082")
    }
    private val aiTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(10.5f)
        color = Color.parseColor("#EDE7F6")
    }
    private val virtualRootTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(12.5f)
        typeface = Typeface.DEFAULT_BOLD
        color = Color.parseColor("#A5F3C4")
        textAlign = Paint.Align.CENTER
    }

    private val tempRect = RectF()
    private val tempPath = Path()

    init {
        buildVisualTree()
        layoutVisualTree()
    }

    private fun buildVisualTree() {
        allVisualNodes.clear()
        if (tree.nodes.isEmpty()) {
            rootVisual = null
            return
        }

        // アクティブ経路上の全ノードIDを収集
        val activeIds = mutableSetOf<String>()
        var trace = currentNodeId ?: tree.currentNodeId
        while (trace != null) {
            activeIds.add(trace)
            trace = tree.nodes[trace]?.parentId
        }

        // 親を持たないルートノード群を抽出
        val rawRoots = tree.nodes.values
            .filter { it.parentId == null || !tree.nodes.containsKey(it.parentId) }
            .sortedBy { it.completedAtMs ?: 0L }

        if (rawRoots.isEmpty()) {
            rootVisual = null
            return
        }

        val visited = mutableSetOf<String>()

        fun buildFromRawNode(raw: ChatNode, depth: Int, turnNum: Int): VisualNode {
            visited.add(raw.id)
            if (raw.isUser) {
                val aiChildren = raw.childrenIds
                    .mapNotNull { tree.nodes[it] }
                    .filter { !it.isUser && it.id !in visited }
                val userChildren = raw.childrenIds
                    .mapNotNull { tree.nodes[it] }
                    .filter { it.isUser && it.id !in visited }

                // ユーザー発言にAI返信が1つだけなら1枚のカードに統合して見やすくする
                if (aiChildren.size == 1 && userChildren.isEmpty()) {
                    val ai = aiChildren.first()
                    visited.add(ai.id)
                    val (badge, color) = resolveRouteVisual(ai)
                    val vNode = VisualNode(
                        id = ai.id,
                        targetNodeId = ai.id,
                        depth = depth,
                        turnNumber = turnNum,
                        userPreview = cleanPreview(raw.text, "（選択）"),
                        aiPreview = cleanPreview(ai.text, "（返信）"),
                        routeBadge = badge,
                        routeColor = color,
                        isOnActivePath = ai.id in activeIds || raw.id in activeIds,
                        isCurrent = ai.id == currentNodeId || raw.id == currentNodeId
                    )
                    allVisualNodes.add(vNode)
                    for (cid in ai.childrenIds) {
                        val child = tree.nodes[cid] ?: continue
                        if (child.id !in visited) {
                            vNode.children.add(buildFromRawNode(child, depth + 1, turnNum + 1))
                        }
                    }
                    return vNode
                } else {
                    // 同じユーザー発言からAI返信が複数分岐（再生成等）している場合
                    val vUser = VisualNode(
                        id = raw.id,
                        targetNodeId = raw.id,
                        depth = depth,
                        turnNumber = turnNum,
                        userPreview = cleanPreview(raw.text, "（発言）"),
                        aiPreview = if (aiChildren.size > 1) "🌱 ${aiChildren.size}通りの返信へ分岐" else "（待機中）",
                        routeBadge = "👤 選択",
                        routeColor = Color.parseColor("#81D4FA"),
                        isOnActivePath = raw.id in activeIds,
                        isCurrent = raw.id == currentNodeId
                    )
                    allVisualNodes.add(vUser)
                    for (cid in raw.childrenIds) {
                        val child = tree.nodes[cid] ?: continue
                        if (child.id !in visited) {
                            vUser.children.add(buildFromRawNode(child, depth + 1, turnNum))
                        }
                    }
                    return vUser
                }
            } else {
                val (badge, color) = resolveRouteVisual(raw)
                val vAi = VisualNode(
                    id = raw.id,
                    targetNodeId = raw.id,
                    depth = depth,
                    turnNumber = turnNum,
                    userPreview = "（導入／別パターン返信）",
                    aiPreview = cleanPreview(raw.text, "（返信）"),
                    routeBadge = badge,
                    routeColor = color,
                    isOnActivePath = raw.id in activeIds,
                    isCurrent = raw.id == currentNodeId
                )
                allVisualNodes.add(vAi)
                for (cid in raw.childrenIds) {
                    val child = tree.nodes[cid] ?: continue
                    if (child.id !in visited) {
                        vAi.children.add(buildFromRawNode(child, depth + 1, turnNum + 1))
                    }
                }
                return vAi
            }
        }

        // 常に最上部に「🌱 物語の始まり」クラウンを置き、そこから下向きに根を伸ばす
        val crown = VisualNode(
            id = "__ROOT__",
            targetNodeId = null,
            depth = 0,
            turnNumber = 0,
            userPreview = "",
            aiPreview = "",
            routeBadge = "",
            routeColor = Color.parseColor("#69F0AE"),
            isOnActivePath = true,
            isCurrent = false,
            isVirtualRoot = true
        )
        allVisualNodes.add(crown)
        for (rawRoot in rawRoots) {
            if (rawRoot.id !in visited) {
                crown.children.add(buildFromRawNode(rawRoot, 1, 1))
            }
        }
        rootVisual = crown
    }

    private fun resolveRouteVisual(node: ChatNode): Pair<String, Int> {
        val roll = ChatReplayManager.deserializeRollResult(node.pachinkoRollJson)
        if (roll != null && roll.isHit) {
            return when (roll.route) {
                PachinkoSGamePolicy.Route.AFFECTIONATE -> "💖 甘々 Lv.${roll.newLevel}" to Color.parseColor("#FF80AB")
                PachinkoSGamePolicy.Route.POSSESSIVE -> "🔥 独占 Lv.${roll.newLevel}" to Color.parseColor("#FFAB40")
                PachinkoSGamePolicy.Route.SADISTIC -> "👑 ドS Lv.${roll.newLevel}" to Color.parseColor("#CE93D8")
            }
        }
        if (node.allowPachinkoSeal == true) {
            return "✨ 演出あり" to Color.parseColor("#FFD54F")
        }
        return "💬 会話" to Color.parseColor("#80CBC4")
    }

    private fun cleanPreview(raw: String, fallback: String): String {
        val cleaned = raw
            .replace(Regex("\\s+"), " ")
            .replace("【", "")
            .replace("】", "")
            .trim()
        return cleaned.ifEmpty { fallback }
    }

    private fun layoutVisualTree() {
        val root = rootVisual ?: return

        fun measureWidth(node: VisualNode): Float {
            val ownW = if (node.isVirtualRoot) virtualRootW else nodeW
            if (node.children.isEmpty()) {
                node.subtreeWidth = ownW
                return ownW
            }
            var total = 0f
            for ((idx, ch) in node.children.withIndex()) {
                total += measureWidth(ch)
                if (idx > 0) total += hGap
            }
            node.subtreeWidth = max(ownW, total)
            return node.subtreeWidth
        }

        fun assignPos(node: VisualNode, leftX: Float, topY: Float) {
            val h = if (node.isVirtualRoot) virtualRootH else nodeH
            node.x = leftX + node.subtreeWidth / 2f
            node.y = topY + h / 2f

            if (node.children.isNotEmpty()) {
                val childrenTotalW = node.children.sumOf { it.subtreeWidth.toDouble() }.toFloat() +
                    hGap * (node.children.size - 1)
                var curX = node.x - childrenTotalW / 2f
                val childTopY = topY + h + vGap
                for (ch in node.children) {
                    assignPos(ch, curX, childTopY)
                    curX += ch.subtreeWidth + hGap
                }
            }
        }

        measureWidth(root)
        assignPos(root, canvasPad, canvasPad)

        worldMinX = allVisualNodes.minOf { it.x - (if (it.isVirtualRoot) virtualRootW else nodeW) / 2f } - canvasPad
        worldMaxX = allVisualNodes.maxOf { it.x + (if (it.isVirtualRoot) virtualRootW else nodeW) / 2f } + canvasPad
        worldMinY = allVisualNodes.minOf { it.y - (if (it.isVirtualRoot) virtualRootH else nodeH) / 2f } - canvasPad
        worldMaxY = allVisualNodes.maxOf { it.y + (if (it.isVirtualRoot) virtualRootH else nodeH) / 2f } + canvasPad
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        bgPaint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(
                Color.parseColor("#161224"),
                Color.parseColor("#12171D"),
                Color.parseColor("#0D1214")
            ),
            null,
            Shader.TileMode.CLAMP
        )
        if (!hasInitializedCamera && w > 0 && h > 0) {
            hasInitializedCamera = true
            centerOnCurrentNode()
        }
    }

    fun centerOnCurrentNode() {
        val target = allVisualNodes.firstOrNull { it.isCurrent }
            ?: allVisualNodes.lastOrNull { it.isOnActivePath && !it.isVirtualRoot }
            ?: rootVisual
            ?: return
        scaleFactor = 0.92f
        offsetX = width / 2f - target.x * scaleFactor
        offsetY = height * 0.45f - target.y * scaleFactor
        invalidate()
    }

    fun fitAll() {
        if (width <= 0 || height <= 0 || allVisualNodes.isEmpty()) return
        val worldW = (worldMaxX - worldMinX).coerceAtLeast(1f)
        val worldH = (worldMaxY - worldMinY).coerceAtLeast(1f)
        val sx = width / worldW
        val sy = height / worldH
        scaleFactor = min(sx, sy).coerceIn(0.32f, 1.15f)
        val centerX = (worldMinX + worldMaxX) / 2f
        val centerY = (worldMinY + worldMaxY) / 2f
        offsetX = width / 2f - centerX * scaleFactor
        offsetY = height / 2f - centerY * scaleFactor
        invalidate()
    }

    fun zoomBy(multiplier: Float) {
        val oldScale = scaleFactor
        val newScale = (scaleFactor * multiplier).coerceIn(0.32f, 1.8f)
        val cx = width / 2f
        val cy = height / 2f
        offsetX = cx - (cx - offsetX) * (newScale / oldScale)
        offsetY = cy - (cy - offsetY) * (newScale / oldScale)
        scaleFactor = newScale
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

        val root = rootVisual
        if (root == null) {
            virtualRootTextPaint.color = Color.parseColor("#B8AFC9")
            canvas.drawText("表示できる会話ノードがありません", width / 2f, height / 2f, virtualRootTextPaint)
            return
        }

        canvas.save()
        canvas.translate(offsetX, offsetY)
        canvas.scale(scaleFactor, scaleFactor)

        // 地層風のうっすらガイド線（深さごと）
        val maxDepth = allVisualNodes.maxOfOrNull { it.depth } ?: 0
        for (d in 1..maxDepth) {
            val yLine = canvasPad + virtualRootH + vGap / 2f + (d - 1) * (nodeH + vGap)
            canvas.drawLine(worldMinX, yLine, worldMaxX, yLine, strataPaint)
        }

        // 1) まず下向きの根っこベジェ曲線を描画（非アクティブ -> アクティブの順で重ねる）
        drawRootEdges(canvas, root, activePass = false)
        drawRootEdges(canvas, root, activePass = true)

        // 2) 各ノードカードを描画
        for (node in allVisualNodes) {
            if (node.isVirtualRoot) {
                drawVirtualRootCard(canvas, node)
            } else {
                drawStoryNodeCard(canvas, node)
            }
        }

        canvas.restore()
    }

    private fun drawRootEdges(canvas: Canvas, parent: VisualNode, activePass: Boolean) {
        val parentH = if (parent.isVirtualRoot) virtualRootH else nodeH
        val startX = parent.x
        val startY = parent.y + parentH / 2f

        for (child in parent.children) {
            val isEdgeActive = parent.isOnActivePath && child.isOnActivePath
            if (isEdgeActive == activePass) {
                val childH = if (child.isVirtualRoot) virtualRootH else nodeH
                val endX = child.x
                val endY = child.y - childH / 2f
                val midY = (startY + endY) / 2f

                tempPath.reset()
                tempPath.moveTo(startX, startY)
                // 下向きに有機的にうねって広がる根っこカーブ
                tempPath.cubicTo(startX, midY + dp(6f), endX, midY - dp(6f), endX, endY)

                if (isEdgeActive) {
                    canvas.drawPath(tempPath, rootLineActiveGlowPaint)
                    canvas.drawPath(tempPath, rootLineActivePaint)
                } else {
                    canvas.drawPath(tempPath, rootLineInactivePaint)
                }

                // 分岐点に小さな根の節ドットを描画
                junctionDotPaint.color = if (isEdgeActive) Color.parseColor("#FFD54F") else Color.parseColor("#7E9689")
                canvas.drawCircle(startX, startY, dp(3.5f), junctionDotPaint)
                canvas.drawCircle(endX, endY, dp(3f), junctionDotPaint)
            }
            drawRootEdges(canvas, child, activePass)
        }
    }

    private fun drawVirtualRootCard(canvas: Canvas, node: VisualNode) {
        val halfW = virtualRootW / 2f
        val halfH = virtualRootH / 2f
        tempRect.set(node.x - halfW, node.y - halfH, node.x + halfW, node.y + halfH)

        cardFillPaint.color = Color.parseColor("#1E332A")
        cardStrokePaint.color = Color.parseColor("#69F0AE")
        cardStrokePaint.strokeWidth = dp(1.8f)
        val r = dp(22f)
        canvas.drawRoundRect(tempRect, r, r, cardFillPaint)
        canvas.drawRoundRect(tempRect, r, r, cardStrokePaint)

        val branchLabel = if (node.children.size > 1) {
            "🌱 物語の始まり（${node.children.size}分岐）"
        } else {
            "🌱 物語の始まり"
        }
        virtualRootTextPaint.color = Color.parseColor("#A5F3C4")
        val fm = virtualRootTextPaint.fontMetrics
        val textY = node.y - (fm.ascent + fm.descent) / 2f
        canvas.drawText(branchLabel, node.x, textY, virtualRootTextPaint)
    }

    private fun drawStoryNodeCard(canvas: Canvas, node: VisualNode) {
        val halfW = nodeW / 2f
        val halfH = nodeH / 2f
        tempRect.set(node.x - halfW, node.y - halfH, node.x + halfW, node.y + halfH)

        cardFillPaint.color = when {
            node.isCurrent -> Color.parseColor("#352447")
            node.isOnActivePath -> Color.parseColor("#262038")
            else -> Color.parseColor("#1B1E28")
        }
        cardStrokePaint.color = when {
            node.isCurrent -> Color.parseColor("#FFD54F")
            node.isOnActivePath -> node.routeColor
            else -> Color.parseColor("#444B5E")
        }
        cardStrokePaint.strokeWidth = if (node.isCurrent) dp(2.6f) else dp(1.3f)

        val r = dp(12f)
        canvas.drawRoundRect(tempRect, r, r, cardFillPaint)
        canvas.drawRoundRect(tempRect, r, r, cardStrokePaint)

        val padX = dp(9f)
        val left = tempRect.left + padX
        val maxTextW = nodeW - padX * 2f

        // 1行目: ルートバッジ + ターン番号 + 分岐数/イマココ
        val badgeText = node.routeBadge
        val badgeW = badgeTextPaint.measureText(badgeText) + dp(10f)
        val badgeH = dp(16f)
        val badgeTop = tempRect.top + dp(7f)
        val badgeRect = RectF(left, badgeTop, left + badgeW, badgeTop + badgeH)
        badgeBgPaint.color = node.routeColor
        canvas.drawRoundRect(badgeRect, dp(8f), dp(8f), badgeBgPaint)
        canvas.drawText(badgeText, left + dp(5f), badgeTop + dp(11.5f), badgeTextPaint)

        val rightTag = buildString {
            append("#${node.turnNumber}")
            if (node.children.size > 1) append(" 🌱${node.children.size}")
            if (node.isCurrent) append(" 📍")
        }
        val tagW = turnTextPaint.measureText(rightTag)
        turnTextPaint.color = if (node.isCurrent) Color.parseColor("#FFD54F") else Color.parseColor("#B8AFC9")
        canvas.drawText(rightTag, tempRect.right - padX - tagW, badgeTop + dp(12f), turnTextPaint)

        // 2行目: ユーザー発言プレビュー
        val userEllip = TextUtils.ellipsize(
            "▶ ${node.userPreview}",
            userTextPaint,
            maxTextW,
            TextUtils.TruncateAt.END
        ).toString()
        canvas.drawText(userEllip, left, badgeTop + dp(32f), userTextPaint)

        // 3〜4行目: AI返信プレビュー（最大2行）
        val aiFull = node.aiPreview
        val breakIdx = aiTextPaint.breakText(aiFull, true, maxTextW, null)
        val line1 = aiFull.substring(0, breakIdx)
        canvas.drawText(line1, left, badgeTop + dp(49f), aiTextPaint)
        if (breakIdx < aiFull.length) {
            val rest = aiFull.substring(breakIdx).trimStart()
            val line2 = TextUtils.ellipsize(rest, aiTextPaint, maxTextW, TextUtils.TruncateAt.END).toString()
            canvas.drawText(line2, left, badgeTop + dp(64f), aiTextPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                lastTouchX = event.x
                lastTouchY = event.y
                isDragging = false
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!scaleDetector.isInProgress) {
                    val dx = event.x - lastTouchX
                    val dy = event.y - lastTouchY
                    if (!isDragging && hypot(event.x - downX, event.y - downY) > touchSlop) {
                        isDragging = true
                    }
                    if (isDragging) {
                        offsetX += dx
                        offsetY += dy
                        invalidate()
                    }
                    lastTouchX = event.x
                    lastTouchY = event.y
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (!isDragging && !scaleDetector.isInProgress &&
                    abs(event.x - downX) <= touchSlop && abs(event.y - downY) <= touchSlop
                ) {
                    handleTap(event.x, event.y)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun handleTap(screenX: Float, screenY: Float) {
        val wx = (screenX - offsetX) / scaleFactor
        val wy = (screenY - offsetY) / scaleFactor
        for (node in allVisualNodes.asReversed()) {
            if (node.isVirtualRoot || node.targetNodeId == null) continue
            val halfW = nodeW / 2f
            val halfH = nodeH / 2f
            if (wx in (node.x - halfW)..(node.x + halfW) &&
                wy in (node.y - halfH)..(node.y + halfH)
            ) {
                val label = "#${node.turnNumber} ${node.userPreview.take(18)}"
                onNodeSelected(node.targetNodeId, label)
                return
            }
        }
    }
}
