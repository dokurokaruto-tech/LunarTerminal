package com.example.kennys_dokidoki_wallpaper

import android.app.Application
import android.content.Context

/**
 * アプリ（＝プロセス）の起動処理を担う Application クラスじゃ。
 *
 * 壁紙の「チャット用 / ホーム画面用」切り替えは `is_chat_active` という設定値で行っている。
 * これが前回の起動でチャットを開いたままプロセスが落とされた場合などに `true` のまま残ると、
 * ホーム画面なのにチャット用のイメージセットが表示されてしまうバグになる。
 *
 * プロセスが新しく作られた時点ではチャットは絶対に開いていないので、
 * ここで必ず `false` に戻すことでバグを防ぐ。
 * （チャット画面を開いたときに onResume で改めて `true` にする）
 */
class KennysApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        LunarCrashReporter.install(this)
        getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("is_chat_active", false)
            .apply()
        // 壁紙・ギャラリー等どの画面でイメージセットの現在画像やチャット設定を変えても自動Pushされるよう常時監視
        ChatRealtimeCloudSync.installGlobalSettingsObserver(this)
        OriginalImageMemoryCache.initialize(this)
        ImageMemoryGovernor.start(this)
        // 起動描画やメインスレッドの ANR を防ぐため、共有ストレージ I/O や Drive 初期化は裏スレッドで順次実行する
        Thread({
            // 共有ストレージに保存された Drive 接続・保存先設定があれば再インストール後も自動復元する
            runCatching { PersistentSyncConfigStore.restoreIfNeeded(this@KennysApplication) }
            // ストリーム再生用の一時キャッシュ破棄
            runCatching { MusicOnlineSearchService.clearEphemeralCache(this@KennysApplication) }
            // Drive 認証キャッシュが期限切れ／残り僅かな場合のみ裏で1回プリウォームする
            runCatching { DriveSessionCache.warmUpInBackground(this@KennysApplication) }
            // アプリ更新後の初回起動時のみ、既存の devices/registry.json へこの端末のバージョンを1回自動反映する
            runCatching { DeviceProfileStore.syncRegistryIfAppVersionChangedAsync(this@KennysApplication) }
        }, "LunarStartupInit").start()
        // 開いていない間は心拍・監視・RAM画像を全て捨てる省電力思想の入り口。
        AppPowerGovernor.install(this)
        // アプリ内全画面の演出オーバーレイ機構（システムオーバーレイ権限不要）を登録
        TransitionOverlayManager.install(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        ImageMemoryGovernor.onTrimMemory(this, level)
        MusicPlayerController.onTrimMemory(level)
        ShutterAssetResolver.onTrimMemory(level)
        TinyAsrEngine.onTrimMemory(level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        ImageMemoryGovernor.onLowMemory(this)
        MusicPlayerController.onLowMemory()
        ShutterAssetResolver.onLowMemory()
        TinyAsrEngine.unloadNow()
    }
}
