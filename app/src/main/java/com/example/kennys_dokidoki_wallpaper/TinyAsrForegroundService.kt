package com.example.kennys_dokidoki_wallpaper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * ステータスバーのクイックメニュー等、他アプリ上で TinyASR 音声入力を行う間だけ起動する
 * microphone タイプの軽量フォアグラウンドサービス。
 * Android 11〜15 でバックグラウンドからの AudioRecord が無音化される制約を回避する。
 */
class TinyAsrForegroundService : Service() {

    companion object {
        private const val TAG = "TinyAsrFgs"
        private const val CHANNEL_ID = "lunar_tinyasr_mic_channel"
        private const val NOTIF_ID = 49311
        private const val ACTION_START = "com.example.kennys_dokidoki_wallpaper.ACTION_TINYASR_FGS_START"
        private const val ACTION_STOP = "com.example.kennys_dokidoki_wallpaper.ACTION_TINYASR_FGS_STOP"

        fun start(context: Context) {
            val app = context.applicationContext
            val intent = Intent(app, TinyAsrForegroundService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                ContextCompat.startForegroundService(app, intent)
            }.onFailure { err ->
                Log.w(TAG, "startForegroundService failed (fallback to direct capture): ${err.message}")
            }
        }

        fun stop(context: Context) {
            val app = context.applicationContext
            runCatching {
                app.stopService(Intent(app, TinyAsrForegroundService::class.java))
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForegroundSafely()
            stopSelf()
            return START_NOT_STICKY
        }
        ensureChannel()
        val notif = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "startForeground(microphone) failed: ${t.message}")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopForegroundSafely()
        super.onDestroy()
    }

    private fun stopForegroundSafely() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "TinyASR 音声入力",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "クイックメニューからのオフライン音声入力中のみ表示されます"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("TinyASR 音声入力中")
            .setContentText("オフライン音声認識を実行しています…")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}
