package com.example.kennys_dokidoki_wallpaper

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ビジュアル同期・音楽同期画面の上部に配置する AIブリッジ（Live Bridge）トグルバーと、
 * 表示中の差分スナップショットを Google Drive のデバイス outbox へ一時ログとして送信するヘルパー。
 */
internal object SyncLiveBridgeHelper {

    private const val COLOR_SURFACE = 0xFF1C1C1E.toInt()
    private const val COLOR_ELEVATED = 0xFF2C2C2E.toInt()
    private const val COLOR_HAIRLINE = 0xFF38383A.toInt()
    private const val COLOR_SECONDARY = 0xFF98989D.toInt()
    private const val COLOR_SUCCESS = 0xFF30D158.toInt()
    private const val COLOR_SUCCESS_BORDER = 0x6630D158
    private const val COLOR_SUCCESS_SOFT = 0x2430D158
    private const val COLOR_WARN = 0xFFFF9F0A.toInt()
    private const val COLOR_OFF_DOT = 0xFF636366.toInt()
    private const val COLOR_ACCENT_BLUE = 0xFF0A84FF.toInt()
    private const val COLOR_ACCENT_BLUE_SOFT = 0x260A84FF

    private const val MAX_LOG_ITEMS = 500
    private const val MAX_TAG_CHANGE_ITEMS = 120

    class BridgeBarController(
        val view: View,
        private val triggerUpload: () -> Unit,
        private val syncUiState: () -> Unit
    ) {
        fun onScanFinished() {
            syncUiState()
            if (TerminalBridgeService.isRunning) {
                triggerUpload()
            }
        }

        fun refreshUi() {
            syncUiState()
        }
    }

    data class SyncPlanApplyResult(
        val ok: Boolean,
        val title: String,
        val detail: String,
        val changedCount: Int
    )

    fun createToggleBar(
        context: Context,
        dp: Float,
        scope: CoroutineScope,
        screenName: String,
        onApplyPlan: ((JSONObject) -> SyncPlanApplyResult)? = null,
        buildPayload: () -> JSONObject
    ): BridgeBarController {
        var isUploading = false
        var isApplyingPlan = false
        var lastUploadedTimeLabel: String? = null
        var lastAppliedPlanLabel: String? = null
        var lastUploadError: String? = null
        var uploadJob: Job? = null
        var planJob: Job? = null

        val containerBg = GradientDrawable().apply {
            cornerRadius = 14f * dp
            setColor(COLOR_SURFACE)
            setStroke((1 * dp).toInt().coerceAtLeast(1), COLOR_HAIRLINE)
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = containerBg
            setPadding((12 * dp).toInt(), (7 * dp).toInt(), (10 * dp).toInt(), (7 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins((20 * dp).toInt(), (4 * dp).toInt(), (20 * dp).toInt(), (4 * dp).toInt())
            }
        }

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (7 * dp).toInt()
            }
            visibility = View.GONE
        }

        val statusDot = View(context).apply {
            layoutParams = LinearLayout.LayoutParams((8 * dp).toInt(), (8 * dp).toInt()).apply {
                marginEnd = (8 * dp).toInt()
            }
        }

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (8 * dp).toInt()
            }
        }

        val tvTitle = TextView(context).apply {
            text = "AIブリッジ (Live Bridge)"
            textSize = 12.5f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        val tvStatus = TextView(context).apply {
            textSize = 11f
            setTextColor(COLOR_SECONDARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        textCol.addView(tvTitle)
        textCol.addView(tvStatus)

        val btnResend = TextView(context).apply {
            text = "ログ再送"
            textSize = 11.5f
            setTextColor(COLOR_SUCCESS)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding((9 * dp).toInt(), (5 * dp).toInt(), (9 * dp).toInt(), (5 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12f * dp
                setColor(COLOR_SUCCESS_SOFT)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = (6 * dp).toInt()
            }
            visibility = View.GONE
        }

        val btnToggle = TextView(context).apply {
            textSize = 12f
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            minWidth = (56 * dp).toInt()
            setPadding((11 * dp).toInt(), (5 * dp).toInt(), (11 * dp).toInt(), (5 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val btnApplyPlan = TextView(context).apply {
            text = "AIプラン適用"
            textSize = 11.5f
            setTextColor(COLOR_ACCENT_BLUE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            setPadding((11 * dp).toInt(), (5 * dp).toInt(), (11 * dp).toInt(), (5 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12f * dp
                setColor(COLOR_ACCENT_BLUE_SOFT)
            }
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            ).apply {
                marginEnd = (6 * dp).toInt()
            }
            visibility = if (onApplyPlan != null) View.VISIBLE else View.GONE
        }

        btnResend.gravity = Gravity.CENTER
        btnResend.layoutParams = LinearLayout.LayoutParams(
            if (onApplyPlan != null) 0 else ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            if (onApplyPlan != null) 1f else 0f
        )

        topRow.addView(statusDot)
        topRow.addView(textCol)
        topRow.addView(btnToggle)
        actionRow.addView(btnApplyPlan)
        actionRow.addView(btnResend)
        container.addView(topRow)
        container.addView(actionRow)

        fun updateUi() {
            val running = TerminalBridgeService.isRunning
            statusDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (running) COLOR_SUCCESS else COLOR_OFF_DOT)
            }
            containerBg.setStroke(
                (1 * dp).toInt().coerceAtLeast(1),
                if (running) COLOR_SUCCESS_BORDER else COLOR_HAIRLINE
            )
            if (running) {
                btnToggle.text = "● ON"
                btnToggle.setTextColor(Color.WHITE)
                btnToggle.background = GradientDrawable().apply {
                    cornerRadius = 14f * dp
                    setColor(COLOR_SUCCESS)
                }
                actionRow.visibility = View.VISIBLE
                btnResend.visibility = View.VISIBLE
                btnResend.isEnabled = !isUploading
                btnResend.alpha = if (isUploading) 0.5f else 1f
                btnApplyPlan.visibility = if (onApplyPlan != null) View.VISIBLE else View.GONE
                btnApplyPlan.isEnabled = !isApplyingPlan
                btnApplyPlan.alpha = if (isApplyingPlan) 0.5f else 1f
                btnApplyPlan.text = if (isApplyingPlan) "プラン取得中..." else "AIプラン適用"
                tvStatus.text = when {
                    isApplyingPlan -> "接続中 · AI同期プランをDriveから取得中..."
                    isUploading -> "接続中 · 差分ログをDriveへ送信中..."
                    lastUploadError != null -> "接続中 · ログ送信失敗（再送可）"
                    lastAppliedPlanLabel != null -> "AIプラン適用済み · $lastAppliedPlanLabel"
                    lastUploadedTimeLabel != null -> "接続中 · 差分ログ送信済み ($lastUploadedTimeLabel)"
                    else -> "接続中 · 差分ログを自動連携します"
                }
                tvStatus.setTextColor(
                    when {
                        lastUploadError != null -> COLOR_WARN
                        lastUploadedTimeLabel != null -> COLOR_SUCCESS
                        else -> COLOR_SECONDARY
                    }
                )
            } else {
                btnToggle.text = "OFF"
                btnToggle.setTextColor(COLOR_SECONDARY)
                btnToggle.background = GradientDrawable().apply {
                    cornerRadius = 14f * dp
                    setColor(COLOR_ELEVATED)
                }
                actionRow.visibility = View.GONE
                btnResend.visibility = View.GONE
                tvStatus.text = "ONでGeminiと接続・差分ログ送信＆AIプラン適用"
                tvStatus.setTextColor(COLOR_SECONDARY)
            }
        }

        fun uploadCurrentContext(showToast: Boolean) {
            if (!TerminalBridgeService.isRunning) return
            uploadJob?.cancel()
            isUploading = true
            lastUploadError = null
            updateUi()
            val snapshotPayload = runCatching { buildPayload() }.getOrElse { err ->
                JSONObject()
                    .put("screen", screenName)
                    .put("payloadBuildError", err.message ?: "unknown")
            }
            uploadJob = scope.launch {
                val res = withContext(Dispatchers.IO) {
                    TerminalLiveDriveWorker.uploadSyncScreenContextLog(context.applicationContext, snapshotPayload)
                }
                isUploading = false
                res.onSuccess {
                    lastUploadedTimeLabel = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
                    lastUploadError = null
                    updateUi()
                    if (showToast) {
                        Toast.makeText(context, "差分ログを Drive へ送信しました", Toast.LENGTH_SHORT).show()
                    }
                }.onFailure { err ->
                    lastUploadError = err.message ?: "送信失敗"
                    updateUi()
                    if (showToast) {
                        Toast.makeText(context, "差分ログ送信に失敗: ${lastUploadError}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        fun isDriveConfigured(): Boolean {
            val (url, token) = MusicLibraryStore.loadDriveSyncConfig(context)
            return url.isNotBlank() && token.isNotBlank() && DriveRootResolver.getRootFolderId(context) != null
        }

        fun ensureAllFilesPermission(): Boolean {
            if (TerminalBridgeEngine.hasAllFilesAccess()) return true
            ApplePopupAlertDialogBuilder(context)
                .setTitle("ストレージ権限が必要です")
                .setMessage("AIブリッジで端末のファイルを安全に確認・連携するため、「すべてのファイルへのアクセス」を許可してください。")
                .setPositiveButton("設定を開く") { _, _ ->
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:${context.packageName}")
                        ).apply {
                            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        runCatching { context.startActivity(intent) }.onFailure {
                            val fallback = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).apply {
                                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            runCatching { context.startActivity(fallback) }
                        }
                    }
                }
                .setNegativeButton("キャンセル", null)
                .show()
            return false
        }

        btnToggle.setOnClickListener {
            if (!TerminalBridgeService.isRunning) {
                if (!isDriveConfigured()) {
                    Toast.makeText(context, "先に Google Drive 同期設定を完了してください", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                if (!ensureAllFilesPermission()) {
                    return@setOnClickListener
                }
                val ro = TerminalBridgePrefs.isLiveReadOnly(context)
                TerminalBridgeService.start(context, readOnly = ro)
                lastUploadedTimeLabel = null
                lastUploadError = null
                Toast.makeText(context, "AIブリッジを起動し、差分ログを送信します", Toast.LENGTH_SHORT).show()
                updateUi()
                // start() は非同期に isRunning を立てるため、少し待ってから送信開始
                scope.launch {
                    delay(250L)
                    updateUi()
                    if (TerminalBridgeService.isRunning) {
                        uploadCurrentContext(showToast = false)
                    } else {
                        delay(500L)
                        updateUi()
                        if (TerminalBridgeService.isRunning) {
                            uploadCurrentContext(showToast = false)
                        }
                    }
                }
            } else {
                uploadJob?.cancel()
                isUploading = false
                TerminalBridgeService.stop(context)
                Toast.makeText(context, "AIブリッジを停止しました", Toast.LENGTH_SHORT).show()
                scope.launch {
                    delay(250L)
                    updateUi()
                }
            }
        }

        btnResend.setOnClickListener {
            uploadCurrentContext(showToast = true)
        }

        btnApplyPlan.setOnClickListener {
            val handler = onApplyPlan ?: return@setOnClickListener
            if (isApplyingPlan) return@setOnClickListener
            planJob?.cancel()
            isApplyingPlan = true
            updateUi()
            planJob = scope.launch {
                val res = withContext(Dispatchers.IO) {
                    TerminalLiveDriveWorker.downloadSyncPlan(context.applicationContext)
                }
                isApplyingPlan = false
                res.onSuccess { planJson ->
                    if (planJson == null) {
                        updateUi()
                        Toast.makeText(
                            context,
                            "Drive に AI同期プラン (sync_plan_latest.json) が見つかりませんでした",
                            Toast.LENGTH_LONG
                        ).show()
                        return@onSuccess
                    }
                    val applied = runCatching { handler(planJson) }.getOrElse { err ->
                        SyncPlanApplyResult(
                            ok = false,
                            title = "プラン適用エラー",
                            detail = err.message ?: "不明なエラー",
                            changedCount = 0
                        )
                    }
                    if (applied.ok) {
                        lastAppliedPlanLabel = applied.title
                    }
                    updateUi()
                    ApplePopupAlertDialogBuilder(context)
                        .setTitle(if (applied.ok) "AI同期プランを適用しました" else "AI同期プランを適用できませんでした")
                        .setMessage(applied.detail)
                        .setPositiveButton("OK", null)
                        .show()
                }.onFailure { err ->
                    updateUi()
                    Toast.makeText(
                        context,
                        "AI同期プランの取得に失敗: ${err.message ?: "不明なエラー"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        // 通知バー等から外部停止された場合にも表示を同期する軽量ポーリング
        scope.launch {
            var prevRunning = TerminalBridgeService.isRunning
            updateUi()
            while (isActive) {
                delay(2000L)
                val nowRunning = TerminalBridgeService.isRunning
                if (nowRunning != prevRunning) {
                    prevRunning = nowRunning
                    if (!nowRunning) {
                        isUploading = false
                    }
                    updateUi()
                }
            }
        }

        return BridgeBarController(
            view = container,
            triggerUpload = { uploadCurrentContext(showToast = false) },
            syncUiState = { updateUi() }
        )
    }

    fun buildVisualSyncContextPayload(
        context: Context,
        scan: VisualDiffScanResult?,
        items: List<VisualSyncItem>,
        isScanning: Boolean,
        subtitle: String,
        statsText: String
    ): JSONObject {
        val nowMs = System.currentTimeMillis()
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(Date(nowMs))
        val appVer = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
        }.getOrDefault("")

        val modCnt = items.count {
            it.kind == VisualSyncKind.MODIFIED_IMAGE ||
                it.kind == VisualSyncKind.METADATA_BUNDLE ||
                it.kind == VisualSyncKind.TAGS_PROMPTS ||
                it.kind == VisualSyncKind.PROMPT_CARDS ||
                it.kind == VisualSyncKind.CHAT_SESSIONS
        }
        val cloudOnlyCnt = items.count {
            it.kind == VisualSyncKind.CLOUD_ONLY_IMAGE || it.kind == VisualSyncKind.CLOUD_ONLY_THREEJS
        }
        val phoneOnlyCnt = items.count {
            it.kind == VisualSyncKind.PHONE_ONLY_IMAGE ||
                it.kind == VisualSyncKind.PHONE_ONLY_THUMB ||
                it.kind == VisualSyncKind.PHONE_ONLY_THREEJS
        }
        val pullCnt = items.count { it.action == VisualSyncAction.DRIVE_TO_PHONE || it.action == VisualSyncAction.MERGE }
        val pushCnt = items.count { it.action == VisualSyncAction.PHONE_TO_DRIVE }
        val trashCnt = items.count { it.action == VisualSyncAction.TRASH_DRIVE }
        val skipCnt = items.count { it.action == VisualSyncAction.SKIP }

        val summary = JSONObject()
            .put("totalDiffCount", items.size)
            .put("modifiedCount", modCnt)
            .put("cloudOnlyCount", cloudOnlyCnt)
            .put("phoneOnlyCount", phoneOnlyCnt)
            .put("pullOrMergeCount", pullCnt)
            .put("pushCount", pushCnt)
            .put("trashCount", trashCnt)
            .put("skipCount", skipCnt)
            .put("localImageCount", scan?.localImageCount ?: -1)
            .put("cloudImageCount", scan?.cloudImageCount ?: -1)
            .put("syncedImageCount", scan?.syncedImageCount ?: -1)
            .put("localTagCount", scan?.localTagCount ?: -1)
            .put("cloudTagCount", scan?.cloudTagCount ?: -1)
            .put("localChatCount", scan?.localChatCount ?: -1)
            .put("cloudChatCount", scan?.cloudChatCount ?: -1)
            .put("localThreeJsCount", scan?.localThreeJsCount ?: 0)
            .put("cloudThreeJsCount", scan?.cloudThreeJsCount ?: 0)
            .put("errorMessage", scan?.errorMessage ?: JSONObject.NULL)

        val itemsArr = JSONArray()
        val limit = minOf(items.size, MAX_LOG_ITEMS)
        for (i in 0 until limit) {
            val it = items[i]
            val reasonsArr = JSONArray()
            for (r in it.changeReasons) reasonsArr.put(r)
            val obj = JSONObject()
                .put("id", it.id)
                .put("kind", it.kind.name)
                .put("title", it.title)
                .put("subtitle", it.subtitle)
                .put("action", it.action.name)
                .put("defaultAction", it.defaultAction.name)
                .put("cloudFileName", it.cloudFileName ?: JSONObject.NULL)
                .put("driveFileId", it.driveFileId ?: JSONObject.NULL)
                .put("localUri", it.localUri ?: JSONObject.NULL)
                .put("imageMd5", it.imageMd5 ?: JSONObject.NULL)
                .put("localUpdatedAtMs", it.localUpdatedAtMs)
                .put("cloudUpdatedAtMs", it.cloudUpdatedAtMs)
                .put("changeReasons", reasonsArr)
            it.editedTags?.let { tags ->
                val tArr = JSONArray()
                tags.sorted().forEach { t -> tArr.put(t) }
                obj.put("editedTags", tArr)
            }
            itemsArr.put(obj)
        }

        return JSONObject()
            .put("schemaVersion", 1)
            .put("screen", "visual_sync")
            .put("capturedAtMs", nowMs)
            .put("capturedAtIso", iso)
            .put("deviceId", DeviceProfileStore.getDeviceId(context))
            .put("deviceName", DeviceProfileStore.getDeviceNickname(context))
            .put("appVersion", appVer)
            .put("liveBridgeReadOnly", TerminalBridgeService.isReadOnly)
            .put("isScanning", isScanning)
            .put("subtitle", subtitle)
            .put("statsText", statsText)
            .put("summary", summary)
            .put("truncated", items.size > MAX_LOG_ITEMS)
            .put("items", itemsArr)
    }

    fun buildMusicSyncContextPayload(
        context: Context,
        scan: DiffScanResult?,
        tagDiff: MusicTagSyncDiff?,
        tagPlan: TagSyncPlan?,
        audioItems: List<UnifiedSyncItem>,
        isScanning: Boolean,
        subtitle: String
    ): JSONObject {
        val nowMs = System.currentTimeMillis()
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(Date(nowMs))
        val appVer = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
        }.getOrDefault("")

        val modCnt = audioItems.count { it.kind == SyncItemKind.MODIFIED }
        val driveOnlyCnt = audioItems.count { it.kind == SyncItemKind.DRIVE_ONLY }
        val phoneOnlyCnt = audioItems.count { it.kind == SyncItemKind.PHONE_ONLY }
        val pullCnt = audioItems.count { it.action == SyncAction.DRIVE_TO_PHONE }
        val pushCnt = audioItems.count { it.action == SyncAction.PHONE_TO_DRIVE }
        val trashCnt = audioItems.count { it.action == SyncAction.TRASH_DRIVE }
        val skipCnt = audioItems.count { it.action == SyncAction.SKIP }

        val summary = JSONObject()
            .put("checkedTrackCount", scan?.checkedTrackCount ?: -1)
            .put("hasTagDiff", tagDiff != null && tagDiff.hasChanges)
            .put("audioDiffCount", audioItems.size)
            .put("modifiedCount", modCnt)
            .put("driveOnlyCount", driveOnlyCnt)
            .put("phoneOnlyCount", phoneOnlyCnt)
            .put("pullCount", pullCnt)
            .put("pushCount", pushCnt)
            .put("trashCount", trashCnt)
            .put("skipCount", skipCnt)
            .put("targetDriveFolderId", scan?.targetDriveFolderId ?: JSONObject.NULL)
            .put("errorMessage", scan?.errorMessage ?: JSONObject.NULL)

        val tagObj: Any = if (tagDiff != null && tagDiff.hasChanges) {
            val plan = tagPlan ?: tagDiff.initialPlan()
            val changesArr = JSONArray()
            val cLimit = minOf(tagDiff.trackTagChanges.size, MAX_TAG_CHANGE_ITEMS)
            for (i in 0 until cLimit) {
                val c = tagDiff.trackTagChanges[i]
                changesArr.put(
                    JSONObject()
                        .put("trackId", c.trackId)
                        .put("title", c.title)
                        .put("effectiveAction", plan.effectiveTrackAction(c.trackId).name)
                        .put("suggestedAction", c.suggestedAction.name)
                        .put("decisionKind", c.decisionKind.name)
                        .put("decisionReason", c.decisionReason)
                        .put("isConflict", c.isConflict)
                        .put("oldTags", JSONArray(c.oldTags))
                        .put("newTags", JSONArray(c.newTags))
                        .put("oldFavorite", c.oldFavorite)
                        .put("newFavorite", c.newFavorite)
                        .put("oldArtist", c.oldArtist)
                        .put("newArtist", c.newArtist)
                        .put("oldAlbum", c.oldAlbum)
                        .put("newAlbum", c.newAlbum)
                )
            }
            val orderOverridesObj = JSONObject()
            for ((k, v) in plan.orderSourceOverrides) {
                orderOverridesObj.put(k, v.name)
            }
            JSONObject()
                .put("remoteModifiedMs", tagDiff.remoteModifiedMs)
                .put("lastAppliedMs", tagDiff.diagnosticLastAppliedMs)
                .put("lastSyncWallMs", tagDiff.diagnosticLastSyncWallMs)
                .put("localTagEditedMs", tagDiff.diagnosticLocalTagEditedMs)
                .put("lastLocalEditLabel", tagDiff.diagnosticLastLocalEditLabel)
                .put("hasBaseSnapshot", tagDiff.hasBaseSnapshot)
                .put("decisionSummary", tagDiff.decisionSummary)
                .put("conflictCount", tagDiff.conflictCount)
                .put("destructiveGuardCount", tagDiff.destructiveGuardCount)
                .put("suggestedAction", tagDiff.suggestedAction.name)
                .put("selectedAction", plan.action.name)
                .put("orderSourceOverrides", orderOverridesObj)
                .put("compactSummary", tagDiff.buildCompactSummary(plan))
                .put("addedFavoriteLists", JSONArray(tagDiff.addedFavoriteLists))
                .put("removedFavoriteLists", JSONArray(tagDiff.removedFavoriteLists))
                .put("addedPoolTags", JSONArray(tagDiff.addedPoolTags))
                .put("removedPoolTags", JSONArray(tagDiff.removedPoolTags))
                .put("orderChangedTags", JSONArray(tagDiff.orderChangedTags))
                .put("trackTagChangeTotal", tagDiff.trackTagChanges.size)
                .put("trackTagChangesTruncated", tagDiff.trackTagChanges.size > MAX_TAG_CHANGE_ITEMS)
                .put("trackTagChanges", changesArr)
        } else {
            JSONObject.NULL
        }

        val itemsArr = JSONArray()
        val limit = minOf(audioItems.size, MAX_LOG_ITEMS)
        for (i in 0 until limit) {
            val item = audioItems[i]
            val cand = item.diffCandidate
            val track = cand?.track ?: item.phoneTrack
            val remote = cand?.remoteMeta ?: item.remoteMeta
            val obj = JSONObject()
                .put("kind", item.kind.name)
                .put("action", item.action.name)
                .put("title", track?.title ?: remote?.name ?: "")
                .put("artist", track?.artist ?: "")
                .put("localPath", track?.localPath ?: JSONObject.NULL)
                .put("driveFileId", remote?.id ?: JSONObject.NULL)
                .put("driveFileName", remote?.name ?: JSONObject.NULL)
                .put("driveSizeBytes", remote?.sizeBytes ?: -1L)
                .put("driveMd5", remote?.md5Checksum ?: JSONObject.NULL)
            if (cand != null) {
                val reasonsArr = JSONArray()
                for (r in cand.changeReasons) reasonsArr.put(r)
                obj.put("contentChanged", cand.contentChanged)
                    .put("coverChanged", cand.coverChanged)
                    .put("nameChanged", cand.nameChanged)
                    .put("expectedDriveName", cand.expectedDriveName)
                    .put("localFileSizeBytes", cand.localFileSizeBytes)
                    .put("remoteFileSizeBytes", cand.remoteFileSizeBytes)
                    .put("localModifiedMs", cand.localModifiedMs)
                    .put("remoteModifiedMs", cand.remoteModifiedMs)
                    .put("localArtSize", "${cand.localArtWidth}x${cand.localArtHeight}")
                    .put("remoteArtSize", "${cand.remoteArtWidth}x${cand.remoteArtHeight}")
                    .put("previewStatus", cand.previewStatus.name)
                    .put("changeReasons", reasonsArr)
            }
            itemsArr.put(obj)
        }

        return JSONObject()
            .put("schemaVersion", 1)
            .put("screen", "music_sync")
            .put("capturedAtMs", nowMs)
            .put("capturedAtIso", iso)
            .put("deviceId", DeviceProfileStore.getDeviceId(context))
            .put("deviceName", DeviceProfileStore.getDeviceNickname(context))
            .put("appVersion", appVer)
            .put("liveBridgeReadOnly", TerminalBridgeService.isReadOnly)
            .put("isScanning", isScanning)
            .put("subtitle", subtitle)
            .put("summary", summary)
            .put("tagDiff", tagObj)
            .put("truncated", audioItems.size > MAX_LOG_ITEMS)
            .put("audioItems", itemsArr)
    }

    /**
     * Gemini が Drive へ出力した sync_plan_latest.json を解析し、
     * 表示中の VisualSyncItem リストへ方向・タグ修正を一括反映する（自動実行はせず確認待ちにする）。
     */
    fun applyVisualSyncPlan(
        items: List<VisualSyncItem>,
        plan: JSONObject
    ): SyncPlanApplyResult {
        val targetScreen = plan.optString("screen", "").trim()
        if (targetScreen.isNotEmpty() && targetScreen != "visual_sync") {
            return SyncPlanApplyResult(
                ok = false,
                title = "対象画面不一致",
                detail = "このプランは "$targetScreen" 向けのため、ビジュアル同期画面には適用できません。",
                changedCount = 0
            )
        }

        fun parseAction(raw: String?): VisualSyncAction? {
            val norm = raw?.trim()?.uppercase(Locale.US).orEmpty()
            return when (norm) {
                "MERGE" -> VisualSyncAction.MERGE
                "DRIVE_TO_PHONE", "CLOUD", "PULL" -> VisualSyncAction.DRIVE_TO_PHONE
                "PHONE_TO_DRIVE", "PHONE", "DEVICE", "PUSH" -> VisualSyncAction.PHONE_TO_DRIVE
                "TRASH_DRIVE", "TRASH", "DELETE_CLOUD" -> VisualSyncAction.TRASH_DRIVE
                "SKIP", "NONE" -> VisualSyncAction.SKIP
                else -> null
            }
        }

        val defaultAction = parseAction(plan.optString("defaultAction", ""))
        val kindActions = HashMap<String, VisualSyncAction>()
        plan.optJSONObject("kindActions")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                parseAction(obj.optString(k, ""))?.let { act ->
                    kindActions[k.trim().uppercase(Locale.US)] = act
                }
            }
        }

        val itemActions = HashMap<String, VisualSyncAction>()
        plan.optJSONObject("itemActions")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                parseAction(obj.optString(k, ""))?.let { act ->
                    itemActions[k.trim()] = act
                }
            }
        }

        val itemTags = HashMap<String, Set<String>>()
        plan.optJSONObject("itemTags")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val arr = obj.optJSONArray(k) ?: continue
                val set = LinkedHashSet<String>()
                for (i in 0 until arr.length()) {
                    val t = arr.optString(i, "").trim()
                    if (t.isNotEmpty()) set.add(t)
                }
                itemTags[k.trim()] = set
            }
        }

        val rulesArr = plan.optJSONArray("rules")
        var changedCount = 0
        var tagOverrideCount = 0

        for (item in items) {
            var nextAction: VisualSyncAction? = defaultAction
            kindActions[item.kind.name]?.let { nextAction = it }

            if (rulesArr != null) {
                for (i in 0 until rulesArr.length()) {
                    val rule = rulesArr.optJSONObject(i) ?: continue
                    val act = parseAction(rule.optString("action", "")) ?: continue
                    val rKind = rule.optString("kind", "").trim()
                    if (rKind.isNotEmpty() && !rKind.equals(item.kind.name, ignoreCase = true)) continue
                    val rPrefix = rule.optString("titlePrefix", "").trim()
                    if (rPrefix.isNotEmpty() && !item.title.startsWith(rPrefix, ignoreCase = true)) continue
                    val rContains = rule.optString("titleContains", "").trim()
                    if (rContains.isNotEmpty() && !item.title.contains(rContains, ignoreCase = true)) continue
                    val rSubContains = rule.optString("subtitleContains", "").trim()
                    if (rSubContains.isNotEmpty() && !item.subtitle.contains(rSubContains, ignoreCase = true)) continue
                    nextAction = act
                }
            }

            val directAct = itemActions[item.id]
                ?: itemActions[item.title]
                ?: item.cloudFileName?.let { itemActions[it] }
            if (directAct != null) {
                nextAction = directAct
            }

            if (nextAction != null && item.action != nextAction) {
                item.action = nextAction
                changedCount++
            }

            val directTags = itemTags[item.id]
                ?: itemTags[item.title]
                ?: item.cloudFileName?.let { itemTags[it] }
            if (directTags != null) {
                item.editedTags = directTags
                tagOverrideCount++
            }
        }

        val mergeCnt = items.count { it.action == VisualSyncAction.MERGE }
        val pullCnt = items.count { it.action == VisualSyncAction.DRIVE_TO_PHONE }
        val pushCnt = items.count { it.action == VisualSyncAction.PHONE_TO_DRIVE }
        val trashCnt = items.count { it.action == VisualSyncAction.TRASH_DRIVE }
        val skipCnt = items.count { it.action == VisualSyncAction.SKIP }

        val planTitle = plan.optString("title", "").trim().ifEmpty {
            plan.optString("planId", "").trim().ifEmpty { "AI同期プラン" }
        }
        val planSummary = plan.optString("summary", "").trim()
        val detail = buildString {
            appendLine(planTitle)
            if (planSummary.isNotEmpty()) {
                appendLine()
                appendLine(planSummary)
            }
            appendLine()
            appendLine("・方向を変更した項目: ${changedCount}件")
            if (tagOverrideCount > 0) {
                appendLine("・個別タグ指定: ${tagOverrideCount}件")
            }
            appendLine("・両方統合: ${mergeCnt}件 / 端末へ取得: ${pullCnt}件")
            appendLine("・クラウドへ保存: ${pushCnt}件 / クラウド削除: ${trashCnt}件 / スキップ: ${skipCnt}件")
            appendLine()
            append("各カードの設定を確認してから、下の実行ボタンを押してください。")
        }
        return SyncPlanApplyResult(
            ok = true,
            title = planTitle,
            detail = detail,
            changedCount = changedCount
        )
    }
}
