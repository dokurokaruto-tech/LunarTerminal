package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * 簡易動画編集エンジン（安定化・キャンセル対応版）：
 * - アスペクト比が「元のまま (original)」の場合：MediaExtractor + MediaMuxer による高速・無劣化トリム
 * - アスペクト比を変更する場合：MediaCodec デコード → 専用 HandlerThread 付き OpenGL ES クロップ描画
 *   → MediaCodec H.264 エンコード + 互換音声トラックの無劣化パススルー
 */
object LunarVideoEditorEngine {

    data class EditResult(
        val outputFile: File,
        val width: Int,
        val height: Int,
        val durationMs: Long,
        val wasLosslessTrim: Boolean,
        val audioDropped: Boolean = false
    )

    fun processVideo(
        context: Context,
        inputFile: File,
        startMs: Long,
        endMs: Long,
        aspectRatio: String,
        offsetRatio: Float, // -1.0f .. 1.0f (0.0f = center)
        overwrite: Boolean,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: (percent: Int, label: String) -> Unit
    ): EditResult {
        if (!inputFile.exists() || !inputFile.isFile) {
            throw IOException("元動画ファイルが見つかりません")
        }

        val meta = readVideoMetadata(inputFile)
        val totalDurationMs = meta.durationMs.coerceAtLeast(100L)
        val safeStartMs = startMs.coerceIn(0L, (totalDurationMs - 200L).coerceAtLeast(0L))
        val safeEndMs = (if (endMs <= 0L) totalDurationMs else endMs)
            .coerceIn((safeStartMs + 200L).coerceAtMost(totalDurationMs), totalDurationMs)
        val startUs = safeStartMs * 1000L
        val endUs = safeEndMs * 1000L
        val clipDurationMs = (safeEndMs - safeStartMs).coerceAtLeast(100L)

        val targetRatio = parseAspectRatio(aspectRatio)
        val parentDir = inputFile.parentFile ?: PersistentStorageResolver.visualRecordingsDir(context)
        if (!parentDir.exists()) parentDir.mkdirs()

        val baseName = inputFile.nameWithoutExtension
            .replace(Regex("_edit_\\d+$"), "")
        val ts = SimpleDateFormat("HHmmss", Locale.US).format(Date())
        val finalTargetFile = if (overwrite) {
            inputFile
        } else {
            val ratioSuffix = if (targetRatio != null) {
                "_" + aspectRatio.replace(":", "x")
            } else ""
            File(parentDir, "${baseName}${ratioSuffix}_edit_${ts}.mp4")
        }
        val tempOutFile = File(parentDir, ".lunar_edit_tmp_${System.currentTimeMillis()}.mp4")

        try {
            val outW: Int
            val outH: Int
            val lossless: Boolean
            var audioDropped = false

            if (targetRatio == null) {
                onProgress(10, "無劣化トリムを実行中...")
                trimLossless(inputFile, tempOutFile, startUs, endUs, meta.rotation, cancelFlag) { pct ->
                    onProgress(10 + (pct * 0.85f).toInt(), "無劣化トリム中... ${pct}%")
                }
                outW = meta.displayWidth
                outH = meta.displayHeight
                lossless = true
            } else {
                val (w, h) = computeOutputDimensions(meta.displayWidth, meta.displayHeight, targetRatio)
                outW = w
                outH = h
                lossless = false
                audioDropped = transcodeWithCrop(
                    inputFile = inputFile,
                    outputFile = tempOutFile,
                    startUs = startUs,
                    endUs = endUs,
                    srcDisplayW = meta.displayWidth,
                    srcDisplayH = meta.displayHeight,
                    srcRotation = meta.rotation,
                    outW = outW,
                    outH = outH,
                    targetRatio = targetRatio,
                    offsetRatio = offsetRatio.coerceIn(-1f, 1f),
                    cancelFlag = cancelFlag,
                    onProgress = onProgress
                )
            }

            if (cancelFlag.get()) {
                throw CancellationException("書き出しをキャンセルしました")
            }
            if (!tempOutFile.exists() || tempOutFile.length() < 1024L) {
                throw IOException("書き出しファイルが正常に生成されませんでした")
            }

            onProgress(97, "保存先へ反映中...")
            if (overwrite) {
                val backup = File(parentDir, ".lunar_backup_${System.currentTimeMillis()}.mp4")
                if (inputFile.renameTo(backup)) {
                    if (tempOutFile.renameTo(finalTargetFile)) {
                        runCatching { backup.delete() }
                    } else {
                        runCatching { backup.renameTo(inputFile) }
                        throw IOException("上書き保存に失敗しました")
                    }
                } else {
                    tempOutFile.copyTo(finalTargetFile, overwrite = true)
                    runCatching { tempOutFile.delete() }
                }
            } else {
                if (!tempOutFile.renameTo(finalTargetFile)) {
                    tempOutFile.copyTo(finalTargetFile, overwrite = true)
                    runCatching { tempOutFile.delete() }
                }
            }

            runCatching {
                MediaScannerConnection.scanFile(
                    context.applicationContext,
                    arrayOf(finalTargetFile.absolutePath),
                    arrayOf("video/mp4"),
                    null
                )
            }

            onProgress(100, "書き出し完了")
            return EditResult(
                outputFile = finalTargetFile,
                width = outW,
                height = outH,
                durationMs = clipDurationMs,
                wasLosslessTrim = lossless,
                audioDropped = audioDropped
            )
        } catch (t: Throwable) {
            runCatching { tempOutFile.delete() }
            throw t
        }
    }

    private data class VideoMeta(
        val rawWidth: Int,
        val rawHeight: Int,
        val rotation: Int,
        val durationMs: Long
    ) {
        val displayWidth: Int get() = if (rotation == 90 || rotation == 270) rawHeight else rawWidth
        val displayHeight: Int get() = if (rotation == 90 || rotation == 270) rawWidth else rawHeight
    }

    private fun readVideoMetadata(file: File): VideoMeta {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 720
            val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 1280
            val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 1000L
            VideoMeta(w.coerceAtLeast(64), h.coerceAtLeast(64), ((rot % 360) + 360) % 360, dur.coerceAtLeast(100L))
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun parseAspectRatio(raw: String): Float? {
        return when (raw.trim().lowercase(Locale.US)) {
            "", "original", "orig", "none" -> null
            "16:9" -> 16f / 9f
            "9:16" -> 9f / 16f
            "1:1" -> 1f
            "4:3" -> 4f / 3f
            "3:4" -> 3f / 4f
            "4:5" -> 4f / 5f
            "21:9" -> 21f / 9f
            else -> {
                val parts = raw.split(":")
                if (parts.size == 2) {
                    val a = parts[0].toFloatOrNull()
                    val b = parts[1].toFloatOrNull()
                    if (a != null && b != null && a > 0f && b > 0f) a / b else null
                } else null
            }
        }
    }

    private fun computeOutputDimensions(srcW: Int, srcH: Int, targetRatio: Float): Pair<Int, Int> {
        val srcRatio = srcW.toFloat() / srcH.toFloat()
        var cropW: Float
        var cropH: Float
        if (srcRatio > targetRatio) {
            cropH = srcH.toFloat()
            cropW = cropH * targetRatio
        } else {
            cropW = srcW.toFloat()
            cropH = cropW / targetRatio
        }

        val maxEdge = 1280f
        val longEdge = maxOf(cropW, cropH)
        if (longEdge > maxEdge) {
            val scale = maxEdge / longEdge
            cropW *= scale
            cropH *= scale
        }
        val outW = ((cropW / 16f).roundToInt() * 16).coerceIn(160, 1920)
        val outH = ((cropH / 16f).roundToInt() * 16).coerceIn(160, 1920)
        return outW to outH
    }

    private fun trimLossless(
        inputFile: File,
        outputFile: File,
        startUs: Long,
        endUs: Long,
        rotation: Int,
        cancelFlag: AtomicBoolean,
        onProgress: (Int) -> Unit
    ) {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var writtenSamples = 0
        try {
            extractor.setDataSource(inputFile.absolutePath)
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (rotation != 0) {
                runCatching { muxer.setOrientationHint(rotation) }
            }

            val trackIndexMap = HashMap<Int, Int>()
            var videoTrackIndex = -1
            var maxBufferSize = 1024 * 1024

            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    val dstIdx = runCatching { muxer.addTrack(fmt) }.getOrNull() ?: continue
                    extractor.selectTrack(i)
                    trackIndexMap[i] = dstIdx
                    if (mime.startsWith("video/") && videoTrackIndex < 0) {
                        videoTrackIndex = i
                    }
                    if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        val sz = fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                        if (sz > maxBufferSize) maxBufferSize = sz
                    }
                }
            }
            if (trackIndexMap.isEmpty()) {
                throw IOException("MP4 に書き出し可能な動画・音声トラックが見つかりません")
            }

            muxer.start()
            muxerStarted = true
            val buf = ByteBuffer.allocateDirect(maxBufferSize)
            val info = MediaCodec.BufferInfo()

            if (startUs > 0L) {
                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }

            var basePtsUs = -1L
            var videoStarted = (videoTrackIndex < 0)
            val spanUs = (endUs - startUs).coerceAtLeast(1L)
            var lastPct = 0

            while (true) {
                if (cancelFlag.get()) throw CancellationException("キャンセルしました")
                val sampleSize = extractor.readSampleData(buf, 0)
                if (sampleSize < 0) break
                val trackIdx = extractor.sampleTrackIndex
                val ptsUs = extractor.sampleTime
                val dstTrack = trackIndexMap[trackIdx]

                if (dstTrack != null) {
                    if (ptsUs > endUs) {
                        if (trackIdx == videoTrackIndex || videoTrackIndex < 0) break
                        extractor.advance()
                        continue
                    }

                    val flags = extractor.sampleFlags
                    if (!videoStarted && trackIdx == videoTrackIndex) {
                        val isSync = (flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                        if (isSync) {
                            videoStarted = true
                            basePtsUs = ptsUs
                        } else {
                            extractor.advance()
                            continue
                        }
                    }

                    if (videoStarted) {
                        if (basePtsUs < 0L) basePtsUs = ptsUs
                        val relPts = (ptsUs - basePtsUs).coerceAtLeast(0L)
                        if (ptsUs >= basePtsUs) {
                            info.offset = 0
                            info.size = sampleSize
                            info.presentationTimeUs = relPts
                            info.flags = flags
                            muxer.writeSampleData(dstTrack, buf, info)
                            writtenSamples++

                            val pct = (((ptsUs - startUs) * 100L) / spanUs).toInt().coerceIn(0, 99)
                            if (pct >= lastPct + 3) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
                extractor.advance()
            }
            if (writtenSamples == 0) {
                throw IOException("指定範囲に書き出し可能なフレームがありませんでした")
            }
            onProgress(100)
        } finally {
            if (muxerStarted && writtenSamples > 0) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    /**
     * @return audioDropped: 非互換音声トラックのため音声を省略した場合 true
     */
    private fun transcodeWithCrop(
        inputFile: File,
        outputFile: File,
        startUs: Long,
        endUs: Long,
        srcDisplayW: Int,
        srcDisplayH: Int,
        srcRotation: Int,
        outW: Int,
        outH: Int,
        targetRatio: Float,
        offsetRatio: Float,
        cancelFlag: AtomicBoolean,
        onProgress: (Int, String) -> Unit
    ): Boolean {
        onProgress(5, "エンコーダーを準備中...")
        val videoExtractor = MediaExtractor()
        var audioExtractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var eglState: EglCropRenderer? = null
        var muxerStarted = false
        var writtenVideoSamples = 0
        var audioDropped = false

        try {
            videoExtractor.setDataSource(inputFile.absolutePath)
            var videoTrackIndex = -1
            var videoFormat: MediaFormat? = null
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null

            for (i in 0 until videoExtractor.trackCount) {
                val fmt = videoExtractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && videoTrackIndex < 0) {
                    videoTrackIndex = i
                    videoFormat = fmt
                } else if (mime.startsWith("audio/") && audioTrackIndex < 0) {
                    audioTrackIndex = i
                    audioFormat = fmt
                }
            }
            if (videoTrackIndex < 0 || videoFormat == null) {
                throw IOException("動画トラックが見つかりません")
            }

            videoExtractor.selectTrack(videoTrackIndex)
            if (startUs > 0L) {
                videoExtractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }

            val bitrate = (outW.toLong() * outH.toLong() * 8L).coerceIn(2_500_000L, 10_000_000L).toInt()
            val encFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val encoderInputSurface = encoder.createInputSurface()
            encoder.start()

            eglState = EglCropRenderer(
                outputSurface = encoderInputSurface,
                outW = outW,
                outH = outH,
                srcDisplayW = srcDisplayW,
                srcDisplayH = srcDisplayH,
                srcRotation = srcRotation,
                targetRatio = targetRatio,
                offsetRatio = offsetRatio
            )

            val decMime = videoFormat.getString(MediaFormat.KEY_MIME)!!
            decoder = MediaCodec.createDecoderByType(decMime)
            decoder.configure(videoFormat, eglState.decoderSurface, null, 0)
            decoder.start()

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var muxerVideoTrack = -1
            var muxerAudioTrack = -1

            val decBufInfo = MediaCodec.BufferInfo()
            val encBufInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var decoderDone = false
            var encoderDone = false
            var eosSignaledToEncoder = false
            var firstKeptPtsUs = -1L
            var renderedFrames = 0
            val spanUs = (endUs - startUs).coerceAtLeast(1L)
            var lastPct = 5

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream && !eosSignaledToEncoder) {
                    eosSignaledToEncoder = true
                    runCatching { encoder.signalEndOfInputStream() }
                }
                var emptyPolls = 0
                while (true) {
                    if (cancelFlag.get()) throw CancellationException("キャンセルしました")
                    val outIdx = encoder.dequeueOutputBuffer(encBufInfo, if (endOfStream) 10_000L else 0L)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) break
                            emptyPolls++
                            if (emptyPolls >= 200) {
                                encoderDone = true
                                break
                            }
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                muxerVideoTrack = muxer.addTrack(encoder.outputFormat)
                                if (audioFormat != null) {
                                    val addedAudio = runCatching { muxer.addTrack(audioFormat) }.getOrNull()
                                    if (addedAudio != null) {
                                        muxerAudioTrack = addedAudio
                                    } else {
                                        audioDropped = true
                                    }
                                }
                                muxer.start()
                                muxerStarted = true
                            }
                        }
                        outIdx >= 0 -> {
                            emptyPolls = 0
                            val encodedData = encoder.getOutputBuffer(outIdx)
                            if (encodedData != null) {
                                if ((encBufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                    encBufInfo.size = 0
                                }
                                if (encBufInfo.size > 0 && muxerStarted && muxerVideoTrack >= 0) {
                                    encodedData.position(encBufInfo.offset)
                                    encodedData.limit(encBufInfo.offset + encBufInfo.size)
                                    muxer.writeSampleData(muxerVideoTrack, encodedData, encBufInfo)
                                    writtenVideoSamples++
                                }
                            }
                            val eos = (encBufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            encoder.releaseOutputBuffer(outIdx, false)
                            if (eos) {
                                encoderDone = true
                                break
                            }
                        }
                    }
                }
            }

            onProgress(10, "アスペクト比を調整して書き出し中...")
            while (!encoderDone) {
                if (cancelFlag.get()) throw CancellationException("キャンセルしました")

                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)!!
                        val sampleSize = videoExtractor.readSampleData(inBuf, 0)
                        val sampleTime = videoExtractor.sampleTime
                        if (sampleSize < 0 || sampleTime > endUs) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, sampleTime, 0)
                            videoExtractor.advance()
                        }
                    }
                }

                if (!decoderDone) {
                    val outIdx = decoder.dequeueOutputBuffer(decBufInfo, 10_000L)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                        outIdx >= 0 -> {
                            val eos = (decBufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            val ptsUs = decBufInfo.presentationTimeUs
                            val shouldRender = decBufInfo.size > 0 && ptsUs >= startUs && ptsUs <= endUs
                            decoder.releaseOutputBuffer(outIdx, shouldRender)
                            if (shouldRender) {
                                if (firstKeptPtsUs < 0L) firstKeptPtsUs = ptsUs
                                val relPtsUs = (ptsUs - firstKeptPtsUs).coerceAtLeast(0L)
                                if (eglState.awaitNewImage()) {
                                    eglState.drawCroppedFrame(relPtsUs * 1000L)
                                    renderedFrames++
                                }
                                val pct = 10 + (((ptsUs - startUs) * 78L) / spanUs).toInt().coerceIn(0, 78)
                                if (pct >= lastPct + 2) {
                                    lastPct = pct
                                    onProgress(pct, "動画を変換中... ${pct}%")
                                }
                            }
                            drainEncoder(false)
                            if (eos) {
                                decoderDone = true
                                if (renderedFrames == 0) {
                                    throw IOException("指定範囲に描画可能な映像フレームがありませんでした")
                                }
                                drainEncoder(true)
                            }
                        }
                    }
                } else {
                    drainEncoder(true)
                }
            }

            if (muxerStarted && muxerAudioTrack >= 0 && audioTrackIndex >= 0 && !cancelFlag.get()) {
                onProgress(90, "音声トラックを結合中...")
                audioExtractor = MediaExtractor().apply {
                    setDataSource(inputFile.absolutePath)
                    selectTrack(audioTrackIndex)
                    if (startUs > 0L) seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                }
                val aBuf = ByteBuffer.allocateDirect(256 * 1024)
                val aInfo = MediaCodec.BufferInfo()
                val audioBaseUs = if (firstKeptPtsUs >= 0L) firstKeptPtsUs else startUs
                while (true) {
                    if (cancelFlag.get()) throw CancellationException("キャンセルしました")
                    val sz = audioExtractor.readSampleData(aBuf, 0)
                    if (sz < 0) break
                    val pts = audioExtractor.sampleTime
                    if (pts > endUs) break
                    if (pts >= audioBaseUs) {
                        aInfo.offset = 0
                        aInfo.size = sz
                        aInfo.presentationTimeUs = (pts - audioBaseUs).coerceAtLeast(0L)
                        aInfo.flags = audioExtractor.sampleFlags
                        muxer.writeSampleData(muxerAudioTrack, aBuf, aInfo)
                    }
                    audioExtractor.advance()
                }
            }
            return audioDropped
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { eglState?.release() }
            if (muxerStarted && writtenVideoSamples > 0) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor?.release() }
        }
    }

    /**
     * 専用 HandlerThread 付き SurfaceTexture + EGL14 / GLES20 クロップレンダラー。
     */
    private class EglCropRenderer(
        outputSurface: Surface,
        private val outW: Int,
        private val outH: Int,
        srcDisplayW: Int,
        srcDisplayH: Int,
        srcRotation: Int,
        targetRatio: Float,
        offsetRatio: Float
    ) : SurfaceTexture.OnFrameAvailableListener {

        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private var textureId = 0
        private var programId = 0
        private var uStMatrixHandle = 0
        private var uCropRectHandle = 0
        private var aPosHandle = 0
        private var aTexHandle = 0
        private val stMatrix = FloatArray(16)
        private val rotMatrix = FloatArray(16)
        private val finalTexMatrix = FloatArray(16)
        private val frameLock = Object()
        private var frameAvailable = false

        private val frameThread = HandlerThread("LunarCropGL").apply { start() }
        private val frameHandler = Handler(frameThread.looper)

        val surfaceTexture: SurfaceTexture
        val decoderSurface: Surface

        private val cropU0: Float
        private val cropV0: Float
        private val cropUSpan: Float
        private val cropVSpan: Float

        private val vertexBuffer: FloatBuffer

        init {
            val srcRatio = srcDisplayW.toFloat() / srcDisplayH.toFloat()
            if (srcRatio > targetRatio) {
                cropUSpan = (targetRatio / srcRatio).coerceIn(0.1f, 1f)
                cropVSpan = 1f
                val maxShift = (1f - cropUSpan) * 0.5f
                cropU0 = (0.5f - cropUSpan * 0.5f + offsetRatio * maxShift).coerceIn(0f, 1f - cropUSpan)
                cropV0 = 0f
            } else {
                cropUSpan = 1f
                cropVSpan = (srcRatio / targetRatio).coerceIn(0.1f, 1f)
                val maxShift = (1f - cropVSpan) * 0.5f
                cropU0 = 0f
                cropV0 = (0.5f - cropVSpan * 0.5f + offsetRatio * maxShift).coerceIn(0f, 1f - cropVSpan)
            }

            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw IOException("EGL display 取得に失敗しました")
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                throw IOException("EGL 初期化に失敗しました")
            }
            val attribs = intArrayOf(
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
            if (!EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, numConfigs, 0) || configs[0] == null) {
                throw IOException("EGL config 選択に失敗しました")
            }
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT) throw IOException("EGL context 作成に失敗しました")
            val surfAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], outputSurface, surfAttribs, 0)
            if (eglSurface == EGL14.EGL_NO_SURFACE) throw IOException("EGL surface 作成に失敗しました")
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                throw IOException("EGL makeCurrent に失敗しました")
            }

            val texIds = IntArray(1)
            GLES20.glGenTextures(1, texIds, 0)
            textureId = texIds[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            val vertexShaderSrc = """
                attribute vec4 aPosition;
                attribute vec2 aTexCoord;
                uniform mat4 uTexMatrix;
                uniform vec4 uCropRect;
                varying vec2 vTexCoord;
                void main() {
                    gl_Position = aPosition;
                    vec2 cropped = vec2(
                        uCropRect.x + aTexCoord.x * uCropRect.z,
                        1.0 - (uCropRect.y + aTexCoord.y * uCropRect.w)
                    );
                    vTexCoord = (uTexMatrix * vec4(cropped, 0.0, 1.0)).xy;
                }
            """.trimIndent()

            val fragmentShaderSrc = """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                varying vec2 vTexCoord;
                uniform samplerExternalOES sTexture;
                void main() {
                    gl_FragColor = texture2D(sTexture, vTexCoord);
                }
            """.trimIndent()

            programId = createProgram(vertexShaderSrc, fragmentShaderSrc)
            aPosHandle = GLES20.glGetAttribLocation(programId, "aPosition")
            aTexHandle = GLES20.glGetAttribLocation(programId, "aTexCoord")
            uStMatrixHandle = GLES20.glGetUniformLocation(programId, "uTexMatrix")
            uCropRectHandle = GLES20.glGetUniformLocation(programId, "uCropRect")

            val quad = floatArrayOf(
                -1f, -1f, 0f, 1f,
                 1f, -1f, 1f, 1f,
                -1f,  1f, 0f, 0f,
                 1f,  1f, 1f, 0f
            )
            vertexBuffer = ByteBuffer.allocateDirect(quad.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(quad)
                    position(0)
                }

            Matrix.setIdentityM(rotMatrix, 0)
            if (srcRotation != 0) {
                Matrix.translateM(rotMatrix, 0, 0.5f, 0.5f, 0f)
                Matrix.rotateM(rotMatrix, 0, srcRotation.toFloat(), 0f, 0f, 1f)
                Matrix.translateM(rotMatrix, 0, -0.5f, -0.5f, 0f)
            }

            surfaceTexture = SurfaceTexture(textureId)
            surfaceTexture.setOnFrameAvailableListener(this, frameHandler)
            decoderSurface = Surface(surfaceTexture)
        }

        override fun onFrameAvailable(st: SurfaceTexture?) {
            synchronized(frameLock) {
                frameAvailable = true
                frameLock.notifyAll()
            }
        }

        fun awaitNewImage(): Boolean {
            synchronized(frameLock) {
                val deadline = System.currentTimeMillis() + 2000L
                while (!frameAvailable) {
                    val remain = deadline - System.currentTimeMillis()
                    if (remain <= 0L) return false
                    frameLock.wait(remain)
                }
                frameAvailable = false
            }
            surfaceTexture.updateTexImage()
            return true
        }

        fun drawCroppedFrame(ptsNs: Long) {
            surfaceTexture.getTransformMatrix(stMatrix)
            Matrix.multiplyMM(finalTexMatrix, 0, stMatrix, 0, rotMatrix, 0)

            GLES20.glViewport(0, 0, outW, outH)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            GLES20.glUseProgram(programId)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

            vertexBuffer.position(0)
            GLES20.glVertexAttribPointer(aPosHandle, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)
            GLES20.glEnableVertexAttribArray(aPosHandle)

            vertexBuffer.position(2)
            GLES20.glVertexAttribPointer(aTexHandle, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)
            GLES20.glEnableVertexAttribArray(aTexHandle)

            GLES20.glUniformMatrix4fv(uStMatrixHandle, 1, false, finalTexMatrix, 0)
            GLES20.glUniform4f(uCropRectHandle, cropU0, cropV0, cropUSpan, cropVSpan)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        }

        fun release() {
            runCatching { decoderSurface.release() }
            runCatching { surfaceTexture.setOnFrameAvailableListener(null) }
            runCatching { surfaceTexture.release() }
            runCatching { frameThread.quitSafely() }
            if (programId != 0) runCatching { GLES20.glDeleteProgram(programId) }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY
            eglContext = EGL14.EGL_NO_CONTEXT
            eglSurface = EGL14.EGL_NO_SURFACE
        }

        private fun createProgram(vertSrc: String, fragSrc: String): Int {
            val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertSrc)
            val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragSrc)
            val prog = GLES20.glCreateProgram()
            GLES20.glAttachShader(prog, vs)
            GLES20.glAttachShader(prog, fs)
            GLES20.glLinkProgram(prog)
            val linkStatus = IntArray(1)
            GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
            if (linkStatus[0] == 0) {
                val log = GLES20.glGetProgramInfoLog(prog)
                GLES20.glDeleteProgram(prog)
                throw IOException("OpenGL シェーダーリンク失敗: $log")
            }
            return prog
        }

        private fun compileShader(type: Int, src: String): Int {
            val sh = GLES20.glCreateShader(type)
            GLES20.glShaderSource(sh, src)
            GLES20.glCompileShader(sh)
            val compiled = IntArray(1)
            GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, compiled, 0)
            if (compiled[0] == 0) {
                val log = GLES20.glGetShaderInfoLog(sh)
                GLES20.glDeleteShader(sh)
                throw IOException("OpenGL シェーダーコンパイル失敗: $log")
            }
            return sh
        }
    }
}
