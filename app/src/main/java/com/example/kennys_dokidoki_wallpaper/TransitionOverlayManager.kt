package com.example.kennys_dokidoki_wallpaper

import android.app.Activity
import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.ProgressBar
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

/**
 * アプリ内の全 Activity / WebView の上に被さる全画面演出オーバーレイマネージャー。
 * - システムオーバーレイ権限（SYSTEM_ALERT_WINDOW）は一切使用しない。
 * - KennysApplication で install(this) することで現在のフォアグラウンド Activity の decorView に直接重畳する。
 * - Activity 跨ぎ遷移では、遷移元オーバーレイを遷移先が完全描画されるまで残しつつ、
 *   遷移先の onStart（初回描画前）に不透明オーバーレイを即時重畳することで暗転・キャラちらつきを防ぐ。
 */
internal object TransitionOverlayManager {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ruleEngine = TransitionOverlayRuleEngine()

    internal interface ExternalShutterHost {
        fun showShutter(
            resolved: ResolvedShutterAssets,
            rule: TransitionOverlayRule,
            onFinished: () -> Unit
        ): ShutterOverlayView?
        fun removeShutter(view: ShutterOverlayView)
    }

    private data class PendingHandoff(
        val sourceActivity: WeakReference<Activity>,
        val rule: TransitionOverlayRule,
        val assetThemeId: String,
        val resolved: ResolvedShutterAssets,
        val initialFrame: Float,
        val startFullyOpaque: Boolean = true,
        val createdAtMs: Long
    )

    private var installed = false
    private var resumedActivityRef: WeakReference<Activity>? = null
    private var activeOverlayView: ShutterOverlayView? = null
    private var activeOverlayHost: WeakReference<ViewGroup>? = null
    private var activePriority: Int = Int.MIN_VALUE
    private var activeToken: String? = null
    private var pendingHandoff: PendingHandoff? = null

    // 遷移先が画面を完全に覆うまで遷移元 Activity に残すオーバーレイ参照
    private var handoffSourceActivityRef: WeakReference<Activity>? = null
    private var handoffSourceOverlayView: ShutterOverlayView? = null
    private var handoffSourceOverlayHost: WeakReference<ViewGroup>? = null

    // ホーム壁紙からの起動時に AccessibilityService 経由で出す外部シャッター参照
    @Volatile
    private var externalShutterHost: ExternalShutterHost? = null
    private var externalShutterView: ShutterOverlayView? = null
    private var externalShutterToken: String? = null

    fun setExternalShutterHost(host: ExternalShutterHost?) {
        externalShutterHost = host
        if (host == null) {
            mainHandler.post { clearExternalShutter() }
        }
    }

    private fun clearExternalShutter() {
        val view = externalShutterView ?: return
        externalShutterView = null
        externalShutterToken = null
        try {
            view.stopAndRelease()
        } catch (_: Throwable) {
        }
        try {
            externalShutterHost?.removeShutter(view)
        } catch (_: Throwable) {
        }
    }

    private val asyncLoadingActivities: MutableSet<Activity> =
        Collections.newSetFromMap(WeakHashMap())

    /**
     * 遷移先 Activity が非同期データ読込を行う場合に onCreate で呼ぶと、
     * notifyActivityReady(this) が呼ばれるまでロード画面を自動で延長する。
     */
    fun holdTransitionUntilReady(activity: Activity) {
        mainHandler.post {
            asyncLoadingActivities.add(activity)
        }
    }

    /**
     * 遷移先 Activity の初期表示準備が完了したことを通知し、ロード画面をフェードアウトさせる。
     */
    fun notifyActivityReady(activity: Activity) {
        mainHandler.post {
            asyncLoadingActivities.remove(activity)
            val host = activeOverlayHost?.get()
            if (host != null && host === activity.window?.decorView) {
                clearHandoffSourceOverlay()
                activeOverlayView?.markTargetReady()
            }
        }
    }

    fun install(application: Application) {
        if (installed) return
        installed = true
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

            override fun onActivityStarted(activity: Activity) {
                // 遷移先 Activity の初回描画前にオーバーレイを先回りして重畳（暗転防止）
                tryConsumePendingHandoff(activity)
            }

            override fun onActivityResumed(activity: Activity) {
                resumedActivityRef = WeakReference(activity)
                tryConsumePendingHandoff(activity)
                val host = activeOverlayHost?.get()
                if (host != null && host === activity.window?.decorView) {
                    activeOverlayView?.bringToFront()
                }
                if (activity is MenuThemeActivity) {
                    ShutterAssetResolver.prewarmInBackground(activity)
                }
            }

            override fun onActivityPaused(activity: Activity) {
                val handoff = pendingHandoff
                val waitingHandoffFromThis = handoff != null &&
                    handoff.sourceActivity.get() === activity &&
                    (SystemClock.uptimeMillis() - handoff.createdAtMs) < 3000L
                if (waitingHandoffFromThis) {
                    // 遷移先 Activity の onStart/onResume でシームレスに引き継ぐためここでは消さない
                    return
                }
                if (handoffSourceActivityRef?.get() === activity) {
                    // 遷移先が完全描画されて onStop が来るまで遷移元オーバーレイを保持
                    return
                }
                if (resumedActivityRef?.get() === activity) {
                    dismissImmediate()
                }
            }

            override fun onActivityStopped(activity: Activity) {
                if (handoffSourceActivityRef?.get() === activity) {
                    // 遷移先 Activity が画面を完全に覆ったため遷移元オーバーレイを安全に撤去
                    clearHandoffSourceOverlay()
                    return
                }
                val host = activeOverlayHost?.get()
                if (host != null && host === activity.window?.decorView) {
                    dismissImmediate()
                }
            }

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

            override fun onActivityDestroyed(activity: Activity) {
                if (handoffSourceActivityRef?.get() === activity) {
                    clearHandoffSourceOverlay()
                }
                if (resumedActivityRef?.get() === activity) {
                    resumedActivityRef = null
                    dismissImmediate()
                }
            }
        })
        mainHandler.postDelayed({
            ShutterAssetResolver.prewarmInBackground(application)
        }, 800L)
    }

    private fun tryConsumePendingHandoff(activity: Activity) {
        val handoff = pendingHandoff ?: return
        val isDifferentActivity = handoff.sourceActivity.get() !== activity
        val isFresh = (SystemClock.uptimeMillis() - handoff.createdAtMs) < 3000L
        if (isDifferentActivity) {
            pendingHandoff = null
            if (isFresh) {
                attachHandoffFadeOut(activity, handoff)
            } else {
                clearHandoffSourceOverlay()
                dismissImmediate()
            }
        } else if (!isFresh) {
            pendingHandoff = null
        }
    }

    private fun clearHandoffSourceOverlay() {
        val srcView = handoffSourceOverlayView
        val srcHost = handoffSourceOverlayHost?.get()
        handoffSourceOverlayView = null
        handoffSourceOverlayHost = null
        handoffSourceActivityRef = null
        if (srcView != null) {
            try {
                srcView.stopAndRelease()
                srcHost?.removeView(srcView)
            } catch (_: Throwable) {
            }
        }
        clearExternalShutter()
    }

    /**
     * 宣言的ルールに一致するトリガーがあれば全画面演出を再生する。
     * @param onActionReady 演出が開始されたタイミング（またはスキップ時即座）に呼ばれるコールバック
     * @return 実際にオーバーレイを再生できた場合はトークン文字列、スキップ時は null
     */
    fun trigger(
        type: TransitionTriggerType,
        target: String,
        activity: Activity? = null,
        onActionReady: (() -> Unit)? = null
    ): String? {
        val hostActivity = resolveHostActivity(activity)
        if (hostActivity == null) {
            onActionReady?.invoke()
            return null
        }
        val config = TransitionOverlayStore.load(hostActivity)
        val nowMs = SystemClock.uptimeMillis()
        val matched = ruleEngine.matchRule(config, type, target, nowMs)
        if (matched == null) {
            onActionReady?.invoke()
            return null
        }

        val token = playRuleInternal(
            activity = hostActivity,
            rule = matched,
            assetThemeId = config.assetThemeId,
            recordCooldown = true,
            onActionReady = onActionReady
        )
        if (token == null) {
            onActionReady?.invoke()
        }
        return token
    }

    /**
     * ライブ壁紙（ホーム画面）からアプリ機能を開く際にシャッター演出を再生する。
     * - AccessibilityService の外部シャッターホストが接続されていれば、ホーム画面上で
     *   210ms フェードインしてから遷移先 Activity へシームレスに引き継ぐ。
     * - 未接続の場合でも遷移先 Activity の起動直後にシャッター演出を再生する。
     */
    fun triggerFromWallpaper(
        context: Context,
        type: TransitionTriggerType,
        target: String,
        onLaunch: (() -> Unit)? = null
    ): String? {
        val appContext = context.applicationContext
        val config = TransitionOverlayStore.load(appContext)
        val nowMs = SystemClock.uptimeMillis()
        val matched = ruleEngine.matchRule(config, type, target, nowMs)
        if (matched == null) {
            onLaunch?.invoke()
            return null
        }

        val resolved = ShutterAssetResolver.resolve(
            context = appContext,
            preferredThemeId = config.assetThemeId,
            animationId = matched.animation,
            fallback = matched.fallback
        )
        if (resolved == null) {
            onLaunch?.invoke()
            return null
        }

        val token = "wp_${matched.id}_$nowMs"
        ruleEngine.recordFired(matched.id, nowMs)

        mainHandler.post {
            val host = externalShutterHost
            val effectiveRule = matched.copy(
                timeoutMs = matched.timeoutMs.coerceAtLeast(3200L)
            )
            if (host != null) {
                clearExternalShutter()
                val extView = host.showShutter(resolved, effectiveRule) {
                    if (externalShutterToken == token) {
                        clearExternalShutter()
                    }
                }
                if (extView != null) {
                    externalShutterView = extView
                    externalShutterToken = token
                    extView.setHoldDuringHandoff(true)
                    extView.startPlayback()

                    // フェードインで不透明になった直後に遷移先 Activity を起動して引き継ぐ
                    mainHandler.postDelayed({
                        if (externalShutterToken == token) {
                            pendingHandoff = PendingHandoff(
                                sourceActivity = WeakReference(null),
                                rule = matched,
                                assetThemeId = config.assetThemeId,
                                resolved = resolved,
                                initialFrame = externalShutterView?.currentFramePosition() ?: 12f,
                                startFullyOpaque = true,
                                createdAtMs = SystemClock.uptimeMillis()
                            )
                            // 万一遷移先が開かなかった場合でもホーム画面を塞ぎ続けない安全タイマー
                            mainHandler.postDelayed({
                                if (externalShutterToken == token) {
                                    externalShutterView?.setHoldDuringHandoff(false)
                                    externalShutterView?.forceDismiss()
                                }
                            }, 2800L)
                        }
                        onLaunch?.invoke()
                    }, 210L)
                    return@post
                }
            }

            // AccessibilityService 未接続時は遷移先 Activity 側でフェードインから再生
            pendingHandoff = PendingHandoff(
                sourceActivity = WeakReference(null),
                rule = matched,
                assetThemeId = config.assetThemeId,
                resolved = resolved,
                initialFrame = 0f,
                startFullyOpaque = false,
                createdAtMs = SystemClock.uptimeMillis()
            )
            onLaunch?.invoke()
        }
        return token
    }

    /**
     * 設定画面・デバッグ用のプレビュー再生（クールダウンや globalEnabled を無視して即座に再生）。
     * アセット欠損時でもプレビューでは軽量ベクター演出へフォールバックして動作確認できる。
     */
    fun playPreview(
        activity: Activity,
        animationId: String,
        loopRange: TransitionLoopRange? = null,
        minDurationMs: Long = 900L,
        blockInput: Boolean = true,
        fallback: TransitionFallbackPolicy = TransitionFallbackPolicy.PROCEDURAL
    ): Boolean {
        val config = TransitionOverlayStore.load(activity)
        val previewRule = TransitionOverlayRule(
            id = "manual_preview_$animationId",
            label = "Preview",
            enabled = true,
            trigger = TransitionTriggerSpec(TransitionTriggerType.MANUAL, "preview"),
            animation = animationId,
            loopRange = loopRange,
            minDurationMs = minDurationMs,
            timeoutMs = (minDurationMs + 1200L).coerceAtLeast(1800L),
            dismissPolicy = TransitionDismissPolicy.MIN_DURATION,
            blockInput = blockInput,
            priority = Int.MAX_VALUE,
            cooldownMs = 0L,
            fallback = fallback
        )
        return playRuleInternal(
            activity = activity,
            rule = previewRule,
            assetThemeId = config.assetThemeId,
            recordCooldown = false,
            onActionReady = null
        ) != null
    }

    /**
     * `dismissPolicy == TARGET_READY` のオーバーレイに対して対象画面の準備完了を通知する。
     */
    fun markTargetReady(token: String? = null) {
        mainHandler.post {
            if (token != null && activeToken != token) return@post
            clearHandoffSourceOverlay()
            activeOverlayView?.markTargetReady()
        }
    }

    fun dismissCurrent() {
        mainHandler.post {
            clearHandoffSourceOverlay()
            activeOverlayView?.forceDismiss()
        }
    }

    fun dismissImmediate() {
        mainHandler.post {
            clearHandoffSourceOverlay()
            val view = activeOverlayView ?: return@post
            val host = activeOverlayHost?.get()
            view.stopAndRelease()
            host?.removeView(view)
            activeOverlayView = null
            activeOverlayHost = null
            activePriority = Int.MIN_VALUE
            activeToken = null
        }
    }

    private fun playRuleInternal(
        activity: Activity,
        rule: TransitionOverlayRule,
        assetThemeId: String,
        recordCooldown: Boolean,
        onActionReady: (() -> Unit)?
    ): String? {
        if (activity.isFinishing || activity.isDestroyed) return null
        if (activeOverlayView != null && rule.priority < activePriority) {
            return null
        }

        val resolved = ShutterAssetResolver.resolve(
            context = activity,
            preferredThemeId = assetThemeId,
            animationId = rule.animation,
            fallback = rule.fallback
        ) ?: return null

        val token = "${rule.id}_${SystemClock.uptimeMillis()}"
        if (recordCooldown) {
            ruleEngine.recordFired(rule.id, SystemClock.uptimeMillis())
        }

        mainHandler.post {
            if (activity.isFinishing || activity.isDestroyed) {
                onActionReady?.invoke()
                return@post
            }

            clearHandoffSourceOverlay()
            // 既存の低い優先度オーバーレイを置き換え
            activeOverlayView?.let { prev ->
                prev.stopAndRelease()
                activeOverlayHost?.get()?.removeView(prev)
            }

            val decor = activity.window?.decorView as? ViewGroup
            if (decor == null) {
                onActionReady?.invoke()
                return@post
            }

            val effectiveRule = if (rule.dismissPolicy == TransitionDismissPolicy.TARGET_READY) {
                rule.copy(timeoutMs = rule.timeoutMs.coerceAtLeast(5200L))
            } else {
                rule
            }
            val overlayView = ShutterOverlayView(
                context = activity,
                resolved = resolved,
                rule = effectiveRule,
                onFinished = {
                    if (activeToken == token) {
                        decor.removeView(activeOverlayView)
                        activeOverlayView = null
                        activeOverlayHost = null
                        activePriority = Int.MIN_VALUE
                        activeToken = null
                    }
                }
            )

            decor.addView(
                overlayView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            activeOverlayView = overlayView
            activeOverlayHost = WeakReference(decor)
            activePriority = rule.priority
            activeToken = token
            overlayView.startPlayback()

            if (onActionReady != null) {
                // フェードイン（10フレーム = 約167ms）で完全に不透明になった直後（210ms）に遷移先を起動
                overlayView.setHoldDuringHandoff(true)
                mainHandler.postDelayed({
                    if (activeToken == token && !activity.isFinishing && !activity.isDestroyed) {
                        pendingHandoff = PendingHandoff(
                            sourceActivity = WeakReference(activity),
                            rule = rule,
                            assetThemeId = assetThemeId,
                            resolved = resolved,
                            initialFrame = activeOverlayView?.currentFramePosition() ?: 12f,
                            createdAtMs = SystemClock.uptimeMillis()
                        )
                        // 同一 Activity 内遷移（テーマ切替等）で別 Activity が開かない場合は 650ms 後に自動解除
                        mainHandler.postDelayed({
                            if (activeToken == token) {
                                activeOverlayView?.setHoldDuringHandoff(false)
                            }
                        }, 650L)
                    }
                    onActionReady.invoke()
                }, 210L)
            }
        }

        return token
    }

    private fun attachHandoffFadeOut(activity: Activity, handoff: PendingHandoff) {
        if (activity.isFinishing || activity.isDestroyed) {
            dismissImmediate()
            return
        }
        val handedBitmap = handoff.resolved.charaBitmap
        val resolved = if (handedBitmap == null || !handedBitmap.isRecycled) {
            handoff.resolved
        } else {
            ShutterAssetResolver.resolve(
                context = activity,
                preferredThemeId = handoff.assetThemeId,
                animationId = handoff.resolved.spec.id,
                fallback = handoff.rule.fallback
            )
        }
        if (resolved == null) {
            dismissImmediate()
            return
        }
        val decor = activity.window?.decorView as? ViewGroup
        if (decor == null) {
            dismissImmediate()
            return
        }

        // 遷移先 Activity のウィンドウ切り替えアニメを無効化してシームレスに接続
        @Suppress("DEPRECATION")
        activity.overridePendingTransition(0, 0)

        // 遷移元の現在フレームを引き継ぎ、遷移元オーバーレイは遷移先の初回描画まで残す（キャラちらつき防止）
        val liveSourceFrame = externalShutterView?.currentFramePosition()
            ?: activeOverlayView?.currentFramePosition()
            ?: handoff.initialFrame
        if (externalShutterView == null) {
            clearHandoffSourceOverlay()
        }
        if (activeOverlayView != null && activeOverlayHost != null) {
            handoffSourceActivityRef = handoff.sourceActivity
            handoffSourceOverlayView = activeOverlayView
            handoffSourceOverlayHost = activeOverlayHost
            activeOverlayView = null
            activeOverlayHost = null
        }

        val handoffRule = handoff.rule.copy(
            dismissPolicy = TransitionDismissPolicy.TARGET_READY,
            minDurationMs = if (handoff.startFullyOpaque) 260L else 420L,
            timeoutMs = 5500L
        )
        val token = "handoff_${handoff.rule.id}_${SystemClock.uptimeMillis()}"
        val overlayView = ShutterOverlayView(
            context = activity,
            resolved = resolved,
            rule = handoffRule,
            startFullyOpaque = handoff.startFullyOpaque,
            initialFrame = liveSourceFrame,
            onFinished = {
                if (activeToken == token) {
                    clearHandoffSourceOverlay()
                    decor.removeView(activeOverlayView)
                    activeOverlayView = null
                    activeOverlayHost = null
                    activePriority = Int.MIN_VALUE
                    activeToken = null
                }
            }
        )
        decor.addView(
            overlayView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        overlayView.bringToFront()
        activeOverlayView = overlayView
        activeOverlayHost = WeakReference(decor)
        activePriority = handoffRule.priority
        activeToken = token
        overlayView.startPlayback()

        // 遷移先 Activity の実描画・WebView・初期ローディング完了を監視し、
        // 読み込みが終わったタイミングで即座にフェードアウトを開始する
        watchDestinationReady(activity, decor, overlayView, token)
    }

    private fun watchDestinationReady(
        activity: Activity,
        decor: ViewGroup,
        overlayView: ShutterOverlayView,
        token: String
    ) {
        val startedAt = SystemClock.uptimeMillis()
        fun check() {
            if (activeToken != token || activity.isFinishing || activity.isDestroyed) return
            val elapsed = SystemClock.uptimeMillis() - startedAt
            if (elapsed >= 5200L) {
                clearHandoffSourceOverlay()
                overlayView.markTargetReady()
                return
            }
            val stillLoading = asyncLoadingActivities.contains(activity) ||
                hasIncompleteWebViewOrLoader(decor, overlayView) ||
                decor.width <= 0 || decor.height <= 0 || decor.isLayoutRequested
            if (stillLoading) {
                mainHandler.postDelayed({ check() }, 50L)
                return
            }
            // レイアウト＆読込完了後、2フレーム実描画させてから遷移元オーバーレイ撤去＆フェードアウト開始
            Choreographer.getInstance().postFrameCallback {
                Choreographer.getInstance().postFrameCallback {
                    if (activeToken == token) {
                        clearHandoffSourceOverlay()
                        overlayView.markTargetReady()
                    }
                }
            }
        }
        decor.post { check() }
    }

    private fun hasIncompleteWebViewOrLoader(root: View, ignoreView: View): Boolean {
        if (root === ignoreView) return false
        if (root is WebView && root.visibility == View.VISIBLE) {
            if (root.progress < 100) return true
        }
        if (root is ProgressBar && root.visibility == View.VISIBLE && root.isIndeterminate) {
            return true
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                if (hasIncompleteWebViewOrLoader(root.getChildAt(i), ignoreView)) return true
            }
        }
        return false
    }

    private fun resolveHostActivity(explicit: Activity?): Activity? {
        val candidate = explicit ?: resumedActivityRef?.get() ?: return null
        if (candidate.isFinishing || candidate.isDestroyed) return null
        return candidate
    }
}
