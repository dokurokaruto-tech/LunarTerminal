package com.example.kennys_dokidoki_wallpaper

import android.content.Context

/**
 * SharedPreferences ベースの演出オーバーレイ設定永続化ストア。
 * 宣言的ルール（JSON）と全体有効/無効を再起動後も保持する。
 */
internal object TransitionOverlayStore {

    private const val PREFS_NAME = "lunar_transition_overlay_prefs"
    private const val KEY_CONFIG_JSON = "overlay_config_json"

    fun load(context: Context): TransitionOverlayConfig {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_CONFIG_JSON, null)
        return TransitionOverlayConfig.fromJsonString(raw)
    }

    fun save(context: Context, config: TransitionOverlayConfig) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_CONFIG_JSON, config.toJson().toString()).apply()
    }

    fun update(context: Context, transform: (TransitionOverlayConfig) -> TransitionOverlayConfig): TransitionOverlayConfig {
        val updated = transform(load(context))
        save(context, updated)
        return updated
    }

    fun resetToDemoDefaults(context: Context): TransitionOverlayConfig {
        val defaults = TransitionOverlayConfig()
        save(context, defaults)
        return defaults
    }

    fun buildSummaryText(context: Context): String {
        val cfg = load(context)
        if (!cfg.globalEnabled) return "無効（全トリガー停止中）"
        val activeCount = cfg.rules.count { it.enabled }
        return "有効 · ルール ${activeCount}/${cfg.rules.size} 件"
    }
}
