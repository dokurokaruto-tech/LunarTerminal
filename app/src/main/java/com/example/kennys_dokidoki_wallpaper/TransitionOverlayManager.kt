package com.example.kennys_dokidoki_wallpaper

import android.app.Activity
import android.app.Application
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
 * - アセット欠損時は rule.fallback == SKIP なら何もせず即座に素通りする。
 */
internal object TransitionOverlayManager {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ruleEngine = TransitionOverlayRuleEngine()

    private data class PendingHandoff(
        val sourceActivity: WeakReference<Activity>,
        val rule: TransitionOverlayRule,
        val assetThemeId: String,
        val initialFrame: Float,
        val createdAtMs: Long
    )

    private var installed = false
    private var resumedActivityRef: WeakReference<Activity>? = null
    private var activeOverlayView: ShutterOverlayView? = null
    private var activeOverlayHost: WeakReference<ViewGroup>? = null
    private var activePriority: Int = Int.MIN_VALUE
    private var activeToken: String? = null
    private var pendingHandoff: PendingHandoff? = null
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
                activeOverlayView?.markTargetReady()
            }
        }
    }

    fun install(application: Application) {
        if (installed) return
        installed = true
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

            override fun onActivityStarted(activity: Activity) = Unit

            override fun onActivityResumed(activity: Activity) {
                resumedActivityRef = WeakReference(activity)
                val handoff = pendingHandoff
                if (handoff != null) {
                    val isDifferentActivity = handoff.sourceActivity.get() !== activity
                    val isFresh = (SystemClock.uptimeMillis() - handoff.createdAtMs) < 2500L
                    if (isDifferentActivity) {
                        pendingHandoff = null
                        if (isFresh) {
                            attachHandoffFadeOut(activity, handoff)
                        } else {
                            dismissImmediate()
                        }
                    } else if (!isFresh) {
                        pendingHandoff = null
                    }
                }
            }

            override fun onActivityPaused(activity: Activity) {
                val handoff = pendingHandoff
                val waitingHandoffFromThis = handoff != null &&
                    handoff.sourceActivity.get() === activity &&
                    (SystemClock.uptimeMillis() - handoff.createdAtMs) < 2500L
                if (waitingHandoffFromThis) {
                    // 遷移先 Activity の onResume でシームレスに引き継ぐためここでは消さない
                    return
                }
                if (resumedActivityRef?.get() === activity) {
                    dismissImmediate()
                }
            }

            override fun onActivityStopped(activity: Activity) {
                val host = activeOverlayHost?.get()
                if (host != null && host === activity.window?.decorView) {
                    dismissImmediate()
                }
            }

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

            override fun onActivityDestroyed(activity: Activity) {
                if (resumedActivityRef?.get() === activity) {
                    resumedActivityRef = null
                    dismissImmediate()
                }
            }
        })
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
            activeOverlayView?.markTargetReady()
        }
    }

    fun dismissCurrent() {
        mainHandler.post {
            activeOverlayView?.forceDismiss()
        }
    }

    fun dismissImmediate() {
        mainHandler.post {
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
                resolved.charaBitmap?.let { if (!it.isRecycled) it.recycle() }
                onActionReady?.invoke()
                return@post
            }

            // 既存の低い優先度オーバーレイを置き換え
            activeOverlayView?.let { prev ->
                prev.stopAndRelease()
                activeOverlayHost?.get()?.removeView(prev)
            }

            val decor = activity.window?.decorView as? ViewGroup
            if (decor == null) {
                resolved.charaBitmap?.let { if (!it.isRecycled) it.recycle() }
                onActionReady?.invoke()
                return@post
            }

            val overlayView = ShutterOverlayView(
                context = activity,
                resolved = resolved,
                rule = rule,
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
                // フェードインで画面が完全に覆われた直後（約160ms）に遷移先 Activity の起動・読み込みを開始
                overlayView.setHoldDuringHandoff(true)
                mainHandler.postDelayed({
                    if (activeToken == token && !activity.isFinishing && !activity.isDestroyed) {
                        pendingHandoff = PendingHandoff(
                            sourceActivity = WeakReference(activity),
                            rule = rule,
                            assetThemeId = assetThemeId,
                            initialFrame = activeOverlayView?.currentFramePosition() ?: 12f,
                            createdAtMs = SystemClock.uptimeMillis()
                        )
                        // 同一 Activity 内遷移（テーマ切替等）で別 Activity が開かない場合は 600ms 後に自動解除
                        mainHandler.postDelayed({
                            if (activeToken == token) {
                                activeOverlayView?.setHoldDuringHandoff(false)
                            }
                        }, 600L)
                    }
                    onActionReady.invoke()
                }, 160L)
            }
        }

        return token
    }

    private fun attachHandoffFadeOut(activity: Activity, handoff: PendingHandoff) {
        if (activity.isFinishing || activity.isDestroyed) {
            dismissImmediate()
            return
        }
        val resolved = ShutterAssetResolver.resolve(
            context = activity,
            preferredThemeId = handoff.assetThemeId,
            animationId = handoff.rule.animation,
            fallback = handoff.rule.fallback
        )
        if (resolved == null) {
            dismissImmediate()
            return
        }
        val decor = activity.window?.decorView as? ViewGroup
        if (decor == null) {
            resolved.charaBitmap?.let { if (!it.isRecycled) it.recycle() }
            dismissImmediate()
            return
        }

        // 遷移元 Activity のオーバーレイを撤去して遷移先へ引き継ぐ
        activeOverlayView?.let { prev ->
            prev.stopAndRelease()
            activeOverlayHost?.get()?.removeView(prev)
        }

        val handoffRule = handoff.rule.copy(
            dismissPolicy = TransitionDismissPolicy.TARGET_READY,
            minDurationMs = 260L,
            timeoutMs = 4500L
        )
        val token = "handoff_${handoff.rule.id}_${SystemClock.uptimeMillis()}"
        val overlayView = ShutterOverlayView(
            context = activity,
            resolved = resolved,
            rule = handoffRule,
            startFullyOpaque = true,
            initialFrame = handoff.initialFrame,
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
            if (elapsed >= 4200L) {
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
            // レイアウト＆読込完了後、2フレーム実描画させてからフェードアウト開始
            Choreographer.getInstance().postFrameCallback {
                Choreographer.getInstance().postFrameCallback {
                    if (activeToken == token) {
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
