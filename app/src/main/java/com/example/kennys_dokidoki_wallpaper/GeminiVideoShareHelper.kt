package com.example.kennys_dokidoki_wallpaper

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale

/**
 * ローカルの動画・画像・ファイルを Gemini アプリ（com.google.android.apps.bard）
 * または Android 標準の共有シートへ転送するヘルパー。
 */
object GeminiVideoShareHelper {
    const val GEMINI_PACKAGE = "com.google.android.apps.bard"

    fun resolveContentUri(context: Context, file: File): Uri {
        val authority = "${context.packageName}.updater.fileprovider"
        return FileProvider.getUriForFile(context, authority, file)
    }

    fun inferMimeType(file: File): String {
        val ext = file.extension.lowercase(Locale.US)
        return when (ext) {
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "mov" -> "video/quicktime"
            "3gp" -> "video/3gpp"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "wav" -> "audio/wav"
            "pdf" -> "application/pdf"
            "txt", "md", "json", "js", "html", "css", "kt" -> "text/plain"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
        }
    }

    /**
     * Gemini アプリへ直接転送を試み、未インストールまたは起動不可の場合は共有シートへフォールバックする。
     * Android 11+ パッケージ可視性制限下でも確実に動くよう直接 startActivity + 明示的 URI 権限付与を行う。
     */
    fun shareToGemini(context: Context, file: File): Boolean {
        if (!file.exists() || !file.isFile) {
            Toast.makeText(context, "送信するファイルが見つかりません", Toast.LENGTH_SHORT).show()
            return false
        }
        val uri = runCatching { resolveContentUri(context, file) }.getOrElse { err ->
            Toast.makeText(context, "共有URIの生成に失敗しました: ${err.message}", Toast.LENGTH_LONG).show()
            return false
        }
        val mime = inferMimeType(file)

        runCatching {
            context.grantUriPermission(GEMINI_PACKAGE, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        val directIntent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            setPackage(GEMINI_PACKAGE)
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val directOk = runCatching {
            context.startActivity(directIntent)
            true
        }.getOrDefault(false)

        if (directOk) return true

        Toast.makeText(context, "Geminiアプリへ直接送信できないため共有メニューを開きます", Toast.LENGTH_SHORT).show()
        return shareWithChooser(context, file)
    }

    /**
     * Android 標準の共有シートでファイルを共有する。
     */
    fun shareWithChooser(context: Context, file: File): Boolean {
        if (!file.exists() || !file.isFile) {
            Toast.makeText(context, "共有するファイルが見つかりません", Toast.LENGTH_SHORT).show()
            return false
        }
        val uri = runCatching { resolveContentUri(context, file) }.getOrElse { err ->
            Toast.makeText(context, "共有URIの生成に失敗しました: ${err.message}", Toast.LENGTH_LONG).show()
            return false
        }
        val mime = inferMimeType(file)

        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(sendIntent, "ファイルを共有 / Geminiへ送信").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return runCatching {
            context.startActivity(chooser)
            true
        }.getOrElse { err ->
            Toast.makeText(context, "共有メニューを開けませんでした: ${err.message}", Toast.LENGTH_LONG).show()
            false
        }
    }
}
