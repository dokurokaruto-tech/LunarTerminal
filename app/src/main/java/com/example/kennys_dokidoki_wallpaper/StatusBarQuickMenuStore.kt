package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * ステータスバーのダブルタップで LunarTerminal の簡易クイックメニューを表示する機能の
 * 設定ストアおよび設定ダイアログ。
 */
internal object StatusBarQuickMenuStore {

    private const val PREFS_NAME = "settings"
    private const val KEY_ENABLED = "status_bar_double_tap_menu_enabled"

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    fun isEnabled(context: Context): Boolean {
        val value = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)
        if (_enabled.value != value) {
            _enabled.value = value
        }
        return value
    }

    fun syncPrefs(context: Context) {
        isEnabled(context)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
        _enabled.value = enabled
    }

    fun buildSummaryText(context: Context): String {
        val on = isEnabled(context)
        if (!on) {
            return "オフ（ステータスバーのダブルタップで簡易メニューを表示）"
        }
        return if (MusicLockOverlayService.isEnabled(context)) {
            "オン（ステータスバーをダブルタップでメニュー表示）"
        } else {
            "オン（要：ユーザー補助サービスの有効化）"
        }
    }

    fun showSettingsDialog(context: Context, onChanged: () -> Unit = {}) {
        val currentlyEnabled = isEnabled(context)
        val accessibilityReady = MusicLockOverlayService.isEnabled(context)
        val stateLabel = if (currentlyEnabled) "現在：オン" else "現在：オフ"
        val serviceLabel = if (accessibilityReady) {
            "ユーザー補助サービス：有効"
        } else {
            "ユーザー補助サービス：未有効（動作には有効化が必要です）"
        }
        val message = buildString {
            append(stateLabel)
            append("\n")
            append(serviceLabel)
            append("\n\n")
            append("画面最上部のステータスバー領域をダブルタップすると、LunarTerminal のメニュー画面へ移動できる簡易オーバーレイメニューを表示します。")
            append("\n\n")
            append("※通知バーを引き下ろす下スワイプ操作はそのまま利用できます。")
        }

        val builder = MaterialAlertDialogBuilder(context)
            .setTitle("ステータスバーのダブルタップメニュー")
            .setMessage(message)
            .setPositiveButton(if (currentlyEnabled) "オフにする" else "オンにする") { _, _ ->
                val next = !currentlyEnabled
                setEnabled(context, next)
                onChanged()
                val toastText = if (next) {
                    if (MusicLockOverlayService.isEnabled(context)) {
                        "ステータスバーのダブルタップメニューをオンにしました"
                    } else {
                        "オンにしました（動作させるにはユーザー補助を有効にしてください）"
                    }
                } else {
                    "ステータスバーのダブルタップメニューをオフにしました"
                }
                Toast.makeText(context, toastText, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("閉じる", null)

        if (!accessibilityReady) {
            builder.setNeutralButton("ユーザー補助を開く") { _, _ ->
                MusicLockOverlayService.openAccessibilitySettings(context)
            }
        }

        builder.show()
    }
}
