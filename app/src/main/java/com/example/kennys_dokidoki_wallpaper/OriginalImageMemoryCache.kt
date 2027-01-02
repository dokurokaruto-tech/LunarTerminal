package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.LinkedHashMap
import java.util.concurrent.TimeUnit

/**
 * 原寸はディスクを正本にする。
 * OkHttp による HTTP/2 コネクション再利用と、表示中画像（前景）と先読み（背景）の優先度分離を行う。
 */
object OriginalImageMemoryCache {
    private lateinit var disk: OriginalDiskCache
    private var appContext: Context? = null
    private val foregroundGate = Semaphore(6)
    private val prefetchGate = Semaphore(1)

    private val httpClient: OkHttpClient by lazy {
        val dispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 12
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(12, 5, TimeUnit.MINUTES))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun initialize(context: Context) {
        val app = context.applicationContext
        appContext = app
        disk = OriginalDiskCache(File(app.cacheDir, "original_images"))
    }

    fun getFileIfPresent(uri: Uri): File? = disk.existing(uri.toString())

    suspend fun getFile(uri: Uri): File {
        val key = OriginalDiskCache.key(uri.toString())
        synchronized(lock) { foregroundKeys.add(key) }
        return try {
            requestOwnedDownload(uri, key, isPrefetch = false).await()
        } finally {
            synchronized(lock) { foregroundKeys.remove(key) }
        }
    }

    private val maxEntries: Int = ImageMemoryPressurePolicy.MAX_ORIGINALS_CALM
    private val maxBytes: Long = ImageMemoryPressurePolicy.originalBudgetBytes(Runtime.getRuntime().maxMemory())

    private val lock = Any()
    private val entries = LinkedHashMap<String, ByteArray>(maxEntries, 0.75f, true)
    private val inFlight = mutableMapOf<String, CompletableDeferred<File>>()
    private val downloadJobs = mutableMapOf<String, Job>()
    private val activeCalls = mutableMapOf<String, Call>()
    private val foregroundKeys = mutableSetOf<String>()
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var totalBytes = 0L
    private var generation = 0L

    fun getIfPresent(uri: Uri): ByteArray? = synchronized(lock) { entries[uri.toString()] }

    suspend fun getOrDownload(uri: Uri): ByteArray {
        val key = uri.toString()
        synchronized(lock) { entries[key] }?.let { return it }
        val epoch = synchronized(lock) { generation }
        val file = getFile(uri)
        val bytes = withContext(Dispatchers.IO) { file.readBytes() }
        synchronized(lock) {
            if (epoch == generation) {
                putLocked(key, bytes)
            }
        }
        return bytes
    }

    private fun requestOwnedDownload(uri: Uri, key: String, isPrefetch: Boolean): CompletableDeferred<File> =
        synchronized(lock) {
            inFlight[key]?.let { return@synchronized it }

            val deferred = CompletableDeferred<File>()
            inFlight[key] = deferred
            lateinit var job: Job
            job = downloadScope.launch(start = CoroutineStart.LAZY) {
                try {
                    val gate = if (isPrefetch) prefetchGate else foregroundGate
                    val file = gate.withPermit {
                        disk.existing(uri.toString()) ?: download(uri, key)
                    }
                    deferred.complete(file)
                } catch (error: Throwable) {
                    deferred.completeExceptionally(error)
                } finally {
                    synchronized(lock) {
                        if (inFlight[key] === deferred) inFlight.remove(key)
                        if (downloadJobs[key] === job) downloadJobs.remove(key)
                        activeCalls.remove(key)
                    }
                }
            }
            downloadJobs[key] = job
            job.start()
            deferred
        }

    suspend fun prefetch(uri: Uri) {
        if (!ImageStoragePolicy.isRemote(uri)) return
        if (getFileIfPresent(uri) != null) return
        val key = OriginalDiskCache.key(uri.toString())
        try {
            requestOwnedDownload(uri, key, isPrefetch = true).await()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // A failed speculative request must not affect the currently viewed image.
        }
    }

    /**
     * 画面の前後範囲（workingSet）から外れた不要な先読み通信を即座に中断し、
     * 今見ている画像や次の進行方向の画像に帯域を譲る。
     */
    fun cancelStalePrefetches(keepUris: Set<String>) {
        val keepKeys = keepUris.map { OriginalDiskCache.key(it) }.toSet()
        val toCancel: List<Pair<Job?, Call?>> = synchronized(lock) {
            val staleKeys = downloadJobs.keys.filter { it !in keepKeys && it !in foregroundKeys }
            staleKeys.map { k -> downloadJobs[k] to activeCalls[k] }
        }
        toCancel.forEach { (job, call) ->
            call?.cancel()
            job?.cancel()
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            totalBytes = 0L
            generation++
        }
    }

    /**
     * 進行中のダウンロードを全部止める。背面で投機転送を続ける理由はない。
     */
    fun cancelTransfers() {
        val (jobs, calls) = synchronized(lock) {
            val nonForegroundKeys = downloadJobs.keys.filter { it !in foregroundKeys }
            nonForegroundKeys.mapNotNull { downloadJobs[it] } to nonForegroundKeys.mapNotNull { activeCalls[it] }
        }
        calls.forEach { it.cancel() }
        jobs.forEach { it.cancel() }
    }

    fun entryCount(): Int = synchronized(lock) { entries.size }
    fun inFlightCount(): Int = synchronized(lock) { inFlight.size }
    fun byteSize(): Long = synchronized(lock) { totalBytes }

    fun retainThenTrim(keep: Set<String>, maxKept: Int = maxEntries, budgetBytes: Long = maxBytes) {
        synchronized(lock) {
            evictLocked(keep, maxKept, budgetBytes)
        }
    }

    private fun putLocked(key: String, bytes: ByteArray) {
        entries.remove(key)?.let { totalBytes -= it.size }
        entries[key] = bytes
        totalBytes += bytes.size
        evictLocked(emptySet(), maxEntries, maxBytes)
    }

    private fun evictLocked(keep: Set<String>, maxKept: Int, budgetBytes: Long) {
        val snapshot = entries.map { ImageMemoryPressurePolicy.Slot(it.key, it.value.size) }
        val remaining = ImageMemoryPressurePolicy.evictToBudget(
            lruOldestFirst = snapshot,
            keep = keep,
            maxEntries = maxKept,
            maxBytes = budgetBytes
        ).map { it.key }.toSet()
        entries.keys.filter { it !in remaining }.forEach { key ->
            entries.remove(key)?.let { totalBytes -= it.size }
        }
        if (totalBytes < 0L) totalBytes = 0L
    }

    private suspend fun download(uri: Uri, key: String): File = withContext(Dispatchers.IO) {
        val driveId = GeneratedImageIdentity.driveFileId(uri.toString())
        if (driveId != null) {
            val ctx = appContext ?: throw IOException("OriginalImageMemoryCache is not initialized")
            return@withContext DriveGeneratedLibraryClient.withDriveToken(ctx) { accessToken ->
                downloadHttp(uri, accessToken, key)
            }
        }
        downloadHttp(uri, null, key)
    }

    private fun downloadHttp(uri: Uri, bearerToken: String?, key: String): File {
        val requestUrl = uri.toString().substringBefore('#')
        val builder = Request.Builder().url(requestUrl).get()
        if (!bearerToken.isNullOrBlank()) {
            builder.header("Authorization", "Bearer $bearerToken")
        }
        val call = httpClient.newCall(builder.build())
        synchronized(lock) {
            activeCalls[key] = call
        }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("Original image HTTP ${response.code}")
                }
                val body = response.body ?: throw IOException("Empty response body")
                body.byteStream().use { input ->
                    return disk.store(uri.toString(), input, body.contentLength())
                }
            }
        } finally {
            synchronized(lock) {
                if (activeCalls[key] === call) activeCalls.remove(key)
            }
        }
    }
}
