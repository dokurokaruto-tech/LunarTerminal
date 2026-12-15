package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.google.android.material.appbar.MaterialToolbar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 生成画像の日付フォルダを全画面で選ぶ。
 * MainActivity -> この画面 -> AlbumDetailActivity なので、往復でビルダーが一瞬出ない。
 */
class GeneratedFolderPickerActivity : AppCompatActivity() {
    private data class FolderItem(
        val name: String,
        val count: Int,
        val thumbnail: Any?,
        val localFolder: DocumentFile? = null,
        val remoteDate: String? = null
    )

    private lateinit var recyclerView: RecyclerView
    private lateinit var folderAdapter: FolderAdapter
    private lateinit var loadingOverlay: View
    private lateinit var emptyState: View
    private lateinit var emptyMessage: TextView
    private var awaitingAlbumReturn = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_generated_folder_picker)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.generated_folders_root)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar_generated_folders)
        toolbar.title = GeneratedFolderPickerPolicy.TITLE
        toolbar.subtitle = GeneratedFolderPickerPolicy.SUBTITLE
        toolbar.setNavigationOnClickListener { finish() }

        recyclerView = findViewById(R.id.recycler_view_tags)
        loadingOverlay = findViewById(R.id.generated_folders_loading_overlay)
        emptyState = findViewById(R.id.tv_generated_folders_empty)
        emptyMessage = findViewById(R.id.tv_generated_folders_empty_message)
        recyclerView.layoutManager = GridLayoutManager(this, 2)
        folderAdapter = FolderAdapter(::onFolderSelected)
        recyclerView.adapter = folderAdapter

        val autoDate = intent.getStringExtra(GenerationPipExpandPolicy.EXTRA_AUTO_OPEN_DATE)
        if (GenerationPipExpandPolicy.shouldAutoOpen(autoDate)) {
            openRemoteFolder(
                date = autoDate!!,
                allowEmpty = intent.getBooleanExtra(GenerationPipExpandPolicy.EXTRA_ALLOW_EMPTY_FOLDER, false),
                thenShowLivePreview = intent.getBooleanExtra(
                    GenerationPipExpandPolicy.EXTRA_SHOW_LIVE_PREVIEW,
                    false
                )
            )
        } else {
            showInstantFolders()
            loadFolders(reportRemoteFailure = true)
        }
        observeLiveFolders()
    }

    override fun onStart() {
        super.onStart()
        GeneratedLibraryLiveUpdate.bind(this, GenerationPipExpandPolicy.todayDate())
    }

    override fun onStop() {
        GeneratedLibraryLiveUpdate.unbind()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (awaitingAlbumReturn) {
            awaitingAlbumReturn = false
            loadFolders(reportRemoteFailure = false)
        }
    }

    private fun observeLiveFolders() {
        lifecycleScope.launch {
            GeneratedLibraryLiveUpdate.snapshot.collect { snapshot ->
                if (isFinishing || isDestroyed || snapshot.folders.isEmpty() || !::recyclerView.isInitialized) return@collect
                applyRemoteFolders(snapshot.folders)
            }
        }
    }

    private fun applyRemoteFolders(remote: List<AgentGeneratedFolder>) {
        persistRemoteCache(remote)
        val combined = combineFolders(
            remote.map { FolderItem(it.date, it.count, it.thumbnailUrl, remoteDate = it.date) },
            loadLocalFolders()
        )
        folderAdapter.updateFolders(combined)
        emptyState.visibility = if (combined.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun showInstantFolders() {
        val items = instantFolderItems()
        if (items.isEmpty()) return
        folderAdapter.updateFolders(items)
        emptyState.visibility = View.GONE
    }

    private fun instantFolderItems(): List<FolderItem> {
        val live = GeneratedLibraryLiveUpdate.snapshot.value.folders
        val cached = if (live.isNotEmpty()) {
            live.map { GeneratedFolderCachePolicy.Entry(it.date, it.count, it.thumbnailUrl) }
        } else {
            GeneratedFolderCachePolicy.decode(
                getSharedPreferences("settings", Context.MODE_PRIVATE)
                    .getString(GeneratedFolderCachePolicy.KEY, null)
            )
        }
        return combineFolders(
            cached.map { FolderItem(it.date, it.count, it.thumbnailUrl, remoteDate = it.date) },
            loadLocalFolders()
        )
    }

    private fun combineFolders(remote: List<FolderItem>, local: List<FolderItem>): List<FolderItem> {
        val remoteNames = remote.map { it.name }.toSet()
        val taggedLocal = local.map {
            if (it.name in remoteNames) it.copy(name = "${it.name} (端末)") else it
        }
        return remote + taggedLocal
    }

    private fun persistRemoteCache(remote: List<AgentGeneratedFolder>) {
        getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putString(
                GeneratedFolderCachePolicy.KEY,
                GeneratedFolderCachePolicy.encode(
                    remote.map { GeneratedFolderCachePolicy.Entry(it.date, it.count, it.thumbnailUrl) }
                )
            )
            .apply()
    }

    private fun loadFolders(reportRemoteFailure: Boolean) {
        lifecycleScope.launch {
            var driveErrorMessage: String? = null
            val items = try {
                val fetched = DriveGeneratedLibraryClient.fetchFolders(this@GeneratedFolderPickerActivity)
                persistRemoteCache(fetched)
                combineFolders(
                    fetched.map { FolderItem(it.date, it.count, it.thumbnailUrl, remoteDate = it.date) },
                    loadLocalFolders()
                )
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                driveErrorMessage = error.message ?: "Google Drive の読み込みに失敗しました"
                loadLocalFolders()
            }

            if (!isActive || isFinishing || isDestroyed) return@launch

            val keepCurrent = items.isEmpty() && folderAdapter.itemCount > 0
            if (!keepCurrent) {
                folderAdapter.updateFolders(items)
                if (items.isEmpty()) {
                    emptyState.visibility = View.VISIBLE
                    emptyMessage.text = if (driveErrorMessage != null) {
                        "Google Drive から日付フォルダを取得できませんでした。\n$driveErrorMessage"
                    } else {
                        "Google Drive（${DriveGeneratedLibraryClient.getDriveFolderName(this@GeneratedFolderPickerActivity)}）に\n日付フォルダがまだありません。"
                    }
                } else {
                    emptyState.visibility = View.GONE
                }
            }
            if (reportRemoteFailure && driveErrorMessage != null && !isFinishing && !isDestroyed) {
                Toast.makeText(
                    this@GeneratedFolderPickerActivity,
                    driveErrorMessage,
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun onFolderSelected(folder: FolderItem) {
        if (folder.remoteDate != null) {
            openRemoteFolder(folder.remoteDate)
        } else {
            folder.localFolder?.let(::openLocalFolder)
        }
    }

    private fun openRemoteFolder(
        date: String,
        allowEmpty: Boolean = false,
        thenShowLivePreview: Boolean = false
    ) {
        openAlbum(
            albumName = "生成: $date",
            uris = emptyList(),
            remoteDate = date,
            thenShowLivePreview = thenShowLivePreview
        )
    }

    private fun openLocalFolder(folder: DocumentFile) {
        openAlbum(
            albumName = "生成: ${folder.name ?: "Unknown"}",
            uris = emptyList(),
            folderUri = folder.uri.toString()
        )
    }

    private fun openAlbum(
        albumName: String,
        uris: List<String>,
        thumbnailUris: List<String>? = null,
        tagLists: List<String>? = null,
        remoteDate: String? = null,
        folderUri: String? = null,
        thenShowLivePreview: Boolean = false
    ) {
        awaitingAlbumReturn = true
        setLoading(false)
        startActivity(Intent(this, AlbumDetailActivity::class.java).apply {
            putExtra("ALBUM_NAME", albumName)
            putExtra("FROM_GENERATED_FOLDER_PICKER", true)
            putExtra("REMOTE_GENERATED", remoteDate != null)
            putExtra("PAGED_GENERATED", remoteDate != null)
            remoteDate?.let { putExtra("REMOTE_DATE", it) }
            folderUri?.let { putExtra("FOLDER_URI", it) }
            putStringArrayListExtra("VIRTUAL_ALBUM_URIS", ArrayList(uris))
            thumbnailUris?.let {
                putStringArrayListExtra("VIRTUAL_ALBUM_THUMBNAIL_URIS", ArrayList(it))
            }
            tagLists?.let {
                putStringArrayListExtra("VIRTUAL_ALBUM_TAGS", ArrayList(it))
            }
        })
        if (thenShowLivePreview) {
            startActivity(Intent(this, GenerationLivePreviewActivity::class.java))
        }
        overridePendingTransition(0, 0)
    }

    private fun loadLocalFolders(): List<FolderItem> {
        val folderUri = getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getString("gen_save_folder_uri", null)?.let(Uri::parse) ?: return emptyList()
        val root = DocumentFile.fromTreeUri(this, folderUri)?.takeIf { it.exists() } ?: return emptyList()
        return root.listFiles()
            .filter { it.isDirectory }
            .sortedByDescending { it.name }
            .map { folder ->
                FolderItem(
                    name = folder.name ?: "Unknown",
                    count = -1,
                    thumbnail = null,
                    localFolder = folder
                )
            }

    }

    private fun isGeneratedImageFile(file: DocumentFile): Boolean =
        file.isFile && (file.type?.startsWith("image/") == true ||
            file.name?.lowercase()?.let {
                it.endsWith(".png") || it.endsWith(".jpg") ||
                    it.endsWith(".jpeg") || it.endsWith(".webp")
            } == true)

    private fun setLoading(loading: Boolean) {
        loadingOverlay.visibility = if (loading) View.VISIBLE else View.GONE
    }

    private class FolderAdapter(
        private val onClick: (FolderItem) -> Unit
    ) : RecyclerView.Adapter<FolderAdapter.ViewHolder>() {
        private val folders = mutableListOf<FolderItem>()

        init {
            setHasStableIds(true)
        }

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val thumbnail: ImageView = view.findViewById(R.id.iv_folder_thumbnail)
            val name: TextView = view.findViewById(R.id.tv_folder_name)
            val count: TextView = view.findViewById(R.id.tv_image_count)
            val card: View = view.findViewById(R.id.card_folder)
            var boundThumbKey: String? = null
        }

        private fun stableThumbKey(thumb: Any?): String {
            val raw = thumb?.toString().orEmpty()
            if (raw.isEmpty()) return ""
            return if (ThumbnailLocalCachePolicy.isRemote(raw)) {
                ThumbnailLocalCachePolicy.sourceKey(raw)
            } else {
                raw
            }
        }

        private fun sameFolderItem(a: FolderItem, b: FolderItem): Boolean =
            a.name == b.name &&
                a.count == b.count &&
                stableThumbKey(a.thumbnail) == stableThumbKey(b.thumbnail)

        fun updateFolders(newItems: List<FolderItem>) {
            if (folders.size == newItems.size && folders.indices.all { sameFolderItem(folders[it], newItems[it]) }) {
                return
            }
            if (folders.size == newItems.size && folders.indices.all { folders[it].name == newItems[it].name }) {
                val changed = mutableListOf<Int>()
                for (i in newItems.indices) {
                    if (!sameFolderItem(folders[i], newItems[i])) {
                        folders[i] = newItems[i]
                        changed.add(i)
                    }
                }
                changed.forEach { notifyItemChanged(it) }
                return
            }
            folders.clear()
            folders.addAll(newItems)
            notifyDataSetChanged()
        }

        override fun getItemId(position: Int): Long = folders[position].name.hashCode().toLong()

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            return ViewHolder(
                LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_generated_folder, parent, false)
            )
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val folder = folders[position]
            holder.name.text = GeneratedFolderPickerPolicy.formatFolderLabel(folder.name)
            holder.count.text = if (folder.count < 0) { "開いて読み込む" } else { GeneratedFolderPickerPolicy.countLabel(folder.count) }
            val thumbKey = stableThumbKey(folder.thumbnail)
            if (folder.thumbnail != null) {
                val context = holder.thumbnail.context
                val remoteThumb = folder.thumbnail.toString()
                    .takeIf { ThumbnailLocalCachePolicy.isRemote(it) }
                val model: Any = when {
                    remoteThumb == null -> folder.thumbnail
                    else -> ThumbnailLocalCache.existingLibrary(context, remoteThumb) ?: remoteThumb
                }
                if (remoteThumb != null) ThumbnailLocalCache.ensureLibrary(context, remoteThumb)
                if (holder.boundThumbKey != thumbKey || holder.thumbnail.drawable == null) {
                    holder.boundThumbKey = thumbKey
                    holder.thumbnail.loadThumb(
                        model,
                        ImageMemoryPressurePolicy.GRID_THUMB_WIDTH,
                        ImageMemoryPressurePolicy.GRID_THUMB_HEIGHT,
                        ImageStoragePolicy.glideDiskCache(
                            if (model is Uri) model else Uri.parse(model.toString())
                        )
                    )
                }
                ImageMemoryGovernor.onGridBind(holder.thumbnail.context)
            } else {
                holder.boundThumbKey = null
                Glide.with(holder.thumbnail).clear(holder.thumbnail)
                holder.thumbnail.setImageResource(R.drawable.ic_md3_gallery)
                holder.thumbnail.scaleType = ImageView.ScaleType.CENTER_INSIDE
            }
            holder.card.setOnClickListener { onClick(folder) }
        }

        override fun onViewRecycled(holder: ViewHolder) {
            holder.boundThumbKey = null
            Glide.with(holder.thumbnail).clear(holder.thumbnail)
            super.onViewRecycled(holder)
        }

        override fun getItemCount(): Int = folders.size
    }
}
