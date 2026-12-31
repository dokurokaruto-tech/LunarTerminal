package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Typeface
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 画面最上部（ステータスバー）および画面最下部（ジェスチャーバー）のダブルタップで
 * LunarTerminal の簡易クイックメニューを表示する機能の設定ストアおよび設定ダイアログ。
 */
internal object StatusBarQuickMenuStore {

    enum class TriggerZone(
        val id: String,
        val label: String,
        val shortLabel: String
    ) {
        TOP_ONLY("top", "上のみ（ステータスバー）", "上のみ"),
        BOTTOM_ONLY("bottom", "下のみ（ジェスチャーバー）", "下のみ"),
        BOTH("both", "上下の両方（ステータスバー＋ジェスチャーバー）", "上下の両方");

        companion object {
            fun fromId(id: String?): TriggerZone =
                entries.firstOrNull { it.id == id } ?: TOP_ONLY
        }
    }

    private const val PREFS_NAME = "settings"
    private const val KEY_ENABLED = "status_bar_double_tap_menu_enabled"
    private const val KEY_TRIGGER_ZONE = "status_bar_double_tap_trigger_zone"

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _triggerZone = MutableStateFlow(TriggerZone.TOP_ONLY)
    val triggerZone: StateFlow<TriggerZone> = _triggerZone.asStateFlow()

    fun isEnabled(context: Context): Boolean {
        val value = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)
        if (_enabled.value != value) {
            _enabled.value = value
        }
        return value
    }

    fun getTriggerZone(context: Context): TriggerZone {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_TRIGGER_ZONE, TriggerZone.TOP_ONLY.id)
        val zone = TriggerZone.fromId(raw)
        if (_triggerZone.value != zone) {
            _triggerZone.value = zone
        }
        return zone
    }

    fun syncPrefs(context: Context) {
        isEnabled(context)
        getTriggerZone(context)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
        _enabled.value = enabled
    }

    fun setTriggerZone(context: Context, zone: TriggerZone) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TRIGGER_ZONE, zone.id)
            .apply()
        _triggerZone.value = zone
    }

    fun buildSummaryText(context: Context): String {
        val on = isEnabled(context)
        if (!on) {
            return "オフ（上・下バーのダブルタップでクイックメニュー表示）"
        }
        val zone = getTriggerZone(context)
        return if (MusicLockOverlayService.isEnabled(context)) {
            "オン：${zone.shortLabel}（ダブルタップでメニュー表示）"
        } else {
            "オン：${zone.shortLabel}（要：ユーザー補助サービスの有効化）"
        }
    }

    fun showSettingsDialog(context: Context, onChanged: () -> Unit = {}) {
        val currentlyEnabled = isEnabled(context)
        val currentZone = getTriggerZone(context)
        val accessibilityReady = MusicLockOverlayService.isEnabled(context)

        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(14), dp(22), dp(8))
        }

        val statusView = TextView(context).apply {
            text = if (accessibilityReady) {
                "ユーザー補助サービス：有効"
            } else {
                "ユーザー補助サービス：未有効（動作には有効化が必要です）"
            }
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(
                if (accessibilityReady) 0xFF10B981.toInt() else 0xFFF59E0B.toInt()
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
        }
        root.addView(statusView)

        val sectionLabel = TextView(context).apply {
            text = "ダブルタップを有効にする範囲"
            textSize = 13.5f
            setTypeface(Typeface.DEFAULT_BOLD)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(6)
            }
        }
        root.addView(sectionLabel)

        val radioGroup = RadioGroup(context).apply {
            orientation = RadioGroup.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val idOff = 1001
        val idTop = 1002
        val idBottom = 1003
        val idBoth = 1004

        val options = listOf(
            idOff to "オフ（無効）",
            idTop to TriggerZone.TOP_ONLY.label,
            idBottom to TriggerZone.BOTTOM_ONLY.label,
            idBoth to TriggerZone.BOTH.label
        )

        options.forEach { (btnId, label) ->
            val rb = RadioButton(context).apply {
                id = btnId
                text = label
                textSize = 14.5f
                setPadding(dp(8), dp(10), dp(8), dp(10))
                layoutParams = RadioGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            radioGroup.addView(rb)
        }

        val initialCheckedId = when {
            !currentlyEnabled -> idOff
            currentZone == TriggerZone.TOP_ONLY -> idTop
            currentZone == TriggerZone.BOTTOM_ONLY -> idBottom
            else -> idBoth
        }
        radioGroup.check(initialCheckedId)
        root.addView(radioGroup)

        val noteView = TextView(context).apply {
            text = buildString {
                append("【競合対策】\n")
                append("・上バー：下スワイプで通知シェードを引き下ろせます。\n")
                append("・下バー：中央の白いバー付近だけに限定配置し、左右端の「戻る」ジェスチャーを妨げません。\n")
                append("・下バーの上スワイプはホームへ、上スワイプ＋少し長押しはアプリ履歴へ橋渡しします。\n")
                append("・キーボード表示中は下バーを自動で一時オフにし、入力の邪魔を防ぎます。")
            }
            textSize = 12.2f
            alpha = 0.78f
            setLineSpacing(dp(2).toFloat(), 1f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(12)
            }
        }
        root.addView(noteView)

        val scrollView = ScrollView(context).apply {
            addView(root)
        }

        val builder = MaterialAlertDialogBuilder(context)
            .setTitle("画面端ダブルタップメニュー")
            .setView(scrollView)
            .setPositiveButton("保存") { _, _ ->
                when (radioGroup.checkedRadioButtonId) {
                    idOff -> {
                        setEnabled(context, false)
                        onChanged()
                        Toast.makeText(
                            context,
                            "画面端ダブルタップメニューをオフにしました",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    idTop -> {
                        setTriggerZone(context, TriggerZone.TOP_ONLY)
                        setEnabled(context, true)
                        onChanged()
                        showEnabledToast(context, TriggerZone.TOP_ONLY)
                    }
                    idBottom -> {
                        setTriggerZone(context, TriggerZone.BOTTOM_ONLY)
                        setEnabled(context, true)
                        onChanged()
                        showEnabledToast(context, TriggerZone.BOTTOM_ONLY)
                    }
                    idBoth -> {
                        setTriggerZone(context, TriggerZone.BOTH)
                        setEnabled(context, true)
                        onChanged()
                        showEnabledToast(context, TriggerZone.BOTH)
                    }
                }
            }
            .setNegativeButton("キャンセル", null)

        if (!accessibilityReady) {
            builder.setNeutralButton("ユーザー補助を開く") { _, _ ->
                MusicLockOverlayService.openAccessibilitySettings(context)
            }
        }

        builder.show()
    }

    private fun showEnabledToast(context: Context, zone: TriggerZone) {
        val msg = if (MusicLockOverlayService.isEnabled(context)) {
            "クイックメニューを「${zone.shortLabel}」に設定しました"
        } else {
            "「${zone.shortLabel}」に設定しました（動作にはユーザー補助を有効にしてください）"
        }
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }
}
