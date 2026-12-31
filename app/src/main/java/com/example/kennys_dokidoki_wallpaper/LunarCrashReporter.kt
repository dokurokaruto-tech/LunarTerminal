package com.example.kennys_dokidoki_wallpaper

import android.app.Activity
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.pm.PackageInfoCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 予期しないクラッシュやフリーズ（ANR・メモリ不足強制終了）のログを自動保存し、
 * 次回起動時に Google Drive (`My digital record/crash_logs`) へ自動アップロードするレポーター。
 */
internal object LunarCrashReporter {

    private const val TAG = "LunarCrashReporter"
    private const val PREFS_NAME = "lunar_crash_reporter_prefs"
    private const val KEY_UNREAD = "has_unread_crash"
    private const val KEY_LAST_EXIT_TS = "last_harvested_exit_ts"
    private const val KEY_LAST_CRASH_TS = "last_uncaught_crash_ts"
    private const val KEY_CRASH_FOLDER_ID = "drive_crash_logs_folder_id"
    private const val KEY_CRASH_FOLDER_ROOT_ID = "drive_crash_logs_root_id"
    private const val CRASH_FILE_NAME = "last_crash_log.txt"
    private const val PENDING_DIR_NAME = "pending_crash_uploads"
    private const val DRIVE_CRASH_FOLDER_NAME = "crash_logs"
    private const val DRIVE_LATEST_FILE_NAME = "latest_crash.txt"
    private const val MAX_STACK_CHARS = 32_000
    private const val MAX_EXIT_TRACE_BYTES = 64 * 1024
    private const val MAX_NATIVE_TOMBSTONE_BYTES = 512 * 1024
    private const val CRASH_DEDUP_WINDOW_MS = 15_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val uploadMutex = Mutex()

    @Volatile
    private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                saveCrash(appContext, thread, throwable)
            }
            previous?.uncaughtException(thread, throwable)
        }
        installMainLooperOsBugGuard()
        // 次回起動時に ANR / ネイティブクラッシュ / メモリ不足終了を回収し、未送信ログを Drive へ自動送信
        scope.launch {
            delay(1_500L)
            runCatching { harvestSystemExitLogs(appContext) }
            runCatching { uploadPendingCrashes(appContext) }
        }
    }

    /**
     * Android 12 (API 31) 系の既知 OS フレームワーク不具合
     * (ViewRootImpl.relayoutWindow -> IWindowSession.relayout -> Parcel.readTypedArray: bad array lengths)
     * による突発的なプロセス終了のみを限定的に吸収し、通常のアプリバグはそのままクラッシュ報告へ流す。
     */
    private fun installMainLooperOsBugGuard() {
        val recentCatchTimestamps = ArrayDeque<Long>()
        Handler(Looper.getMainLooper()).post {
            while (true) {
                try {
                    Looper.loop()
                } catch (t: Throwable) {
                    if (isKnownRelayoutBadArrayLengthsBug(t)) {
                        val now = System.currentTimeMillis()
                        while (recentCatchTimestamps.isNotEmpty() && now - recentCatchTimestamps.first() > 10_000L) {
                            recentCatchTimestamps.removeFirst()
                        }
                        if (recentCatchTimestamps.size < 3) {
                            recentCatchTimestamps.addLast(now)
                            Log.w(TAG, "Recovered from transient Android ViewRootImpl.relayoutWindow bad array lengths OS bug", t)
                            continue
                        }
                    }
                    throw t
                }
            }
        }
    }

    private fun isKnownRelayoutBadArrayLengthsBug(t: Throwable): Boolean {
        if (t !is RuntimeException) return false
        val msg = t.message ?: return false
        if (!msg.contains("bad array lengths", ignoreCase = true)) return false
        val frames = t.stackTrace ?: return false
        var hasParcelReadTypedArray = false
        var hasRelayoutProxy = false
        var hasRelayoutWindow = false
        for (frame in frames) {
            val cls = frame.className
            val method = frame.methodName
            if (cls.startsWith("com.example.kennys_dokidoki_wallpaper")) return false
            if (cls == "android.os.Parcel" && method == "readTypedArray") hasParcelReadTypedArray = true
            if (cls.contains("IWindowSession") && method == "relayout") hasRelayoutProxy = true
            if (cls == "android.view.ViewRootImpl" && method == "relayoutWindow") hasRelayoutWindow = true
        }
        return hasParcelReadTypedArray && hasRelayoutProxy && hasRelayoutWindow
    }

    private fun pendingDir(appContext: Context): File =
        File(appContext.filesDir, PENDING_DIR_NAME).apply { mkdirs() }

    private fun sanitizedModel(): String =
        Build.MODEL.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "device" }

    private fun formatVersionInfo(appContext: Context): String = runCatching {
        val pi = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        "v${pi.versionName ?: "?"} (build ${PackageInfoCompat.getLongVersionCode(pi)})"
    }.getOrDefault("unknown")

    private fun formatMemoryInfo(): String {
        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val maxMb = rt.maxMemory() / (1024L * 1024L)
        return "JavaHeap=${usedMb}MB / ${maxMb}MB"
    }

    private fun saveCrash(appContext: Context, thread: Thread, throwable: Throwable) {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val nowMs = System.currentTimeMillis()
        val versionInfo = formatVersionInfo(appContext)
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(nowMs))
        val fileStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMs))
        val report = buildString {
            appendLine("=== LunarTerminal Crash Report ===")
            appendLine("Type: UNCAUGHT_EXCEPTION")
            appendLine("Time: $time")
            appendLine("App: $versionInfo")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})")
            appendLine("Memory: ${formatMemoryInfo()}")
            appendLine("Thread: ${thread.name}")
            appendLine()
            append(sw.toString().take(MAX_STACK_CHARS))
        }
        File(appContext.filesDir, CRASH_FILE_NAME).writeText(report, Charsets.UTF_8)
        val pendingFile = File(pendingDir(appContext), "crash_${fileStamp}_${sanitizedModel()}.txt")
        pendingFile.writeText(report, Charsets.UTF_8)
        // プロセス終了直前なので同期的に永続化する
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_UNREAD, true)
            .putLong(KEY_LAST_CRASH_TS, nowMs)
            .commit()
    }

    /**
     * Android 11 (API 30) 以降で、前回プロセスの ANR（フリーズ）・ネイティブクラッシュ・
     * メモリ不足強制終了などを OS 履歴から回収して未送信キューへ積む。
     */
    private fun harvestSystemExitLogs(appContext: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        val exits = runCatching {
            am.getHistoricalProcessExitReasons(appContext.packageName, 0, 5)
        }.getOrNull().orEmpty()
        if (exits.isEmpty()) return

        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastHarvestedTs = prefs.getLong(KEY_LAST_EXIT_TS, 0L)
        val lastCrashTs = prefs.getLong(KEY_LAST_CRASH_TS, 0L)
        var maxSeenTs = lastHarvestedTs
        var newestReport: String? = null

        for (info in exits.sortedBy { it.timestamp }) {
            if (info.timestamp <= lastHarvestedTs) continue
            if (info.timestamp > maxSeenTs) maxSeenTs = info.timestamp

            val reasonName = when (info.reason) {
                ApplicationExitInfo.REASON_ANR -> "ANR_FREEZE"
                ApplicationExitInfo.REASON_CRASH -> "CRASH"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "NATIVE_CRASH"
                ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY_OOM"
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE"
                else -> null
            } ?: continue

            val traceText = runCatching {
                info.traceInputStream?.use { input ->
                    val maxBytes = if (info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                        MAX_NATIVE_TOMBSTONE_BYTES
                    } else {
                        MAX_EXIT_TRACE_BYTES
                    }
                    val raw = readStreamLimited(input, maxBytes)
                    if (info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE && isBinaryTombstoneProto(raw)) {
                        parseNativeTombstoneProto(raw) ?: String(raw, 0, minOf(raw.size, MAX_EXIT_TRACE_BYTES), Charsets.UTF_8)
                    } else {
                        String(raw, Charsets.UTF_8)
                    }
                }.orEmpty()
            }.getOrDefault("")

            // Java/Kotlin の未捕捉例外は saveCrash() 側で詳細なスタックトレースを保存済みのため、
            // トレースを持たない OS 側の REASON_CRASH で上書き・重複生成しない
            if (info.reason == ApplicationExitInfo.REASON_CRASH &&
                traceText.isBlank() &&
                lastCrashTs > 0L &&
                kotlin.math.abs(info.timestamp - lastCrashTs) <= CRASH_DEDUP_WINDOW_MS
            ) {
                continue
            }

            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(info.timestamp))
            val fileStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(info.timestamp))
            val pssMb = info.pss / 1024L
            val rssMb = info.rss / 1024L
            val report = buildString {
                appendLine("=== LunarTerminal Process Exit Report ===")
                appendLine("Type: $reasonName (reasonCode=${info.reason}, status=${info.status})")
                appendLine("Time: $time")
                appendLine("App: ${formatVersionInfo(appContext)}")
                appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})")
                appendLine("Process: ${info.processName} (PSS=${pssMb}MB, RSS=${rssMb}MB)")
                appendLine("Description: ${info.description ?: "(none)"}")
                if (traceText.isNotBlank()) {
                    appendLine()
                    appendLine("--- System Trace ---")
                    append(traceText.take(MAX_EXIT_TRACE_BYTES))
                }
            }
            val fileName = "exit_${reasonName.lowercase(Locale.US)}_${fileStamp}_${sanitizedModel()}.txt"
            File(pendingDir(appContext), fileName).writeText(report, Charsets.UTF_8)
            newestReport = report
        }

        if (maxSeenTs > lastHarvestedTs) {
            prefs.edit().putLong(KEY_LAST_EXIT_TS, maxSeenTs).apply()
        }
        if (newestReport != null && !hasUnreadCrash(appContext)) {
            File(appContext.filesDir, CRASH_FILE_NAME).writeText(newestReport, Charsets.UTF_8)
            prefs.edit().putBoolean(KEY_UNREAD, true).apply()
        }
    }

    /** 未送信のクラッシュ・ANRログを Google Drive (`My digital record/crash_logs`) へ送信する */
    fun uploadPendingCrashesInBackground(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            runCatching { uploadPendingCrashes(appContext) }
        }
    }

    private suspend fun uploadPendingCrashes(appContext: Context) {
        uploadMutex.withLock {
            val dir = pendingDir(appContext)
            val pendingFiles = dir.listFiles { f -> f.isFile && f.name.endsWith(".txt") && f.length() > 0L }
                ?.sortedBy { it.lastModified() }
                .orEmpty()
            if (pendingFiles.isEmpty()) return

            val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(appContext)
            if (webAppUrl.isBlank() || token.isBlank()) return
            val rootFolder = DriveRootResolver.getRootFolder(appContext) ?: return

            runCatching {
                DriveSessionCache.withValidSession(appContext, webAppUrl, token) { session ->
                    val crashFolderId = resolveOrEnsureCrashLogsFolderId(
                        appContext = appContext,
                        accessToken = session.accessToken,
                        rootFolderId = rootFolder.first
                    ) ?: return@withValidSession

                    var latestBytes: ByteArray? = null
                    for (file in pendingFiles) {
                        val bytes = runCatching { file.readBytes() }.getOrNull() ?: continue
                        if (bytes.isEmpty()) {
                            file.delete()
                            continue
                        }
                        val uploaded = runCatching {
                            TerminalBridgeEngine.uploadOrOverwrite(
                                accessToken = session.accessToken,
                                folderId = crashFolderId,
                                fileName = file.name,
                                mimeType = "text/plain",
                                bytes = bytes
                            )
                        }.isSuccess
                        if (uploaded) {
                            latestBytes = bytes
                            file.delete()
                        }
                    }
                    if (latestBytes != null) {
                        runCatching {
                            TerminalBridgeEngine.uploadOrOverwrite(
                                accessToken = session.accessToken,
                                folderId = crashFolderId,
                                fileName = DRIVE_LATEST_FILE_NAME,
                                mimeType = "text/plain",
                                bytes = latestBytes
                            )
                        }
                    }
                }
            }.onFailure { err ->
                Log.w(TAG, "Failed to upload crash logs to Drive: ${err.message}")
            }
        }
    }

    private suspend fun resolveOrEnsureCrashLogsFolderId(
        appContext: Context,
        accessToken: String,
        rootFolderId: String
    ): String? {
        val cleanRootId = rootFolderId.trim()
        if (cleanRootId.isEmpty()) return null
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cachedRoot = prefs.getString(KEY_CRASH_FOLDER_ROOT_ID, "").orEmpty()
        val cachedId = prefs.getString(KEY_CRASH_FOLDER_ID, "").orEmpty()
        if (cachedRoot == cleanRootId && cachedId.isNotBlank()) {
            return cachedId
        }
        val resolved = GoogleDriveClient.ensureSubfolderDirect(
            accessToken = accessToken,
            parentFolderId = cleanRootId,
            defaultName = DRIVE_CRASH_FOLDER_NAME,
            aliasNames = listOf("crash_logs", "crash logs", "CrashLogs", "クラッシュログ")
        )
        if (resolved.isNotBlank()) {
            prefs.edit()
                .putString(KEY_CRASH_FOLDER_ROOT_ID, cleanRootId)
                .putString(KEY_CRASH_FOLDER_ID, resolved)
                .apply()
        }
        return resolved.takeIf { it.isNotBlank() }
    }

    fun hasUnreadCrash(context: Context): Boolean {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_UNREAD, false) && File(app.filesDir, CRASH_FILE_NAME).isFile
    }

    fun readLastCrash(context: Context): String? {
        val file = File(context.applicationContext.filesDir, CRASH_FILE_NAME)
        if (!file.isFile) return null
        return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    fun markCrashRead(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_UNREAD, false)
            .apply()
    }

    fun clearCrash(context: Context) {
        val app = context.applicationContext
        File(app.filesDir, CRASH_FILE_NAME).delete()
        markCrashRead(app)
    }

    fun copyCrashForGemini(context: Context, crashText: String? = null): Boolean {
        val crash = crashText?.takeIf { it.isNotBlank() } ?: readLastCrash(context) ?: return false
        val promptText = buildString {
            appendLine("LunarTerminal crashed. Please investigate the cause and fix it.")
            appendLine()
            appendLine("```")
            appendLine(crash.trim())
            appendLine("```")
        }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("LunarCrashLog", promptText))
        Toast.makeText(context, "Crash log copied (ready to paste in chat)", Toast.LENGTH_SHORT).show()
        return true
    }

    fun showUnreadCrashDialogIfNeeded(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (!hasUnreadCrash(activity)) return
        val crash = readLastCrash(activity) ?: return
        markCrashRead(activity)
        uploadPendingCrashesInBackground(activity)

        val dp = activity.resources.displayMetrics.density
        val preview = crash.lineSequence().take(18).joinToString("\n")
        val hScroll = HorizontalScrollView(activity)
        val vScroll = ScrollView(activity).apply {
            setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (10 * dp).toInt())
        }
        val tv = TextView(activity).apply {
            text = preview
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        vScroll.addView(tv)
        hScroll.addView(vScroll)

        runCatching {
            MaterialAlertDialogBuilder(activity)
                .setTitle("App Closed Unexpectedly")
                .setMessage("The crash log has been saved and is being uploaded to the crash_logs folder on Google Drive.")
                .setView(hScroll)
                .setPositiveButton("Copy Log") { _, _ ->
                    copyCrashForGemini(activity, crash)
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    private fun readStreamLimited(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val baos = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (total < maxBytes) {
            val toRead = minOf(buf.size, maxBytes - total)
            val n = input.read(buf, 0, toRead)
            if (n <= 0) break
            baos.write(buf, 0, n)
            total += n
        }
        return baos.toByteArray()
    }

    private fun isBinaryTombstoneProto(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        var controlCount = 0
        val sampleLen = minOf(bytes.size, 256)
        for (i in 0 until sampleLen) {
            val b = bytes[i].toInt() and 0xFF
            if (b == 0 || (b < 0x20 && b != 0x09 && b != 0x0A && b != 0x0D)) {
                controlCount++
            }
        }
        return controlCount >= 4
    }

    private class ProtoReader(
        private val data: ByteArray,
        private var pos: Int = 0,
        private val end: Int = data.size
    ) {
        fun hasRemaining(): Boolean = pos < end

        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (pos < end && shift < 64) {
                val b = data[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            return result
        }

        fun readBytesSlice(): Pair<Int, Int>? {
            val len = readVarint().toInt()
            if (len < 0 || pos + len > end) {
                pos = end
                return null
            }
            val start = pos
            pos += len
            return start to (start + len)
        }

        fun readString(): String {
            val slice = readBytesSlice() ?: return ""
            return String(data, slice.first, slice.second - slice.first, Charsets.UTF_8)
        }

        fun skipField(wireType: Int): Boolean {
            when (wireType) {
                0 -> readVarint()
                1 -> pos = minOf(end, pos + 8)
                2 -> {
                    val len = readVarint().toInt()
                    if (len < 0 || pos + len > end) {
                        pos = end
                        return false
                    }
                    pos += len
                }
                5 -> pos = minOf(end, pos + 4)
                else -> {
                    pos = end
                    return false
                }
            }
            return true
        }
    }

    private data class TombstoneFrame(
        val relPc: Long = 0L,
        val fileName: String = "",
        val functionName: String = "",
        val functionOffset: Long = 0L
    )

    private data class TombstoneThread(
        val id: Int = 0,
        val name: String = "",
        val frames: List<TombstoneFrame> = emptyList()
    )

    /**
     * Android 12+ (API 31+) の ApplicationExitInfo.REASON_CRASH_NATIVE が返す
     * バイナリ Tombstone Protobuf をデコードし、クラッシュしたスレッドのバックトレースを
     * 可読テキストとして抽出する。
     */
    private fun parseNativeTombstoneProto(bytes: ByteArray): String? {
        return runCatching {
            val reader = ProtoReader(bytes)
            var pid = 0
            var tid = 0
            var buildFingerprint = ""
            var abortMessage = ""
            var signalName = ""
            var signalCodeName = ""
            var faultAddress = 0L
            var hasFaultAddress = false
            val commandLine = ArrayList<String>()
            val threads = LinkedHashMap<Int, TombstoneThread>()

            while (reader.hasRemaining()) {
                val tag = reader.readVarint()
                val fieldNum = (tag ushr 3).toInt()
                val wireType = (tag and 0x7L).toInt()
                when {
                    fieldNum == 5 && wireType == 0 -> pid = reader.readVarint().toInt()
                    fieldNum == 6 && wireType == 0 -> tid = reader.readVarint().toInt()
                    fieldNum == 9 && wireType == 2 -> commandLine.add(reader.readString())
                    fieldNum == 10 && wireType == 2 -> {
                        val slice = reader.readBytesSlice() ?: break
                        // AOSP tombstone.proto: field 10 is signal_info (message) or build_fingerprint (string)
                        val sub = ProtoReader(bytes, slice.first, slice.second)
                        var parsedSignal = false
                        while (sub.hasRemaining()) {
                            val st = sub.readVarint()
                            val sf = (st ushr 3).toInt()
                            val sw = (st and 0x7L).toInt()
                            when {
                                sf == 2 && sw == 2 -> { signalName = sub.readString(); parsedSignal = true }
                                sf == 4 && sw == 2 -> { signalCodeName = sub.readString(); parsedSignal = true }
                                sf == 6 && sw == 0 -> { faultAddress = sub.readVarint(); hasFaultAddress = true; parsedSignal = true }
                                else -> if (!sub.skipField(sw)) break
                            }
                        }
                        if (!parsedSignal) {
                            buildFingerprint = String(bytes, slice.first, slice.second - slice.first, Charsets.UTF_8)
                        }
                    }
                    fieldNum == 14 && wireType == 2 -> abortMessage = reader.readString()
                    fieldNum == 15 && wireType == 2 -> {
                        val entrySlice = reader.readBytesSlice() ?: break
                        val parsed = parseTombstoneThreadMapEntry(bytes, entrySlice.first, entrySlice.second)
                        if (parsed != null) {
                            threads[parsed.id] = parsed
                        }
                    }
                    else -> if (!reader.skipField(wireType)) break
                }
            }

            if (threads.isEmpty() && abortMessage.isBlank() && signalName.isBlank()) {
                return@runCatching null
            }

            buildString {
                appendLine("[Decoded Android Tombstone]")
                if (buildFingerprint.isNotBlank()) appendLine("Build: $buildFingerprint")
                if (pid > 0 || tid > 0) appendLine("PID: $pid, Crashing TID: $tid")
                if (commandLine.isNotEmpty()) appendLine("Cmdline: ${commandLine.joinToString(" ")}")
                if (signalName.isNotBlank()) {
                    val faultStr = if (hasFaultAddress) ", fault addr 0x${faultAddress.toString(16)}" else ""
                    appendLine("Signal: $signalName ($signalCodeName)$faultStr")
                }
                if (abortMessage.isNotBlank()) {
                    appendLine("Abort message: $abortMessage")
                }

                val crashingThread = threads[tid]
                    ?: threads.values.firstOrNull { t ->
                        t.frames.any { f ->
                            f.functionName.contains("abort", ignoreCase = true) ||
                                f.functionName.contains("scudo", ignoreCase = true) ||
                                f.functionName.contains("tgkill", ignoreCase = true) ||
                                f.functionName.contains("Fatal", ignoreCase = true)
                        }
                    }

                if (crashingThread != null) {
                    appendLine()
                    appendLine("=== Crashing Thread: ${crashingThread.name} (tid=${crashingThread.id}) ===")
                    crashingThread.frames.take(40).forEachIndexed { idx, frame ->
                        val fnPart = if (frame.functionName.isNotBlank()) {
                            if (frame.functionOffset > 0L) " (${frame.functionName}+${frame.functionOffset})"
                            else " (${frame.functionName})"
                        } else ""
                        val pcHex = frame.relPc.toString(16).padStart(16, '0')
                        appendLine("#${idx.toString().padStart(2, '0')} pc $pcHex  ${frame.fileName}$fnPart")
                    }
                }

                val otherThreads = threads.values.filter { it.id != crashingThread?.id }
                if (otherThreads.isNotEmpty()) {
                    appendLine()
                    appendLine("Other threads (${otherThreads.size}): " +
                        otherThreads.take(20).joinToString(", ") { "${it.name}(${it.id})" })
                }
            }
        }.getOrNull()
    }

    private fun parseTombstoneThreadMapEntry(bytes: ByteArray, start: Int, end: Int): TombstoneThread? {
        val entry = ProtoReader(bytes, start, end)
        var mapKey = 0
        var threadSlice: Pair<Int, Int>? = null
        while (entry.hasRemaining()) {
            val tag = entry.readVarint()
            val fn = (tag ushr 3).toInt()
            val wt = (tag and 0x7L).toInt()
            when {
                fn == 1 && wt == 0 -> mapKey = entry.readVarint().toInt()
                fn == 2 && wt == 2 -> threadSlice = entry.readBytesSlice()
                else -> if (!entry.skipField(wt)) break
            }
        }
        val slice = threadSlice ?: return null
        val tr = ProtoReader(bytes, slice.first, slice.second)
        var tid = mapKey
        var name = ""
        val frames = ArrayList<TombstoneFrame>()
        while (tr.hasRemaining()) {
            val tag = tr.readVarint()
            val fn = (tag ushr 3).toInt()
            val wt = (tag and 0x7L).toInt()
            when {
                fn == 1 && wt == 0 -> tid = tr.readVarint().toInt()
                fn == 2 && wt == 2 -> name = tr.readString()
                fn == 4 && wt == 2 -> {
                    val fSlice = tr.readBytesSlice() ?: break
                    frames.add(parseTombstoneFrame(bytes, fSlice.first, fSlice.second))
                }
                else -> if (!tr.skipField(wt)) break
            }
        }
        return TombstoneThread(id = tid, name = name, frames = frames)
    }

    private fun parseTombstoneFrame(bytes: ByteArray, start: Int, end: Int): TombstoneFrame {
        val fr = ProtoReader(bytes, start, end)
        var relPc = 0L
        var fileName = ""
        var functionName = ""
        var functionOffset = 0L
        while (fr.hasRemaining()) {
            val tag = fr.readVarint()
            val fn = (tag ushr 3).toInt()
            val wt = (tag and 0x7L).toInt()
            when {
                fn == 1 && wt == 0 -> relPc = fr.readVarint()
                fn == 4 && wt == 2 -> functionName = fr.readString()
                fn == 5 && wt == 0 -> functionOffset = fr.readVarint()
                fn == 6 && wt == 2 -> fileName = fr.readString()
                else -> if (!fr.skipField(wt)) break
            }
        }
        return TombstoneFrame(
            relPc = relPc,
            fileName = fileName,
            functionName = functionName,
            functionOffset = functionOffset
        )
    }
}
