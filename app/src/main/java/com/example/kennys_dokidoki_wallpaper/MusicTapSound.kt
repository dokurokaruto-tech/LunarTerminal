package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.SoundPool
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.roundToInt

enum class MusicTapSound(val key: String, val label: String) {
    NONE("none", "Off"),
    KEYPRESS("keypress", "Keypress"),
    NOTES("notes", "Notes");

    companion object {
        fun fromKey(raw: String?): MusicTapSound {
            val clean = raw?.trim().orEmpty()
            return entries.firstOrNull { it.key.equals(clean, ignoreCase = true) } ?: NONE
        }
    }
}

/**
 * ミュージックプレイヤー専用ボタンタップ効果音の低遅延再生ドライバ。
 *
 * - 共有オーディオステージ（MusicSharedAudioStage）が稼働中のときは、事前デコード済み
 *   48kHz ステレオ PCM を同じミキシングフレームへ直接合成し、曲切替の 1 音目と
 *   Bluetooth 遅延下でも物理的に 0ms ズレで同時発音させる。
 * - ステージ待機・停止中は従来の SoundPool（USAGE_MEDIA）へ自動フォールバックする。
 */
internal object MusicTapSoundPlayer {

    private const val MAX_STREAMS = 4
    private const val DEFAULT_VOLUME = 0.85f
    private const val MAX_SFX_DURATION_SECONDS = 2

    private val lock = Any()
    private val sfxExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "MusicTapSfx").apply { isDaemon = true }
    }
    private var pool: SoundPool? = null
    private var keypressId: Int = 0
    private var notesId: Int = 0
    private val loadedIds = HashSet<Int>()
    private var pendingSound: MusicTapSound = MusicTapSound.NONE
    private var pendingVolume: Float = DEFAULT_VOLUME

    private val decodedPcm48k = ConcurrentHashMap<MusicTapSound, ShortArray>()

    @Volatile
    private var pcmPreloadScheduled = false

    fun preload(context: Context) {
        val app = context.applicationContext
        sfxExecutor.execute {
            synchronized(lock) {
                ensureInitializedLocked(app)
            }
            ensurePcmDecoded(app)
        }
    }

    /**
     * 共有オーディオステージが稼働中かつ PCM デコード済みなら、スレッド切替なしで即座に
     * 共有ミキサーへタップ音を投入する（曲切替と同じ 5ms フレームで完全同時発音）。
     * それ以外は専用スレッド上の SoundPool へフォールバックする。
     */
    fun play(context: Context, sound: MusicTapSound, volume: Float = DEFAULT_VOLUME) {
        if (sound == MusicTapSound.NONE) {
            return
        }
        val clampedVol = volume.coerceIn(0f, 1f)
        if (clampedVol <= 0.001f) {
            return
        }

        val cachedPcm = decodedPcm48k[sound]
        if (cachedPcm != null && MusicSharedAudioStage.triggerOneShotSfx(cachedPcm, clampedVol)) {
            return
        }

        val app = context.applicationContext
        if (!pcmPreloadScheduled) {
            pcmPreloadScheduled = true
            sfxExecutor.execute { ensurePcmDecoded(app) }
        }

        sfxExecutor.execute {
            synchronized(lock) {
                ensureInitializedLocked(app)
                val sp = pool ?: return@synchronized
                val sampleId = sampleIdFor(sound)
                if (sampleId == 0) {
                    return@synchronized
                }
                if (sampleId in loadedIds) {
                    sp.play(sampleId, clampedVol, clampedVol, 1, 0, 1.0f)
                } else {
                    pendingSound = sound
                    pendingVolume = clampedVol
                }
            }
        }
    }

    private fun sampleIdFor(sound: MusicTapSound): Int = when (sound) {
        MusicTapSound.KEYPRESS -> keypressId
        MusicTapSound.NOTES -> notesId
        MusicTapSound.NONE -> 0
    }

    private fun ensureInitializedLocked(app: Context) {
        if (pool != null) {
            return
        }
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val sp = SoundPool.Builder()
            .setMaxStreams(MAX_STREAMS)
            .setAudioAttributes(attrs)
            .build()
        sp.setOnLoadCompleteListener { loadedPool, sampleId, status ->
            if (status != 0) {
                return@setOnLoadCompleteListener
            }
            synchronized(lock) {
                loadedIds.add(sampleId)
                if (sampleId == sampleIdFor(pendingSound)) {
                    val vol = pendingVolume
                    pendingSound = MusicTapSound.NONE
                    loadedPool.play(sampleId, vol, vol, 1, 0, 1.0f)
                }
            }
        }
        keypressId = sp.load(app, R.raw.sfx_music_keypress, 1)
        notesId = sp.load(app, R.raw.sfx_music_notes, 1)
        pool = sp
    }

    private fun ensurePcmDecoded(app: Context) {
        if (!decodedPcm48k.containsKey(MusicTapSound.KEYPRESS)) {
            decodeRawTo48kStereoPcm(app, R.raw.sfx_music_keypress)?.let {
                decodedPcm48k[MusicTapSound.KEYPRESS] = it
            }
        }
        if (!decodedPcm48k.containsKey(MusicTapSound.NOTES)) {
            decodeRawTo48kStereoPcm(app, R.raw.sfx_music_notes)?.let {
                decodedPcm48k[MusicTapSound.NOTES] = it
            }
        }
    }

    /**
     * res/raw の軽量 OGG 効果音を 48kHz ステレオ 16-bit PCM 配列へ一度だけデコードする。
     */
    private fun decodeRawTo48kStereoPcm(app: Context, rawResId: Int): ShortArray? {
        val afd = runCatching { app.resources.openRawResourceFd(rawResId) }.getOrNull() ?: return null
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            var audioTrackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    trackFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || trackFormat == null) return null
            val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: return null
            extractor.selectTrack(audioTrackIndex)

            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(trackFormat, null, null, 0)
            decoder.start()

            var srcSampleRate = trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var srcChannels = trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)

            val rawSamples = ArrayList<Short>(4096)
            val maxRawSamples = srcSampleRate * srcChannels * MAX_SFX_DURATION_SECONDS
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone && rawSamples.size < maxRawSamples) {
                if (!inputDone) {
                    val inIdx = decoder.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)
                        val sampleSize = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val pts = extractor.sampleTime.coerceAtLeast(0L)
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = decoder.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcSampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = decoder.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val savedOrder = outBuf.order()
                            outBuf.order(ByteOrder.LITTLE_ENDIAN)
                            val shortCount = info.size / 2
                            for (i in 0 until shortCount) {
                                if (rawSamples.size >= maxRawSamples) break
                                rawSamples.add(outBuf.short)
                            }
                            outBuf.order(savedOrder)
                        }
                        decoder.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            val totalInFrames = rawSamples.size / srcChannels
            if (totalInFrames <= 0 || srcSampleRate <= 0) return null

            val targetRate = MusicSharedAudioStage.STAGE_SAMPLE_RATE
            if (srcSampleRate == targetRate && srcChannels == 2) {
                return ShortArray(totalInFrames * 2) { rawSamples[it] }
            }

            val outFrames = ((totalInFrames.toLong() * targetRate) / srcSampleRate).toInt().coerceAtLeast(1)
            val out = ShortArray(outFrames * 2)
            val step = srcSampleRate.toDouble() / targetRate.toDouble()
            for (f in 0 until outFrames) {
                val srcPos = f * step
                val i0 = srcPos.toInt().coerceIn(0, totalInFrames - 1)
                val i1 = (i0 + 1).coerceAtMost(totalInFrames - 1)
                val frac = (srcPos - i0).toFloat()

                val base0 = i0 * srcChannels
                val base1 = i1 * srcChannels
                val l0 = rawSamples[base0].toFloat()
                val l1 = rawSamples[base1].toFloat()
                val r0 = if (srcChannels >= 2) rawSamples[base0 + 1].toFloat() else l0
                val r1 = if (srcChannels >= 2) rawSamples[base1 + 1].toFloat() else l1

                out[f * 2] = (l0 + (l1 - l0) * frac).coerceIn(-32768f, 32767f).roundToInt().toShort()
                out[f * 2 + 1] = (r0 + (r1 - r0) * frac).coerceIn(-32768f, 32767f).roundToInt().toShort()
            }
            return out
        } catch (_: Throwable) {
            return null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
            runCatching { afd.close() }
        }
    }
}
