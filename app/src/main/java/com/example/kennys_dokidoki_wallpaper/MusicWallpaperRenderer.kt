package com.example.kennys_dokidoki_wallpaper

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt

sealed class MusicWallpaperHit {
    data object None : MusicWallpaperHit()
    data object PlayPause : MusicWallpaperHit()
    data object Previous : MusicWallpaperHit()
    data object Next : MusicWallpaperHit()
    data object CyclePlayMode : MusicWallpaperHit()
    data object OpenQueue : MusicWallpaperHit()
    data object OpenColorPicker : MusicWallpaperHit()
    data class Seek(val fraction: Float) : MusicWallpaperHit()
    data object ToggleMediaSwitcher : MusicWallpaperHit()
    data class SelectMediaSource(val packageName: String?) : MusicWallpaperHit()
    data object DismissMediaSwitcher : MusicWallpaperHit()
    data object OpenExternalMediaSettings : MusicWallpaperHit()
}

enum class RenderCacheMode {
    CACHED,
    DIRECT
}

/**
 * 単色背景（ジャケット自動抽出／曲別手動設定）＋自由配置可能なジャケット・操作パネル・
 * 実音声FFT連動ビジュアライザーを描画するライブ壁紙レンダラー。
 */
internal class MusicWallpaperRenderer {

    companion object {
        private const val MAX_ART_DECODE_PX = 960
        private const val HIT_SLOP_RATIO = 0.25f
        private const val MIN_VISUALIZER_BAR_RATIO = 0.003f

        internal data class SwitcherRowEntry(
            val label: String,
            val subtitle: String,
            val isPlaying: Boolean,
            val isSelected: Boolean,
            val isActionHint: Boolean,
            val hit: MusicWallpaperHit
        )

        internal data class MediaSwitcherDropdownGeometry(
            val panelRect: RectF,
            val rowRects: List<RectF>,
            val rowHits: List<MusicWallpaperHit>,
            val padV: Float,
            val padH: Float,
            val rowH: Float
        )

        /** 曲名左のメディア切替ボタンを表示すべきか（他に切り替え可能な外部メディアが存在するときのみ true） */
        fun hasSwitchableExternalMedia(
            extState: ExternalMediaState = ExternalMediaHub.state.value,
            externalSession: ExternalMediaSessionInfo? = null
        ): Boolean {
            return externalSession != null ||
                (extState.enabled && extState.hasPermission && extState.availableSessions.isNotEmpty())
        }

        /** 曲名＋メディア切替アイコンのタップ領域を算出する（ホーム画面・ロック画面共用） */
        fun titleSwitcherBounds(
            w: Float,
            h: Float,
            layout: MusicWallpaperLayout = MusicWallpaperLayoutStore.activeLayout.value
        ): RectF {
            if (w <= 0f || h <= 0f) {
                return RectF()
            }
            val unit = min(w, h)
            val safeMargin = w * layout.controlsMarginX.coerceIn(0.04f, 0.30f)
            val panelWidth = (w - safeMargin * 2f).coerceAtLeast(unit * 0.38f)
            val panelCenterX = (w * layout.controlsCenterX.coerceIn(0.20f, 0.80f))
                .coerceIn(panelWidth / 2f, (w - panelWidth / 2f).coerceAtLeast(panelWidth / 2f))
            val controlsY = h * layout.controlsY.coerceIn(0.20f, 0.95f)
            val seekY = controlsY - unit * 0.095f
            val titleY = seekY - unit * 0.088f
            val artistY = seekY - unit * 0.044f
            val titleSize = unit * 0.042f
            val artistSize = unit * 0.028f
            val hitHalfW = (panelWidth * 0.50f).coerceAtLeast(unit * 0.24f)
            return RectF(
                (panelCenterX - hitHalfW).coerceAtLeast(0f),
                (titleY - titleSize * 1.15f).coerceAtLeast(0f),
                (panelCenterX + hitHalfW).coerceAtMost(w),
                (artistY + artistSize * 0.45f).coerceAtMost(h)
            )
        }

        internal fun buildMediaSwitcherRows(
            state: MusicPlaybackState,
            library: MusicLibrarySnapshot,
            extState: ExternalMediaState = ExternalMediaHub.state.value,
            externalSession: ExternalMediaSessionInfo? = ExternalMediaHub.activeDisplaySession(state)
        ): List<SwitcherRowEntry> {
            val rows = ArrayList<SwitcherRowEntry>()
            val localTrack = state.currentTrack ?: library.tracks.firstOrNull()
            val localSub = localTrack?.title?.ifBlank { "内蔵プレーヤー" } ?: "内蔵プレーヤー"
            rows.add(
                SwitcherRowEntry(
                    label = "LunarTune",
                    subtitle = localSub,
                    isPlaying = state.isPlaying,
                    isSelected = (externalSession == null),
                    isActionHint = false,
                    hit = MusicWallpaperHit.SelectMediaSource(null)
                )
            )
            for (session in extState.availableSessions) {
                val sub = buildString {
                    append(session.title.ifBlank { session.appLabel })
                    if (session.artist.isNotBlank() && session.artist != session.title) {
                        append(" · ")
                        append(session.artist)
                    }
                }
                rows.add(
                    SwitcherRowEntry(
                        label = session.appLabel,
                        subtitle = sub,
                        isPlaying = session.isPlaying,
                        isSelected = (externalSession?.packageName == session.packageName),
                        isActionHint = false,
                        hit = MusicWallpaperHit.SelectMediaSource(session.packageName)
                    )
                )
            }
            if (!extState.hasPermission) {
                rows.add(
                    SwitcherRowEntry(
                        label = "外部アプリ連携を許可する",
                        subtitle = "タップして通知アクセス設定を開く",
                        isPlaying = false,
                        isSelected = false,
                        isActionHint = true,
                        hit = MusicWallpaperHit.OpenExternalMediaSettings
                    )
                )
            } else if (extState.availableSessions.isEmpty()) {
                rows.add(
                    SwitcherRowEntry(
                        label = "他のメディアは未検出",
                        subtitle = "Brave や YouTube 等で再生するとここに並びます",
                        isPlaying = false,
                        isSelected = false,
                        isActionHint = true,
                        hit = MusicWallpaperHit.DismissMediaSwitcher
                    )
                )
            }
            return rows.take(6)
        }

        internal fun computeMediaSwitcherDropdownGeometry(
            w: Float,
            h: Float,
            layout: MusicWallpaperLayout,
            rows: List<SwitcherRowEntry>
        ): MediaSwitcherDropdownGeometry {
            val unit = min(w, h)
            val safeMargin = w * layout.controlsMarginX.coerceIn(0.04f, 0.30f)
            val panelWidth = (w - safeMargin * 2f).coerceAtLeast(unit * 0.38f)
            val panelCenterX = (w * layout.controlsCenterX.coerceIn(0.20f, 0.80f))
                .coerceIn(panelWidth / 2f, (w - panelWidth / 2f).coerceAtLeast(panelWidth / 2f))
            val controlsY = h * layout.controlsY.coerceIn(0.20f, 0.95f)
            val seekY = controlsY - unit * 0.095f

            val menuW = (panelWidth * 0.98f).coerceIn(unit * 0.58f, w * 0.90f)
            val menuLeft = (panelCenterX - menuW / 2f).coerceIn(w * 0.04f, (w - menuW - w * 0.04f).coerceAtLeast(w * 0.04f))
            val padV = unit * 0.016f
            val padH = unit * 0.022f
            val rowH = unit * 0.104f
            val menuH = padV * 2f + rowH * rows.size
            val preferredTop = seekY - unit * 0.024f
            val maxTop = (h - menuH - unit * 0.04f).coerceAtLeast(unit * 0.06f)
            val menuTop = preferredTop.coerceAtMost(maxTop)

            val panelRect = RectF(menuLeft, menuTop, menuLeft + menuW, menuTop + menuH)
            val rowRects = ArrayList<RectF>(rows.size)
            val rowHits = ArrayList<MusicWallpaperHit>(rows.size)
            for (i in rows.indices) {
                val rTop = menuTop + padV + i * rowH
                val rBottom = rTop + rowH
                rowRects.add(
                    RectF(
                        menuLeft + unit * 0.012f,
                        rTop + unit * 0.004f,
                        menuLeft + menuW - unit * 0.012f,
                        rBottom - unit * 0.004f
                    )
                )
                rowHits.add(rows[i].hit)
            }
            return MediaSwitcherDropdownGeometry(
                panelRect = panelRect,
                rowRects = rowRects,
                rowHits = rowHits,
                padV = padV,
                padH = padH,
                rowH = rowH
            )
        }

        /** 画面サイズと現在レイアウトから直接タップ判定を行う（ロック画面透明オーバーレイ共用） */
        fun hitTestForBounds(
            w: Float,
            h: Float,
            x: Float,
            y: Float,
            layout: MusicWallpaperLayout = MusicWallpaperLayoutStore.activeLayout.value,
            isMediaSwitcherOpen: Boolean = false,
            state: MusicPlaybackState = MusicPlayerController.state.value,
            library: MusicLibrarySnapshot = MusicLibraryStore.snapshot.value,
            extState: ExternalMediaState = ExternalMediaHub.state.value,
            externalSession: ExternalMediaSessionInfo? = ExternalMediaHub.activeDisplaySession(state)
        ): MusicWallpaperHit {
            if (w <= 0f || h <= 0f) {
                return MusicWallpaperHit.None
            }
            val unit = min(w, h)
            val showSwitcher = hasSwitchableExternalMedia(extState, externalSession)
            val titleRect = if (showSwitcher) titleSwitcherBounds(w, h, layout) else RectF()
            if (isMediaSwitcherOpen && showSwitcher) {
                if (!titleRect.isEmpty && titleRect.contains(x, y)) {
                    return MusicWallpaperHit.ToggleMediaSwitcher
                }
                val rows = buildMediaSwitcherRows(state, library, extState, externalSession)
                val dropdown = computeMediaSwitcherDropdownGeometry(w, h, layout, rows)
                for (i in dropdown.rowRects.indices) {
                    if (dropdown.rowRects[i].contains(x, y)) {
                        return dropdown.rowHits[i]
                    }
                }
                return MusicWallpaperHit.DismissMediaSwitcher
            }
            if (showSwitcher && !titleRect.isEmpty && titleRect.contains(x, y)) {
                return MusicWallpaperHit.ToggleMediaSwitcher
            }

            if (layout.showPaletteIcon && layout.backgroundStyle == MusicBackgroundStyle.SOLID) {
                val pSize = unit * 0.092f
                val px = w * layout.paletteX.coerceIn(0.10f, 0.90f)
                val py = h * layout.paletteY.coerceIn(0.05f, 0.94f)
                val pRect = RectF(px - pSize / 2f, py - pSize / 2f, px + pSize / 2f, py + pSize / 2f)
                if (rectContainsWithSlop(pRect, x, y)) {
                    return MusicWallpaperHit.OpenColorPicker
                }
            }

            val safeMargin = w * layout.controlsMarginX.coerceIn(0.04f, 0.30f)
            val panelWidth = (w - safeMargin * 2f).coerceAtLeast(unit * 0.38f)
            val panelCenterX = (w * layout.controlsCenterX.coerceIn(0.20f, 0.80f))
                .coerceIn(panelWidth / 2f, (w - panelWidth / 2f).coerceAtLeast(panelWidth / 2f))
            val panelLeft = panelCenterX - panelWidth / 2f
            val panelRight = panelCenterX + panelWidth / 2f

            val controlsY = h * layout.controlsY.coerceIn(0.20f, 0.95f)
            val seekY = controlsY - unit * 0.095f
            val timeBlockW = unit * 0.105f
            val barLeft = panelLeft + timeBlockW
            val barRight = (panelRight - timeBlockW).coerceAtLeast(barLeft + unit * 0.12f)
            val barHeight = (unit * 0.011f).coerceAtLeast(4f)
            val sRect = RectF(barLeft, seekY - barHeight / 2f, barRight, seekY + barHeight / 2f)

            val btnSize = unit * 0.090f
            val half = btnSize / 2f
            val span = ((panelWidth - btnSize * 0.4f) / 4f).coerceAtLeast(btnSize * 0.85f)
            val startX = panelCenterX - span * 2f

            val mRect = RectF(startX - half, controlsY - half, startX + half, controlsY + half)
            val prRect = RectF(startX + span - half, controlsY - half, startX + span + half, controlsY + half)
            val ppRect = RectF(panelCenterX - half * 1.15f, controlsY - half * 1.15f, panelCenterX + half * 1.15f, controlsY + half * 1.15f)
            val nxRect = RectF(startX + span * 3f - half, controlsY - half, startX + span * 3f + half, controlsY + half)
            val qRect = RectF(startX + span * 4f - half, controlsY - half, startX + span * 4f + half, controlsY + half)

            return when {
                rectContainsWithSlop(ppRect, x, y) -> MusicWallpaperHit.PlayPause
                rectContainsWithSlop(prRect, x, y) -> MusicWallpaperHit.Previous
                rectContainsWithSlop(nxRect, x, y) -> MusicWallpaperHit.Next
                rectContainsWithSlop(mRect, x, y) -> MusicWallpaperHit.CyclePlayMode
                rectContainsWithSlop(qRect, x, y) -> MusicWallpaperHit.OpenQueue
                x >= sRect.left && x <= sRect.right &&
                    y >= sRect.top - sRect.height() * 2.5f &&
                    y <= sRect.bottom + sRect.height() * 2.5f -> {
                    val frac = ((x - sRect.left) / sRect.width()).coerceIn(0f, 1f)
                    MusicWallpaperHit.Seek(frac)
                }
                else -> MusicWallpaperHit.None
            }
        }

        /** 下部操作パネル（曲名切替＋シークバー＋5ボタン、展開時はドロップダウン含む）の外接矩形を返す（ロック画面の透明タッチ帯用） */
        fun controlsStripBounds(
            w: Float,
            h: Float,
            layout: MusicWallpaperLayout = MusicWallpaperLayoutStore.activeLayout.value,
            isMediaSwitcherOpen: Boolean = false,
            state: MusicPlaybackState = MusicPlayerController.state.value,
            library: MusicLibrarySnapshot = MusicLibraryStore.snapshot.value,
            extState: ExternalMediaState = ExternalMediaHub.state.value,
            externalSession: ExternalMediaSessionInfo? = ExternalMediaHub.activeDisplaySession(state)
        ): RectF {
            val unit = min(w, h)
            val safeMargin = w * layout.controlsMarginX.coerceIn(0.04f, 0.30f)
            val panelWidth = (w - safeMargin * 2f).coerceAtLeast(unit * 0.38f)
            val panelCenterX = (w * layout.controlsCenterX.coerceIn(0.20f, 0.80f))
                .coerceIn(panelWidth / 2f, (w - panelWidth / 2f).coerceAtLeast(panelWidth / 2f))
            val panelLeft = panelCenterX - panelWidth / 2f
            val panelRight = panelCenterX + panelWidth / 2f

            val controlsY = h * layout.controlsY.coerceIn(0.20f, 0.95f)
            val seekY = controlsY - unit * 0.095f
            val btnSize = unit * 0.090f
            val half = btnSize / 2f
            val slop = btnSize * HIT_SLOP_RATIO

            val showSwitcher = hasSwitchableExternalMedia(extState, externalSession)
            var left = (panelLeft - slop).coerceAtLeast(0f)
            var top = (seekY - unit * 0.045f).coerceAtLeast(0f)
            var right = (panelRight + slop).coerceAtMost(w)
            var bottom = (controlsY + half * 1.25f + slop).coerceAtMost(h)

            if (showSwitcher) {
                val titleRect = titleSwitcherBounds(w, h, layout)
                left = minOf(left, titleRect.left).coerceAtLeast(0f)
                top = minOf(top, titleRect.top).coerceAtLeast(0f)
                right = maxOf(right, titleRect.right).coerceAtMost(w)
                bottom = maxOf(bottom, titleRect.bottom).coerceAtMost(h)
            }

            if (isMediaSwitcherOpen && showSwitcher) {
                val rows = buildMediaSwitcherRows(state, library, extState, externalSession)
                val dropdown = computeMediaSwitcherDropdownGeometry(w, h, layout, rows)
                left = minOf(left, dropdown.panelRect.left).coerceAtLeast(0f)
                top = minOf(top, dropdown.panelRect.top).coerceAtLeast(0f)
                right = maxOf(right, dropdown.panelRect.right).coerceAtMost(w)
                bottom = maxOf(bottom, dropdown.panelRect.bottom).coerceAtMost(h)
            }
            return RectF(left, top, right, bottom)
        }

        private fun rectContainsWithSlop(rect: RectF, x: Float, y: Float): Boolean {
            if (rect.isEmpty) {
                return false
            }
            val slop = rect.width() * HIT_SLOP_RATIO
            return x >= rect.left - slop &&
                x <= rect.right + slop &&
                y >= rect.top - slop &&
                y <= rect.bottom + slop
        }
    }

    private var lastArtPreRounded: Boolean = false
    private var staticCacheKey: String? = null
    private var staticCacheBitmap: Bitmap? = null
    private var staticCacheTheme: MusicThemeColors? = null
    private var cachedFluidPalette: MusicFluidPalette? = null
    private val fluidBgRenderer = MusicFluidBgRenderer()
    private val reusablePath = Path()
    private val reusableOval = RectF()
    private val reusableShadowRect = RectF()
    private val reusableSrcRect = Rect()
    private val emptyBands = FloatArray(0)

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55000000
    }
    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x26000000
    }
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val eqPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val artistPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val barUnfilledPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barFilledPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val extBadgeTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }

    private val artRect = RectF()
    private val paletteRect = RectF()
    private val seekBarRect = RectF()
    private val modeRect = RectF()
    private val prevRect = RectF()
    private val playPauseRect = RectF()
    private val nextRect = RectF()
    private val queueRect = RectF()
    private val titleSwitcherRect = RectF()
    private val titleSwitchIconRect = RectF()

    private val dropdownBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dropdownStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val dropdownDividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val dropdownTitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.LEFT
    }
    private val dropdownSubPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textAlign = Paint.Align.LEFT
    }
    private val dropdownBadgePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.RIGHT
    }

    val isMediaSwitcherOpen: Boolean
        get() = ExternalMediaHub.mediaSwitcherOpen.value

    private val dropdownPanelRect = RectF()
    private val dropdownRowRects = ArrayList<RectF>()
    private val dropdownRowHits = ArrayList<MusicWallpaperHit>()

    fun toggleMediaSwitcher(): Boolean {
        val next = ExternalMediaHub.toggleMediaSwitcher()
        if (!next) {
            dropdownPanelRect.setEmpty()
            dropdownRowRects.clear()
            dropdownRowHits.clear()
        }
        return next
    }

    fun closeMediaSwitcher() {
        ExternalMediaHub.closeMediaSwitcher()
        dropdownPanelRect.setEmpty()
        dropdownRowRects.clear()
        dropdownRowHits.clear()
    }

    fun draw(
        canvas: Canvas,
        state: MusicPlaybackState,
        library: MusicLibrarySnapshot,
        layout: MusicWallpaperLayout = MusicWallpaperLayoutStore.activeLayout.value,
        visualizerBands: FloatArray = emptyBands,
        renderMode: RenderCacheMode = RenderCacheMode.CACHED,
        externalSession: ExternalMediaSessionInfo? = null
    ) {
        val cw = canvas.width
        val ch = canvas.height
        if (cw <= 0 || ch <= 0) {
            return
        }
        val w = cw.toFloat()
        val h = ch.toFloat()
        val unit = min(w, h)
        val track = if (externalSession != null) null else (state.currentTrack ?: library.tracks.firstOrNull())
        val isFluid = layout.backgroundStyle == MusicBackgroundStyle.FLUID_GRADIENT

        // 1. 動くグラデーション背景（FLUID_GRADIENT 時のみ先に描画）
        val theme = if (renderMode == RenderCacheMode.DIRECT) {
            drawStaticDirect(canvas, w, h, unit, track, layout, isFluid, externalSession)
        } else {
            drawOrReuseStaticLayer(canvas, cw, ch, unit, track, layout, isFluid, externalSession)
        }

        // 2. 実音声FFT連動ビジュアライザー（ONかつ残存バーがある間のみ描画）
        if (externalSession == null && layout.showVisualizer && hasVisibleVisualizer(visualizerBands)) {
            val cornerPx = (layout.cornerRadiusDp * (unit / 360f)).coerceAtLeast(0f)
            drawAudioVisualizer(
                canvas = canvas,
                artRect = artRect,
                cornerPx = cornerPx,
                bands = visualizerBands,
                heightScale = layout.visualizerHeight,
                accentArgb = theme.accentArgb,
                unit = unit
            )
        }

        // 3. 動的コントロール部（シークバー・再生時間・5ボタン）
        drawDynamicControls(canvas, w, h, unit, layout, track, state, theme, externalSession)

        // 4. 切り替え可能な外部メディアがある場合のみ曲名タップ領域を有効化 & 展開中ドロップダウンを描画
        val showSwitcher = hasSwitchableExternalMedia(ExternalMediaHub.state.value, externalSession)
        if (showSwitcher) {
            updateTitleSwitcherHitArea(w, h, unit, layout)
        } else {
            titleSwitcherRect.setEmpty()
            titleSwitchIconRect.setEmpty()
        }
        if (isMediaSwitcherOpen && showSwitcher) {
            drawMediaSwitcherDropdown(canvas, w, h, unit, layout, state, library, theme, externalSession)
        } else {
            dropdownPanelRect.setEmpty()
            dropdownRowRects.clear()
            dropdownRowHits.clear()
        }
    }

    private fun drawStaticDirect(
        canvas: Canvas,
        w: Float,
        h: Float,
        unit: Float,
        track: MusicTrack?,
        layout: MusicWallpaperLayout,
        isFluid: Boolean,
        externalSession: ExternalMediaSessionInfo? = null
    ): MusicThemeColors {
        val artSize = w * layout.artScale.coerceIn(0.40f, 0.96f)
        val artCenterX = w * layout.artCenterX.coerceIn(0.15f, 0.85f)
        val artLeft = (artCenterX - artSize / 2f).coerceIn(0f, (w - artSize).coerceAtLeast(0f))
        val artCenterY = h * layout.artCenterY.coerceIn(0.18f, 0.75f)
        val artTop = artCenterY - artSize / 2f
        artRect.set(artLeft, artTop, artLeft + artSize, artTop + artSize)

        val artKey = externalSession?.artworkKey ?: (track?.artPath ?: track?.thumbPath)
        val art: Bitmap? = if (externalSession != null) {
            lastArtPreRounded = false
            externalSession.artwork
        } else {
            val cornerPx = (layout.cornerRadiusDp * (unit / 360f)).coerceAtLeast(0f)
            val artPx = artSize.roundToInt().coerceIn(64, MAX_ART_DECODE_PX)
            MusicArtworkPreloadCache.updateTargetGeometry(artPx, cornerPx)
            val cachedArt = MusicArtworkPreloadCache.getOrLoad(track, artKey, artPx, cornerPx)
            lastArtPreRounded = cachedArt != null
            cachedArt?.bitmap
        }
        val baseTheme = MusicColorExtractor.resolve(track, art)
        val theme = if (isFluid) {
            baseTheme.copy(foregroundArgb = 0xFFFFFFFF.toInt(), mutedForegroundArgb = 0xB8FFFFFF.toInt())
        } else {
            baseTheme
        }
        if (isFluid) {
            val palette = MusicColorExtractor.extractFluidPalette(artKey, art)
            fluidBgRenderer.draw(canvas, w, h, palette)
        }
        renderStaticElements(canvas, w, h, unit, track, art, layout, theme, drawSolidBg = !isFluid, externalSession = externalSession)
        return theme
    }

    private fun drawOrReuseStaticLayer(
        canvas: Canvas,
        cw: Int,
        ch: Int,
        unit: Float,
        track: MusicTrack?,
        layout: MusicWallpaperLayout,
        isFluid: Boolean,
        externalSession: ExternalMediaSessionInfo? = null
    ): MusicThemeColors {
        val w = cw.toFloat()
        val h = ch.toFloat()
        val artSize = w * layout.artScale.coerceIn(0.40f, 0.96f)
        val artCenterX = w * layout.artCenterX.coerceIn(0.15f, 0.85f)
        val artLeft = (artCenterX - artSize / 2f).coerceIn(0f, (w - artSize).coerceAtLeast(0f))
        val artCenterY = h * layout.artCenterY.coerceIn(0.18f, 0.75f)
        val artTop = artCenterY - artSize / 2f
        artRect.set(artLeft, artTop, artLeft + artSize, artTop + artSize)

        val showSwitchIcon = hasSwitchableExternalMedia(ExternalMediaHub.state.value, externalSession)
        val key = if (externalSession != null) {
            "$cw:$ch:EXT:${externalSession.artworkKey}:${externalSession.appLabel}:${externalSession.title}:${externalSession.artist}:$showSwitchIcon:$layout"
        } else {
            "$cw:$ch:${track?.id}:${track?.artPath}:${track?.thumbPath}:${track?.title}:${track?.artist}:${track?.bgColorArgb}:$showSwitchIcon:$layout"
        }
        val existingBmp = staticCacheBitmap
        val existingTheme = staticCacheTheme
        if (key == staticCacheKey && existingBmp != null && !existingBmp.isRecycled && existingTheme != null) {
            if (isFluid) {
                cachedFluidPalette?.let { fluidBgRenderer.draw(canvas, w, h, it) }
            }
            canvas.drawBitmap(existingBmp, 0f, 0f, null)
            return existingTheme
        }

        val artKey = externalSession?.artworkKey ?: (track?.artPath ?: track?.thumbPath)
        val art: Bitmap? = if (externalSession != null) {
            lastArtPreRounded = false
            externalSession.artwork
        } else {
            val cornerPx = (layout.cornerRadiusDp * (unit / 360f)).coerceAtLeast(0f)
            val artPx = artSize.roundToInt().coerceIn(64, MAX_ART_DECODE_PX)
            MusicArtworkPreloadCache.updateTargetGeometry(artPx, cornerPx)
            val cachedArt = MusicArtworkPreloadCache.getOrLoad(track, artKey, artPx, cornerPx)
            lastArtPreRounded = cachedArt != null
            cachedArt?.bitmap
        }
        val baseTheme = MusicColorExtractor.resolve(track, art)
        val theme = if (isFluid) {
            baseTheme.copy(foregroundArgb = 0xFFFFFFFF.toInt(), mutedForegroundArgb = 0xB8FFFFFF.toInt())
        } else {
            baseTheme
        }
        val fluidPalette = if (isFluid) {
            MusicColorExtractor.extractFluidPalette(artKey, art)
        } else {
            null
        }
        cachedFluidPalette = fluidPalette

        // ハードウェア Canvas (RenderThread) が前フレームの Bitmap を非同期参照中の可能性があるため、
        // 既存 Bitmap の in-place 書き換えや手動 recycle() は行わず新しい Bitmap を確保して GC に委ねる。
        val targetBmp = runCatching { Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888) }.getOrNull()

        if (isFluid && fluidPalette != null) {
            fluidBgRenderer.draw(canvas, w, h, fluidPalette)
        }
        if (targetBmp == null) {
            renderStaticElements(canvas, w, h, unit, track, art, layout, theme, drawSolidBg = !isFluid, externalSession = externalSession)
            return theme
        }

        val cacheCanvas = Canvas(targetBmp)
        renderStaticElements(cacheCanvas, w, h, unit, track, art, layout, theme, drawSolidBg = !isFluid, externalSession = externalSession)
        staticCacheBitmap = targetBmp
        staticCacheKey = key
        staticCacheTheme = theme

        canvas.drawBitmap(targetBmp, 0f, 0f, null)
        return theme
    }

    private fun renderStaticElements(
        canvas: Canvas,
        w: Float,
        h: Float,
        unit: Float,
        track: MusicTrack?,
        art: Bitmap?,
        layout: MusicWallpaperLayout,
        theme: MusicThemeColors,
        drawSolidBg: Boolean,
        externalSession: ExternalMediaSessionInfo? = null
    ) {
        if (drawSolidBg) {
            canvas.drawColor(theme.backgroundArgb)
        }
        if (externalSession == null && layout.showPaletteIcon && layout.backgroundStyle == MusicBackgroundStyle.SOLID) {
            drawPaletteButton(canvas, w, h, unit, layout, theme)
        } else {
            paletteRect.setEmpty()
        }
        val cornerPx = (layout.cornerRadiusDp * (unit / 360f)).coerceAtLeast(0f)
        drawAlbumArt(canvas, art, artRect, cornerPx, layout, theme, fitUnCropped = (externalSession != null))
        drawStaticTitle(canvas, w, h, unit, layout, track, theme, externalSession, isFluid = !drawSolidBg)
    }

    private fun drawStaticTitle(
        canvas: Canvas,
        w: Float,
        h: Float,
        unit: Float,
        layout: MusicWallpaperLayout,
        track: MusicTrack?,
        theme: MusicThemeColors,
        externalSession: ExternalMediaSessionInfo? = null,
        isFluid: Boolean = false
    ) {
        val safeMargin = w * layout.controlsMarginX.coerceIn(0.04f, 0.30f)
        val panelWidth = (w - safeMargin * 2f).coerceAtLeast(unit * 0.38f)
        val panelCenterX = (w * layout.controlsCenterX.coerceIn(0.20f, 0.80f))
            .coerceIn(panelWidth / 2f, (w - panelWidth / 2f).coerceAtLeast(panelWidth / 2f))
        val controlsY = h * layout.controlsY.coerceIn(0.20f, 0.95f)
        val seekY = controlsY - unit * 0.095f

        val titleText = externalSession?.title?.ifBlank { externalSession.appLabel }
            ?: track?.title?.ifBlank { "No Title" }
            ?: "No Songs"
        val artistText = MusicColorExtractor.normalizeDisplayArtist(
            externalSession?.artist ?: track?.artist,
            titleText
        )
        val artistY = seekY - unit * 0.044f
        val titleY = if (artistText != null) seekY - unit * 0.088f else seekY - unit * 0.064f

        if (externalSession != null) {
            val badgeLabel = "● ${externalSession.appLabel}"
            extBadgeTextPaint.textSize = unit * 0.026f
            extBadgeTextPaint.color = theme.foregroundArgb
            val maxBadgeW = panelWidth * 0.88f
            val ellipsizedBadge = TextUtils.ellipsize(
                badgeLabel,
                extBadgeTextPaint,
                maxBadgeW,
                TextUtils.TruncateAt.END
            ).toString()
            val textW = extBadgeTextPaint.measureText(ellipsizedBadge)
            val padH = unit * 0.024f
            val pillH = unit * 0.044f
            val minPillCy = (artRect.bottom + pillH * 0.65f).coerceAtMost(titleY - unit * 0.045f)
            val pillCy = (titleY - unit * 0.062f).coerceAtLeast(minPillCy)
            pillBgPaint.color = withAlpha(theme.foregroundArgb, 38)
            reusableOval.set(
                panelCenterX - textW / 2f - padH,
                pillCy - pillH / 2f,
                panelCenterX + textW / 2f + padH,
                pillCy + pillH / 2f
            )
            canvas.drawRoundRect(reusableOval, pillH / 2f, pillH / 2f, pillBgPaint)
            val textBaseline = pillCy + extBadgeTextPaint.textSize * 0.35f
            canvas.drawText(ellipsizedBadge, panelCenterX, textBaseline, extBadgeTextPaint)
        }

        titlePaint.color = theme.foregroundArgb
        titlePaint.textSize = unit * 0.042f
        val showSwitchIcon = hasSwitchableExternalMedia(ExternalMediaHub.state.value, externalSession)
        if (showSwitchIcon) {
            val iconSize = unit * 0.048f
            val iconGap = unit * 0.018f
            val maxTitleW = (panelWidth - iconSize - iconGap - unit * 0.016f).coerceAtLeast(unit * 0.22f)
            val ellipsizedTitle = TextUtils.ellipsize(
                titleText,
                titlePaint,
                maxTitleW,
                TextUtils.TruncateAt.END
            ).toString()
            val textW = titlePaint.measureText(ellipsizedTitle)
            val groupW = iconSize + iconGap + textW
            val groupLeft = panelCenterX - groupW / 2f
            val iconCx = groupLeft + iconSize / 2f
            val iconCy = titleY - titlePaint.textSize * 0.34f

            // 曲名の左に丸いメディア切替アイコンを配置（他アプリのメディアがある時のみ）
            pillBgPaint.color = withAlpha(theme.foregroundArgb, 42)
            canvas.drawCircle(iconCx, iconCy, iconSize / 2f, pillBgPaint)
            iconStrokePaint.color = withAlpha(theme.foregroundArgb, 95)
            iconStrokePaint.strokeWidth = (unit * 0.0026f).coerceAtLeast(1.2f)
            canvas.drawCircle(iconCx, iconCy, iconSize / 2f, iconStrokePaint)
            drawSourceSwitchIcon(
                canvas,
                iconCx,
                iconCy,
                iconSize * 0.30f,
                theme.foregroundArgb,
                (unit * 0.0040f).coerceAtLeast(1.8f)
            )
            titleSwitchIconRect.set(
                iconCx - iconSize / 2f,
                iconCy - iconSize / 2f,
                iconCx + iconSize / 2f,
                iconCy + iconSize / 2f
            )

            val textCenterX = groupLeft + iconSize + iconGap + textW / 2f
            canvas.drawText(ellipsizedTitle, textCenterX, titleY, titlePaint)
        } else {
            titleSwitchIconRect.setEmpty()
            val maxTitleW = (panelWidth - unit * 0.016f).coerceAtLeast(unit * 0.22f)
            val ellipsizedTitle = TextUtils.ellipsize(
                titleText,
                titlePaint,
                maxTitleW,
                TextUtils.TruncateAt.END
            ).toString()
            canvas.drawText(ellipsizedTitle, panelCenterX, titleY, titlePaint)
        }

        if (artistText != null) {
            artistPaint.color = MusicColorExtractor.resolveArtistTextColor(theme, isFluid = isFluid)
            artistPaint.textSize = unit * 0.028f
            val maxArtistW = (panelWidth - unit * 0.024f).coerceAtLeast(unit * 0.22f)
            val ellipsizedArtist = TextUtils.ellipsize(
                artistText,
                artistPaint,
                maxArtistW,
                TextUtils.TruncateAt.END
            ).toString()
            canvas.drawText(ellipsizedArtist, panelCenterX, artistY, artistPaint)
        }
    }

    private fun updateTitleSwitcherHitArea(
        w: Float,
        h: Float,
        unit: Float,
        layout: MusicWallpaperLayout
    ) {
        titleSwitcherRect.set(titleSwitcherBounds(w, h, layout))
    }

    private fun drawMediaSwitcherDropdown(
        canvas: Canvas,
        w: Float,
        h: Float,
        unit: Float,
        layout: MusicWallpaperLayout,
        state: MusicPlaybackState,
        library: MusicLibrarySnapshot,
        theme: MusicThemeColors,
        externalSession: ExternalMediaSessionInfo?
    ) {
        // 開いている間、左の切替アイコンをアクセントリングでハイライト
        if (!titleSwitchIconRect.isEmpty) {
            iconStrokePaint.color = theme.accentArgb
            iconStrokePaint.strokeWidth = (unit * 0.0048f).coerceAtLeast(2f)
            canvas.drawCircle(
                titleSwitchIconRect.centerX(),
                titleSwitchIconRect.centerY(),
                titleSwitchIconRect.width() / 2f + unit * 0.003f,
                iconStrokePaint
            )
        }

        val rows = buildMediaSwitcherRows(state, library, ExternalMediaHub.state.value, externalSession)
        val geometry = computeMediaSwitcherDropdownGeometry(w, h, layout, rows)
        val menuLeft = geometry.panelRect.left
        val menuTop = geometry.panelRect.top
        val menuW = geometry.panelRect.width()
        val padV = geometry.padV
        val padH = geometry.padH
        val rowH = geometry.rowH

        dropdownPanelRect.set(geometry.panelRect)
        val corner = unit * 0.036f

        // 影
        reusableShadowRect.set(dropdownPanelRect)
        reusableShadowRect.offset(0f, unit * 0.010f)
        shadowPaint.color = 0x7A000000
        canvas.drawRoundRect(reusableShadowRect, corner, corner, shadowPaint)

        // フロストダーク背景＋外枠
        dropdownBgPaint.color = 0xEC161822.toInt()
        canvas.drawRoundRect(dropdownPanelRect, corner, corner, dropdownBgPaint)
        dropdownStrokePaint.color = 0x45FFFFFF
        dropdownStrokePaint.strokeWidth = (unit * 0.0028f).coerceAtLeast(1.3f)
        canvas.drawRoundRect(dropdownPanelRect, corner, corner, dropdownStrokePaint)

        dropdownRowRects.clear()
        dropdownRowHits.clear()

        val dotRadius = unit * 0.010f
        val dotX = menuLeft + padH + dotRadius
        val textLeft = dotX + dotRadius + unit * 0.022f
        val rightColW = unit * 0.085f
        val maxTextW = (menuLeft + menuW - padH - rightColW - textLeft).coerceAtLeast(unit * 0.20f)

        dropdownTitlePaint.textSize = unit * 0.031f
        dropdownSubPaint.textSize = unit * 0.023f
        dropdownBadgePaint.textSize = unit * 0.028f
        dropdownDividerPaint.color = 0x20FFFFFF
        dropdownDividerPaint.strokeWidth = (unit * 0.0018f).coerceAtLeast(1f)

        for (i in rows.indices) {
            val row = rows[i]
            val rTop = menuTop + padV + i * rowH
            val rBottom = rTop + rowH
            val rowRect = RectF(menuLeft + unit * 0.012f, rTop + unit * 0.004f, menuLeft + menuW - unit * 0.012f, rBottom - unit * 0.004f)
            dropdownRowRects.add(rowRect)
            dropdownRowHits.add(row.hit)

            if (row.isSelected) {
                pillBgPaint.color = withAlpha(theme.accentArgb, 62)
                canvas.drawRoundRect(rowRect, corner * 0.58f, corner * 0.58f, pillBgPaint)
                dropdownStrokePaint.color = withAlpha(theme.accentArgb, 165)
                dropdownStrokePaint.strokeWidth = (unit * 0.0028f).coerceAtLeast(1.3f)
                canvas.drawRoundRect(rowRect, corner * 0.58f, corner * 0.58f, dropdownStrokePaint)
            }

            if (i > 0) {
                canvas.drawLine(
                    menuLeft + padH,
                    rTop,
                    menuLeft + menuW - padH,
                    rTop,
                    dropdownDividerPaint
                )
            }

            val rowCy = (rTop + rBottom) / 2f
            // 左側の状態ドット
            iconFillPaint.color = when {
                row.isPlaying -> theme.accentArgb
                row.isSelected -> 0xE6FFFFFF.toInt()
                row.isActionHint -> 0x66FFFFFF
                else -> 0x55FFFFFF
            }
            canvas.drawCircle(dotX, rowCy, dotRadius, iconFillPaint)

            // 1行目: メディア／アプリ名
            dropdownTitlePaint.color = if (row.isActionHint) 0xCC9AD8FF.toInt() else 0xFFFFFFFF.toInt()
            val titleLabel = if (row.isPlaying) "${row.label}  ▶" else row.label
            val ellTitle = TextUtils.ellipsize(titleLabel, dropdownTitlePaint, maxTextW, TextUtils.TruncateAt.END).toString()
            canvas.drawText(ellTitle, textLeft, rowCy - unit * 0.007f, dropdownTitlePaint)

            // 2行目: 曲名・タイトル
            dropdownSubPaint.color = 0xB8E2E6F0.toInt()
            val ellSub = TextUtils.ellipsize(row.subtitle, dropdownSubPaint, maxTextW, TextUtils.TruncateAt.END).toString()
            canvas.drawText(ellSub, textLeft, rowCy + unit * 0.028f, dropdownSubPaint)

            // 右端: 選択中チェックマーク
            if (row.isSelected) {
                dropdownBadgePaint.color = theme.accentArgb
                canvas.drawText("✓", menuLeft + menuW - padH, rowCy + dropdownBadgePaint.textSize * 0.35f, dropdownBadgePaint)
            }
        }
    }

    fun hitTest(x: Float, y: Float): MusicWallpaperHit {
        if (isMediaSwitcherOpen) {
            if (!titleSwitcherRect.isEmpty && titleSwitcherRect.contains(x, y)) {
                return MusicWallpaperHit.ToggleMediaSwitcher
            }
            for (i in dropdownRowRects.indices) {
                if (dropdownRowRects[i].contains(x, y)) {
                    return dropdownRowHits[i]
                }
            }
            return MusicWallpaperHit.DismissMediaSwitcher
        }
        if (!titleSwitcherRect.isEmpty && titleSwitcherRect.contains(x, y)) {
            return MusicWallpaperHit.ToggleMediaSwitcher
        }
        if (containsWithSlop(paletteRect, x, y)) {
            return MusicWallpaperHit.OpenColorPicker
        }
        if (containsWithSlop(playPauseRect, x, y)) {
            return MusicWallpaperHit.PlayPause
        }
        if (containsWithSlop(prevRect, x, y)) {
            return MusicWallpaperHit.Previous
        }
        if (containsWithSlop(nextRect, x, y)) {
            return MusicWallpaperHit.Next
        }
        if (containsWithSlop(modeRect, x, y)) {
            return MusicWallpaperHit.CyclePlayMode
        }
        if (containsWithSlop(queueRect, x, y)) {
            return MusicWallpaperHit.OpenQueue
        }
        if (!seekBarRect.isEmpty &&
            x >= seekBarRect.left &&
            x <= seekBarRect.right &&
            y >= seekBarRect.top - seekBarRect.height() * 2.5f &&
            y <= seekBarRect.bottom + seekBarRect.height() * 2.5f
        ) {
            val frac = ((x - seekBarRect.left) / seekBarRect.width()).coerceIn(0f, 1f)
            return MusicWallpaperHit.Seek(frac)
        }
        return MusicWallpaperHit.None
    }

    fun release() {
        lastArtPreRounded = false
        // RenderThread が前フレームのハードウェア描画で参照中の可能性があるため recycle() せず GC に委ねる
        staticCacheBitmap = null
        staticCacheKey = null
        staticCacheTheme = null
        cachedFluidPalette = null
        fluidBgRenderer.release()
    }

    private fun drawPaletteButton(
        canvas: Canvas,
        w: Float,
        h: Float,
        unit: Float,
        layout: MusicWallpaperLayout,
        theme: MusicThemeColors
    ) {
        val size = unit * 0.092f
        val cx = w * layout.paletteX.coerceIn(0.10f, 0.90f)
        val cy = h * layout.paletteY.coerceIn(0.05f, 0.94f)
        paletteRect.set(cx - size / 2f, cy - size / 2f, cx + size / 2f, cy + size / 2f)

        pillBgPaint.color = withAlpha(theme.foregroundArgb, 38)
        canvas.drawCircle(cx, cy, size / 2f, pillBgPaint)
        drawPaletteIcon(canvas, cx, cy, size * 0.28f, theme.foregroundArgb)
    }

    private fun hasVisibleVisualizer(bands: FloatArray): Boolean {
        for (i in bands.indices) {
            if (bands[i] >= 0.01f) {
                return true
            }
        }
        return false
    }

    private fun drawAudioVisualizer(
        canvas: Canvas,
        artRect: RectF,
        cornerPx: Float,
        bands: FloatArray,
        heightScale: Float,
        accentArgb: Int,
        unit: Float
    ) {
        val count = bands.size
        if (count <= 0) {
            return
        }
        // ジャケットの角丸半径ぶん左右を自動で内側に寄せ、上辺の直線部分だけに収める
        val inset = cornerPx.coerceIn(0f, artRect.width() * 0.42f)
        val spanW = (artRect.width() - inset * 2f).coerceAtLeast(artRect.width() * 0.16f)
        val startX = artRect.left + (artRect.width() - spanW) / 2f
        val slotW = spanW / count
        val barW = (slotW * 0.56f).coerceAtLeast(2f)
        val maxBarH = unit * 0.055f * heightScale.coerceIn(0.4f, 2.2f)

        for (i in 0 until count) {
            val level = bands[i].coerceIn(0f, 1f)
            if (level < 0.01f) {
                continue
            }
            val fadeAlpha = (215f * (level / 0.14f).coerceIn(0f, 1f)).toInt()
            eqPaint.color = withAlpha(accentArgb, fadeAlpha)
            val bh = maxBarH * level
            val left = startX + i * slotW + (slotW - barW) / 2f
            val top = artRect.top - bh
            canvas.drawRoundRect(left, top, left + barW, artRect.top + 1f, barW / 2f, barW / 2f, eqPaint)
        }
    }

    private val reusableFitRect = RectF()

    private fun drawAlbumArt(
        canvas: Canvas,
        art: Bitmap?,
        rect: RectF,
        radius: Float,
        layout: MusicWallpaperLayout,
        theme: MusicThemeColors,
        fitUnCropped: Boolean = false
    ) {
        val hasValidArt = art != null && !art.isRecycled && art.width > 0 && art.height > 0
        val useFitAspect = fitUnCropped && hasValidArt &&
            kotlin.math.abs(art!!.width.toFloat() / art.height.toFloat() - 1f) > 0.06f

        val targetRect: RectF = if (useFitAspect) {
            val bw = art!!.width.toFloat()
            val bh = art.height.toFloat()
            val aspect = bw / bh
            // 16:9 等の動画サムネイルを切り取らず全体を少しコンパクトに収める
            val maxW = rect.width() * 0.94f
            val maxH = rect.height() * 0.94f
            val fitW: Float
            val fitH: Float
            if (aspect >= 1f) {
                fitW = maxW
                fitH = (maxW / aspect).coerceAtMost(maxH)
            } else {
                fitH = maxH
                fitW = (maxH * aspect).coerceAtMost(maxW)
            }
            val cx = rect.centerX()
            val cy = rect.centerY()
            reusableFitRect.set(cx - fitW / 2f, cy - fitH / 2f, cx + fitW / 2f, cy + fitH / 2f)
            reusableFitRect
        } else {
            rect
        }
        val effectiveRadius = if (useFitAspect) {
            radius.coerceAtMost(min(targetRect.width(), targetRect.height()) * 0.16f)
        } else {
            radius
        }

        val shadowAlpha = layout.artShadowAlpha.coerceIn(0f, 0.85f)
        if (shadowAlpha > 0.001f) {
            val dx = targetRect.width() * layout.artShadowOffsetX.coerceIn(-0.04f, 0.04f)
            val dy = targetRect.width() * layout.artShadowOffsetY.coerceIn(-0.04f, 0.04f)
            reusableShadowRect.set(
                targetRect.left + dx,
                targetRect.top + dy,
                targetRect.right + dx,
                targetRect.bottom + dy
            )
            shadowPaint.color = withAlpha(0xFF000000.toInt(), (shadowAlpha * 255f).toInt())
            canvas.drawRoundRect(reusableShadowRect, effectiveRadius, effectiveRadius, shadowPaint)
        }
        canvas.drawRoundRect(targetRect, effectiveRadius, effectiveRadius, cardPaint)

        if (!hasValidArt) {
            iconFillPaint.color = theme.mutedForegroundArgb
            val cx = targetRect.centerX()
            val cy = targetRect.centerY()
            val r = targetRect.width() * 0.07f
            canvas.drawCircle(cx - r * 0.4f, cy + r * 0.7f, r, iconFillPaint)
            canvas.drawRect(cx + r * 0.2f, cy - r * 1.5f, cx + r * 0.65f, cy + r * 0.7f, iconFillPaint)
            canvas.drawRect(cx + r * 0.2f, cy - r * 1.5f, cx + r * 1.6f, cy - r * 1.0f, iconFillPaint)
            return
        }

        if (lastArtPreRounded && !useFitAspect) {
            canvas.drawBitmap(art!!, null, targetRect, artPaint)
        } else {
            val save = canvas.save()
            val clip = Path().apply { addRoundRect(targetRect, effectiveRadius, effectiveRadius, Path.Direction.CW) }
            canvas.clipPath(clip)
            if (useFitAspect) {
                reusableSrcRect.set(0, 0, art!!.width, art.height)
                canvas.drawBitmap(art, reusableSrcRect, targetRect, artPaint)
            } else {
                val src = centerCropSrc(art!!.width, art.height)
                canvas.drawBitmap(art, src, targetRect, artPaint)
            }
            canvas.restoreToCount(save)
        }
    }

    private fun drawDynamicControls(
        canvas: Canvas,
        w: Float,
        h: Float,
        unit: Float,
        layout: MusicWallpaperLayout,
        track: MusicTrack?,
        state: MusicPlaybackState,
        theme: MusicThemeColors,
        externalSession: ExternalMediaSessionInfo? = null
    ) {
        val safeMargin = w * layout.controlsMarginX.coerceIn(0.04f, 0.30f)
        val panelWidth = (w - safeMargin * 2f).coerceAtLeast(unit * 0.38f)
        val panelCenterX = (w * layout.controlsCenterX.coerceIn(0.20f, 0.80f))
            .coerceIn(panelWidth / 2f, (w - panelWidth / 2f).coerceAtLeast(panelWidth / 2f))
        val panelLeft = panelCenterX - panelWidth / 2f
        val panelRight = panelCenterX + panelWidth / 2f

        val controlsY = h * layout.controlsY.coerceIn(0.20f, 0.95f)
        val seekY = controlsY - unit * 0.095f

        timePaint.color = theme.mutedForegroundArgb
        timePaint.textSize = unit * 0.027f

        val effectivePosMs = externalSession?.computeLivePositionMs() ?: state.positionMs
        val durMs = externalSession?.durationMs ?: (if (state.durationMs > 0L) state.durationMs else (track?.durationMs ?: 0L))
        val effectiveIsPlaying = externalSession?.isPlaying ?: state.isPlaying

        val elapsedStr = MusicDrivePolicy.formatDuration(effectivePosMs)
        val durStr = if (durMs > 0L) MusicDrivePolicy.formatDuration(durMs) else if (externalSession != null) "LIVE" else "0:00"

        val timeBlockW = unit * 0.105f
        val barLeft = panelLeft + timeBlockW
        val barRight = (panelRight - timeBlockW).coerceAtLeast(barLeft + unit * 0.12f)
        val barHeight = (unit * 0.011f).coerceAtLeast(4f)
        val barRadius = barHeight / 2f
        seekBarRect.set(barLeft, seekY - barHeight / 2f, barRight, seekY + barHeight / 2f)

        val timeBaseline = seekY + timePaint.textSize * 0.34f
        timePaint.textAlign = Paint.Align.LEFT
        canvas.drawText(elapsedStr, panelLeft, timeBaseline, timePaint)
        timePaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(durStr, panelRight, timeBaseline, timePaint)

        barUnfilledPaint.color = withAlpha(theme.foregroundArgb, 220)
        canvas.drawRoundRect(seekBarRect, barRadius, barRadius, barUnfilledPaint)

        val fraction = if (durMs > 0L) (effectivePosMs.toFloat() / durMs.toFloat()).coerceIn(0f, 1f) else 0f
        val thumbX = barLeft + seekBarRect.width() * fraction
        barFilledPaint.color = theme.accentArgb
        if (fraction > 0f) {
            canvas.drawRoundRect(barLeft, seekBarRect.top, thumbX, seekBarRect.bottom, barRadius, barRadius, barFilledPaint)
        }
        canvas.drawCircle(thumbX, seekY, barHeight * 1.15f, barFilledPaint)

        val btnSize = unit * 0.090f
        val half = btnSize / 2f
        val span = ((panelWidth - btnSize * 0.4f) / 4f).coerceAtLeast(btnSize * 0.85f)
        val startX = panelCenterX - span * 2f

        modeRect.set(startX - half, controlsY - half, startX + half, controlsY + half)
        prevRect.set(startX + span - half, controlsY - half, startX + span + half, controlsY + half)
        playPauseRect.set(panelCenterX - half * 1.15f, controlsY - half * 1.15f, panelCenterX + half * 1.15f, controlsY + half * 1.15f)
        nextRect.set(startX + span * 3f - half, controlsY - half, startX + span * 3f + half, controlsY + half)
        queueRect.set(startX + span * 4f - half, controlsY - half, startX + span * 4f + half, controlsY + half)

        val fg = theme.foregroundArgb
        val strokeW = (unit * 0.0065f).coerceAtLeast(3f)

        // 左ボタン: 外部モード時はソース切替アイコン (⇄)、通常時は再生モード
        pillBgPaint.color = withAlpha(fg, 46)
        canvas.drawCircle(modeRect.centerX(), modeRect.centerY(), half * 0.78f, pillBgPaint)
        if (externalSession != null) {
            drawSourceSwitchIcon(canvas, modeRect.centerX(), modeRect.centerY(), half * 0.42f, fg, strokeW)
        } else {
            when (state.playbackMode) {
                PlaybackMode.REPEAT_ALL -> drawRepeatIcon(
                    canvas,
                    modeRect.centerX(),
                    modeRect.centerY(),
                    half * 0.44f,
                    fg,
                    strokeW,
                    isOne = false
                )
                PlaybackMode.REPEAT_ONE -> drawRepeatIcon(
                    canvas,
                    modeRect.centerX(),
                    modeRect.centerY(),
                    half * 0.44f,
                    fg,
                    strokeW,
                    isOne = true
                )
                PlaybackMode.SHUFFLE -> drawShuffleIcon(
                    canvas,
                    modeRect.centerX(),
                    modeRect.centerY(),
                    half * 0.42f,
                    fg,
                    strokeW
                )
            }
        }

        drawDoubleChevron(canvas, prevRect.centerX(), prevRect.centerY(), half * 0.48f, fg, strokeW, isNext = false)

        if (effectiveIsPlaying) {
            drawPauseBars(canvas, playPauseRect.centerX(), playPauseRect.centerY(), half * 0.56f, fg)
        } else {
            drawPlayTriangle(canvas, playPauseRect.centerX(), playPauseRect.centerY(), half * 0.58f, fg)
        }

        drawDoubleChevron(canvas, nextRect.centerX(), nextRect.centerY(), half * 0.48f, fg, strokeW, isNext = true)

        // 右ボタン: 外部モード時は元アプリを開くアイコン (↗)、通常時は再生リスト (Queue)
        if (externalSession != null) {
            drawOpenAppIcon(canvas, queueRect.centerX(), queueRect.centerY(), half * 0.42f, fg, strokeW)
        } else {
            drawQueueIcon(canvas, queueRect.centerX(), queueRect.centerY(), half * 0.44f, fg, strokeW)
        }
    }

    private fun drawSourceSwitchIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, strokeW: Float) {
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = strokeW
        val topY = cy - r * 0.36f
        val botY = cy + r * 0.36f
        // 上向き右矢印
        canvas.drawLine(cx - r * 0.85f, topY, cx + r * 0.85f, topY, iconStrokePaint)
        canvas.drawLine(cx + r * 0.45f, topY - r * 0.34f, cx + r * 0.85f, topY, iconStrokePaint)
        canvas.drawLine(cx + r * 0.45f, topY + r * 0.34f, cx + r * 0.85f, topY, iconStrokePaint)
        // 下向き左矢印
        canvas.drawLine(cx + r * 0.85f, botY, cx - r * 0.85f, botY, iconStrokePaint)
        canvas.drawLine(cx - r * 0.45f, botY - r * 0.34f, cx - r * 0.85f, botY, iconStrokePaint)
        canvas.drawLine(cx - r * 0.45f, botY + r * 0.34f, cx - r * 0.85f, botY, iconStrokePaint)
    }

    private fun drawOpenAppIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, strokeW: Float) {
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = strokeW
        // 左下の角丸ボックス枠
        reusablePath.reset()
        reusablePath.moveTo(cx + r * 0.05f, cy - r * 0.72f)
        reusablePath.lineTo(cx - r * 0.72f, cy - r * 0.72f)
        reusablePath.lineTo(cx - r * 0.72f, cy + r * 0.72f)
        reusablePath.lineTo(cx + r * 0.72f, cy + r * 0.72f)
        reusablePath.lineTo(cx + r * 0.72f, cy - r * 0.05f)
        canvas.drawPath(reusablePath, iconStrokePaint)
        // 右上へ抜ける矢印
        canvas.drawLine(cx - r * 0.12f, cy + r * 0.12f, cx + r * 0.78f, cy - r * 0.78f, iconStrokePaint)
        canvas.drawLine(cx + r * 0.25f, cy - r * 0.78f, cx + r * 0.78f, cy - r * 0.78f, iconStrokePaint)
        canvas.drawLine(cx + r * 0.78f, cy - r * 0.78f, cx + r * 0.78f, cy - r * 0.25f, iconStrokePaint)
    }

    private fun drawPlayTriangle(canvas: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        iconFillPaint.color = color
        reusablePath.reset()
        reusablePath.moveTo(cx - s * 0.55f, cy - s * 0.85f)
        reusablePath.lineTo(cx + s * 0.90f, cy)
        reusablePath.lineTo(cx - s * 0.55f, cy + s * 0.85f)
        reusablePath.close()
        canvas.drawPath(reusablePath, iconFillPaint)
    }

    private fun drawPauseBars(canvas: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        iconFillPaint.color = color
        val barW = s * 0.38f
        val gap = s * 0.24f
        canvas.drawRoundRect(cx - gap - barW, cy - s * 0.8f, cx - gap, cy + s * 0.8f, 4f, 4f, iconFillPaint)
        canvas.drawRoundRect(cx + gap, cy - s * 0.8f, cx + gap + barW, cy + s * 0.8f, 4f, 4f, iconFillPaint)
    }

    private fun drawDoubleChevron(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        s: Float,
        color: Int,
        strokeW: Float,
        isNext: Boolean
    ) {
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = strokeW
        val dir = if (isNext) 1f else -1f
        val offsets = floatArrayOf(-s * 0.36f, s * 0.26f)
        for (ox in offsets) {
            reusablePath.reset()
            reusablePath.moveTo(cx + ox - dir * s * 0.32f, cy - s * 0.65f)
            reusablePath.lineTo(cx + ox + dir * s * 0.32f, cy)
            reusablePath.lineTo(cx + ox - dir * s * 0.32f, cy + s * 0.65f)
            canvas.drawPath(reusablePath, iconStrokePaint)
        }
    }

    private fun drawRepeatIcon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        color: Int,
        strokeW: Float,
        isOne: Boolean
    ) {
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = strokeW * 0.9f
        reusableOval.set(cx - r, cy - r, cx + r, cy + r)
        canvas.drawArc(reusableOval, -55f, 300f, false, iconStrokePaint)
        val ax = cx + r * 0.56f
        val ay = cy - r * 0.82f
        reusablePath.reset()
        reusablePath.moveTo(ax - r * 0.32f, ay + r * 0.08f)
        reusablePath.lineTo(ax + r * 0.14f, ay + r * 0.06f)
        reusablePath.lineTo(ax + r * 0.04f, ay - r * 0.36f)
        canvas.drawPath(reusablePath, iconStrokePaint)
        if (isOne) {
            timePaint.color = color
            timePaint.textAlign = Paint.Align.CENTER
            timePaint.textSize = r * 0.95f
            canvas.drawText("1", cx, cy + r * 0.34f, timePaint)
        }
    }

    private fun drawShuffleIcon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        s: Float,
        color: Int,
        strokeW: Float
    ) {
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = strokeW * 0.9f
        reusablePath.reset()
        reusablePath.moveTo(cx - s, cy - s * 0.55f)
        reusablePath.lineTo(cx - s * 0.2f, cy - s * 0.55f)
        reusablePath.lineTo(cx + s * 0.35f, cy + s * 0.55f)
        reusablePath.lineTo(cx + s, cy + s * 0.55f)
        canvas.drawPath(reusablePath, iconStrokePaint)
        reusablePath.reset()
        reusablePath.moveTo(cx - s, cy + s * 0.55f)
        reusablePath.lineTo(cx - s * 0.2f, cy + s * 0.55f)
        reusablePath.lineTo(cx + s * 0.35f, cy - s * 0.55f)
        reusablePath.lineTo(cx + s, cy - s * 0.55f)
        canvas.drawPath(reusablePath, iconStrokePaint)
    }

    private fun drawQueueIcon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        s: Float,
        color: Int,
        strokeW: Float
    ) {
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = strokeW * 0.9f
        val left = cx - s * 0.9f
        val right = cx + s * 0.9f
        canvas.drawLine(left, cy - s * 0.62f, right, cy - s * 0.62f, iconStrokePaint)
        canvas.drawLine(left, cy, right, cy, iconStrokePaint)
        canvas.drawLine(left, cy + s * 0.62f, cx + s * 0.15f, cy + s * 0.62f, iconStrokePaint)

        iconFillPaint.color = color
        reusablePath.reset()
        reusablePath.moveTo(cx + s * 0.42f, cy + s * 0.30f)
        reusablePath.lineTo(cx + s * 0.96f, cy + s * 0.62f)
        reusablePath.lineTo(cx + s * 0.42f, cy + s * 0.94f)
        reusablePath.close()
        canvas.drawPath(reusablePath, iconFillPaint)
    }

    private fun drawPaletteIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int) {
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = (r * 0.16f).coerceAtLeast(2.5f)
        canvas.drawCircle(cx, cy, r, iconStrokePaint)
        iconFillPaint.color = color
        val dotR = r * 0.17f
        canvas.drawCircle(cx - r * 0.38f, cy - r * 0.20f, dotR, iconFillPaint)
        canvas.drawCircle(cx, cy - r * 0.44f, dotR, iconFillPaint)
        canvas.drawCircle(cx + r * 0.38f, cy - r * 0.20f, dotR, iconFillPaint)
        canvas.drawCircle(cx + r * 0.22f, cy + r * 0.28f, dotR * 1.2f, iconFillPaint)
    }

    private fun containsWithSlop(rect: RectF, x: Float, y: Float): Boolean {
        if (rect.isEmpty) {
            return false
        }
        val slop = rect.width() * HIT_SLOP_RATIO
        return x >= rect.left - slop &&
            x <= rect.right + slop &&
            y >= rect.top - slop &&
            y <= rect.bottom + slop
    }

    private fun withAlpha(argb: Int, alpha: Int): Int =
        (argb and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)

    private fun centerCropSrc(bw: Int, bh: Int): Rect {
        val edge = min(bw, bh)
        val left = (bw - edge) / 2
        val top = (bh - edge) / 2
        return Rect(left, top, left + edge, top + edge)
    }


}
