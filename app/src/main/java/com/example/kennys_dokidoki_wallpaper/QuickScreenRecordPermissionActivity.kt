package com.example.kennys_dokidoki_wallpaper

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

/**
 * ステータスバーのクイックメニューから画面録画を開始するための透明パーミッション橋渡し Activity。
 * MediaProjection のシステム許可ダイアログを取得した直後に FocusVideoRecordService を起動し、即座に終了する。
 */
class QuickScreenRecordPermissionActivity : ComponentActivity() {

    companion object {
        private const val EXTRA_CROP_LEFT = "crop_left"
        private const val EXTRA_CROP_TOP = "crop_top"
        private const val EXTRA_CROP_WIDTH = "crop_width"
        private const val EXTRA_CROP_HEIGHT = "crop_height"
        private const val EXTRA_SCREEN_WIDTH = "screen_width"
        private const val EXTRA_SCREEN_HEIGHT = "screen_height"
        private const val EXTRA_SCREEN_DPI = "screen_dpi"

        @Volatile
        private var pendingCallback: ((granted: Boolean) -> Unit)? = null

        fun launch(
            context: Context,
            cropLeft: Int,
            cropTop: Int,
            cropWidth: Int,
            cropHeight: Int,
            screenWidth: Int,
            screenHeight: Int,
            screenDpi: Int,
            onResult: (granted: Boolean) -> Unit
        ) {
            pendingCallback = onResult
            val intent = Intent(context, QuickScreenRecordPermissionActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )
                putExtra(EXTRA_CROP_LEFT, cropLeft)
                putExtra(EXTRA_CROP_TOP, cropTop)
                putExtra(EXTRA_CROP_WIDTH, cropWidth)
                putExtra(EXTRA_CROP_HEIGHT, cropHeight)
                putExtra(EXTRA_SCREEN_WIDTH, screenWidth)
                putExtra(EXTRA_SCREEN_HEIGHT, screenHeight)
                putExtra(EXTRA_SCREEN_DPI, screenDpi)
            }
            runCatching {
                context.startActivity(intent)
            }.onFailure {
                val cb = pendingCallback
                pendingCallback = null
                cb?.invoke(false)
            }
        }
    }

    private var callbackDispatched = false

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            startScreenRecordService(result.resultCode, data)
            dispatchCallback(true)
        } else {
            Toast.makeText(applicationContext, "画面録画をキャンセルしました", Toast.LENGTH_SHORT).show()
            dispatchCallback(false)
        }
        finishWithoutAnimation()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            finishWithoutAnimation()
            return
        }
        if (FocusVideoRecordService.isRecording) {
            Toast.makeText(applicationContext, "すでに録画中です", Toast.LENGTH_SHORT).show()
            dispatchCallback(false)
            finishWithoutAnimation()
            return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mpm == null) {
            Toast.makeText(applicationContext, "画面録画サービスを利用できません", Toast.LENGTH_SHORT).show()
            dispatchCallback(false)
            finishWithoutAnimation()
            return
        }
        runCatching {
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        }.onFailure {
            Toast.makeText(applicationContext, "画面録画の許可画面を開けませんでした", Toast.LENGTH_SHORT).show()
            dispatchCallback(false)
            finishWithoutAnimation()
        }
    }

    override fun onDestroy() {
        if (!callbackDispatched && isFinishing) {
            dispatchCallback(false)
        }
        super.onDestroy()
    }

    private fun startScreenRecordService(resultCode: Int, resultData: Intent) {
        val screenW = intent.getIntExtra(EXTRA_SCREEN_WIDTH, resources.displayMetrics.widthPixels).coerceAtLeast(320)
        val screenH = intent.getIntExtra(EXTRA_SCREEN_HEIGHT, resources.displayMetrics.heightPixels).coerceAtLeast(320)
        val screenDpi = intent.getIntExtra(EXTRA_SCREEN_DPI, resources.displayMetrics.densityDpi).coerceIn(120, 640)
        val cropLeft = intent.getIntExtra(EXTRA_CROP_LEFT, 0).coerceIn(0, screenW - 64)
        val cropTop = intent.getIntExtra(EXTRA_CROP_TOP, 0).coerceIn(0, screenH - 64)
        val cropW = intent.getIntExtra(EXTRA_CROP_WIDTH, screenW).coerceIn(64, screenW - cropLeft)
        val cropH = intent.getIntExtra(EXTRA_CROP_HEIGHT, screenH).coerceIn(64, screenH - cropTop)

        val visualDir = PersistentStorageResolver.visualRecordingsDir(applicationContext)
        val folderLabel = PersistentStorageResolver.visualRecordingsDisplayLabel(applicationContext)

        val serviceIntent = Intent(applicationContext, FocusVideoRecordService::class.java).apply {
            action = FocusVideoRecordService.ACTION_START
            putExtra(FocusVideoRecordService.EXTRA_RESULT_CODE, resultCode)
            putExtra(FocusVideoRecordService.EXTRA_RESULT_DATA, resultData)
            putExtra(FocusVideoRecordService.EXTRA_CROP_LEFT, cropLeft)
            putExtra(FocusVideoRecordService.EXTRA_CROP_TOP, cropTop)
            putExtra(FocusVideoRecordService.EXTRA_CROP_WIDTH, cropW)
            putExtra(FocusVideoRecordService.EXTRA_CROP_HEIGHT, cropH)
            putExtra(FocusVideoRecordService.EXTRA_SCREEN_WIDTH, screenW)
            putExtra(FocusVideoRecordService.EXTRA_SCREEN_HEIGHT, screenH)
            putExtra(FocusVideoRecordService.EXTRA_SCREEN_DPI, screenDpi)
            putExtra(FocusVideoRecordService.EXTRA_IMMEDIATE_START, true)
            putExtra(FocusVideoRecordService.EXTRA_AUTO_STOP_SILENCE, false)
            putExtra(FocusVideoRecordService.EXTRA_DISABLE_LEADING_TRIM, true)
            putExtra(FocusVideoRecordService.EXTRA_AUTO_HEADSET_VOL, false)
            putExtra(FocusVideoRecordService.EXTRA_TITLE, "LunarClip")
            putExtra(FocusVideoRecordService.EXTRA_QUALITY_PRESET, FocusVideoRecordService.PRESET_HIGH)
            putExtra(FocusVideoRecordService.EXTRA_SAVE_DIR_PATH, visualDir.absolutePath)
            putExtra(FocusVideoRecordService.EXTRA_SAVE_FOLDER_LABEL, folderLabel)
            putExtra(FocusVideoRecordService.EXTRA_POST_RECORD_PROMPT, true)
        }
        ContextCompat.startForegroundService(applicationContext, serviceIntent)
    }

    private fun dispatchCallback(granted: Boolean) {
        if (callbackDispatched) return
        callbackDispatched = true
        val cb = pendingCallback
        pendingCallback = null
        cb?.invoke(granted)
    }

    private fun finishWithoutAnimation() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
