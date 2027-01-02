package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/** 一覧と全画面で保存処理を共用。全画面を閉じてもダウンロードは継続する。 */
object GeneratedImageDeviceStore {
    data class Saved(val uri: Uri, val addedToLibrary: Boolean)

    data class BatchResult(
        val savedSourceUris: List<String>,
        val addedCount: Int,
        val failedCount: Int,
        val elapsedMs: Long
    )

    private data class DownloadedItem(
        val sourceUriStr: String,
        val sourceUri: Uri,
        val localUri: Uri
    )

    private const val DEFAULT_BATCH_CONCURRENCY = 6
    private const val DEFAULT_COMMIT_CHUNK_SIZE = 8

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val batchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val commitMutex = Mutex()

    fun launchBatch(
        context: Context,
        sourceUris: List<Pair<String, Uri>>,
        date: String,
        maxConcurrency: Int = DEFAULT_BATCH_CONCURRENCY,
        commitChunkSize: Int = DEFAULT_COMMIT_CHUNK_SIZE,
        onChunkCommitted: ((savedSoFar: Int, addedSoFar: Int, total: Int) -> Unit)? = null,
        onFinished: ((BatchResult) -> Unit)? = null
    ) {
        val app = context.applicationContext
        batchScope.launch {
            val result = saveBatch(
                context = app,
                sourceUris = sourceUris,
                date = date,
                maxConcurrency = maxConcurrency,
                commitChunkSize = commitChunkSize,
                onChunkCommitted = onChunkCommitted
            )
            onFinished?.invoke(result)
        }
    }
    private val active = MutableStateFlow<String?>(null)
    val savingUri = active.asStateFlow()

    fun saveInBackground(context: Context, source: Uri) {
        if (active.value != null) {
            return
        }
        val ref = GeneratedImageIdentity.remoteRef(source.toString()) ?: return
        val app = context.applicationContext
        Toast.makeText(app, R.string.viewer_save_in_progress, Toast.LENGTH_SHORT).show()
        scope.launch {
            val saved = save(app, source, ref.date)
            Toast.makeText(
                app,
                if (saved != null) R.string.viewer_save_success else R.string.viewer_save_failed,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    suspend fun save(context: Context, source: Uri, date: String): Saved? {
        val app = context.applicationContext
        withContext(Dispatchers.Main.immediate) { active.value = source.toString() }
        return try {
            val local = downloadToManagedLocal(app, source, date) ?: return null
            val added = commitMutex.withLock {
                val isNew = registerSingleIntoLibraryLocked(app, source, local)
                DataManager.saveData(app)
                VisualCloudDiffSync.enqueueAutoSyncSavedImage(app, local)
                isNew
            }
            Saved(local, added)
        } catch (error: Exception) {
            if (error is CancellationException) {
                throw error
            }
            Log.w("GeneratedDeviceStore", "Device save failed", error)
            null
        } finally {
            withContext(Dispatchers.Main.immediate) { active.value = null }
        }
    }

    /**
     * 複数画像を並列ダウンロード（既定6並列・一時エラー1回自動リトライ）し、
     * 一定枚数（既定8枚）ごとにまとめて DataManager へ高速コミットするバッチ保存パイプライン。
     */
    suspend fun saveBatch(
        context: Context,
        sourceUris: List<Pair<String, Uri>>,
        date: String,
        maxConcurrency: Int = DEFAULT_BATCH_CONCURRENCY,
        commitChunkSize: Int = DEFAULT_COMMIT_CHUNK_SIZE,
        onChunkCommitted: ((savedSoFar: Int, addedSoFar: Int, total: Int) -> Unit)? = null
    ): BatchResult {
        val app = context.applicationContext
        val startMs = System.currentTimeMillis()
        if (sourceUris.isEmpty()) {
            return BatchResult(emptyList(), 0, 0, 0L)
        }
        val total = sourceUris.size
        val semaphore = Semaphore(maxConcurrency.coerceIn(1, 8))
        val pendingCommits = ArrayList<DownloadedItem>(commitChunkSize)
        val savedSourceUris = ArrayList<String>(total)
        val totalAdded = AtomicInteger(0)
        val totalFailed = AtomicInteger(0)

        suspend fun flushPendingLocked(forceNotify: Boolean) {
            if (pendingCommits.isEmpty()) return
            val batch = ArrayList(pendingCommits)
            pendingCommits.clear()

            var chunkAdded = 0
            val syncedLocalUris = ArrayList<Uri>(batch.size)
            for (item in batch) {
                val isNew = registerSingleIntoLibraryLocked(app, item.sourceUri, item.localUri)
                if (isNew) chunkAdded++
                savedSourceUris.add(item.sourceUriStr)
                syncedLocalUris.add(item.localUri)
            }
            DataManager.saveData(app)
            for (localUri in syncedLocalUris) {
                VisualCloudDiffSync.enqueueAutoSyncSavedImage(app, localUri)
            }
            val addedNow = totalAdded.addAndGet(chunkAdded)
            val savedNow = savedSourceUris.size
            if (forceNotify || chunkAdded > 0) {
                onChunkCommitted?.invoke(savedNow, addedNow, total)
            }
        }

        withContext(Dispatchers.Main.immediate) { active.value = "batch:$total" }
        return try {
            coroutineScope {
                sourceUris.map { (uriStr, parsedUri) ->
                    async(Dispatchers.IO) {
                        val local = semaphore.withPermit {
                            downloadWithRetry(app, parsedUri, date)
                        }
                        if (local == null) {
                            totalFailed.incrementAndGet()
                            return@async
                        }
                        commitMutex.withLock {
                            pendingCommits.add(DownloadedItem(uriStr, parsedUri, local))
                            if (pendingCommits.size >= commitChunkSize) {
                                flushPendingLocked(forceNotify = false)
                            }
                        }
                    }
                }.awaitAll()
            }
            commitMutex.withLock {
                flushPendingLocked(forceNotify = true)
            }
            BatchResult(
                savedSourceUris = savedSourceUris.toList(),
                addedCount = totalAdded.get(),
                failedCount = totalFailed.get(),
                elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            )
        } finally {
            withContext(Dispatchers.Main.immediate) { active.value = null }
        }
    }

    private suspend fun downloadWithRetry(app: Context, source: Uri, date: String): Uri? {
        repeat(2) { attempt ->
            val local = runCatching { downloadToManagedLocal(app, source, date) }.getOrNull()
            if (local != null) return local
            if (attempt == 0) {
                delay(350L)
            }
        }
        return null
    }

    private suspend fun downloadToManagedLocal(app: Context, source: Uri, date: String): Uri? {
        val downloaded = GeneratedImageImporter.download(app, source, date) ?: return null
        // 手動SAFフォルダへ保存された場合でも、アプリ管理フォルダ (MyDigitalRecord/visual/images) へ
        // 複製したURIをDataManagerに登録することで、再起動・サインイン時の消失とクラウド同期漏れを防ぐ。
        val refName = GeneratedImageIdentity.remoteRef(source.toString())?.name
        return withContext(Dispatchers.IO) {
            if (ManagedVisualStorage.isManagedUri(app, downloaded)) {
                downloaded
            } else {
                ManagedVisualStorage.copyIntoManagedDir(app, downloaded, preferredName = refName) ?: downloaded
            }
        }
    }

    private fun registerSingleIntoLibraryLocked(app: Context, source: Uri, local: Uri): Boolean {
        val draft = GeneratedImageDraftStore.get(app, GeneratedImageDraftStore.keyFor(source))
        val imported = GeneratedImageDraftStore.migrateOnImport(app, source, local)
        val existing = DataManager.allImages.find { it.uri == local }
        if (existing == null) {
            DataManager.allImages.add(0, imported)
        } else {
            if (existing.tags.isEmpty()) {
                existing.tags.addAll(imported.tags)
            }
            if (existing.description.isNullOrBlank()) {
                existing.description = imported.description
            }
            if (existing.linkedChatId.isNullOrBlank()) {
                existing.linkedChatId = imported.linkedChatId
            }
        }
        // 保存後も閲覧中のPC/Drive画像を同じシードで再生成できるよう、生成条件を残す。
        draft?.let {
            GeneratedImageDraftStore.seedGeneratedSource(
                app,
                source,
                it.tags,
                it.cardStates,
                it.width,
                it.height,
                it.steps,
                it.sampler,
                it.prompt,
                it.randomPickedIds,
                it.randomEnabledCategories,
                it.seed,
                it.negativePrompt
            )
        }
        return existing == null
    }
}
