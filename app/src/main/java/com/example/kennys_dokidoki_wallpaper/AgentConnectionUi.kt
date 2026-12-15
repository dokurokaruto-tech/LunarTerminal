package com.example.kennys_dokidoki_wallpaper

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog

object AgentConnectionUi {
    private const val TAG = "AgentConnectionUi"

    fun showDiagnosis(context: Context, diagnosis: AgentConnectionDiagnosis, title: String = "PC接続の失敗") {
        if (!canShowDialog(context)) {
            Log.w(TAG, "Skip showDiagnosis because host activity is not running: $title")
            return
        }
        val text = diagnosis.displayText()
        val dialog = AlertDialog.Builder(context, R.style.Theme_Kennys_dokidoki_wallpaper)
            .setTitle(title)
            .setMessage(text)
            .setPositiveButton("閉じる", null)
            .setNeutralButton("コピー") { _, _ -> copy(context, text) }
            .setNegativeButton("ログ全部") { _, _ -> showLog(context) }
            .create()
        if (!safeShow(dialog)) return
        dialog.findViewById<TextView>(android.R.id.message)?.apply {
            setTextIsSelectable(true)
            textSize = 13f
        }
    }

    fun showLog(context: Context) {
        if (!canShowDialog(context)) {
            Log.w(TAG, "Skip showLog because host activity is not running")
            return
        }
        val text = AgentConnectionLog.formatAll(context)
        val dialog = AlertDialog.Builder(context, R.style.Theme_Kennys_dokidoki_wallpaper)
            .setTitle("PC接続ログ")
            .setMessage(text)
            .setPositiveButton("閉じる", null)
            .setNeutralButton("コピー") { _, _ -> copy(context, text) }
            .create()
        if (!safeShow(dialog)) return
        dialog.findViewById<TextView>(android.R.id.message)?.apply {
            setTextIsSelectable(true)
            textSize = 12f
        }
    }

    fun copy(context: Context, text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("pc_connection_log", text))
        Toast.makeText(context, "接続ログをコピーした。", Toast.LENGTH_SHORT).show()
    }

    private fun canShowDialog(context: Context): Boolean {
        val activity = context.findHostActivity() ?: return false
        return !activity.isFinishing && !activity.isDestroyed
    }

    private fun safeShow(dialog: AlertDialog): Boolean {
        return try {
            dialog.show()
            true
        } catch (error: WindowManager.BadTokenException) {
            Log.w(TAG, "Skip dialog.show() due to invalid window token", error)
            false
        } catch (error: IllegalStateException) {
            Log.w(TAG, "Skip dialog.show() due to illegal activity state", error)
            false
        }
    }

    private fun Context.findHostActivity(): Activity? {
        var current: Context? = this
        while (current is ContextWrapper) {
            if (current is Activity) return current
            val next = current.baseContext
            if (next === current) return null
            current = next
        }
        return current as? Activity
    }
}
