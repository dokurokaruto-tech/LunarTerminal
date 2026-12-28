package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.media.AudioAttributes as AndroidAudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 複数の ExoPlayer（メイン・次曲スタンバイ・前曲スタンバイ）の音声出力と
 * ボタンタップ効果音を単一の常設 AudioTrack（48kHz / Stereo / 16-bit PCM）へ集約する共有オーディオステージ。
 *
 * - 曲切替時に ExoPlayer 内部スレッドの起動を待たず、先読み済み PCM を 0.01ms で即座に切り替える（instantCutover）。
 * - タップ効果音も同じ 5ms ミキシングフレームへ直接合成することで、Bluetooth 遅延下でも
 *   「ポチッ」と次の曲の 1 音目を物理的に同時発音させる。
 */
enum class MusicAudioEngineMode(
    val key: String,
    val badge: String,
    val label: String,
    val subtitle: String
) {
    SHARED_STAGE(
        key = "shared_stage",
        badge = "共有・低遅延",
        label = "共有オーディオステージ（低遅延・最速）",
        subtitle = "3台先読み＋単一常設ステージ(低遅延経路)＋先読みPCM即時切替＋タップ音同時合成"
    ),
    SHARED_STAGE_STANDARD(
        key = "shared_stage_standard",
        badge = "共有・標準",
        label = "共有オーディオステージ（標準経路・干渉軽減）",
        subtitle = "共有ステージのシームレス切替を維持しつつ標準AudioTrack経路で再生（Dolby Atmos等の干渉を軽減）"
    ),
    SINGLE_PLAYER(
        key = "single_player",
        badge = "1台統合",
        label = "1台統合プレーヤー（案B・軽量安定）",
        subtitle = "ExoPlayer 1台のみで再生（省メモリ・自然遷移は無停止・手動スキップ時のみ仕切り直し）"
    ),
    LEGACY_TRIPLE(
        key = "legacy_triple",
        badge = "従来3台",
        label = "従来の3台個別プレーヤー（旧方式）",
        subtitle = "3台先読み＋各ExoPlayer標準出力＋SoundPoolタップ音"
    );

    val usesSharedStage: Boolean
        get() = this == SHARED_STAGE || this == SHARED_STAGE_STANDARD

    val usesLowLatencyTrack: Boolean
        get() = this == SHARED_STAGE

    companion object {
        fun fromKey(raw: String?): MusicAudioEngineMode {
            val clean = raw?.trim().orEmpty()
            return entries.firstOrNull { it.key.equals(clean, ignoreCase = true) } ?: SHARED_STAGE
        }
    }
}

enum class MusicArtworkSyncMode(
    val key: String,
    val badge: String,
    val label: String,
    val subtitle: String
) {
    SPEED_FIRST(
        key = "speed_first",
        badge = "速度優先",
        label = "速度優先（タップ即座にジャケット切替）",
        subtitle = "音とのズレよりボタン反応と画面切替の速さを最優先"
    ),
    SYNC_WITH_AUDIO(
        key = "sync_with_audio",
        badge = "音と同期",
        label = "音とジャケットを同期（発音タイミングで切替）",
        subtitle = "実際の音出し開始（Bluetooth遅延も補正）に合わせてジャケットを切替"
    );

    companion object {
        fun fromKey(raw: String?): MusicArtworkSyncMode {
            val clean = raw?.trim().orEmpty()
            return entries.firstOrNull { it.key.equals(clean, ignoreCase = true) } ?: SPEED_FIRST
        }
    }
}

@OptIn(UnstableApi::class)
internal object MusicSharedAudioStage {

    private const val TAG = "LunarAudioStage"
    private const val PREFS_NAME = "settings"
    private const val KEY_SHARED_STAGE_ENABLED = "music_shared_audio_stage_enabled"
    private const val KEY_AUDIO_ENGINE_MODE = "music_audio_engine_mode"
    private const val KEY_ARTWORK_SYNC_MODE = "music_artwork_sync_mode"
    const val STAGE_SAMPLE_RATE = 48_000
    const val STAGE_CHANNELS = 2
    private const val BYTES_PER_STAGE_FRAME = STAGE_CHANNELS * 2 // 16-bit stereo = 4 bytes

    // 5ms ごとにミキシングして AudioTrack へ書き込む (240 frames = 480 shorts = 960 bytes)
    private const val MIX_FRAME_COUNT = 240

    // 各チャンネルのリングバッファ容量: 500ms 分 (先読みスタンバイの冒頭 PCM を十分保持)
    private const val CHANNEL_RING_CAPACITY_FRAMES = STAGE_SAMPLE_RATE / 2

    // 再生停止・一時停止後も 8 秒間は無音を流して AudioTrack / Bluetooth パイプラインを温存
    private const val IDLE_KEEP_WARM_MS = 8_000L

    // 音量変化時のマイクロランプ（約 5ms で 0 -> 1）によるクリックノイズ防止
    private const val VOLUME_RAMP_PER_FRAME = 1.0f / (STAGE_SAMPLE_RATE * 0.005f)

    // 曲切替・再生開始時の極短フェードイン（2ms = 96 frames）
    private const val START_FADE_IN_FRAMES = (STAGE_SAMPLE_RATE * 0.002f).toInt()

    private const val MAX_CONCURRENT_SFX = 4

    internal class ChannelHandle internal constructor(internal val channel: StageChannel)

    private class ActiveSfx(
        val pcm48kStereo: ShortArray,
        val volume: Float
    ) {
        var sampleOffset: Int = 0
    }

    private val channels = CopyOnWriteArrayList<StageChannel>()
    private val activeSfxList = CopyOnWriteArrayList<ActiveSfx>()
    private val bindingLock = Any()
    private val playerBindings = WeakHashMap<Any, StageChannel>()

    private val stageLock = Any()
    private val wakeLock = Object()

    @Volatile
    private var sharedSessionId: Int = C.AUDIO_SESSION_ID_UNSET

    @Volatile
    private var audioTrack: AudioTrack? = null

    @Volatile
    private var mixerThread: Thread? = null

    @Volatile
    private var stageRunning: Boolean = false

    @Volatile
    private var stageSleeping: Boolean = true

    @Volatile
    private var lastActiveElapsedMs: Long = 0L

    @Volatile
    private var prefsLoaded: Boolean = false

    @Volatile
    private var engineModeCached: MusicAudioEngineMode = MusicAudioEngineMode.SHARED_STAGE

    @Volatile
    private var artworkSyncModeCached: MusicArtworkSyncMode = MusicArtworkSyncMode.SPEED_FIRST

    @Volatile
    private var enabledCached: Boolean = true

    private fun ensurePrefsLoaded(context: Context) {
        if (prefsLoaded) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rawEngine = prefs.getString(KEY_AUDIO_ENGINE_MODE, null)
        val resolvedEngine = if (rawEngine != null) {
            MusicAudioEngineMode.fromKey(rawEngine)
        } else {
            val legacyEnabled = prefs.getBoolean(KEY_SHARED_STAGE_ENABLED, true)
            if (legacyEnabled) MusicAudioEngineMode.SHARED_STAGE else MusicAudioEngineMode.LEGACY_TRIPLE
        }
        engineModeCached = resolvedEngine
        enabledCached = resolvedEngine.usesSharedStage
        artworkSyncModeCached = MusicArtworkSyncMode.fromKey(prefs.getString(KEY_ARTWORK_SYNC_MODE, null))
        prefsLoaded = true
    }

    fun getEngineMode(context: Context): MusicAudioEngineMode {
        ensurePrefsLoaded(context)
        return engineModeCached
    }

    fun setEngineMode(context: Context, mode: MusicAudioEngineMode) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val prevMode = engineModeCached
        val useShared = mode.usesSharedStage
        prefs.edit()
            .putString(KEY_AUDIO_ENGINE_MODE, mode.key)
            .putBoolean(KEY_SHARED_STAGE_ENABLED, useShared)
            .apply()
        engineModeCached = mode
        enabledCached = useShared
        prefsLoaded = true
        if (!useShared || prevMode != mode) {
            release()
        }
    }

    fun usesStandbyPlayers(context: Context): Boolean {
        return getEngineMode(context) != MusicAudioEngineMode.SINGLE_PLAYER
    }

    fun getArtworkSyncMode(context: Context): MusicArtworkSyncMode {
        ensurePrefsLoaded(context)
        return artworkSyncModeCached
    }

    fun setArtworkSyncMode(context: Context, mode: MusicArtworkSyncMode) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_ARTWORK_SYNC_MODE, mode.key).apply()
        artworkSyncModeCached = mode
        prefsLoaded = true
    }

    fun isEnabled(context: Context): Boolean {
        return getEngineMode(context).usesSharedStage
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        setEngineMode(
            context,
            if (enabled) MusicAudioEngineMode.SHARED_STAGE else MusicAudioEngineMode.LEGACY_TRIPLE
        )
    }

    fun createChannelHandle(): ChannelHandle = ChannelHandle(StageChannel())

    fun bindPlayer(player: Any, handle: ChannelHandle) {
        synchronized(bindingLock) {
            playerBindings[player] = handle.channel
        }
    }

    /**
     * 単一常設 AudioTrack に紐づく AudioSessionId を確定して返す。
     * MusicAudioVisualizer や ExoPlayer のセッション ID と統一するために使用する。
     */
    fun ensureSessionId(context: Context, preferredSessionId: Int = C.AUDIO_SESSION_ID_UNSET): Int {
        synchronized(stageLock) {
            val existingTrack = audioTrack
            if (existingTrack != null && existingTrack.state == AudioTrack.STATE_INITIALIZED) {
                val trackSid = existingTrack.audioSessionId
                if (trackSid > 0) {
                    sharedSessionId = trackSid
                    return trackSid
                }
            }
            if (sharedSessionId != C.AUDIO_SESSION_ID_UNSET && sharedSessionId > 0) {
                return sharedSessionId
            }
            if (preferredSessionId != C.AUDIO_SESSION_ID_UNSET && preferredSessionId > 0) {
                sharedSessionId = preferredSessionId
                return preferredSessionId
            }
            val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val generated = runCatching { am?.generateAudioSessionId() ?: AudioManager.ERROR }
                .getOrDefault(AudioManager.ERROR)
            if (generated != AudioManager.ERROR && generated > 0) {
                sharedSessionId = generated
            }
            return sharedSessionId
        }
    }

    fun activeAudioSessionId(): Int {
        val trackSid = runCatching { audioTrack?.audioSessionId ?: C.AUDIO_SESSION_ID_UNSET }
            .getOrDefault(C.AUDIO_SESSION_ID_UNSET)
        if (trackSid > 0) return trackSid
        return sharedSessionId
    }

    /**
     * ステージの AudioTrack が稼働中（または 8 秒ウォーム待機中）かどうか。
     * true のときタップ効果音を共有ステージへ直接ミキシングして音楽と完全同期させる。
     */
    fun isStageWarmOrActive(): Boolean {
        return stageRunning && !stageSleeping && audioTrack?.state == AudioTrack.STATE_INITIALIZED
    }

    /**
     * 曲切替時に ExoPlayer 内部スレッドの play() 到達を待たず、
     * メインスレッドから即座に旧チャンネルを止め、先読み済み新チャンネルの PCM 出力を開始する。
     */
    fun instantCutover(fromPlayer: Any?, toPlayer: Any?, targetVolume: Float) {
        if (!enabledCached) return
        val fromCh: StageChannel?
        val toCh: StageChannel?
        synchronized(bindingLock) {
            fromCh = if (fromPlayer != null) playerBindings[fromPlayer] else null
            toCh = if (toPlayer != null) playerBindings[toPlayer] else null
        }
        if (fromCh != null && fromCh !== toCh) {
            fromCh.onPause()
        }
        if (toCh != null) {
            if (!channels.contains(toCh)) {
                channels.add(toCh)
            }
            toCh.targetVolume = targetVolume.coerceIn(0f, 1f)
            toCh.onPlay()
            ensureStageStartedAndWake()
        }
    }

    /**
     * 48kHz ステレオ 16-bit PCM 化されたタップ効果音を共有ステージの現在フレームへ直接混ぜて鳴らす。
     * ステージが稼働していない場合は false を返す（呼び出し元で SoundPool フォールバック可能）。
     */
    fun triggerOneShotSfx(pcm48kStereo: ShortArray, volume: Float): Boolean {
        if (!enabledCached || pcm48kStereo.isEmpty() || !isStageWarmOrActive()) {
            return false
        }
        val clampedVol = volume.coerceIn(0f, 1f)
        if (clampedVol <= 0.001f) {
            return true
        }
        while (activeSfxList.size >= MAX_CONCURRENT_SFX) {
            runCatching { activeSfxList.removeAt(0) }
        }
        activeSfxList.add(ActiveSfx(pcm48kStereo, clampedVol))
        ensureStageStartedAndWake()
        return true
    }

    /**
     * ExoPlayer の DefaultRenderersFactory.buildAudioSink から呼び出される Sink を生成する。
     */
    fun createAudioSink(
        context: Context,
        preferredSessionId: Int = C.AUDIO_SESSION_ID_UNSET,
        handle: ChannelHandle = createChannelHandle()
    ): AudioSink {
        val appCtx = context.applicationContext
        ensureSessionId(appCtx, preferredSessionId)
        val channel = handle.channel
        if (!channels.contains(channel)) {
            channels.add(channel)
        }
        val fallbackDelegate = DefaultAudioSink.Builder(appCtx).build()
        return StageAudioSink(fallbackDelegate, channel)
    }

    private fun ensureStageStartedAndWake() {
        lastActiveElapsedMs = SystemClock.elapsedRealtime()
        synchronized(stageLock) {
            if (!stageRunning || mixerThread?.isAlive != true) {
                stageRunning = true
                stageSleeping = false
                val thread = Thread({ runMixerLoop() }, "LunarAudioStageMixer").apply {
                    isDaemon = true
                }
                mixerThread = thread
                thread.start()
            }
        }
        synchronized(wakeLock) {
            wakeLock.notifyAll()
        }
    }

    /**
     * 完全停止（MusicPlayerController.releasePlayer）時に常設 AudioTrack とスレッドを解放する。
     */
    fun release() {
        val threadToJoin: Thread?
        synchronized(stageLock) {
            stageRunning = false
            stageSleeping = true
            threadToJoin = mixerThread
            mixerThread = null
        }
        activeSfxList.clear()
        synchronized(wakeLock) {
            wakeLock.notifyAll()
        }
        if (threadToJoin != null && threadToJoin !== Thread.currentThread()) {
            runCatching { threadToJoin.join(350L) }
        }
        synchronized(stageLock) {
            releaseAudioTrackLocked()
        }
        channels.forEach { it.resetAll() }
    }

    private fun buildPersistentAudioTrackLocked(): AudioTrack? {
        val minBufBytes = AudioTrack.getMinBufferSize(
            STAGE_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufBytes <= 0) {
            Log.e(TAG, "Invalid AudioTrack minBufferSize=$minBufBytes")
            return null
        }
        val useLowLatency = engineModeCached.usesLowLatencyTrack
        // 低遅延モードは 20ms 下限、標準経路モードは 40ms 下限（端末の minBufferSize が大きければそちらを尊重）
        val bufMultiplier = if (useLowLatency) 4 else 8
        val targetBufBytes = max(minBufBytes, MIX_FRAME_COUNT * BYTES_PER_STAGE_FRAME * bufMultiplier)

        val attrs = AndroidAudioAttributes.Builder()
            .setUsage(AndroidAudioAttributes.USAGE_MEDIA)
            .setContentType(AndroidAudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(STAGE_SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()

        val builder = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(targetBufBytes)
            .setPerformanceMode(
                if (useLowLatency) AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
                else AudioTrack.PERFORMANCE_MODE_NONE
            )

        val sid = sharedSessionId
        if (sid != C.AUDIO_SESSION_ID_UNSET && sid > 0) {
            builder.setSessionId(sid)
        }

        val track = runCatching { builder.build() }.getOrElse { err ->
            Log.w(TAG, "Low-latency AudioTrack build failed, retrying standard mode", err)
            runCatching {
                val fallbackBuilder = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(targetBufBytes)
                if (sid != C.AUDIO_SESSION_ID_UNSET && sid > 0) {
                    fallbackBuilder.setSessionId(sid)
                }
                fallbackBuilder.build()
            }.getOrNull()
        }

        if (track != null && track.state == AudioTrack.STATE_INITIALIZED) {
            if (track.audioSessionId > 0) {
                sharedSessionId = track.audioSessionId
            }
            audioTrack = track
            return track
        }
        runCatching { track?.release() }
        return null
    }

    private fun releaseAudioTrackLocked() {
        val track = audioTrack
        audioTrack = null
        if (track != null) {
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                }
                track.flush()
                track.release()
            }
        }
    }

    private fun runMixerLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }

        val mixFloat = FloatArray(MIX_FRAME_COUNT * STAGE_CHANNELS)
        val mixOut = ShortArray(MIX_FRAME_COUNT * STAGE_CHANNELS)
        val scratchCh = ShortArray(MIX_FRAME_COUNT * STAGE_CHANNELS)

        while (stageRunning) {
            val anyActive = hasAnyActiveAudio()
            val nowMs = SystemClock.elapsedRealtime()

            if (anyActive) {
                lastActiveElapsedMs = nowMs
                stageSleeping = false
            } else if (nowMs - lastActiveElapsedMs >= IDLE_KEEP_WARM_MS) {
                stageSleeping = true
                synchronized(stageLock) {
                    val t = audioTrack
                    if (t != null && t.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        runCatching {
                            t.pause()
                            t.flush()
                        }
                    }
                }
                synchronized(wakeLock) {
                    while (stageRunning && !hasAnyActiveAudio()) {
                        try {
                            wakeLock.wait(2_000L)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
                if (!stageRunning) break
                lastActiveElapsedMs = SystemClock.elapsedRealtime()
                stageSleeping = false
                continue
            }

            val track = synchronized(stageLock) {
                val cur = audioTrack
                if (cur != null && cur.state == AudioTrack.STATE_INITIALIZED) {
                    cur
                } else {
                    releaseAudioTrackLocked()
                    buildPersistentAudioTrackLocked()
                }
            }

            if (track == null) {
                SystemClock.sleep(20L)
                continue
            }

            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                val started = runCatching {
                    track.play()
                    true
                }.getOrDefault(false)
                if (!started) {
                    synchronized(stageLock) { releaseAudioTrackLocked() }
                    SystemClock.sleep(20L)
                    continue
                }
            }

            // 5ms フレーム分をゼロ初期化してアクティブチャンネル + タップ効果音を加算ミキシング
            mixFloat.fill(0f)
            for (ch in channels) {
                if (ch.isPlaying) {
                    ch.mixInto(mixFloat, scratchCh, MIX_FRAME_COUNT)
                }
            }
            if (activeSfxList.isNotEmpty()) {
                mixActiveSfxInto(mixFloat)
            }

            // ソフトクランプして 16-bit PCM に変換
            for (i in mixOut.indices) {
                val sample = mixFloat[i]
                val clamped = when {
                    sample > 32767f -> 32767
                    sample < -32768f -> -32768
                    else -> sample.roundToInt()
                }
                mixOut[i] = clamped.toShort()
            }

            val written = runCatching {
                track.write(mixOut, 0, mixOut.size, AudioTrack.WRITE_BLOCKING)
            }.getOrDefault(AudioTrack.ERROR_DEAD_OBJECT)

            if (written < 0) {
                Log.w(TAG, "AudioTrack write error=$written; recreating shared stage track")
                synchronized(stageLock) { releaseAudioTrackLocked() }
                SystemClock.sleep(15L)
            }
        }

        stageSleeping = true
        synchronized(stageLock) { releaseAudioTrackLocked() }
    }

    private fun mixActiveSfxInto(mixFloat: FloatArray) {
        val totalSamples = mixFloat.size
        for (sfx in activeSfxList) {
            val src = sfx.pcm48kStereo
            val offset = sfx.sampleOffset
            val remain = src.size - offset
            if (remain <= 0) {
                activeSfxList.remove(sfx)
                continue
            }
            val count = min(totalSamples, remain)
            val vol = sfx.volume
            for (i in 0 until count) {
                mixFloat[i] += src[offset + i] * vol
            }
            sfx.sampleOffset = offset + count
            if (sfx.sampleOffset >= src.size) {
                activeSfxList.remove(sfx)
            }
        }
    }

    private fun hasAnyActiveAudio(): Boolean {
        if (activeSfxList.isNotEmpty()) return true
        for (ch in channels) {
            if (ch.isPlaying) return true
        }
        return false
    }

    /**
     * 各 ExoPlayer インスタンスに 1 つ割り当てられる入力チャンネル。
     * デコード済み PCM を 48kHz ステレオへ変換してリングバッファに蓄積し、
     * ミキサースレッドからの読み出しに応じて再生フレーム数を進める。
     */
    internal class StageChannel {
        private val bufferLock = Any()

        // インターリーブ済み 48kHz ステレオ 16-bit PCM リングバッファ
        private val ring = ShortArray(CHANNEL_RING_CAPACITY_FRAMES * STAGE_CHANNELS)
        private var readFrameIndex = 0
        private var writeFrameIndex = 0
        private var bufferedFrames = 0

        @Volatile
        var isPlaying: Boolean = false

        @Volatile
        var targetVolume: Float = 1.0f

        private var smoothedVolume: Float = 1.0f

        @Volatile
        var inputEnded: Boolean = false

        @Volatile
        var hasStartTime: Boolean = false

        @Volatile
        var startPresentationTimeUs: Long = 0L

        @Volatile
        var consumedOutputFrames: Long = 0L

        private var inputSampleRate: Int = STAGE_SAMPLE_RATE
        private var inputChannelCount: Int = STAGE_CHANNELS
        private var inputPcmEncoding: Int = C.ENCODING_PCM_16BIT

        private var resamplePhase: Double = 0.0
        private var hasPrevSample: Boolean = false
        private var prevL: Float = 0f
        private var prevR: Float = 0f

        private var fadeInRemainingFrames: Int = 0

        fun configureFormat(sampleRate: Int, channelCount: Int, pcmEncoding: Int) {
            synchronized(bufferLock) {
                inputSampleRate = if (sampleRate > 0) sampleRate else STAGE_SAMPLE_RATE
                inputChannelCount = channelCount.coerceIn(1, 8)
                inputPcmEncoding = pcmEncoding
                clearLocked(triggerFadeIn = true)
            }
        }

        fun onPlay() {
            synchronized(bufferLock) {
                if (!isPlaying) {
                    fadeInRemainingFrames = START_FADE_IN_FRAMES
                    smoothedVolume = targetVolume
                    isPlaying = true
                }
            }
        }

        fun onPause() {
            isPlaying = false
        }

        fun onDiscontinuity() {
            synchronized(bufferLock) {
                hasStartTime = false
                consumedOutputFrames = 0L
                fadeInRemainingFrames = START_FADE_IN_FRAMES
            }
        }

        fun flush() {
            synchronized(bufferLock) {
                clearLocked(triggerFadeIn = true)
            }
        }

        fun resetAll() {
            synchronized(bufferLock) {
                isPlaying = false
                clearLocked(triggerFadeIn = false)
            }
        }

        private fun clearLocked(triggerFadeIn: Boolean) {
            readFrameIndex = 0
            writeFrameIndex = 0
            bufferedFrames = 0
            inputEnded = false
            hasStartTime = false
            startPresentationTimeUs = 0L
            consumedOutputFrames = 0L
            resamplePhase = 0.0
            hasPrevSample = false
            prevL = 0f
            prevR = 0f
            fadeInRemainingFrames = if (triggerFadeIn) START_FADE_IN_FRAMES else 0
        }

        fun hasPendingData(): Boolean = synchronized(bufferLock) { bufferedFrames > 0 }

        fun isEnded(): Boolean = synchronized(bufferLock) { inputEnded && bufferedFrames == 0 }

        fun currentPositionUs(): Long {
            synchronized(bufferLock) {
                if (!hasStartTime) return AudioSink.CURRENT_POSITION_NOT_SET
                val playedUs = (consumedOutputFrames * 1_000_000L) / STAGE_SAMPLE_RATE
                return startPresentationTimeUs + playedUs
            }
        }

        fun offerBuffer(buffer: ByteBuffer, presentationTimeUs: Long): Boolean {
            val remainingBytes = buffer.remaining()
            if (remainingBytes <= 0) return true

            val bytesPerSample = bytesPerPcmSample(inputPcmEncoding)
            val bytesPerInputFrame = bytesPerSample * inputChannelCount
            if (bytesPerInputFrame <= 0) return true

            val inputFrames = remainingBytes / bytesPerInputFrame
            if (inputFrames <= 0) {
                buffer.position(buffer.limit())
                return true
            }

            val ratio = STAGE_SAMPLE_RATE.toDouble() / inputSampleRate.toDouble()
            val estimatedOutFrames = (inputFrames * ratio).toInt() + 4

            synchronized(bufferLock) {
                val freeFrames = CHANNEL_RING_CAPACITY_FRAMES - bufferedFrames
                if (freeFrames < estimatedOutFrames && bufferedFrames > 0) {
                    return false
                }

                if (!hasStartTime) {
                    startPresentationTimeUs = presentationTimeUs
                    consumedOutputFrames = 0L
                    hasStartTime = true
                }

                val savedOrder = buffer.order()
                buffer.order(ByteOrder.LITTLE_ENDIAN)
                try {
                    if (inputSampleRate == STAGE_SAMPLE_RATE) {
                        for (i in 0 until inputFrames) {
                            val l = readSampleAsShortFloat(buffer, inputPcmEncoding)
                            val r = if (inputChannelCount >= 2) {
                                readSampleAsShortFloat(buffer, inputPcmEncoding)
                            } else {
                                l
                            }
                            if (inputChannelCount > 2) {
                                skipExtraChannels(buffer, inputChannelCount - 2, bytesPerSample)
                            }
                            writeRingFrameLocked(l, r)
                            prevL = l
                            prevR = r
                            hasPrevSample = true
                        }
                    } else {
                        val step = inputSampleRate.toDouble() / STAGE_SAMPLE_RATE.toDouble()
                        for (i in 0 until inputFrames) {
                            val curL = readSampleAsShortFloat(buffer, inputPcmEncoding)
                            val curR = if (inputChannelCount >= 2) {
                                readSampleAsShortFloat(buffer, inputPcmEncoding)
                            } else {
                                curL
                            }
                            if (inputChannelCount > 2) {
                                skipExtraChannels(buffer, inputChannelCount - 2, bytesPerSample)
                            }

                            if (!hasPrevSample) {
                                prevL = curL
                                prevR = curR
                                hasPrevSample = true
                                resamplePhase = 0.0
                                writeRingFrameLocked(curL, curR)
                                resamplePhase += step
                            } else {
                                while (resamplePhase < 1.0) {
                                    val t = resamplePhase.toFloat()
                                    val outL = prevL + (curL - prevL) * t
                                    val outR = prevR + (curR - prevR) * t
                                    writeRingFrameLocked(outL, outR)
                                    resamplePhase += step
                                }
                                resamplePhase -= 1.0
                                prevL = curL
                                prevR = curR
                            }
                        }
                    }
                    val leftover = buffer.remaining()
                    if (leftover in 1 until bytesPerInputFrame) {
                        buffer.position(buffer.limit())
                    }
                } finally {
                    buffer.order(savedOrder)
                }
                return true
            }
        }

        private fun writeRingFrameLocked(l: Float, r: Float) {
            if (bufferedFrames >= CHANNEL_RING_CAPACITY_FRAMES) {
                readFrameIndex = (readFrameIndex + 1) % CHANNEL_RING_CAPACITY_FRAMES
                bufferedFrames--
            }
            val base = writeFrameIndex * STAGE_CHANNELS
            ring[base] = l.coerceIn(-32768f, 32767f).roundToInt().toShort()
            ring[base + 1] = r.coerceIn(-32768f, 32767f).roundToInt().toShort()
            writeFrameIndex = (writeFrameIndex + 1) % CHANNEL_RING_CAPACITY_FRAMES
            bufferedFrames++
        }

        fun mixInto(mixFloat: FloatArray, scratch: ShortArray, frameCount: Int) {
            var pulledFrames: Int
            var fadeRem: Int
            synchronized(bufferLock) {
                pulledFrames = min(frameCount, bufferedFrames)
                if (pulledFrames <= 0) return
                var dst = 0
                for (i in 0 until pulledFrames) {
                    val src = readFrameIndex * STAGE_CHANNELS
                    scratch[dst++] = ring[src]
                    scratch[dst++] = ring[src + 1]
                    readFrameIndex = (readFrameIndex + 1) % CHANNEL_RING_CAPACITY_FRAMES
                }
                bufferedFrames -= pulledFrames
                consumedOutputFrames += pulledFrames
                fadeRem = fadeInRemainingFrames
                fadeInRemainingFrames = max(0, fadeInRemainingFrames - pulledFrames)
            }

            val tgtVol = targetVolume
            var curVol = smoothedVolume
            val fadeTotal = START_FADE_IN_FRAMES.toFloat().coerceAtLeast(1f)

            for (i in 0 until pulledFrames) {
                val diff = tgtVol - curVol
                curVol = if (abs(diff) <= VOLUME_RAMP_PER_FRAME) {
                    tgtVol
                } else if (diff > 0f) {
                    curVol + VOLUME_RAMP_PER_FRAME
                } else {
                    curVol - VOLUME_RAMP_PER_FRAME
                }

                val gain = if (fadeRem > 0) {
                    val ramp = 1f - (fadeRem / fadeTotal)
                    fadeRem--
                    curVol * ramp.coerceIn(0f, 1f)
                } else {
                    curVol
                }

                val idx = i * STAGE_CHANNELS
                mixFloat[idx] += scratch[idx] * gain
                mixFloat[idx + 1] += scratch[idx + 1] * gain
            }
            smoothedVolume = curVol
        }
    }

    private fun bytesPerPcmSample(encoding: Int): Int = when (encoding) {
        C.ENCODING_PCM_8BIT -> 1
        C.ENCODING_PCM_16BIT -> 2
        C.ENCODING_PCM_24BIT -> 3
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
        else -> 0
    }

    private fun readSampleAsShortFloat(buffer: ByteBuffer, encoding: Int): Float = when (encoding) {
        C.ENCODING_PCM_16BIT -> buffer.short.toFloat()
        C.ENCODING_PCM_8BIT -> (((buffer.get().toInt() and 0xFF) - 128) shl 8).toFloat()
        C.ENCODING_PCM_24BIT -> {
            val b0 = buffer.get().toInt() and 0xFF
            val b1 = buffer.get().toInt() and 0xFF
            val b2 = buffer.get().toInt()
            val sample24 = (b2 shl 16) or (b1 shl 8) or b0
            (sample24 shr 8).toFloat()
        }
        C.ENCODING_PCM_32BIT -> (buffer.int shr 16).toFloat()
        C.ENCODING_PCM_FLOAT -> (buffer.float.coerceIn(-1f, 1f) * 32767f)
        else -> 0f
    }

    private fun skipExtraChannels(buffer: ByteBuffer, count: Int, bytesPerSample: Int) {
        val skip = count * bytesPerSample
        val nextPos = min(buffer.limit(), buffer.position() + skip)
        buffer.position(nextPos)
    }

    private class StageAudioSink(
        delegate: AudioSink,
        private val channel: StageChannel
    ) : ForwardingAudioSink(delegate) {

        @Volatile
        private var sinkListener: AudioSink.Listener? = null

        @Volatile
        private var playbackParams: PlaybackParameters = PlaybackParameters.DEFAULT

        @Volatile
        private var skipSilence: Boolean = false

        @Volatile
        private var audioAttrs: AudioAttributes = AudioAttributes.DEFAULT

        override fun setListener(listener: AudioSink.Listener) {
            sinkListener = listener
        }

        override fun supportsFormat(format: Format): Boolean {
            return getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED
        }

        override fun getFormatSupport(format: Format): Int {
            if (format.sampleMimeType != MimeTypes.AUDIO_RAW) {
                return AudioSink.SINK_FORMAT_UNSUPPORTED
            }
            val supportedEncoding = when (format.pcmEncoding) {
                C.ENCODING_PCM_8BIT,
                C.ENCODING_PCM_16BIT,
                C.ENCODING_PCM_24BIT,
                C.ENCODING_PCM_32BIT,
                C.ENCODING_PCM_FLOAT -> true
                else -> false
            }
            if (!supportedEncoding) return AudioSink.SINK_FORMAT_UNSUPPORTED
            if (format.channelCount !in 1..8 || format.sampleRate <= 0) {
                return AudioSink.SINK_FORMAT_UNSUPPORTED
            }
            return AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
        }

        override fun configure(
            inputFormat: Format,
            specifiedBufferSize: Int,
            outputChannels: IntArray?
        ) {
            if (!channels.contains(channel)) {
                channels.add(channel)
            }
            channel.configureFormat(
                sampleRate = inputFormat.sampleRate,
                channelCount = inputFormat.channelCount,
                pcmEncoding = inputFormat.pcmEncoding
            )
        }

        override fun play() {
            channel.onPlay()
            ensureStageStartedAndWake()
        }

        override fun pause() {
            channel.onPause()
        }

        override fun handleDiscontinuity() {
            channel.onDiscontinuity()
            sinkListener?.onPositionDiscontinuity()
        }

        override fun handleBuffer(
            buffer: ByteBuffer,
            presentationTimeUs: Long,
            encodedAccessUnitCount: Int
        ): Boolean {
            return channel.offerBuffer(buffer, presentationTimeUs)
        }

        override fun playToEndOfStream() {
            channel.inputEnded = true
        }

        override fun isEnded(): Boolean = channel.isEnded()

        override fun hasPendingData(): Boolean = channel.hasPendingData()

        override fun getCurrentPositionUs(sourceEnded: Boolean): Long = channel.currentPositionUs()

        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
            playbackParams = playbackParameters
        }

        override fun getPlaybackParameters(): PlaybackParameters = playbackParams

        override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {
            skipSilence = skipSilenceEnabled
        }

        override fun getSkipSilenceEnabled(): Boolean = skipSilence

        override fun setAudioAttributes(audioAttributes: AudioAttributes) {
            audioAttrs = audioAttributes
        }

        override fun getAudioAttributes(): AudioAttributes = audioAttrs

        override fun setAudioSessionId(audioSessionId: Int) {
            if (audioSessionId != C.AUDIO_SESSION_ID_UNSET && audioSessionId > 0) {
                synchronized(stageLock) {
                    if (sharedSessionId == C.AUDIO_SESSION_ID_UNSET || sharedSessionId <= 0) {
                        sharedSessionId = audioSessionId
                    }
                }
            }
        }

        override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) {
            // 単一常設ステージでは AuxEffect を個別適用しない
        }

        override fun setVolume(volume: Float) {
            channel.targetVolume = volume.coerceIn(0f, 1f)
        }

        override fun flush() {
            channel.flush()
        }

        override fun reset() {
            channel.resetAll()
        }

        override fun release() {
            channel.resetAll()
            channels.remove(channel)
        }
    }
}
