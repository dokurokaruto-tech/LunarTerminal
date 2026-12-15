package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** サムネイルキャッシュではなく、保存先・ギャラリー登録済みの原画像を確認する。 */
object GeneratedSavedImages {
    private const val PREFS = "settings"
    private const val SAVE_FOLDER = "gen_save_folder_uri"

    suspend fun contains(context: Context, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        val ref = GeneratedImageIdentity.remoteRef(uri.toString())
        if (ref != null) {
            val savedKeys = keys(context, ref.date)
            return@withContext GeneratedSavedPolicy.isSaved(uri.toString(), savedKeys)
        }
        try {
            val file = when (uri.scheme) {
                "content" -> DocumentFile.fromSingleUri(context, uri)
                "file" -> uri.path?.let { DocumentFile.fromFile(File(it)) }
                else -> null
            }
            file != null && file.isFile && file.canRead() && file.length() > 0L
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    suspend fun keys(context: Context, date: String): Set<String> = withContext(Dispatchers.IO) {
        val result = mutableSetOf<String>()

        fun register(fileName: String) {
            result.addAll(GeneratedImageIdentity.savedMatchKeys(date, fileName))
        }

        // 1. 手動設定の SAF 保存先フォルダ（日付サブフォルダおよび直下）を確認
        val rootUri = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(SAVE_FOLDER, null)
        if (!rootUri.isNullOrBlank()) {
            try {
                val root = DocumentFile.fromTreeUri(context, Uri.parse(rootUri))
                val folder = root?.findFile(date)?.takeIf { it.isDirectory }
                folder?.listFiles()?.forEach { file ->
                    val name = file.name ?: return@forEach
                    if (file.isFile && file.length() > 0L) {
                        register(name)
                    }
                }
                root?.listFiles()?.forEach { file ->
                    val name = file.name ?: return@forEach
                    if (file.isFile && file.length() > 0L) {
                        register(name)
                    }
                }
            } catch (_: SecurityException) {
            } catch (_: IllegalArgumentException) {
            }
        }

        // 2. アプリ共通の永続保存先 (MyDigitalRecord/visual/images/<date>/ および直下) を確認
        runCatching {
            val visualRoot = PersistentStorageResolver.visualImagesDir(context)
            val dateDir = File(visualRoot, date)
            if (dateDir.isDirectory) {
                dateDir.listFiles()?.forEach { file ->
                    if (file.isFile && file.length() > 0L) {
                        register(file.name)
                    }
                }
            }
            if (visualRoot.isDirectory) {
                visualRoot.listFiles()?.forEach { file ->
                    if (file.isFile && file.length() > 0L) {
                        register(file.name)
                    }
                }
            }
        }

        // 3. ギャラリー（DataManager.allImages）に登録済みのローカル保存画像も照合
        // （SDカード保存先・別フォルダ・日付またぎ・他端末からのクラウド同期済み画像を取りこぼさない）
        runCatching {
            val snapshot = ArrayList(DataManager.allImages)
            for (entry in snapshot) {
                val uriStr = entry.uri.toString()
                if (uriStr.startsWith("http://", ignoreCase = true) || uriStr.startsWith("https://", ignoreCase = true)) {
                    continue
                }
                GeneratedImageIdentity.extractFileNameFromUri(uriStr)?.let(::register)
            }
        }

        result
    }
}
