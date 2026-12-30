package com.example.kennys_dokidoki_wallpaper

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.webkit.URLUtil
import androidx.core.app.NotificationCompat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class LunarScriptItem(
    val fileName: String,
    val name: String,
    val description: String,
    val icon: String,
    val version: String,
    val code: String,
    val updatedAtMs: Long,
    val isFromDrive: Boolean
)

data class ScriptSyncResult(
    val syncedCount: Int,
    val scriptsFolderId: String,
    val message: String
)

data class PickedFileInfo(
    val id: String,
    val uri: Uri,
    val name: String,
    val size: Long,
    val mimeType: String
)

internal object LunarScriptRepository {

    private const val SCRIPTS_DIR_NAME = "lunar_scripts"
    private const val DEFAULT_SCRIPT_FILE = "split_upload_10mb.js"

    private val DEFAULT_SPLIT_SCRIPT = """
// @name 10MB分割アップローダー
// @description 選択した動画や大容量ファイルを9MB以下に分割（.001/.002…）し、Googleドライブへ直接アップロードします
// @icon 📦
// @version 1.0

async function main() {
  Lunar.log("ファイルを選択してください...");
  const file = await Lunar.pickFile("*/*");
  if (!file) {
    Lunar.log("キャンセルされました。");
    return;
  }

  const sizeMb = (file.size / (1024 * 1024)).toFixed(2);
  Lunar.log(`選択ファイル: ${'$'}{file.name} (${'$'}{sizeMb} MB)`);

  const chunkInput = await Lunar.prompt(
    "1パーツあたりの最大サイズ (MB)",
    "9",
    "Gemini の Drive 読み込み上限 (10MB) 以下にするため 9 がおすすめです"
  );
  if (chunkInput === null) {
    Lunar.log("キャンセルされました。");
    return;
  }

  const chunkMb = Math.max(1, Math.min(9.5, parseFloat(chunkInput) || 9));
  const estParts = Math.max(1, Math.ceil(file.size / (chunkMb * 1024 * 1024)));

  const ok = await Lunar.confirm(
    "分割アップロードの確認",
    `「${'$'}{file.name}」(${'$'}{sizeMb} MB) を約 ${'$'}{chunkMb} MB ずつ ${'$'}{estParts} パートに分割して、Googleドライブの My digital record/splits へアップロードしますか？`
  );
  if (!ok) {
    Lunar.log("キャンセルされました。");
    return;
  }

  const result = await Lunar.splitAndUploadToDrive(file.id, chunkMb, "");
  Lunar.log(`完了！ フォルダ: My digital record/splits/${'$'}{result.folderName}`);
  Lunar.log(`アップロード数: ${'$'}{result.partsCount} パート (+ manifest.json)`);

  const summary = `Driveの「My digital record/splits/${'$'}{result.folderName}」に「${'$'}{file.name}」を${'$'}{result.partsCount}分割してアップロードしたよ！結合して確認して！`;
  Lunar.copy(summary);
  Lunar.toast("完了メッセージをコピーしました");
}
""".trimIndent()

    private fun scriptsDir(context: Context): File {
        val dir = File(context.applicationContext.filesDir, SCRIPTS_DIR_NAME)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun loadLocalScripts(context: Context): List<LunarScriptItem> {
        val dir = scriptsDir(context)
        val existing = dir.listFiles { f -> f.isFile && f.name.endsWith(".js", ignoreCase = true) }
            .orEmpty()
        if (existing.isEmpty()) {
            val seed = File(dir, DEFAULT_SCRIPT_FILE)
            runCatching { seed.writeText(DEFAULT_SPLIT_SCRIPT, Charsets.UTF_8) }
        }
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".js", ignoreCase = true) }
            .orEmpty()
            .sortedBy { it.name.lowercase(Locale.US) }
        return files.mapNotNull { file ->
            runCatching {
                val code = file.readText(Charsets.UTF_8)
                parseScript(file.name, code, file.lastModified(), isFromDrive = true)
            }.getOrNull()
        }
    }

    fun parseScript(
        fileName: String,
        code: String,
        updatedAtMs: Long,
        isFromDrive: Boolean
    ): LunarScriptItem {
        var name = fileName.removeSuffix(".js")
        var description = "Google Drive から同期されたスクリプト"
        var icon = "⚡"
        var version = "1.0"

        code.lineSequence().take(25).forEach { rawLine ->
            val line = rawLine.trim()
            if (!line.startsWith("//")) return@forEach
            val body = line.removePrefix("//").trim()
            when {
                body.startsWith("@name ") -> name = body.removePrefix("@name ").trim().ifBlank { name }
                body.startsWith("@description ") -> description = body.removePrefix("@description ").trim().ifBlank { description }
                body.startsWith("@icon ") -> icon = body.removePrefix("@icon ").trim().ifBlank { icon }
                body.startsWith("@version ") -> version = body.removePrefix("@version ").trim().ifBlank { version }
            }
        }
        return LunarScriptItem(
            fileName = fileName,
            name = name,
            description = description,
            icon = icon,
            version = version,
            code = code,
            updatedAtMs = updatedAtMs,
            isFromDrive = isFromDrive
        )
    }

    suspend fun syncFromDrive(
        context: Context,
        onStatus: ((String) -> Unit)? = null
    ): ScriptSyncResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) {
            throw IOException("Google Drive 同期設定（GAS URL / トークン）が未設定です。ホーム設定 → クラウドストレージ設定から接続してください。")
        }
        val rootFolderId = DriveRootResolver.getRootFolderId(app)
            ?: throw IOException("My digital record ルートフォルダが未設定です。クラウドストレージ設定からフォルダを選択してください。")

        onStatus?.invoke("Drive セッションを接続中...")
        DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
            onStatus?.invoke("scripts フォルダを確認中...")
            val scriptsFolderId = DriveRootResolver.resolveOrEnsureScriptsFolderId(
                context = app,
                accessToken = session.accessToken,
                rootFolderId = rootFolderId
            ) ?: throw IOException("scripts フォルダの解決に失敗しました。")

            onStatus?.invoke("スクリプト一覧を取得中...")
            val allRemoteFiles = GoogleDriveClient.listFolderFilesDirect(session.accessToken, scriptsFolderId)
            // Drive同期型ストレージエクスプローラーUIがあれば同時に最新化
            allRemoteFiles.entries
                .firstOrNull { it.key.equals(StorageExplorerActivity.EXPLORER_DRIVE_FILENAME, ignoreCase = true) }
                ?.let { (htmlName, htmlId) ->
                    runCatching {
                        val htmlText = GoogleDriveClient.downloadFileTextDirect(session.accessToken, htmlId)
                        File(scriptsDir(app), htmlName).writeText(htmlText, Charsets.UTF_8)
                    }
                }
            val remoteFiles = allRemoteFiles
                .filterKeys { it.endsWith(".js", ignoreCase = true) }

            val dir = scriptsDir(app)
            if (remoteFiles.isEmpty()) {
                return@withValidSession ScriptSyncResult(
                    syncedCount = 0,
                    scriptsFolderId = scriptsFolderId,
                    message = "Drive の scripts フォルダに .js ファイルがまだありません"
                )
            }

            var count = 0
            remoteFiles.entries.sortedBy { it.key.lowercase(Locale.US) }.forEach { (fileName, fileId) ->
                count++
                onStatus?.invoke("同期中 ($count/${remoteFiles.size}): $fileName")
                val text = GoogleDriveClient.downloadFileTextDirect(session.accessToken, fileId)
                val safeName = fileName.replace("/", "_").replace("\\", "_")
                File(dir, safeName).writeText(text, Charsets.UTF_8)
            }

            // Drive 側から消された古い同期済み .js を掃除
            val remoteSafeNames = remoteFiles.keys.map { it.replace("/", "_").replace("\\", "_") }.toSet()
            dir.listFiles { f -> f.isFile && f.name.endsWith(".js", ignoreCase = true) }
                .orEmpty()
                .forEach { localFile ->
                    if (localFile.name !in remoteSafeNames) {
                        localFile.delete()
                    }
                }

            ScriptSyncResult(
                syncedCount = remoteFiles.size,
                scriptsFolderId = scriptsFolderId,
                message = "${remoteFiles.size}件のスクリプトを同期しました"
            )
        }
    }
}

internal object LunarDriveScriptHelper {

    fun queryPickedFileInfo(context: Context, uri: Uri, id: String): PickedFileInfo {
        var displayName = "file.bin"
        var size = -1L
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) {
                        cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
        val mimeType = context.contentResolver.getType(uri) ?: "application/octet-stream"
        return PickedFileInfo(
            id = id,
            uri = uri,
            name = displayName,
            size = size.coerceAtLeast(0L),
            mimeType = mimeType
        )
    }

    private suspend fun <T> withDriveAccess(
        context: Context,
        block: suspend (accessToken: String, rootFolderId: String) -> T
    ): T {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) {
            throw IOException("Google Drive 同期設定が未設定です。")
        }
        val rootFolderId = DriveRootResolver.getRootFolderId(app)
            ?: throw IOException("My digital record ルートフォルダが未設定です。")
        return DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
            block(session.accessToken, rootFolderId)
        }
    }

    private suspend fun resolveAliasFolderId(
        context: Context,
        accessToken: String,
        rootFolderId: String,
        folderIdOrAlias: String
    ): String {
        return when (folderIdOrAlias.trim().lowercase(Locale.US)) {
            "", "root" -> rootFolderId
            "scripts" -> DriveRootResolver.resolveOrEnsureScriptsFolderId(context, accessToken, rootFolderId)
                ?: throw IOException("scripts フォルダを作成できませんでした")
            "splits" -> GoogleDriveClient.ensureSubfolderDirect(
                accessToken = accessToken,
                parentFolderId = rootFolderId,
                defaultName = "splits",
                aliasNames = listOf("splits", "Splits")
            )
            else -> folderIdOrAlias.trim()
        }
    }

    suspend fun splitAndUploadToDrive(
        context: Context,
        fileInfo: PickedFileInfo,
        chunkSizeMb: Double,
        customFolderName: String,
        onProgress: (percent: Int, status: String) -> Unit,
        onLog: (String) -> Unit
    ): JSONObject = withContext(Dispatchers.IO) {
        val safeChunkMb = chunkSizeMb.coerceIn(1.0, 9.5)
        val chunkBytes = (safeChunkMb * 1024.0 * 1024.0).toLong()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
        val baseClean = fileInfo.name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifBlank { "file" }
        val targetFolderName = customFolderName.trim().ifBlank { "${baseClean}_parts_$stamp" }

        onProgress(2, "Google Drive に接続中...")
        withDriveAccess(context) { accessToken, rootFolderId ->
            val splitsRootId = GoogleDriveClient.ensureSubfolderDirect(
                accessToken = accessToken,
                parentFolderId = rootFolderId,
                defaultName = "splits",
                aliasNames = listOf("splits", "Splits")
            )
            val targetFolderId = GoogleDriveClient.ensureSubfolderDirect(
                accessToken = accessToken,
                parentFolderId = splitsRootId,
                defaultName = targetFolderName,
                aliasNames = listOf(targetFolderName)
            )
            onLog("アップロード先を作成: My digital record/splits/$targetFolderName")

            val partsArray = JSONArray()
            val tmpChunk = File(context.cacheDir, "lunar_split_chunk_${System.currentTimeMillis()}.tmp")
            val buffer = ByteArray(64 * 1024)
            var partIndex = 0
            var totalRead = 0L
            val knownTotal = fileInfo.size

            try {
                val input = context.contentResolver.openInputStream(fileInfo.uri)
                    ?: throw IOException("選択されたファイルを開けませんでした。")
                input.use { stream ->
                    var reachedEof = false
                    while (!reachedEof) {
                        var chunkWritten = 0L
                        FileOutputStream(tmpChunk).use { out ->
                            while (chunkWritten < chunkBytes) {
                                val toRead = minOf(buffer.size.toLong(), chunkBytes - chunkWritten).toInt()
                                val n = stream.read(buffer, 0, toRead)
                                if (n == -1) {
                                    reachedEof = true
                                    break
                                }
                                if (n > 0) {
                                    out.write(buffer, 0, n)
                                    chunkWritten += n
                                    totalRead += n
                                }
                            }
                        }
                        if (chunkWritten <= 0L) {
                            break
                        }
                        partIndex++
                        val partName = String.format(Locale.US, "%s.%03d", fileInfo.name, partIndex)
                        val estParts = if (knownTotal > 0L) {
                            ((knownTotal + chunkBytes - 1L) / chunkBytes).toInt().coerceAtLeast(partIndex)
                        } else {
                            partIndex
                        }
                        val partMb = String.format(Locale.US, "%.2f", chunkWritten / (1024.0 * 1024.0))
                        onLog("アップロード中 [$partIndex/$estParts]: $partName ($partMb MB)")

                        val basePercent = if (knownTotal > 0L) {
                            (((totalRead - chunkWritten).toDouble() / knownTotal.toDouble()) * 92.0).toInt().coerceIn(5, 92)
                        } else {
                            (10 + partIndex * 8).coerceAtMost(90)
                        }
                        val partSpan = if (knownTotal > 0L) {
                            ((chunkWritten.toDouble() / knownTotal.toDouble()) * 92.0).toInt().coerceAtLeast(1)
                        } else {
                            5
                        }

                        val uploadedId = GoogleDriveClient.uploadFileDirect(
                            accessToken = accessToken,
                            folderId = targetFolderId,
                            fileName = partName,
                            mimeType = "application/octet-stream",
                            file = tmpChunk,
                            onBytesWritten = { written ->
                                val ratio = (written.toDouble() / chunkWritten.toDouble()).coerceIn(0.0, 1.0)
                                val pct = (basePercent + (partSpan * ratio).toInt()).coerceIn(5, 95)
                                onProgress(pct, "送信中 ($partIndex/$estParts) $partName")
                            }
                        )
                        partsArray.put(
                            JSONObject()
                                .put("index", partIndex)
                                .put("name", partName)
                                .put("size", chunkWritten)
                                .put("driveFileId", uploadedId)
                        )
                    }
                }
            } finally {
                tmpChunk.delete()
            }

            onProgress(96, "manifest.json を保存中...")
            val manifest = JSONObject()
                .put("originalName", fileInfo.name)
                .put("mimeType", fileInfo.mimeType)
                .put("totalBytes", totalRead)
                .put("chunkSizeBytes", chunkBytes)
                .put("partsCount", partIndex)
                .put("parts", partsArray)
                .put("createdAtMs", System.currentTimeMillis())

            GoogleDriveClient.uploadFileDirect(
                accessToken = accessToken,
                folderId = targetFolderId,
                fileName = "manifest.json",
                mimeType = "application/json",
                bytes = manifest.toString(2).toByteArray(Charsets.UTF_8)
            )
            onProgress(100, "完了 ($partIndex パート)")

            JSONObject()
                .put("folderId", targetFolderId)
                .put("folderName", targetFolderName)
                .put("partsCount", partIndex)
                .put("totalBytes", totalRead)
        }
    }

    suspend fun driveList(context: Context, folderIdOrAlias: String): JSONArray = withContext(Dispatchers.IO) {
        withDriveAccess(context) { accessToken, rootFolderId ->
            val targetId = resolveAliasFolderId(context, accessToken, rootFolderId, folderIdOrAlias)
            val map = GoogleDriveClient.listFolderFilesDirect(accessToken, targetId)
            val arr = JSONArray()
            map.entries.sortedBy { it.key.lowercase(Locale.US) }.forEach { (name, id) ->
                arr.put(JSONObject().put("name", name).put("id", id))
            }
            arr
        }
    }

    suspend fun driveEnsureFolder(context: Context, parentIdOrAlias: String, name: String): String =
        withContext(Dispatchers.IO) {
            withDriveAccess(context) { accessToken, rootFolderId ->
                val parentId = resolveAliasFolderId(context, accessToken, rootFolderId, parentIdOrAlias)
                GoogleDriveClient.ensureSubfolderDirect(
                    accessToken = accessToken,
                    parentFolderId = parentId,
                    defaultName = name,
                    aliasNames = listOf(name)
                )
            }
        }

    suspend fun driveReadText(context: Context, fileId: String): String = withContext(Dispatchers.IO) {
        withDriveAccess(context) { accessToken, _ ->
            GoogleDriveClient.downloadFileTextDirect(accessToken, fileId)
        }
    }

    suspend fun driveUploadText(
        context: Context,
        parentIdOrAlias: String,
        fileName: String,
        text: String,
        mimeType: String
    ): JSONObject = withContext(Dispatchers.IO) {
        withDriveAccess(context) { accessToken, rootFolderId ->
            val parentId = resolveAliasFolderId(context, accessToken, rootFolderId, parentIdOrAlias)
            val existing = GoogleDriveClient.listFolderFilesDirect(accessToken, parentId)[fileName]
            val bytes = text.toByteArray(Charsets.UTF_8)
            val id = if (!existing.isNullOrBlank()) {
                GoogleDriveClient.overwriteFileDirect(accessToken, existing, fileName, mimeType, bytes)
                existing
            } else {
                GoogleDriveClient.uploadFileDirect(accessToken, parentId, fileName, mimeType, bytes)
            }
            JSONObject().put("id", id).put("name", fileName)
        }
    }

    private val sharedHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    suspend fun httpRequest(
        url: String,
        method: String,
        headersObj: JSONObject?,
        body: String?,
        timeoutMs: Long
    ): JSONObject = withContext(Dispatchers.IO) {
        val cleanUrl = url.trim()
        if (!cleanUrl.startsWith("http://", ignoreCase = true) && !cleanUrl.startsWith("https://", ignoreCase = true)) {
            throw IllegalArgumentException("URL は http:// または https:// で始まる必要があります")
        }
        val normalizedMethod = method.trim().uppercase(Locale.US).ifBlank { "GET" }
        val safeTimeout = timeoutMs.coerceIn(2_000L, 60_000L)
        val client = sharedHttpClient.newBuilder()
            .connectTimeout(safeTimeout, TimeUnit.MILLISECONDS)
            .readTimeout(safeTimeout, TimeUnit.MILLISECONDS)
            .writeTimeout(safeTimeout, TimeUnit.MILLISECONDS)
            .build()

        var contentType: String? = null
        val reqBuilder = Request.Builder().url(cleanUrl)
        if (headersObj != null) {
            val keys = headersObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = headersObj.optString(k, "")
                if (k.equals("content-type", ignoreCase = true)) {
                    contentType = v
                }
                reqBuilder.header(k, v)
            }
        }

        val allowsBody = normalizedMethod != "GET" && normalizedMethod != "HEAD"
        val reqBody = if (allowsBody) {
            val mediaType = (contentType ?: "application/json; charset=utf-8").toMediaTypeOrNull()
            (body ?: "").toRequestBody(mediaType)
        } else {
            null
        }
        reqBuilder.method(normalizedMethod, reqBody)

        client.newCall(reqBuilder.build()).execute().use { resp ->
            val respBody = resp.body?.string().orEmpty()
            val respHeaders = JSONObject()
            for (i in 0 until resp.headers.size) {
                respHeaders.put(resp.headers.name(i).lowercase(Locale.US), resp.headers.value(i))
            }
            JSONObject()
                .put("ok", resp.isSuccessful)
                .put("status", resp.code)
                .put("headers", respHeaders)
                .put("body", respBody)
        }
    }
}

interface LunarScriptHost {
    suspend fun onPickFile(mimeType: String): PickedFileInfo?
    fun getPickedFile(fileId: String): PickedFileInfo?
    suspend fun onPrompt(title: String, defaultValue: String, hint: String): String?
    suspend fun onConfirm(title: String, message: String): Boolean
    suspend fun onOpenUi(title: String, html: String, bindBridge: (WebView) -> Unit)
    fun onCloseUi()
    fun onLog(message: String)
    fun onProgress(percent: Int, status: String)
    fun onFinished(success: Boolean, errorMessage: String?)
}

class LunarScriptRunner(
    private val context: Context,
    private val host: LunarScriptHost
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var scopeJob: Job = SupervisorJob()
    private var scope: CoroutineScope = CoroutineScope(scopeJob + Dispatchers.IO)
    private var webView: WebView? = null
    private var uiWebView: WebView? = null

    @Volatile
    private var isRunning = false

    fun isRunning(): Boolean = isRunning

    private fun buildLunarBootstrapJs(): String = """
(function() {
  if (window.Lunar && window.__lunarResolve) return;
  let seq = 1;
  const pending = new Map();

  function callNative(method, args) {
    return new Promise((resolve, reject) => {
      const id = seq++;
      pending.set(id, { resolve, reject });
      try {
        AndroidBridge.invoke(id, method, JSON.stringify(args || {}));
      } catch (e) {
        pending.delete(id);
        reject(e);
      }
    });
  }

  window.__lunarResolve = function(id, ok, payloadJson) {
    const p = pending.get(id);
    if (!p) return;
    pending.delete(id);
    try {
      const payload = JSON.parse(payloadJson);
      if (ok) p.resolve(payload);
      else p.reject(new Error(String(payload || "Unknown error")));
    } catch (e) {
      if (ok) p.resolve(payloadJson);
      else p.reject(new Error(String(payloadJson)));
    }
  };

  window.Lunar = {
    log: (msg) => AndroidBridge.log(String(msg == null ? "" : msg)),
    progress: (percent, status) => AndroidBridge.progress(Number(percent) || 0, String(status || "")),
    toast: (msg) => AndroidBridge.toast(String(msg || "")),
    copy: (text) => AndroidBridge.copy(String(text || "")),
    closeUi: () => AndroidBridge.closeUi(),
    openUi: (html, title) => callNative("openUi", {
      html: String(html == null ? "" : html),
      title: String(title || "Lunar Script")
    }),
    httpRequest: (opts) => {
      const o = (typeof opts === "string") ? { url: opts } : (opts || {});
      return callNative("httpRequest", {
        url: String(o.url || ""),
        method: String(o.method || "GET"),
        headers: (o.headers && typeof o.headers === "object") ? o.headers : {},
        body: (o.body == null) ? null : (typeof o.body === "string" ? o.body : JSON.stringify(o.body)),
        timeoutMs: Number(o.timeoutMs) || 20000
      });
    },
    pickFile: (mimeType) => callNative("pickFile", { mimeType: mimeType || "*/*" }),
    prompt: (title, defaultValue, hint) => callNative("prompt", {
      title: String(title || "入力"),
      defaultValue: String(defaultValue == null ? "" : defaultValue),
      hint: String(hint || "")
    }),
    confirm: (title, message) => callNative("confirm", {
      title: String(title || "確認"),
      message: String(message || "")
    }),
    splitAndUploadToDrive: (fileId, chunkSizeMb, folderName) => callNative("splitAndUploadToDrive", {
      fileId: String(fileId || ""),
      chunkSizeMb: Number(chunkSizeMb) || 9,
      folderName: String(folderName || "")
    }),
    driveList: (folderIdOrAlias) => callNative("driveList", { folderId: String(folderIdOrAlias || "root") }),
    driveEnsureFolder: (parentIdOrAlias, name) => callNative("driveEnsureFolder", {
      parentId: String(parentIdOrAlias || "root"),
      name: String(name || "")
    }),
    driveReadText: (fileId) => callNative("driveReadText", { fileId: String(fileId || "") }),
    driveUploadText: (parentIdOrAlias, fileName, text, mimeType) => callNative("driveUploadText", {
      parentId: String(parentIdOrAlias || "root"),
      fileName: String(fileName || "output.txt"),
      text: String(text == null ? "" : text),
      mimeType: String(mimeType || "text/plain")
    }),
    openFocusBrowser: (opts) => callNative("openFocusBrowser", opts || {}),
    openStorageExplorer: (opts) => callNative("openStorageExplorer", opts || {}),
    getDetoxStatus: () => callNative("getDetoxStatus", {}),
    stopDetox: () => callNative("stopDetox", {}),
    setFocusBrowserUiHtml: (html) => callNative("setFocusBrowserUiHtml", { html: String(html == null ? "" : html) }),
    setFocusBrowserAdblockRules: (json) => callNative("setFocusBrowserAdblockRules", { json: String(json == null ? "" : json) }),
    storageGet: (key, defaultValue) => callNative("storageGet", { key: String(key || ""), defaultValue: defaultValue == null ? "" : String(defaultValue) }),
    storageSet: (key, value) => callNative("storageSet", { key: String(key || ""), value: value == null ? "" : String(value) }),
    storageRemove: (key) => callNative("storageRemove", { key: String(key || "") }),
    copyText: (text, label) => callNative("copyText", { text: String(text == null ? "" : text), label: String(label || "LunarScript") }),
    shareText: (text, title) => callNative("shareText", { text: String(text == null ? "" : text), title: String(title || "共有") }),
    download: (url, fileName, headers) => callNative("download", { url: String(url || ""), fileName: String(fileName || ""), headers: headers || {} }),
    openUrl: (url) => callNative("openUrl", { url: String(url || "") }),
    notify: (title, body) => callNative("notify", { title: String(title || "LunarTerminal"), body: String(body || "") })
  };
})();
""".trimIndent()

    private fun injectBridgeIntoHtml(rawHtml: String): String {
        val scriptTag = "<script>\n${buildLunarBootstrapJs()}\n</script>"
        val headMatch = Regex("<head[^>]*>", RegexOption.IGNORE_CASE).find(rawHtml)
        return if (headMatch != null) {
            rawHtml.substring(0, headMatch.range.last + 1) + "\n" + scriptTag + "\n" + rawHtml.substring(headMatch.range.last + 1)
        } else {
            scriptTag + "\n" + rawHtml
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun runScript(script: LunarScriptItem) {
        cancel()
        scopeJob = SupervisorJob()
        scope = CoroutineScope(scopeJob + Dispatchers.IO)
        isRunning = true

        mainHandler.post {
            val wv = WebView(context.applicationContext).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                        consoleMessage?.message()?.let { msg ->
                            host.onLog("[JS] $msg")
                        }
                        return true
                    }
                }
                addJavascriptInterface(JsBridge { webView }, "AndroidBridge")
            }
            webView = wv

            val escapedCode = JSONObject.quote(script.code)
            val html = """
<!doctype html>
<html>
<head><meta charset="utf-8"></head>
<body>
<script>
${buildLunarBootstrapJs()}
(function() {
  async function __run() {
    try {
      const userCode = $escapedCode;
      const AsyncFunction = Object.getPrototypeOf(async function(){}).constructor;
      const fn = new AsyncFunction(userCode + "\n;if (typeof main === 'function') { return await main(); }");
      await fn();
      AndroidBridge.finish(true, "");
    } catch (e) {
      AndroidBridge.finish(false, (e && e.message) ? String(e.message) : String(e));
    }
  }

  setTimeout(__run, 30);
})();
</script>
</body>
</html>
""".trimIndent()

            wv.loadDataWithBaseURL("https://lunar.local/", html, "text/html", "UTF-8", null)
        }
    }

    fun cancel() {
        isRunning = false
        scopeJob.cancel()
        host.onCloseUi()
        mainHandler.post {
            uiWebView = null
            webView?.stopLoading()
            webView?.destroy()
            webView = null
        }
    }

    private fun resolveJs(target: WebView?, callId: Int, ok: Boolean, payloadJson: String) {
        val quoted = JSONObject.quote(payloadJson)
        mainHandler.post {
            target?.evaluateJavascript("window.__lunarResolve($callId, $ok, $quoted);", null)
        }
    }

    private inner class JsBridge(
        private val targetWebViewProvider: () -> WebView?
    ) {
        @JavascriptInterface
        fun log(message: String) {
            host.onLog(message)
        }

        @JavascriptInterface
        fun progress(percent: Int, status: String) {
            host.onProgress(percent.coerceIn(0, 100), status)
        }

        @JavascriptInterface
        fun toast(message: String) {
            mainHandler.post {
                Toast.makeText(context.applicationContext, message, Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun copy(text: String) {
            mainHandler.post {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("LunarScript", text))
            }
        }

        @JavascriptInterface
        fun closeUi() {
            host.onCloseUi()
        }

        @JavascriptInterface
        fun finish(success: Boolean, errorMessage: String) {
            isRunning = false
            host.onFinished(success, errorMessage.takeIf { it.isNotBlank() })
        }

        @JavascriptInterface
        fun invoke(callId: Int, method: String, argsJson: String) {
            scope.launch {
                try {
                    val args = runCatching { JSONObject(argsJson) }.getOrDefault(JSONObject())
                    val resultJson: String = when (method) {
                        "openUi" -> {
                            val title = args.optString("title", "Lunar Script")
                            val rawHtml = args.optString("html", "")
                            val wrapped = injectBridgeIntoHtml(rawHtml)
                            host.onOpenUi(title, wrapped) { dialogWv ->
                                uiWebView = dialogWv
                                dialogWv.addJavascriptInterface(JsBridge { uiWebView }, "AndroidBridge")
                            }
                            uiWebView = null
                            "true"
                        }

                        "httpRequest" -> {
                            val url = args.optString("url", "")
                            val reqMethod = args.optString("method", "GET")
                            val headers = args.optJSONObject("headers")
                            val body = if (args.isNull("body")) null else args.optString("body", "")
                            val timeoutMs = args.optLong("timeoutMs", 20_000L)
                            LunarDriveScriptHelper.httpRequest(url, reqMethod, headers, body, timeoutMs).toString()
                        }
                        "pickFile" -> {
                            val mime = args.optString("mimeType", "*/*").ifBlank { "*/*" }
                            val picked = host.onPickFile(mime)
                            if (picked == null) {
                                "null"
                            } else {
                                JSONObject()
                                    .put("id", picked.id)
                                    .put("name", picked.name)
                                    .put("size", picked.size)
                                    .put("mimeType", picked.mimeType)
                                    .toString()
                            }
                        }

                        "prompt" -> {
                            val value = host.onPrompt(
                                title = args.optString("title", "入力"),
                                defaultValue = args.optString("defaultValue", ""),
                                hint = args.optString("hint", "")
                            )
                            if (value == null) "null" else JSONObject.quote(value)
                        }

                        "confirm" -> {
                            val ok = host.onConfirm(
                                title = args.optString("title", "確認"),
                                message = args.optString("message", "")
                            )
                            ok.toString()
                        }

                        "splitAndUploadToDrive" -> {
                            val fileId = args.optString("fileId", "")
                            val fileInfo = host.getPickedFile(fileId)
                                ?: throw IOException("選択ファイルが見つかりません。")
                            val chunkSizeMb = args.optDouble("chunkSizeMb", 9.0)
                            val folderName = args.optString("folderName", "")
                            LunarDriveScriptHelper.splitAndUploadToDrive(
                                context = context,
                                fileInfo = fileInfo,
                                chunkSizeMb = chunkSizeMb,
                                customFolderName = folderName,
                                onProgress = { pct, status -> host.onProgress(pct, status) },
                                onLog = { msg -> host.onLog(msg) }
                            ).toString()
                        }

                        "driveList" -> {
                            val folderId = args.optString("folderId", "root")
                            LunarDriveScriptHelper.driveList(context, folderId).toString()
                        }

                        "driveEnsureFolder" -> {
                            val parentId = args.optString("parentId", "root")
                            val name = args.optString("name", "")
                            JSONObject.quote(LunarDriveScriptHelper.driveEnsureFolder(context, parentId, name))
                        }

                        "driveReadText" -> {
                            val fileId = args.optString("fileId", "")
                            JSONObject.quote(LunarDriveScriptHelper.driveReadText(context, fileId))
                        }

                        "driveUploadText" -> {
                            val parentId = args.optString("parentId", "root")
                            val fileName = args.optString("fileName", "output.txt")
                            val text = args.optString("text", "")
                            val mimeType = args.optString("mimeType", "text/plain")
                            LunarDriveScriptHelper.driveUploadText(context, parentId, fileName, text, mimeType).toString()
                        }

                        "openStorageExplorer" -> {
                            val initialPath = args.optString("initialPath", "")
                            val autoOpenEditor = args.optBoolean("autoOpenEditor", false)
                            withContext(Dispatchers.Main) {
                                context.startActivity(
                                    StorageExplorerActivity.createIntent(
                                        context = context,
                                        initialFilePath = initialPath.ifBlank { null },
                                        autoOpenEditor = autoOpenEditor
                                    ).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                )
                            }
                            "true"
                        }

                        "openFocusBrowser" -> {
                            val startUrl = args.optString("url", "").trim()
                            val whitelistArr = args.optJSONArray("whitelist") ?: JSONArray()
                            val detoxMinutes = args.optInt("detoxMinutes", 0)
                            val endMs = FocusDetoxStore.startSession(
                                context = context,
                                startUrl = startUrl,
                                whitelistJson = whitelistArr.toString(),
                                detoxMinutes = detoxMinutes
                            )
                            withContext(Dispatchers.Main) {
                                val intent = FocusBrowserActivity.createLaunchIntent(context, startUrl)
                                context.applicationContext.startActivity(intent)
                            }
                            JSONObject()
                                .put("ok", true)
                                .put("detoxActive", FocusDetoxStore.isDetoxActive(context))
                                .put("endTimeMs", endMs)
                                .toString()
                        }

                        "getDetoxStatus" -> {
                            FocusDetoxStore.toStatusJson(context).toString()
                        }

                        "stopDetox" -> {
                            FocusDetoxStore.stopDetox(context)
                            "true"
                        }

                        "setFocusBrowserUiHtml" -> {
                            val html = args.optString("html", "")
                            FocusDetoxStore.saveCustomUiHtml(context, html)
                            "true"
                        }

                        "setFocusBrowserAdblockRules" -> {
                            val json = args.optString("json", "")
                            FocusAdBlockEngine.saveRemoteRulesJson(context, json)
                            "true"
                        }

                        "storageGet" -> {
                            val key = args.optString("key", "").trim()
                            val defVal = args.optString("defaultValue", "")
                            val kv = context.applicationContext.getSharedPreferences("lunar_script_kv_prefs", Context.MODE_PRIVATE)
                            JSONObject.quote(kv.getString(key, defVal) ?: defVal)
                        }

                        "storageSet" -> {
                            val key = args.optString("key", "").trim()
                            if (key.isEmpty()) throw IllegalArgumentException("key が空です")
                            val value = args.optString("value", "")
                            val kv = context.applicationContext.getSharedPreferences("lunar_script_kv_prefs", Context.MODE_PRIVATE)
                            kv.edit().putString(key, value).apply()
                            "true"
                        }

                        "storageRemove" -> {
                            val key = args.optString("key", "").trim()
                            val kv = context.applicationContext.getSharedPreferences("lunar_script_kv_prefs", Context.MODE_PRIVATE)
                            kv.edit().remove(key).apply()
                            "true"
                        }

                        "copyText" -> {
                            val text = args.optString("text", "")
                            val label = args.optString("label", "LunarScript")
                            withContext(Dispatchers.Main) {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText(label, text))
                            }
                            "true"
                        }

                        "shareText" -> {
                            val text = args.optString("text", "")
                            val title = args.optString("title", "共有")
                            withContext(Dispatchers.Main) {
                                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, text)
                                }
                                val chooser = Intent.createChooser(sendIntent, title).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                context.applicationContext.startActivity(chooser)
                            }
                            "true"
                        }

                        "download" -> {
                            val url = args.optString("url", "").trim()
                            if (url.isEmpty()) throw IllegalArgumentException("url が空です")
                            val customName = args.optString("fileName", "").trim()
                            val headersObj = args.optJSONObject("headers")
                            val fileName = customName.ifEmpty {
                                URLUtil.guessFileName(url, null, null).ifBlank { "lunar_dl_${System.currentTimeMillis()}" }
                            }
                            val req = DownloadManager.Request(Uri.parse(url)).apply {
                                setTitle(fileName)
                                setDescription("LunarScript ダウンロード")
                                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                                if (headersObj != null) {
                                    val keys = headersObj.keys()
                                    while (keys.hasNext()) {
                                        val k = keys.next()
                                        val v = headersObj.optString(k, "")
                                        if (k.isNotBlank() && v.isNotBlank()) addRequestHeader(k, v)
                                    }
                                }
                            }
                            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                            val id = dm.enqueue(req)
                            JSONObject().put("ok", true).put("downloadId", id).put("fileName", fileName).toString()
                        }

                        "openUrl" -> {
                            val url = args.optString("url", "").trim()
                            if (url.isEmpty()) throw IllegalArgumentException("url が空です")
                            withContext(Dispatchers.Main) {
                                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                context.applicationContext.startActivity(intent)
                            }
                            "true"
                        }

                        "notify" -> {
                            val title = args.optString("title", "LunarTerminal")
                            val body = args.optString("body", "")
                            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                            val chId = "lunar_script_channel"
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                val ch = NotificationChannel(chId, "Lunar Scripts", NotificationManager.IMPORTANCE_DEFAULT)
                                nm.createNotificationChannel(ch)
                            }
                            val notif = NotificationCompat.Builder(context, chId)
                                .setSmallIcon(android.R.drawable.ic_dialog_info)
                                .setContentTitle(title)
                                .setContentText(body)
                                .setAutoCancel(true)
                                .build()
                            runCatching { nm.notify((System.currentTimeMillis() % 100000L).toInt(), notif) }
                            "true"
                        }

                        else -> throw IllegalArgumentException("未対応のAPIです: $method")
                    }
                    resolveJs(targetWebViewProvider(), callId, true, resultJson)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    resolveJs(targetWebViewProvider(), callId, false, JSONObject.quote(t.message ?: t.javaClass.simpleName))
                }
            }
        }
    }
}
