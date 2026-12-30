package com.example.kennys_dokidoki_wallpaper

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.view.Surface
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Lunar Browser 内の指定された動画領域（アスペクト比を維持）を
 * MediaProjection + OpenGL ES リアルタイムクロップ + 内部音声キャプチャで
 * MP4 録画・自動停止保存するフォアグラウンドサービス。
 */
class FocusVideoRecordService : Service() {

    companion object {
        const val ACTION_START = "com.example.kennys_dokidoki_wallpaper.ACTION_FOCUS_REC_START"
        const val ACTION_STOP = "com.example.kennys_dokidoki_wallpaper.ACTION_FOCUS_REC_STOP"
        const val ACTION_PLAYBACK_DETECTED = "com.example.kennys_dokidoki_wallpaper.ACTION_FOCUS_REC_PLAYBACK_DETECTED"
        const val ACTION_CLEAN_READY = "com.example.kennys_dokidoki_wallpaper.ACTION_FOCUS_REC_CLEAN_READY"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_CROP_LEFT = "crop_left"
        const val EXTRA_CROP_TOP = "crop_top"
        const val EXTRA_CROP_WIDTH = "crop_width"
        const val EXTRA_CROP_HEIGHT = "crop_height"
        const val EXTRA_SCREEN_WIDTH = "screen_width"
        const val EXTRA_SCREEN_HEIGHT = "screen_height"
        const val EXTRA_SCREEN_DPI = "screen_dpi"
        const val EXTRA_AUTO_STOP_SILENCE = "auto_stop_silence"
        const val EXTRA_LOCK_VOLUME = "lock_volume"
        const val EXTRA_AUTO_HEADSET_VOL = "auto_headset_vol"
        const val EXTRA_TITLE = "title"
        const val EXTRA_QUALITY_PRESET = "quality_preset"
        const val EXTRA_SAVE_TREE_URI = "save_tree_uri"
        const val EXTRA_SAVE_DIR_PATH = "save_dir_path"
        const val EXTRA_SAVE_FOLDER_LABEL = "save_folder_label"
        const val EXTRA_POST_RECORD_PROMPT = "post_record_prompt"
        const val EXTRA_IMMEDIATE_START = "immediate_start"
        const val EXTRA_DISABLE_LEADING_TRIM = "disable_leading_trim"
        const val PRESET_BALANCED = "balanced"
        const val PRESET_HIGH = "high"
        const val PRESET_ASMR = "asmr"
        const val EXTRA_STOP_REASON = "stop_reason"
        const val EXTRA_COMPLETED_NATURALLY = "completed_naturally"

        @Volatile
        var onRecordingSaved: ((savedFileName: String, completedNaturally: Boolean) -> Unit)? = null
        @Volatile
        var onQuickRecordCompleted: ((filePath: String, displayLabel: String) -> Unit)? = null

        private const val CHANNEL_ID = "lunar_video_record_channel"
        private const val NOTIF_ID = 49210

        @Volatile
        var isRecording: Boolean = false
            private set

        @Volatile
        var isWaitingForPlayback: Boolean = false
            private set

        @Volatile
        var hasDetectedPlaybackAudio: Boolean = false
            private set

        @Volatile
        var hasDetectedPlaybackNetwork: Boolean = false
            private set

        @Volatile
        var hasDetectedPlaybackVisual: Boolean = false
            private set

        fun hasConfirmedPlayback(): Boolean =
            hasDetectedPlaybackAudio || hasDetectedPlaybackNetwork || hasDetectedPlaybackVisual

        @Volatile
        var onRecordingGateOpening: (() -> Unit)? = null

        @Volatile
        var uiOverlaySuppressingCapture: Boolean = false
            private set

        @Volatile
        private var uiOverlayPauseStartedNs: Long = 0L

        @Volatile
        private var uiOverlayTotalPausedUs: Long = 0L

        @Volatile
        var uiOverlayWasVisibleAtStop: Boolean = false
            private set

        fun setUiOverlayVisible(visible: Boolean) {
            if (!isRecording || isWaitingForPlayback) {
                uiOverlaySuppressingCapture = false
                return
            }
            if (visible) {
                if (!uiOverlaySuppressingCapture) {
                    uiOverlaySuppressingCapture = true
                    uiOverlayPauseStartedNs = System.nanoTime()
                }
            } else {
                if (uiOverlaySuppressingCapture) {
                    if (uiOverlayPauseStartedNs > 0L) {
                        val pausedUs = ((System.nanoTime() - uiOverlayPauseStartedNs) / 1000L).coerceAtLeast(0L)
                        uiOverlayTotalPausedUs += pausedUs
                    }
                    uiOverlayPauseStartedNs = 0L
                    uiOverlaySuppressingCapture = false
                }
            }
        }

        fun notifyPlaybackDetected(context: Context) {
            if (!isRecording || !isWaitingForPlayback) return
            if (hasDetectedPlaybackNetwork) return
            hasDetectedPlaybackNetwork = true
            val intent = Intent(context, FocusVideoRecordService::class.java).apply {
                action = ACTION_PLAYBACK_DETECTED
            }
            runCatching { context.startService(intent) }
        }

        fun notifyCleanReady(context: Context) {
            if (!isRecording || !isWaitingForPlayback) return
            hasDetectedPlaybackNetwork = true
            val intent = Intent(context, FocusVideoRecordService::class.java).apply {
                action = ACTION_CLEAN_READY
            }
            runCatching { context.startService(intent) }
        }

        @Volatile
        var startedAtMs: Long = 0L
            private set

        @Volatile
        var outputResolutionLabel: String = ""
            private set

        @Volatile
        var autoStopSilenceLive: Boolean = true

        @Volatile
        var isFinalizing: Boolean = false
            private set

        @Volatile
        var finalizingStageLabel: String = ""
            private set

        @Volatile
        var lastSavedEventMessage: String? = null

        fun elapsedSeconds(): Int {
            if (!isRecording || startedAtMs <= 0L) return 0
            val activePauseUs = if (uiOverlaySuppressingCapture && uiOverlayPauseStartedNs > 0L) {
                ((System.nanoTime() - uiOverlayPauseStartedNs) / 1000L).coerceAtLeast(0L)
            } else {
                0L
            }
            val totalPausedMs = (uiOverlayTotalPausedUs + activePauseUs) / 1000L
            return ((System.currentTimeMillis() - startedAtMs - totalPausedMs) / 1000L).toInt().coerceAtLeast(0)
        }

        fun requestStop(
            context: Context,
            reason: String = "録画を停止して保存しました",
            completedNaturally: Boolean = false
        ) {
            val intent = Intent(context, FocusVideoRecordService::class.java).apply {
                action = ACTION_STOP
                putExtra(EXTRA_STOP_REASON, reason)
                putExtra(EXTRA_COMPLETED_NATURALLY, completedNaturally)
            }
            runCatching { context.startService(intent) }
        }
    }

    private val stopping = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null

    private val muxerLock = Any()
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false
    private var expectAudioTrack = false
    private var lastVideoPtsUs = -1L
    private var lastAudioPtsUs = -1L
    @Volatile
    private var recordingGateOpen = false
    private var wroteFirstKeyframe = false
    private var gateBasePtsUs = -1L
    private var serviceStartedMs = 0L

    private var qualityPreset: String = PRESET_BALANCED
    private var saveTreeUriStr: String = ""
    private var saveDirPath: String = ""
    private var saveFolderLabel: String = "Downloads"
    private var postRecordPrompt: Boolean = false
    private var lastSavedAbsolutePath: String? = null
    private var activeCodecLabel: String = "HEVC"
    private var activeAudioBitrate: Int = 128_000

    private val lumaSampleBuf: ByteBuffer = ByteBuffer.allocateDirect(4 * 4 * 4).order(ByteOrder.nativeOrder())
    private val bottomBarSampleBuf: ByteBuffer = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder())
    @Volatile private var prevBottomBarLuma: Double = -1.0
    @Volatile private var bottomBarStableSinceMs: Long = 0L
    @Volatile private var bottomBarSawChange: Boolean = false
    @Volatile private var lastLumaCheckMs: Long = 0L
    @Volatile private var isCurrentFrameBlack: Boolean = true
    @Volatile private var waitingCenterBaselineLuma: Double = -1.0
    @Volatile private var waitingCenterChangeStreak: Int = 0
    @Volatile private var gateScheduleTriggered: Boolean = false
    @Volatile private var gateOpeningScheduled: Boolean = false
    @Volatile private var firstNonBlackPtsUs: Long = -1L
    @Volatile private var lastNonBlackPtsUs: Long = -1L
    @Volatile private var firstActiveAudioPtsUs: Long = -1L
    @Volatile private var lastActiveAudioPtsUs: Long = -1L
    @Volatile private var stoppedBySilence: Boolean = false
    @Volatile private var stoppedNaturally: Boolean = false

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private var audioThread: Thread? = null
    private var videoDrainThread: Thread? = null
    private var audioDrainThread: Thread? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var glProgram = 0
    private var oesTexId = 0
    private var inputSurfaceTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null
    private var encoderInputSurface: Surface? = null

    private var tempOutputFile: File? = null
    private var recordTitle: String = "LunarVideo"
    private var startTimeNs: Long = 0L
    private var autoStopSilence: Boolean = true
    private var immediateStart: Boolean = false
    private var disableLeadingTrim: Boolean = false
    private var lockVolume: Boolean = false
    private var savedStreamVolume: Int = -1

    private var cropU0 = 0f
    private var cropU1 = 1f
    private var cropVBottom = 0f
    private var cropVTop = 1f
    private var outW = 720
    private var outH = 400

    private val stMatrix = FloatArray(16)
    private lateinit var vertexBuf: FloatBuffer
    private lateinit var texBuf: FloatBuffer
    private var aPosLoc = -1
    private var aTexLoc = -1
    private var uTexMatrixLoc = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CLEAN_READY -> {
                if (isRecording && !recordingGateOpen && !stopping.get()) {
                    gateScheduleTriggered = true
                    // 専用クリーンWebView側で最高画質適用・UI完全消去・0秒シーク完了済み：即座にゲート開放
                    mainHandler.postDelayed({ openRecordingGate() }, 180L)
                }
                return START_NOT_STICKY
            }
            ACTION_PLAYBACK_DETECTED -> {
                if (isRecording && !recordingGateOpen && !stopping.get() && !gateScheduleTriggered &&
                    (System.currentTimeMillis() - serviceStartedMs) >= 700L
                ) {
                    gateScheduleTriggered = true
                    // ストリーム読み込み開始を検知：プレーヤーUIがフェードアウトする約2.8秒後にクリーン録画開始
                    scheduleSmartGateOpen(2800L)
                }
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                val reason = intent.getStringExtra(EXTRA_STOP_REASON) ?: "録画を停止して保存しました"
                stoppedNaturally = intent.getBooleanExtra(EXTRA_COMPLETED_NATURALLY, false)
                stopAndFinalize(reason)
                return START_NOT_STICKY
            }
            ACTION_START -> {
                if (isRecording) {
                    showToast("すでに録画中です")
                    return START_NOT_STICKY
                }
                startRecordingFromIntent(intent)
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (isRecording) {
            stopAndFinalize("録画を終了しました")
        }
        super.onDestroy()
    }

    private fun startRecordingFromIntent(intent: Intent) {
        stopping.set(false)
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val resultData: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA)
        if (resultCode != Activity.RESULT_OK || resultData == null) {
            showToast("画面録画の許可が取得できませんでした")
            stopSelf()
            return
        }

        val screenW = intent.getIntExtra(EXTRA_SCREEN_WIDTH, 1080).coerceAtLeast(320)
        val screenH = intent.getIntExtra(EXTRA_SCREEN_HEIGHT, 1920).coerceAtLeast(320)
        val screenDpi = intent.getIntExtra(EXTRA_SCREEN_DPI, 320).coerceIn(120, 640)
        val cropLeft = intent.getIntExtra(EXTRA_CROP_LEFT, 0).coerceIn(0, screenW - 32)
        val cropTop = intent.getIntExtra(EXTRA_CROP_TOP, 0).coerceIn(0, screenH - 32)
        val cropW = intent.getIntExtra(EXTRA_CROP_WIDTH, screenW).coerceIn(64, screenW - cropLeft)
        val cropH = intent.getIntExtra(EXTRA_CROP_HEIGHT, screenH).coerceIn(64, screenH - cropTop)
        autoStopSilence = intent.getBooleanExtra(EXTRA_AUTO_STOP_SILENCE, true)
        autoStopSilenceLive = autoStopSilence
        immediateStart = intent.getBooleanExtra(EXTRA_IMMEDIATE_START, false)
        disableLeadingTrim = intent.getBooleanExtra(EXTRA_DISABLE_LEADING_TRIM, false)
        val autoHeadsetVol = intent.getBooleanExtra(EXTRA_AUTO_HEADSET_VOL, true)
        lockVolume = intent.getBooleanExtra(EXTRA_LOCK_VOLUME, false)
        savedStreamVolume = -1
        runCatching {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val headsetConnected = isHeadsetOrBluetoothConnected(am)
            if (lockVolume || (autoHeadsetVol && headsetConnected)) {
                savedStreamVolume = curVol
                val targetVol = (maxVol * 0.8f).roundToInt().coerceIn(1, maxVol)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
            } else if (curVol == 0) {
                showToast("⚠️ 端末音量が0のため音声が録音されません。1目盛り以上上げてください")
            }
        }
        recordTitle = sanitizeFullRecordTitle(intent.getStringExtra(EXTRA_TITLE).orEmpty())

        saveTreeUriStr = intent.getStringExtra(EXTRA_SAVE_TREE_URI).orEmpty().trim()
        saveDirPath = intent.getStringExtra(EXTRA_SAVE_DIR_PATH).orEmpty().trim()
        saveFolderLabel = intent.getStringExtra(EXTRA_SAVE_FOLDER_LABEL).orEmpty().trim().ifBlank { "Downloads" }
        postRecordPrompt = intent.getBooleanExtra(EXTRA_POST_RECORD_PROMPT, false)
        lastSavedAbsolutePath = null
        // Clean up any leftover temp files from an earlier interrupted recording
        runCatching {
            cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith("lunar_rec_") && f.name.endsWith(".mp4")) {
                    f.delete()
                }
            }
        }
        qualityPreset = intent.getStringExtra(EXTRA_QUALITY_PRESET)?.trim()?.lowercase(Locale.US)
            ?.takeIf { it == PRESET_HIGH || it == PRESET_BALANCED || it == PRESET_ASMR }
            ?: PRESET_BALANCED
        activeAudioBitrate = when (qualityPreset) {
            PRESET_ASMR -> 192_000
            PRESET_HIGH -> 160_000
            else -> 128_000
        }

        // Compute output dimensions keeping exact video aspect ratio (aligned to 16px)
        val maxDim = when (qualityPreset) {
            PRESET_HIGH -> 1920f
            else -> 1280f
        }
        val scale = if (cropW >= cropH) {
            (maxDim / cropW.toFloat()).coerceAtMost(1f)
        } else {
            (maxDim / cropH.toFloat()).coerceAtMost(1f)
        }
        outW = align16((cropW * scale).roundToInt()).coerceAtLeast(128)
        outH = align16((cropH * scale).roundToInt()).coerceAtLeast(128)

        cropU0 = (cropLeft.toFloat() / screenW.toFloat()).coerceIn(0f, 1f)
        cropU1 = ((cropLeft + cropW).toFloat() / screenW.toFloat()).coerceIn(cropU0 + 0.01f, 1f)
        cropVTop = (1f - (cropTop.toFloat() / screenH.toFloat())).coerceIn(0f, 1f)
        cropVBottom = (1f - ((cropTop + cropH).toFloat() / screenH.toFloat())).coerceIn(0f, cropVTop - 0.01f)

        ensureNotificationChannel()
        val notif = buildNotification("動画領域を録画中 (${outW}×${outH})")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mpm.getMediaProjection(resultCode, resultData)
            if (projection == null) {
                showToast("MediaProjection の開始に失敗しました")
                stopSelf()
                return
            }
            mediaProjection = projection
            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (!stopping.get()) {
                        stopAndFinalize("システムにより録画が終了されました")
                    }
                }
            }, mainHandler)

            val outFile = File(cacheDir, "lunar_rec_${System.currentTimeMillis()}.mp4")
            tempOutputFile = outFile
            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            videoTrackIndex = -1
            audioTrackIndex = -1
            muxerStarted = false
            lastVideoPtsUs = -1L
            lastAudioPtsUs = -1L
            recordingGateOpen = false
            wroteFirstKeyframe = false
            gateBasePtsUs = -1L
            serviceStartedMs = System.currentTimeMillis()
            startTimeNs = System.nanoTime()
            lastLumaCheckMs = 0L
            isCurrentFrameBlack = true
            prevBottomBarLuma = -1.0
            bottomBarStableSinceMs = System.currentTimeMillis()
            bottomBarSawChange = false
            hasDetectedPlaybackAudio = false
        hasDetectedPlaybackNetwork = false
        hasDetectedPlaybackVisual = false
            hasDetectedPlaybackNetwork = false
            hasDetectedPlaybackVisual = false
            waitingCenterBaselineLuma = -1.0
            waitingCenterChangeStreak = 0
            gateScheduleTriggered = false
            gateOpeningScheduled = false
            uiOverlaySuppressingCapture = false
            uiOverlayPauseStartedNs = 0L
            uiOverlayTotalPausedUs = 0L
            uiOverlayWasVisibleAtStop = false
            firstNonBlackPtsUs = -1L
            lastNonBlackPtsUs = -1L
            firstActiveAudioPtsUs = -1L
            lastActiveAudioPtsUs = -1L
            stoppedBySilence = false
            stoppedNaturally = false

            val hasAudioPerm = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            expectAudioTrack = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && hasAudioPerm

            setupVideoEncoder(outW, outH)
            if (expectAudioTrack) {
                val audioOk = setupAudioCaptureAndEncoder(projection)
                if (!audioOk) {
                    expectAudioTrack = false
                }
            }

            startGlPipeline(projection, screenW, screenH, screenDpi)
            startDrainThreads()

            isRecording = true
            isWaitingForPlayback = true
            startedAtMs = 0L
            outputResolutionLabel = "${outW}×${outH} $activeCodecLabel"
            if (immediateStart) {
                // UIゼロ専用プレーヤー／同一オリジン<video>：冒頭無音でも0秒から即録画開始（UI消去描画待ち込み）
                gateScheduleTriggered = true
                mainHandler.postDelayed({ openRecordingGate() }, 450L)
            } else if (!expectAudioTrack) {
                // No audio track: open gate after 1.5s for dialog fade
                gateScheduleTriggered = true
                mainHandler.postDelayed({ openRecordingGate() }, 1500L)
            }
            // ※ 埋め込みiframe時は「ネットワーク動画ストリーム開始」「中央▶ボタン消滅」「音声検知」の
            //   いずれか1つでも再生を確証した瞬間に録画ゲートを開く（一時停止▶のまま誤録画しない）
            // 映像への映り込み防止のため待機中Toastは出さず、通知とフォーカスドックのみで状態を示す
        } catch (t: Throwable) {
            lastSavedEventMessage = "録画開始エラー: ${t.message}"
            showToast("録画開始に失敗しました: ${t.message}")
            cleanupResources(saveFile = false, reason = "")
            stopSelf()
        }
    }

    private fun setupVideoEncoder(width: Int, height: Int) {
        val pixels = width.toDouble() * height.toDouble()
        val fps = when (qualityPreset) {
            PRESET_ASMR -> 20
            else -> 30
        }
        val iFrameSec = when (qualityPreset) {
            PRESET_ASMR -> 6
            PRESET_BALANCED -> 3
            else -> 2
        }
        val hevcBitrate = when (qualityPreset) {
            PRESET_HIGH -> (pixels * 2.2).toLong().coerceIn(1_500_000L, 4_000_000L).toInt()
            PRESET_ASMR -> (pixels * 0.65).toLong().coerceIn(450_000L, 1_000_000L).toInt()
            else -> (pixels * 1.4).toLong().coerceIn(900_000L, 2_200_000L).toInt()
        }
        val avcBitrate = when (qualityPreset) {
            PRESET_HIGH -> (pixels * 4.2).toLong().coerceIn(2_200_000L, 5_500_000L).toInt()
            PRESET_ASMR -> (pixels * 1.3).toLong().coerceIn(800_000L, 1_800_000L).toInt()
            else -> (pixels * 2.6).toLong().coerceIn(1_500_000L, 3_500_000L).toInt()
        }

        fun tryStart(mime: String, bitrate: Int): MediaCodec? = runCatching {
            val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameSec)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            }
            val c = MediaCodec.createEncoderByType(mime)
            try {
                c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (_: Throwable) {
                // Retry without explicit VBR mode if encoder rejects it
                val fallbackFmt = MediaFormat.createVideoFormat(mime, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameSec)
                }
                c.configure(fallbackFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            val surf = c.createInputSurface()
            c.start()
            encoderInputSurface = surf
            c
        }.getOrNull()

        val hevcCodec = tryStart(MediaFormat.MIMETYPE_VIDEO_HEVC, hevcBitrate)
        if (hevcCodec != null) {
            activeCodecLabel = "HEVC"
            videoCodec = hevcCodec
            return
        }

        val avcCodec = tryStart(MediaFormat.MIMETYPE_VIDEO_AVC, avcBitrate)
            ?: throw IllegalStateException("Video encoder initialization failed")
        activeCodecLabel = "H.264"
        videoCodec = avcCodec
    }

    @SuppressLint("MissingPermission")
    private fun setupAudioCaptureAndEncoder(projection: MediaProjection): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return runCatching {
            val sampleRate = 44100
            val channelCount = 2
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channelCount).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, activeAudioBitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            val aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            aCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aCodec.start()
            audioCodec = aCodec

            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)

            val rec = AudioRecord.Builder()
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                aCodec.stop()
                aCodec.release()
                audioCodec = null
                return false
            }
            rec.startRecording()
            audioRecord = rec

            audioThread = Thread({
                val pcm = ByteArray(4096)
                var heardSound = false
                var silentSinceMs = 0L
                var agcGain = 1.0
                while (!stopping.get()) {
                    val read = runCatching { rec.read(pcm, 0, pcm.size) }.getOrDefault(-1)
                    if (read <= 0) {
                        if (stopping.get()) break
                        continue
                    }

                    // Compute raw RMS (for silence auto-stop and smooth AGC)
                    var sumSq = 0.0
                    val samples = read / 2
                    var idx = 0
                    while (idx + 1 < read) {
                        val s = ((pcm[idx + 1].toInt() shl 8) or (pcm[idx].toInt() and 0xFF)).toShort().toDouble()
                        sumSq += s * s
                        idx += 2
                    }
                    val rms = if (samples > 0) sqrt(sumSq / samples) else 0.0

                    val nowMs = System.currentTimeMillis()
                    if (rms > 110.0) {
                        if (!heardSound) {
                            heardSound = true
                            hasDetectedPlaybackAudio = true
                            // Allow 0:00 preroll & player UI/seekbar fade-out; GPU bottom-bar probe confirms UI vanished
                            if (!gateScheduleTriggered) {
                                gateScheduleTriggered = true
                                val delayMs = if (nowMs - serviceStartedMs <= 900L) 2600L else 2800L
                                scheduleSmartGateOpen(delayMs)
                            }
                        }
                        if (recordingGateOpen && wroteFirstKeyframe && gateBasePtsUs >= 0L) {
                            val relUs = ((System.nanoTime() - startTimeNs) / 1000L - gateBasePtsUs).coerceAtLeast(0L)
                            if (firstActiveAudioPtsUs < 0L) firstActiveAudioPtsUs = relUs
                            lastActiveAudioPtsUs = relUs
                        }
                        silentSinceMs = 0L
                    } else if (autoStopSilenceLive && heardSound && recordingGateOpen) {
                        if (silentSinceMs == 0L) {
                            silentSinceMs = nowMs
                        } else if (nowMs - silentSinceMs >= 8000L) {
                            stoppedBySilence = true
                            mainHandler.post {
                                stopAndFinalize("再生終了（無音）を検知して自動保存しました")
                            }
                            break
                        }
                    }

                    // Gentle ASMR-friendly AGC + soft-knee peak limiter (avoids noise pumping & clipping)
                    if (rms > 180.0) {
                        val desiredGain = (4200.0 / rms).coerceIn(0.5, 6.0)
                        val alpha = if (desiredGain < agcGain) 0.25 else 0.04
                        agcGain += (desiredGain - agcGain) * alpha
                    }
                    if (agcGain != 1.0) {
                        var j = 0
                        while (j + 1 < read) {
                            val raw = ((pcm[j + 1].toInt() shl 8) or (pcm[j].toInt() and 0xFF)).toShort().toDouble()
                            var scaled = raw * agcGain
                            if (scaled > 29000.0 || scaled < -29000.0) {
                                scaled = 32000.0 * tanh(scaled / 32000.0)
                            }
                            val clamped = scaled.roundToInt().coerceIn(-32768, 32767)
                            pcm[j] = (clamped and 0xFF).toByte()
                            pcm[j + 1] = ((clamped shr 8) and 0xFF).toByte()
                            j += 2
                        }
                    }

                    val inIdx = runCatching { aCodec.dequeueInputBuffer(10_000L) }.getOrDefault(-1)
                    if (inIdx >= 0) {
                        val inBuf = aCodec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            val toCopy = read.coerceAtMost(inBuf.remaining())
                            inBuf.put(pcm, 0, toCopy)
                            val ptsUs = (System.nanoTime() - startTimeNs) / 1000L
                            aCodec.queueInputBuffer(inIdx, 0, toCopy, ptsUs, 0)
                        }
                    }
                }
                // Signal EOS to audio encoder
                runCatching {
                    val inIdx = aCodec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val ptsUs = (System.nanoTime() - startTimeNs) / 1000L
                        aCodec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    }
                }
            }, "LunarAudioCapture").apply { start() }
            true
        }.getOrDefault(false)
    }

    private fun startGlPipeline(projection: MediaProjection, screenW: Int, screenH: Int, screenDpi: Int) {
        val thread = HandlerThread("LunarGlCropThread").apply { start() }
        glThread = thread
        val h = Handler(thread.looper)
        glHandler = h

        val ready = AtomicBoolean(false)
        var initErr: Throwable? = null
        h.post {
            try {
                initEglAndShaders()
                val st = SurfaceTexture(oesTexId).apply {
                    setDefaultBufferSize(screenW, screenH)
                    setOnFrameAvailableListener({ surfaceTex ->
                        if (stopping.get()) return@setOnFrameAvailableListener
                        runCatching {
                            surfaceTex.updateTexImage()
                            surfaceTex.getTransformMatrix(stMatrix)
                            drawCroppedFrame()
                            val ptsNs = System.nanoTime() - startTimeNs
                            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs)
                            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
                        }
                    }, h)
                }
                inputSurfaceTexture = st
                val surf = Surface(st)
                inputSurface = surf
                virtualDisplay = projection.createVirtualDisplay(
                    "LunarVideoCropRec",
                    screenW,
                    screenH,
                    screenDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    surf,
                    null,
                    h
                )
            } catch (t: Throwable) {
                initErr = t
            } finally {
                ready.set(true)
            }
        }
        val deadline = System.currentTimeMillis() + 5000L
        while (!ready.get() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        initErr?.let { throw it }
    }

    private fun initEglAndShaders() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1, // EGL_RECORDABLE_ANDROID
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, configs.size, numConfigs, 0)
        val config = configs[0] ?: throw IllegalStateException("EGLConfig unavailable")

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)

        val surfAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, encoderInputSurface, surfAttribs, 0)
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)

        val vsCode = """
            attribute vec2 aPos;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """.trimIndent()
        val fsCode = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """.trimIndent()

        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsCode)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsCode)
        glProgram = GLES20.glCreateProgram()
        GLES20.glAttachShader(glProgram, vs)
        GLES20.glAttachShader(glProgram, fs)
        GLES20.glLinkProgram(glProgram)
        aPosLoc = GLES20.glGetAttribLocation(glProgram, "aPos")
        aTexLoc = GLES20.glGetAttribLocation(glProgram, "aTexCoord")
        uTexMatrixLoc = GLES20.glGetUniformLocation(glProgram, "uTexMatrix")

        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        oesTexId = texIds[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val verts = floatArrayOf(
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f
        )
        val uvs = floatArrayOf(
            cropU0, cropVBottom,
            cropU1, cropVBottom,
            cropU0, cropVTop,
            cropU1, cropVTop
        )
        vertexBuf = ByteBuffer.allocateDirect(verts.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(verts)
            position(0)
        }
        texBuf = ByteBuffer.allocateDirect(uvs.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(uvs)
            position(0)
        }
    }

    private fun drawCroppedFrame() {
        GLES20.glViewport(0, 0, outW, outH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(glProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, stMatrix, 0)

        GLES20.glEnableVertexAttribArray(aPosLoc)
        GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuf)
        GLES20.glEnableVertexAttribArray(aTexLoc)
        GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 0, texBuf)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPosLoc)
        GLES20.glDisableVertexAttribArray(aTexLoc)

        // Lightweight 4x4 center luma probe (64 bytes) for black-screen start/end detection
        val nowMs = System.currentTimeMillis()
        val intervalMs = if (!recordingGateOpen) 180L else 500L
        if (nowMs - lastLumaCheckMs >= intervalMs && outW >= 16 && outH >= 16) {
            lastLumaCheckMs = nowMs
            lumaSampleBuf.clear()
            val cx = (outW / 2 - 2).coerceAtLeast(0)
            val cy = (outH / 2 - 2).coerceAtLeast(0)
            GLES20.glReadPixels(cx, cy, 4, 4, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, lumaSampleBuf)
            var sumLuma = 0.0
            for (p in 0 until 16) {
                val base = p * 4
                val r = lumaSampleBuf.get(base).toInt() and 0xFF
                val g = lumaSampleBuf.get(base + 1).toInt() and 0xFF
                val b = lumaSampleBuf.get(base + 2).toInt() and 0xFF
                sumLuma += 0.299 * r + 0.587 * g + 0.114 * b
            }
            val avgLuma = sumLuma / 16.0
            val blackNow = avgLuma < 12.0
            isCurrentFrameBlack = blackNow

            // 再生待機中：ダイアログ消滅後(1400ms以降)に「フレーム間で連続して映像が動いていること」をGPUで検知
            // （一時停止中の静止画やダイアログ消滅時の1回限りの輝度変化を誤検知しない）
            if (!recordingGateOpen && isWaitingForPlayback && (nowMs - serviceStartedMs) >= 1400L) {
                if (waitingCenterBaselineLuma < 0.0) {
                    waitingCenterBaselineLuma = avgLuma
                    waitingCenterChangeStreak = 0
                } else {
                    val frameDelta = abs(avgLuma - waitingCenterBaselineLuma)
                    waitingCenterBaselineLuma = avgLuma
                    if (frameDelta >= 1.8) {
                        waitingCenterChangeStreak++
                        if (waitingCenterChangeStreak >= 3 && !hasDetectedPlaybackVisual) {
                            hasDetectedPlaybackVisual = true
                            if (!gateScheduleTriggered) {
                                gateScheduleTriggered = true
                                mainHandler.post { scheduleSmartGateOpen(1800L) }
                            }
                        }
                    } else {
                        waitingCenterChangeStreak = 0
                    }
                }
            }
            if (!blackNow && recordingGateOpen && wroteFirstKeyframe && gateBasePtsUs >= 0L) {
                val relUs = ((System.nanoTime() - startTimeNs) / 1000L - gateBasePtsUs).coerceAtLeast(0L)
                if (firstNonBlackPtsUs < 0L) firstNonBlackPtsUs = relUs
                lastNonBlackPtsUs = relUs
            }

            // While waiting for clean start, probe bottom 4% strip (where player seekbar renders)
            // Note: in OpenGL ES, y=0 is the BOTTOM edge of the video frame.
            if (!recordingGateOpen && outW >= 32 && outH >= 32) {
                bottomBarSampleBuf.clear()
                val bx = (outW / 2 - 8).coerceAtLeast(0)
                val by = (outH * 0.04f).toInt().coerceIn(2, outH - 2)
                GLES20.glReadPixels(bx, by, 16, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bottomBarSampleBuf)
                var barSum = 0.0
                for (p in 0 until 16) {
                    val bIdx = p * 4
                    val r = bottomBarSampleBuf.get(bIdx).toInt() and 0xFF
                    val g = bottomBarSampleBuf.get(bIdx + 1).toInt() and 0xFF
                    val b = bottomBarSampleBuf.get(bIdx + 2).toInt() and 0xFF
                    barSum += 0.299 * r + 0.587 * g + 0.114 * b
                }
                val barLuma = barSum / 16.0
                if (prevBottomBarLuma < 0.0) {
                    bottomBarStableSinceMs = nowMs
                } else if (abs(barLuma - prevBottomBarLuma) > 3.5) {
                    bottomBarSawChange = true
                    bottomBarStableSinceMs = nowMs
                }
                prevBottomBarLuma = barLuma

                // 無音イントロや静止画に近い動画でも、プレーヤーUIが消えて画面が安定したら即座に録画を開始する
                if (isWaitingForPlayback && !gateScheduleTriggered && !blackNow) {
                    val elapsedWait = nowMs - serviceStartedMs
                    val stableFor = nowMs - bottomBarStableSinceMs
                    val uiFadedAndSettled = bottomBarSawChange && elapsedWait >= 1600L && stableFor >= 850L
                    val alreadyCleanScreen = !bottomBarSawChange && elapsedWait >= 3200L && stableFor >= 1500L
                    if (uiFadedAndSettled || alreadyCleanScreen) {
                        hasDetectedPlaybackVisual = true
                        gateScheduleTriggered = true
                        mainHandler.post { openRecordingGate() }
                    }
                }
            }
        }
    }

    private fun compileShader(type: Int, code: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, code)
        GLES20.glCompileShader(shader)
        return shader
    }

    private fun startDrainThreads() {
        videoDrainThread = Thread({
            drainCodec(videoCodec, isVideo = true)
        }, "LunarVideoDrain").apply { start() }

        if (expectAudioTrack && audioCodec != null) {
            audioDrainThread = Thread({
                drainCodec(audioCodec, isVideo = false)
            }, "LunarAudioDrain").apply { start() }
        }
    }

    private fun drainCodec(codec: MediaCodec?, isVideo: Boolean) {
        if (codec == null) return
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIdx = runCatching { codec.dequeueOutputBuffer(info, 20_000L) }.getOrDefault(-1)
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (stopping.get()) break
                continue
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    val m = muxer ?: return
                    if (isVideo && videoTrackIndex < 0) {
                        videoTrackIndex = m.addTrack(codec.outputFormat)
                    } else if (!isVideo && audioTrackIndex < 0) {
                        audioTrackIndex = m.addTrack(codec.outputFormat)
                    }
                    if (!muxerStarted && videoTrackIndex >= 0 && (!expectAudioTrack || audioTrackIndex >= 0)) {
                        m.start()
                        muxerStarted = true
                    }
                }
            } else if (outIdx >= 0) {
                val outBuf = codec.getOutputBuffer(outIdx)
                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                if (outBuf != null && info.size > 0 && !isConfig) {
                    synchronized(muxerLock) {
                        if (muxerStarted && recordingGateOpen && !uiOverlaySuppressingCapture) {
                            val trackIdx = if (isVideo) videoTrackIndex else audioTrackIndex
                            if (trackIdx >= 0) {
                                if (isVideo && !wroteFirstKeyframe) {
                                    val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                    if (isKey) {
                                        wroteFirstKeyframe = true
                                        gateBasePtsUs = info.presentationTimeUs
                                    }
                                }
                                if (wroteFirstKeyframe) {
                                    val adjPts = (info.presentationTimeUs - gateBasePtsUs - uiOverlayTotalPausedUs).coerceAtLeast(0L)
                                    info.presentationTimeUs = adjPts
                                    if (isVideo) {
                                        if (info.presentationTimeUs <= lastVideoPtsUs) {
                                            info.presentationTimeUs = lastVideoPtsUs + 1000L
                                        }
                                        lastVideoPtsUs = info.presentationTimeUs
                                    } else {
                                        if (info.presentationTimeUs <= lastAudioPtsUs) {
                                            info.presentationTimeUs = lastAudioPtsUs + 1000L
                                        }
                                        lastAudioPtsUs = info.presentationTimeUs
                                    }
                                    outBuf.position(info.offset)
                                    outBuf.limit(info.offset + info.size)
                                    runCatching { muxer?.writeSampleData(trackIdx, outBuf, info) }
                                }
                            }
                        }
                    }
                }
                runCatching { codec.releaseOutputBuffer(outIdx, false) }
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break
                }
            }
        }
    }

    private fun stopAndFinalize(reason: String) {
        if (!stopping.compareAndSet(false, true)) return
        uiOverlayWasVisibleAtStop = uiOverlaySuppressingCapture
        isFinalizing = true
        finalizingStageLabel = "MP4データを確定中..."
        updateProgressNotification("💾 保存処理中... (MP4確定中)")
        Thread({
            try {
                cleanupResources(saveFile = true, reason = reason)
            } finally {
                isFinalizing = false
                finalizingStageLabel = ""
                mainHandler.post {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }, "LunarRecordStopper").start()
    }

    private fun updateProgressNotification(text: String) {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(text))
        }
    }

    private fun cleanupResources(saveFile: Boolean, reason: String) {
        isRecording = false
        isWaitingForPlayback = false
        hasDetectedPlaybackAudio = false
        recordingGateOpen = false
        gateOpeningScheduled = false
        uiOverlaySuppressingCapture = false
        uiOverlayPauseStartedNs = 0L
        uiOverlayTotalPausedUs = 0L
        startedAtMs = 0L
        outputResolutionLabel = ""

        if (savedStreamVolume >= 0) {
            val restoreVol = savedStreamVolume
            savedStreamVolume = -1
            runCatching {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.setStreamVolume(AudioManager.STREAM_MUSIC, restoreVol, 0)
            }
        }

        runCatching { videoCodec?.signalEndOfInputStream() }
        runCatching { audioRecord?.stop() }
        runCatching { audioThread?.join(1500L) }
        runCatching { videoDrainThread?.join(2000L) }
        runCatching { audioDrainThread?.join(2000L) }

        runCatching { virtualDisplay?.release() }
        virtualDisplay = null

        val h = glHandler
        if (h != null) {
            val done = AtomicBoolean(false)
            h.post {
                runCatching { inputSurfaceTexture?.setOnFrameAvailableListener(null) }
                runCatching { inputSurface?.release() }
                runCatching { inputSurfaceTexture?.release() }
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    runCatching {
                        EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                        if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                        if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                        EGL14.eglTerminate(eglDisplay)
                    }
                }
                eglDisplay = EGL14.EGL_NO_DISPLAY
                eglContext = EGL14.EGL_NO_CONTEXT
                eglSurface = EGL14.EGL_NO_SURFACE
                done.set(true)
            }
            val deadline = System.currentTimeMillis() + 1500L
            while (!done.get() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
        }
        runCatching { glThread?.quitSafely() }
        glThread = null
        glHandler = null

        runCatching { encoderInputSurface?.release() }
        encoderInputSurface = null
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { videoCodec?.stop() }
        runCatching { videoCodec?.release() }
        videoCodec = null
        runCatching { audioCodec?.stop() }
        runCatching { audioCodec?.release() }
        audioCodec = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null

        var muxOk = false
        var muxErrorMsg: String? = null
        synchronized(muxerLock) {
            if (muxerStarted) {
                try {
                    muxer?.stop()
                    muxOk = true
                } catch (t: Throwable) {
                    muxErrorMsg = t.message ?: t.javaClass.simpleName
                }
            }
            runCatching { muxer?.release() }
            muxer = null
            muxerStarted = false
        }

        val tmp = tempOutputFile
        tempOutputFile = null
        if (saveFile && muxOk && tmp != null && tmp.exists() && tmp.length() > 1024L) {
            var trimStartUs = 0L
            var trimEndUs = lastVideoPtsUs
            var shouldTrim = false
            var cutTotalSec = 0.0

            val totalDurUs = lastVideoPtsUs
            if (totalDurUs > 2_500_000L) {
                val firstContentUs = when {
                    expectAudioTrack && firstActiveAudioPtsUs >= 0L && firstNonBlackPtsUs >= 0L ->
                        minOf(firstActiveAudioPtsUs, firstNonBlackPtsUs)
                    firstNonBlackPtsUs >= 0L -> firstNonBlackPtsUs
                    expectAudioTrack && firstActiveAudioPtsUs >= 0L -> firstActiveAudioPtsUs
                    else -> 0L
                }
                if (!disableLeadingTrim && firstContentUs > 800_000L) {
                    trimStartUs = (firstContentUs - 200_000L).coerceAtLeast(0L)
                }

                if (stoppedBySilence && expectAudioTrack && lastActiveAudioPtsUs > 0L) {
                    // 無音8秒による自動停止時のみ、末尾の無音区間を無劣化カット
                    trimEndUs = (lastActiveAudioPtsUs + 350_000L).coerceAtMost(totalDurUs)
                } else if (lastNonBlackPtsUs > 0L && (totalDurUs - lastNonBlackPtsUs) > 1_500_000L) {
                    // 手動停止時は、映像自体が黒画面になった末尾区間のみカット（静かな通常シーンは切らない）
                    val contentEnd = if (expectAudioTrack && lastActiveAudioPtsUs > 0L) {
                        maxOf(lastActiveAudioPtsUs, lastNonBlackPtsUs)
                    } else {
                        lastNonBlackPtsUs
                    }
                    trimEndUs = (contentEnd + 350_000L).coerceAtMost(totalDurUs)
                }

                if (uiOverlayWasVisibleAtStop && trimEndUs > 1_800_000L) {
                    trimEndUs = (trimEndUs - 250_000L).coerceAtLeast(trimStartUs + 1_000_000L)
                }
                val cutStartUs = trimStartUs
                val cutEndUs = (totalDurUs - trimEndUs).coerceAtLeast(0L)
                if ((cutStartUs > 500_000L || cutEndUs > 1_000_000L) && (trimEndUs - trimStartUs) > 1_500_000L) {
                    shouldTrim = true
                    cutTotalSec = (cutStartUs + cutEndUs) / 1_000_000.0
                }
            }

            // 1. 高速ダイレクト書き出し（API 26+: 無劣化カット結果を最終保存先へ直接出力して2重コピーを削減）
            var savedPath: String? = null
            var exportedTrimmed = false
            var exportedBytes = tmp.length()
            var lastExportError: String? = null

            if (shouldTrim && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                finalizingStageLabel = "無劣化カット＆直接保存中..."
                updateProgressNotification("💾 無劣化カットしながら保存中...")
                val directRes = exportTrimmedDirectly(tmp, trimStartUs, trimEndUs)
                if (directRes != null) {
                    savedPath = directRes.first
                    exportedBytes = directRes.second.takeIf { it > 1024L } ?: tmp.length()
                    exportedTrimmed = true
                }
            }

            // 2. フォールバック（直接書き出し非対応SAFやトリム不要時：大容量512KBバッファで高速コピー）
            if (savedPath == null) {
                var fileToExport = tmp
                var trimmedFile: File? = null
                if (shouldTrim) {
                    // 空き容量が元ファイルの1.25倍以上ある場合のみキャッシュ内トリミングを実行
                    val freeBytes = runCatching { cacheDir.usableSpace }.getOrDefault(0L)
                    if (freeBytes > (tmp.length() * 1.25).toLong()) {
                        finalizingStageLabel = "無音・黒画面を無劣化カット中..."
                        updateProgressNotification("💾 無音・黒画面を無劣化カット中...")
                        val candidate = File(cacheDir, "lunar_rec_trim_${System.currentTimeMillis()}.mp4")
                        if (trimMp4Lossless(tmp, candidate, trimStartUs, trimEndUs)) {
                            trimmedFile = candidate
                            fileToExport = candidate
                            exportedTrimmed = true
                        } else {
                            runCatching { candidate.delete() }
                        }
                    }
                }
                finalizingStageLabel = "保存先へ高速書き出し中..."
                updateProgressNotification("💾 保存先へ書き出し中...")
                val exportRes = exportToSaveDestination(fileToExport)
                savedPath = exportRes.first
                lastExportError = exportRes.second
                exportedBytes = fileToExport.length()
                if (savedPath != null) {
                    runCatching { trimmedFile?.delete() }
                } else {
                    // 保存失敗時は中間トリムのみ消し、元ファイルは絶対に消さず退避する
                    runCatching { trimmedFile?.delete() }
                }
            }

            if (savedPath != null) {
                // 保存成功を確認してから元の一時ファイルを削除
                runCatching { tmp.delete() }
                val sizeMb = exportedBytes.toDouble() / (1024.0 * 1024.0)
                val trimNote = if (exportedTrimmed && cutTotalSec > 0.0) {
                    String.format(Locale.US, " / 無音・黒画面 %.1f秒を無劣化カット", cutTotalSec)
                } else ""
                val infoLine = String.format(Locale.US, "%s %.1fMB%s", activeCodecLabel, sizeMb, trimNote)
                val msg = "$reason\n($infoLine)\n保存先: $savedPath"
                lastSavedEventMessage = msg
                val savedFileName = savedPath.substringAfterLast('/')
                val naturalComplete = stoppedNaturally || stoppedBySilence
                runCatching { onRecordingSaved?.invoke(savedFileName, naturalComplete) }
                val absPath = lastSavedAbsolutePath
                if (postRecordPrompt && !absPath.isNullOrBlank() && File(absPath).exists()) {
                    postQuickRecordCompletedNotification(absPath, saveFolderLabel)
                    val overlayHook = onQuickRecordCompleted
                    if (overlayHook != null) {
                        runCatching { overlayHook.invoke(absPath, saveFolderLabel) }
                    } else {
                        mainHandler.post {
                            runCatching {
                                startActivity(
                                    QuickRecordFinishedActivity.createIntent(
                                        applicationContext,
                                        absPath,
                                        saveFolderLabel
                                    )
                                )
                            }
                        }
                    }
                } else {
                    showToast(msg)
                }
            } else {
                // データ消失防止：保存に失敗したらアプリ内の保護フォルダへ退避
                val rescued = rescueUnsavedRecording(tmp)
                val errDetail = lastExportError?.let { " ($it)" }.orEmpty()
                val msg = if (rescued != null) {
                    "保存先への書き出しに失敗しました$errDetail\n元データはアプリ内に保護済み: ${rescued.name}"
                } else {
                    "録画ファイルの保存に失敗しました$errDetail"
                }
                lastSavedEventMessage = msg
                showToast(msg)
            }
        } else {
            val hasBigTmp = tmp != null && tmp.exists() && tmp.length() > 100_000L
            if (saveFile && hasBigTmp && tmp != null) {
                val rescued = rescueUnsavedRecording(tmp)
                val errText = muxErrorMsg?.let { " ($it)" }.orEmpty()
                val msg = if (rescued != null) {
                    "MP4の確定時にエラーが発生しました$errText\n元データを保護済み: ${rescued.name}"
                } else {
                    "MP4の確定に失敗しました$errText"
                }
                lastSavedEventMessage = msg
                showToast(msg)
            } else {
                runCatching { tmp?.delete() }
                if (saveFile) {
                    val errText = muxErrorMsg?.let { " ($it)" }.orEmpty()
                    lastSavedEventMessage = "録画データが短すぎるため保存されませんでした$errText"
                    showToast(lastSavedEventMessage!!)
                }
            }
        }
    }

    private fun rescueUnsavedRecording(srcFile: File): File? {
        return runCatching {
            val dir = File(filesDir, "unsaved_recordings").apply { if (!exists()) mkdirs() }
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val dst = File(dir, "${recordTitle}_${ts}_rescue.mp4")
            if (srcFile.renameTo(dst)) dst else {
                FileInputStream(srcFile).use { input ->
                    FileOutputStream(dst).use { out ->
                        copyStreamFast(input, out, srcFile.length(), "保護退避中")
                    }
                }
                runCatching { srcFile.delete() }
                dst
            }
        }.getOrNull()
    }

    private fun copyStreamFast(
        input: java.io.InputStream,
        out: java.io.OutputStream,
        totalBytes: Long,
        stagePrefix: String
    ) {
        val buf = ByteArray(512 * 1024)
        var copied = 0L
        var lastReportMs = 0L
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
            copied += n
            val now = System.currentTimeMillis()
            if (totalBytes > 0L && now - lastReportMs >= 1200L) {
                lastReportMs = now
                val pct = ((copied * 100L) / totalBytes).toInt().coerceIn(0, 99)
                finalizingStageLabel = "$stagePrefix ${pct}%"
                updateProgressNotification("💾 $stagePrefix (${pct}%)")
            }
        }
        out.flush()
    }

    private fun exportTrimmedDirectly(
        srcFile: File,
        startUs: Long,
        endUs: Long
    ): Pair<String, Long>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "${recordTitle}_$ts.mp4"

        // 0. 直接パス指定フォルダ（ビジュアル保存先など）へ無劣化トリム書き出しを試行
        if (saveDirPath.isNotEmpty()) {
            val okDir = runCatching {
                val dir = File(saveDirPath).apply { if (!exists()) mkdirs() }
                if (!dir.isDirectory || !dir.canWrite()) return@runCatching null
                val dst = File(dir, fileName)
                if (!trimMp4Lossless(srcFile, dst, startUs, endUs)) {
                    runCatching { dst.delete() }
                    return@runCatching null
                }
                runCatching {
                    MediaScannerConnection.scanFile(
                        applicationContext,
                        arrayOf(dst.absolutePath),
                        arrayOf("video/mp4"),
                        null
                    )
                }
                lastSavedAbsolutePath = dst.absolutePath
                "$saveFolderLabel/$fileName" to dst.length()
            }.getOrNull()
            if (okDir != null) {
                return okDir
            }
        }

        // 1. カスタムSAFフォルダへ直接無劣化トリム書き出しを試行
        val treeStr = saveTreeUriStr
        if (treeStr.isNotEmpty()) {
            var createdUri: Uri? = null
            val okCustom = runCatching {
                val treeUri = Uri.parse(treeStr)
                val parentDocId = DocumentsContract.getTreeDocumentId(treeUri)
                val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
                createdUri = DocumentsContract.createDocument(
                    contentResolver,
                    parentDocUri,
                    "video/mp4",
                    fileName
                ) ?: return@runCatching null
                val uri = createdUri!!
                val pfd = contentResolver.openFileDescriptor(uri, "rw") ?: return@runCatching null
                pfd.use { fdHolder ->
                    val trimmed = trimMp4LosslessToFd(srcFile, fdHolder.fileDescriptor, startUs, endUs)
                    if (!trimmed) return@runCatching null
                    val outSize = runCatching { fdHolder.statSize }.getOrDefault(-1L)
                    "$saveFolderLabel/$fileName" to outSize
                }
            }.getOrNull()
            if (okCustom != null) {
                return okCustom
            } else if (createdUri != null) {
                runCatching { DocumentsContract.deleteDocument(contentResolver, createdUri!!) }
            }
        }

        // 2. Downloads (MediaStore) へ直接無劣化トリム書き出し
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var insertedUri: Uri? = null
            val okDl = runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                insertedUri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return@runCatching null
                val uri = insertedUri!!
                val pfd = contentResolver.openFileDescriptor(uri, "rw") ?: return@runCatching null
                val outSize = pfd.use { fdHolder ->
                    val trimmed = trimMp4LosslessToFd(srcFile, fdHolder.fileDescriptor, startUs, endUs)
                    if (!trimmed) return@runCatching null
                    runCatching { fdHolder.statSize }.getOrDefault(-1L)
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                "Downloads/$fileName" to outSize
            }.getOrNull()
            if (okDl != null) {
                return okDl
            } else if (insertedUri != null) {
                runCatching { contentResolver.delete(insertedUri!!, null, null) }
            }
        }
        return null
    }

    private fun exportToSaveDestination(srcFile: File): Pair<String?, String?> {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "${recordTitle}_$ts.mp4"
        var customErr: String? = null
        if (saveDirPath.isNotEmpty()) {
            val savedDir = try {
                val dir = File(saveDirPath).apply { if (!exists()) mkdirs() }
                if (dir.isDirectory && dir.canWrite()) {
                    val dst = File(dir, fileName)
                    FileInputStream(srcFile).use { input ->
                        FileOutputStream(dst).use { out ->
                            copyStreamFast(input, out, srcFile.length(), "ビジュアル保存先へ書き出し中")
                        }
                    }
                    runCatching {
                        MediaScannerConnection.scanFile(
                            applicationContext,
                            arrayOf(dst.absolutePath),
                            arrayOf("video/mp4"),
                            null
                        )
                    }
                    lastSavedAbsolutePath = dst.absolutePath
                    "$saveFolderLabel/$fileName"
                } else {
                    val appRecDir = getExternalFilesDir("recordings")?.apply { if (!exists()) mkdirs() }
                    if (appRecDir != null && appRecDir.canWrite()) {
                        val dst = File(appRecDir, fileName)
                        FileInputStream(srcFile).use { input ->
                            FileOutputStream(dst).use { out ->
                                copyStreamFast(input, out, srcFile.length(), "録画フォルダへ書き出し中")
                            }
                        }
                        lastSavedAbsolutePath = dst.absolutePath
                        "App/recordings/$fileName"
                    } else {
                        customErr = "saveDir not writable"
                        null
                    }
                }
            } catch (t: Throwable) {
                customErr = t.message ?: t.javaClass.simpleName
                null
            }
            if (savedDir != null) {
                return savedDir to null
            }
        }
                val treeStr = saveTreeUriStr
        if (treeStr.isNotEmpty()) {
            var createdUri: Uri? = null
            val savedCustom = try {
                val treeUri = Uri.parse(treeStr)
                val parentDocId = DocumentsContract.getTreeDocumentId(treeUri)
                val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
                createdUri = DocumentsContract.createDocument(
                    contentResolver,
                    parentDocUri,
                    "video/mp4",
                    fileName
                )
                if (createdUri != null) {
                    val outStream = contentResolver.openOutputStream(createdUri!!)
                    if (outStream != null) {
                        outStream.use { out ->
                            FileInputStream(srcFile).use { input ->
                                copyStreamFast(input, out, srcFile.length(), "保存先へ書き出し中")
                            }
                        }
                        "$saveFolderLabel/$fileName"
                    } else {
                        customErr = "openOutputStream null"
                        null
                    }
                } else {
                    customErr = "createDocument null"
                    null
                }
            } catch (t: Throwable) {
                customErr = t.message ?: t.javaClass.simpleName
                if (createdUri != null) {
                    runCatching { DocumentsContract.deleteDocument(contentResolver, createdUri!!) }
                }
                null
            }
            if (savedCustom != null) {
                return savedCustom to null
            }
        }
        val (fallbackName, dlErr) = exportToDownloads(srcFile)
        return if (fallbackName != null) {
            "Downloads/$fallbackName" to null
        } else {
            null to (dlErr ?: customErr)
        }
    }

    private fun exportToDownloads(srcFile: File): Pair<String?, String?> {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "${recordTitle}_$ts.mp4"
        var insertedUri: Uri? = null
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                insertedUri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                val uri = insertedUri ?: return null to "MediaStore insert failed"
                val outStream = contentResolver.openOutputStream(uri)
                    ?: throw IllegalStateException("MediaStore openOutputStream null")
                outStream.use { out ->
                    FileInputStream(srcFile).use { input ->
                        copyStreamFast(input, out, srcFile.length(), "Downloadsへ書き出し中")
                    }
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                fileName to null
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (!dir.exists()) dir.mkdirs()
                val dst = File(dir, fileName)
                FileInputStream(srcFile).use { input ->
                    FileOutputStream(dst).use { out ->
                        copyStreamFast(input, out, srcFile.length(), "Downloadsへ書き出し中")
                    }
                }
                fileName to null
            }
        } catch (t: Throwable) {
            if (insertedUri != null) {
                runCatching { contentResolver.delete(insertedUri!!, null, null) }
            }
            null to (t.message ?: t.javaClass.simpleName)
        }
    }

    private fun scheduleSmartGateOpen(initialDelayMs: Long) {
        val maxWaitDeadlineMs = System.currentTimeMillis() + initialDelayMs + 2_800L
        // 再生開始直前の静止UIを「安定済み」と誤判定しないよう、待機開始時点で基準をリセット
        bottomBarStableSinceMs = System.currentTimeMillis() + initialDelayMs
        fun checkAndOpen() {
            if (stopping.get() || recordingGateOpen || !isRecording) return
            val now = System.currentTimeMillis()
            val bottomBarSettled = (now - bottomBarStableSinceMs) >= 750L
            if ((isCurrentFrameBlack || !bottomBarSettled) && now < maxWaitDeadlineMs) {
                mainHandler.postDelayed({ checkAndOpen() }, 150L)
            } else {
                openRecordingGate()
            }
        }
        mainHandler.postDelayed({ checkAndOpen() }, initialDelayMs)
    }

    /**
     * 再エンコードなし（無劣化・高速）で先頭／末尾の無音・黒画面区間をカットして新MP4を生成する。
     */
    private fun trimMp4LosslessToFd(
        srcFile: File,
        dstFd: java.io.FileDescriptor,
        startUs: Long,
        endUs: Long
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return runTrimMp4Lossless(srcFile, startUs, endUs) {
            MediaMuxer(dstFd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        }
    }

    private fun trimMp4Lossless(srcFile: File, dstFile: File, startUs: Long, endUs: Long): Boolean {
        val ok = runTrimMp4Lossless(srcFile, startUs, endUs) {
            MediaMuxer(dstFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        }
        return ok && dstFile.exists() && dstFile.length() > 1024L
    }

    private fun runTrimMp4Lossless(
        srcFile: File,
        startUs: Long,
        endUs: Long,
        muxerFactory: () -> MediaMuxer
    ): Boolean {
        val extractor = MediaExtractor()
        var outMuxer: MediaMuxer? = null
        var muxStarted = false
        var muxStoppedOk = false
        val spanUs = (endUs - startUs).coerceAtLeast(1L)
        return try {
            extractor.setDataSource(srcFile.absolutePath)
            var srcVideoTrack = -1
            var srcAudioTrack = -1
            var dstVideoTrack = -1
            var dstAudioTrack = -1

            outMuxer = muxerFactory()
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") && srcVideoTrack < 0) {
                    srcVideoTrack = i
                    dstVideoTrack = outMuxer.addTrack(fmt)
                } else if (mime.startsWith("audio/") && srcAudioTrack < 0) {
                    srcAudioTrack = i
                    dstAudioTrack = outMuxer.addTrack(fmt)
                }
            }
            if (srcVideoTrack < 0 || dstVideoTrack < 0) return false

            outMuxer.start()
            muxStarted = true

            // 4MB buffer so high-detail 1080p HEVC keyframes never overflow
            val buf = ByteBuffer.allocateDirect(4 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var lastProgressMs = 0L

            // 1. Video track (seek to keyframe <= startUs so trimmed MP4 starts cleanly on an I-frame)
            extractor.selectTrack(srcVideoTrack)
            extractor.seekTo(startUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var actualStartUs = -1L
            var lastV = -1L
            while (true) {
                val sampleSize = extractor.readSampleData(buf, 0)
                if (sampleSize < 0) break
                val pts = extractor.sampleTime
                if (pts < 0L) break
                if (pts > endUs) break
                if (actualStartUs < 0L) actualStartUs = pts
                var outPts = (pts - actualStartUs).coerceAtLeast(0L)
                if (outPts <= lastV) outPts = lastV + 1000L
                lastV = outPts
                val sampleFlags = extractor.sampleFlags
                var muxFlags = 0
                if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    muxFlags = muxFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                }
                info.set(0, sampleSize, outPts, muxFlags)
                outMuxer.writeSampleData(dstVideoTrack, buf, info)
                val now = System.currentTimeMillis()
                if (now - lastProgressMs >= 1200L) {
                    lastProgressMs = now
                    val pct = (((pts - startUs).coerceAtLeast(0L) * 75L) / spanUs).toInt().coerceIn(0, 75)
                    finalizingStageLabel = "無劣化カット＆保存中 ${pct}%"
                    updateProgressNotification("💾 無劣化カット＆保存中 (${pct}%)")
                }
                extractor.advance()
            }
            extractor.unselectTrack(srcVideoTrack)
            if (actualStartUs < 0L) return false

            // 2. Audio track (shifted by the exact same actualStartUs to preserve 100% A/V sync)
            if (srcAudioTrack >= 0 && dstAudioTrack >= 0) {
                extractor.selectTrack(srcAudioTrack)
                extractor.seekTo(actualStartUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                var lastA = -1L
                while (true) {
                    val sampleSize = extractor.readSampleData(buf, 0)
                    if (sampleSize < 0) break
                    val pts = extractor.sampleTime
                    if (pts < 0L) break
                    if (pts < actualStartUs) {
                        extractor.advance()
                        continue
                    }
                    if (pts > endUs) break
                    var outPts = (pts - actualStartUs).coerceAtLeast(0L)
                    if (outPts <= lastA) outPts = lastA + 1000L
                    lastA = outPts
                    info.set(0, sampleSize, outPts, 0)
                    outMuxer.writeSampleData(dstAudioTrack, buf, info)
                    val now = System.currentTimeMillis()
                    if (now - lastProgressMs >= 1200L) {
                        lastProgressMs = now
                        val pct = 75 + (((pts - actualStartUs).coerceAtLeast(0L) * 24L) / spanUs).toInt().coerceIn(0, 24)
                        finalizingStageLabel = "無劣化カット＆保存中 ${pct}%"
                        updateProgressNotification("💾 無劣化カット＆保存中 (${pct}%)")
                    }
                    extractor.advance()
                }
                extractor.unselectTrack(srcAudioTrack)
            }

            if (muxStarted) {
                outMuxer.stop()
                muxStoppedOk = true
                muxStarted = false
            }
            true
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { extractor.release() }
            if (muxStarted) {
                runCatching { outMuxer?.stop() }
            }
            runCatching { outMuxer?.release() }
        } && muxStoppedOk
    }

    private fun openRecordingGate() {
        if (stopping.get() || recordingGateOpen || gateOpeningScheduled || !isRecording) return
        gateOpeningScheduled = true
        // 録画フレーム取得開始の直前に Activity 側ドック（赤停止バー等）を即座に非表示化させる
        runCatching { onRecordingGateOpening?.invoke() }
        // SurfaceFlinger の再描画完了（約8フレーム分）を待ってからゲートを開き、UI映り込みを物理的に0にする
        mainHandler.postDelayed({
            if (stopping.get() || recordingGateOpen || !isRecording) return@postDelayed
            recordingGateOpen = true
            isWaitingForPlayback = false
            startedAtMs = System.currentTimeMillis()
            runCatching {
                val params = Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                }
                videoCodec?.setParameters(params)
            }
            // 映像へのToast映り込みを物理的にゼロにするため、画面表示は行わず短いバイブ＋通知更新のみ行う
            vibrateSubtle(40L)
            runCatching {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIF_ID, buildNotification("🔴 クリーン録画中 (${outW}×${outH} $activeCodecLabel)"))
            }
        }, 140L)
    }

    private fun sanitizeFullRecordTitle(raw: String): String {
        val cleaned = raw
            .replace(Regex("""[\\/:*?"<>|\r\n]+"""), "_")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trimEnd('.', ' ')
        if (cleaned.isBlank()) return "LunarVideo"
        // Android / SAF ファイル名上限(255 UTF-8 bytes)からタイムスタンプ拡張子分(_yyyyMMdd_HHmmss.mp4 = 20 bytes)を除き
        // 安全マージンを残した 220 UTF-8 bytes まで動画タイトルを丸ごと保存する
        val maxBytes = 220
        if (cleaned.toByteArray(Charsets.UTF_8).size <= maxBytes) return cleaned
        val sb = StringBuilder()
        var used = 0
        var i = 0
        while (i < cleaned.length) {
            val cp = cleaned.codePointAt(i)
            val chStr = String(Character.toChars(cp))
            val chBytes = chStr.toByteArray(Charsets.UTF_8).size
            if (used + chBytes > maxBytes) break
            sb.append(chStr)
            used += chBytes
            i += Character.charCount(cp)
        }
        return sb.toString().trim().trimEnd('.', ' ').ifBlank { "LunarVideo" }
    }

    private fun vibrateSubtle(durationMs: Long) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(
                    VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v?.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    v?.vibrate(durationMs)
                }
            }
        }
    }

    private fun isHeadsetOrBluetoothConnected(am: AudioManager): Boolean {
        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.any { d ->
            when (d.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_USB_HEADSET -> true
                else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    d.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
        }
    }

    private fun align16(v: Int): Int = ((v + 8) / 16) * 16

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Lunar 動画領域録画",
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
        }
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = Intent(this, FocusVideoRecordService::class.java).apply {
            action = ACTION_STOP
            putExtra(EXTRA_STOP_REASON, "通知から録画を停止して保存しました")
        }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(if (saveDirPath.isNotEmpty()) "LunarTerminal 画面録画中" else "Lunar Browser 動画録画中")
            .setContentText(text)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "録画停止して保存", stopPi)
            .build()
    }

    private fun showToast(msg: String) {
        mainHandler.post {
            Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun postQuickRecordCompletedNotification(filePath: String, folderLabel: String) {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channelId = "lunar_quick_record_done"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    channelId,
                    "画面録画の完了",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "録画完了後に編集やGemini転送をすぐ行うための通知"
                }
                nm.createNotificationChannel(ch)
            }
            val editIntent = StorageExplorerActivity.createIntent(
                context = applicationContext,
                initialFilePath = filePath,
                autoOpenEditor = true
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val editPi = PendingIntent.getActivity(
                applicationContext,
                9101,
                editIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val geminiIntent = QuickRecordFinishedActivity.createIntent(
                context = applicationContext,
                filePath = filePath,
                displayLabel = folderLabel,
                directGemini = true
            )
            val geminiPi = PendingIntent.getActivity(
                applicationContext,
                9102,
                geminiIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val fileName = File(filePath).name
            val notif = NotificationCompat.Builder(applicationContext, channelId)
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setContentTitle("録画が完了しました")
                .setContentText("$fileName ($folderLabel)")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(editPi)
                .addAction(android.R.drawable.ic_menu_edit, "編集する", editPi)
                .addAction(android.R.drawable.ic_menu_share, "Geminiへ送る", geminiPi)
                .build()
            nm.notify(9100, notif)
        }
    }
}
