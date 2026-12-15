package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Downloads a remote generated image (Google Drive / PC agent) before registering it in the local wallpaper library. */
object GeneratedImageImporter {
    private val VALID_NAME = Regex("""[A-Za-z0-9._-]+""")

    suspend fun download(context: Context, remoteUri: Uri, date: String): Uri? = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val rootUri = prefs.getString("gen_save_folder_uri", null)?.let(Uri::parse)
        val root = rootUri?.let { DocumentFile.fromTreeUri(context, it)?.takeIf { doc -> doc.exists() && doc.isDirectory } }
        val ref = GeneratedImageIdentity.remoteRef(remoteUri.toString())
        val safeDate = (ref?.date ?: date).takeIf { it.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) } ?: "downloaded"
        val candidateName = (ref?.name ?: remoteUri.lastPathSegment?.substringAfterLast('/'))
            ?.trim()
            ?.takeIf { VALID_NAME.matches(it) }
        val rawName = when {
            candidateName == null -> "${ImageTimestampPolicy.formatPrefix(System.currentTimeMillis())}_GEN.png"
            '.' in candidateName -> candidateName
            else -> "$candidateName.png"
        }
        val createdMs = ImageTimestampPolicy.extractTimestampMs(rawName)
            ?: ImageTimestampPolicy.extractTimestampMs(safeDate)
            ?: System.currentTimeMillis()
        val originalName = ImageTimestampPolicy.ensureTimestampPrefix(rawName, createdMs)

        // 手動 SAF フォルダが未設定なら、アプリ共通の管理フォルダ (MyDigitalRecord/visual/images 直下) へ保存する
        if (root == null) {
            return@withContext saveToPersistentVisualDir(remoteUri, context, safeDate, originalName, rawName)
        }

        val dateFolder = root.findFile(safeDate)?.takeIf { it.isDirectory } ?: root.createDirectory(safeDate)
            ?: return@withContext null

        // Re-importing the same generated image reuses the device file rather than creating "(1)" copies.
        for (existingName in GeneratedImageIdentity.equivalentNames(originalName) + rawName) {
            dateFolder.findFile(existingName)?.takeIf { it.isFile }?.let { return@withContext it.uri }
        }
        val extension = originalName.substringAfterLast('.', "png").lowercase()
        val mime = when (extension) {
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            else -> "image/png"
        }
        val file = dateFolder.createFile(mime, originalName) ?: return@withContext null
        try {
            val cached = OriginalImageMemoryCache.getFile(remoteUri)
            val output = context.contentResolver.openOutputStream(file.uri)
                ?: throw IOException("device save folder is not writable")
            output.use { destination -> cached.inputStream().use { source -> source.copyTo(destination) } }
            file.uri
        } catch (_: Exception) {
            file.delete()
            null
        }
    }

    private suspend fun saveToPersistentVisualDir(
        remoteUri: Uri,
        context: Context,
        safeDate: String,
        originalName: String,
        rawName: String
    ): Uri? {
        val visualRoot = PersistentStorageResolver.visualImagesDir(context).apply { mkdirs() }
        val legacyDateDir = File(visualRoot, safeDate)
        val candidateNames = GeneratedImageIdentity.equivalentNames(originalName) + rawName
        for (candidate in candidateNames) {
            val inRoot = File(visualRoot, candidate)
            if (inRoot.isFile && inRoot.length() > 0L) {
                return Uri.fromFile(inRoot)
            }
            val inLegacyDate = File(legacyDateDir, candidate)
            if (inLegacyDate.isFile && inLegacyDate.length() > 0L) {
                return Uri.fromFile(inLegacyDate)
            }
        }
        // ManagedVisualStorage / VisualCloudDiffSync と一致するよう visual/images 直下へフラット保存する
        val target = File(visualRoot, originalName)
        return runCatching {
            val cached = OriginalImageMemoryCache.getFile(remoteUri)
            cached.copyTo(target, overwrite = true)
            Uri.fromFile(target)
        }.getOrNull()
    }
}
