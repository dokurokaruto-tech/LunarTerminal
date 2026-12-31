package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal enum class TagSyncAction {
    CLOUD_TO_PHONE,
    PHONE_TO_CLOUD,
    SKIP;

    fun next(): TagSyncAction = when (this) {
        CLOUD_TO_PHONE -> PHONE_TO_CLOUD
        PHONE_TO_CLOUD -> SKIP
        SKIP -> CLOUD_TO_PHONE
    }
}

internal enum class SyncDecisionKind {
    CLOUD_ONLY_CHANGED,
    PHONE_ONLY_CHANGED,
    BOTH_CHANGED_CONFLICT,
    LOCAL_EDIT_RECORDED,
    CLOUD_PREFERRED,
    SAFETY_GUARD_CLOUD
}

internal data class TagSyncPlan(
    val action: TagSyncAction = TagSyncAction.CLOUD_TO_PHONE,
    val excludedTrackIds: Set<String> = emptySet(),
    val excludedFavoriteLists: Set<String> = emptySet(),
    val excludedPoolTags: Set<String> = emptySet(),
    val excludedOrderTags: Set<String> = emptySet(),
    val trackSourceOverrides: Map<String, TagSyncAction> = emptyMap(),
    val orderSourceOverrides: Map<String, TagSyncAction> = emptyMap()
) {
    fun effectiveTrackAction(trackId: String): TagSyncAction {
        if (trackId in excludedTrackIds) {
            return TagSyncAction.SKIP
        }
        return trackSourceOverrides[trackId] ?: action
    }

    fun effectiveOrderAction(tagKey: String): TagSyncAction {
        if (tagKey in excludedOrderTags) {
            return TagSyncAction.SKIP
        }
        return orderSourceOverrides[tagKey] ?: action
    }

    fun totalItemCount(diff: MusicTagSyncDiff): Int =
        diff.addedFavoriteLists.size +
            diff.removedFavoriteLists.size +
            diff.addedPoolTags.size +
            diff.removedPoolTags.size +
            diff.orderChangedTags.size +
            diff.trackTagChanges.size

    fun selectedItemCount(diff: MusicTagSyncDiff): Int {
        var count = 0
        if (action != TagSyncAction.SKIP) {
            count += diff.addedFavoriteLists.count { it !in excludedFavoriteLists }
            count += diff.removedFavoriteLists.count { it !in excludedFavoriteLists }
            count += diff.addedPoolTags.count { it !in excludedPoolTags }
            count += diff.removedPoolTags.count { it !in excludedPoolTags }
        }
        count += diff.orderChangedTags.count { effectiveOrderAction(it) != TagSyncAction.SKIP }
        count += diff.trackTagChanges.count { effectiveTrackAction(it.trackId) != TagSyncAction.SKIP }
        return count
    }

    fun isExecutable(diff: MusicTagSyncDiff): Boolean = selectedItemCount(diff) > 0

    fun hasPullItems(diff: MusicTagSyncDiff): Boolean {
        val globalPull = action == TagSyncAction.CLOUD_TO_PHONE && (
            diff.addedFavoriteLists.any { it !in excludedFavoriteLists } ||
                diff.removedFavoriteLists.any { it !in excludedFavoriteLists } ||
                diff.addedPoolTags.any { it !in excludedPoolTags } ||
                diff.removedPoolTags.any { it !in excludedPoolTags }
            )
        val orderPull = diff.orderChangedTags.any {
            effectiveOrderAction(it) == TagSyncAction.CLOUD_TO_PHONE
        }
        val trackPull = diff.trackTagChanges.any {
            effectiveTrackAction(it.trackId) == TagSyncAction.CLOUD_TO_PHONE
        }
        return globalPull || orderPull || trackPull
    }

    fun hasPushItems(diff: MusicTagSyncDiff): Boolean {
        val globalPush = action == TagSyncAction.PHONE_TO_CLOUD && (
            diff.addedFavoriteLists.any { it !in excludedFavoriteLists } ||
                diff.removedFavoriteLists.any { it !in excludedFavoriteLists } ||
                diff.addedPoolTags.any { it !in excludedPoolTags } ||
                diff.removedPoolTags.any { it !in excludedPoolTags }
            )
        val orderPush = diff.orderChangedTags.any {
            effectiveOrderAction(it) == TagSyncAction.PHONE_TO_CLOUD
        }
        val trackPush = diff.trackTagChanges.any {
            effectiveTrackAction(it.trackId) == TagSyncAction.PHONE_TO_CLOUD
        }
        return globalPush || orderPush || trackPush
    }

    /** 端末 → クラウド実行時にクラウド側のタグや並び順が減る件数を集計する（誤上書き警告用） */
    fun destructiveCloudShrinkCount(diff: MusicTagSyncDiff): Int {
        var count = 0
        if (action == TagSyncAction.PHONE_TO_CLOUD) {
            count += diff.addedFavoriteLists.count { it !in excludedFavoriteLists }
            count += diff.addedPoolTags.count { it !in excludedPoolTags }
        }
        count += diff.orderChangedTags.count { key ->
            effectiveOrderAction(key) == TagSyncAction.PHONE_TO_CLOUD &&
                (diff.remoteTagTrackOrders[key]?.size ?: 0) > (diff.localTagTrackOrders[key]?.size ?: 0)
        }
        count += diff.trackTagChanges.count { ch ->
            effectiveTrackAction(ch.trackId) == TagSyncAction.PHONE_TO_CLOUD && ch.wouldShrinkCloudTags()
        }
        return count
    }
}

internal data class TrackTagChange(
    val trackId: String,
    val title: String,
    val oldTags: List<String>,
    val newTags: List<String>,
    val oldFavorite: Boolean,
    val newFavorite: Boolean,
    val oldArtist: String = "",
    val newArtist: String = "",
    val oldAlbum: String = "",
    val newAlbum: String = "",
    val oldLoopEnabled: Boolean = false,
    val newLoopEnabled: Boolean = false,
    val oldLoopStartMs: Long = 0L,
    val newLoopStartMs: Long = 0L,
    val oldLoopEndMs: Long = 0L,
    val newLoopEndMs: Long = 0L,
    val oldLeadingSilenceMs: Long = MusicLeadingSilencePolicy.UNANALYZED_MS,
    val newLeadingSilenceMs: Long = MusicLeadingSilencePolicy.UNANALYZED_MS,
    val remoteRawLeadingSilenceMs: Long? = null,
    val oldArtDriveFileId: String? = null,
    val newArtDriveFileId: String? = null,
    val suggestedAction: TagSyncAction = TagSyncAction.CLOUD_TO_PHONE,
    val decisionKind: SyncDecisionKind = SyncDecisionKind.CLOUD_PREFERRED,
    val decisionReason: String = "",
    val isConflict: Boolean = false
) {
    fun wouldShrinkCloudTags(): Boolean {
        val oldNorm = oldTags.map { it.trim().removePrefix("#").trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }.toSet()
        val newNorm = newTags.map { it.trim().removePrefix("#").trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }.toSet()
        return (newNorm - oldNorm).isNotEmpty()
    }

    val tagsChanged: Boolean
        get() = oldTags.map { it.trim().lowercase(Locale.ROOT) }.toSet() !=
            newTags.map { it.trim().lowercase(Locale.ROOT) }.toSet()
    val artistChanged: Boolean get() = oldArtist != newArtist
    val albumChanged: Boolean get() = oldAlbum != newAlbum
    val loopChanged: Boolean
        get() = MusicTagCloudSync.isLoopDifferent(
            localEnabled = oldLoopEnabled,
            localStartMs = oldLoopStartMs,
            localEndMs = oldLoopEndMs,
            remoteEnabled = newLoopEnabled,
            remoteStartMs = newLoopStartMs,
            remoteEndMs = newLoopEndMs
        )
    val leadingSilenceChanged: Boolean get() = oldLeadingSilenceMs != newLeadingSilenceMs
    val artDriveFileIdChanged: Boolean get() = oldArtDriveFileId != newArtDriveFileId

    /** 端末とクラウドの値を明示した差分行リスト（同一値や OFF↔OFF は絶対に返さない） */
    fun formatDiffLines(): List<String> {
        val lines = ArrayList<String>(7)
        if (artistChanged) {
            val phoneVal = oldArtist.ifEmpty { "(空)" }
            val cloudVal = newArtist.ifEmpty { "(空)" }
            lines.add("アーティスト: 端末 $phoneVal ↔ クラウド $cloudVal")
        }
        if (albumChanged) {
            val phoneVal = oldAlbum.ifEmpty { "(空)" }
            val cloudVal = newAlbum.ifEmpty { "(空)" }
            lines.add("アルバム: 端末 $phoneVal ↔ クラウド $cloudVal")
        }
        if (tagsChanged) {
            val phoneVal = if (oldTags.isEmpty()) "なし" else oldTags.joinToString(", ") { "#$it" }
            val cloudVal = if (newTags.isEmpty()) "なし" else newTags.joinToString(", ") { "#$it" }
            lines.add("タグ: 端末 [$phoneVal] ↔ クラウド [$cloudVal]")
        }
        if (oldFavorite != newFavorite) {
            val phoneVal = if (oldFavorite) "★あり" else "なし"
            val cloudVal = if (newFavorite) "★あり" else "なし"
            lines.add("お気に入り: 端末 $phoneVal ↔ クラウド $cloudVal")
        }
        if (loopChanged) {
            val phoneLoop = formatLoopValue(oldLoopEnabled, oldLoopStartMs, oldLoopEndMs)
            val cloudLoop = formatLoopValue(newLoopEnabled, newLoopStartMs, newLoopEndMs)
            if (phoneLoop != cloudLoop) {
                lines.add("ループ: 端末 $phoneLoop ↔ クラウド $cloudLoop")
            }
        }
        if (leadingSilenceChanged) {
            val phoneSkip = formatSilenceValue(oldLeadingSilenceMs)
            val cloudSkip = formatSilenceValue(remoteRawLeadingSilenceMs ?: newLeadingSilenceMs)
            if (phoneSkip != cloudSkip) {
                lines.add("冒頭無音: 端末 $phoneSkip ↔ クラウド $cloudSkip")
            }
        }
        if (artDriveFileIdChanged) {
            val phoneArt = if (oldArtDriveFileId.isNullOrBlank()) "未紐付け" else "設定済み"
            val cloudArt = if (newArtDriveFileId.isNullOrBlank()) "未紐付け" else "設定済み"
            val detail = if (phoneArt == cloudArt) "別の画像に変更" else "端末 $phoneArt ↔ クラウド $cloudArt"
            lines.add("ジャケット紐付け: $detail")
        }
        return lines
    }

    private fun formatLoopValue(enabled: Boolean, startMs: Long, endMs: Long): String {
        if (!enabled) {
            return "OFF"
        }
        return "${formatLoopMs(startMs)}〜${formatLoopMs(endMs)}"
    }

    private fun formatLoopMs(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val totalSec = safe / 1000L
        val min = totalSec / 60L
        val sec = totalSec % 60L
        val hundredths = (safe % 1000L) / 10L
        return String.format(Locale.US, "%d:%02d.%02d", min, sec, hundredths)
    }

    private fun formatSilenceValue(ms: Long): String {
        if (ms < 0L) {
            return "なし"
        }
        return MusicLeadingSilencePolicy.formatSkipSeconds(ms)
    }
}

internal data class MusicTagSyncDiff(
    val remoteModifiedMs: Long,
    val addedFavoriteLists: List<String>,
    val removedFavoriteLists: List<String>,
    val addedPoolTags: List<String>,
    val removedPoolTags: List<String>,
    val trackTagChanges: List<TrackTagChange>,
    val orderChangedTags: List<String>,
    val remoteFavoriteListTags: List<String>,
    val remoteFavoriteTags: List<String>,
    val remoteTagPool: List<String>,
    val remoteTagTrackOrders: Map<String, List<String>>,
    val remoteJsonText: String = "",
    val suggestedAction: TagSyncAction = TagSyncAction.CLOUD_TO_PHONE,
    val localTagTrackOrders: Map<String, List<String>> = emptyMap(),
    val suggestedPlan: TagSyncPlan? = null,
    val decisionSummary: String = "",
    val hasBaseSnapshot: Boolean = false,
    val conflictCount: Int = 0,
    val destructiveGuardCount: Int = 0,
    val orderSuggestedActions: Map<String, TagSyncAction> = emptyMap(),
    val diagnosticLastAppliedMs: Long = 0L,
    val diagnosticLastSyncWallMs: Long = 0L,
    val diagnosticLocalTagEditedMs: Long = 0L,
    val diagnosticLastLocalEditLabel: String = ""
) {
    fun initialPlan(): TagSyncPlan = suggestedPlan ?: TagSyncPlan(action = suggestedAction)
    val hasChanges: Boolean
        get() = addedFavoriteLists.isNotEmpty() ||
            removedFavoriteLists.isNotEmpty() ||
            addedPoolTags.isNotEmpty() ||
            removedPoolTags.isNotEmpty() ||
            trackTagChanges.isNotEmpty() ||
            orderChangedTags.isNotEmpty()

    /** メイン同期画面カード向けの簡潔なサマリー */
    fun buildCompactSummary(plan: TagSyncPlan): String {
        val parts = ArrayList<String>(4)
        val favCount = addedFavoriteLists.size + removedFavoriteLists.size
        if (favCount > 0) {
            val preview = (addedFavoriteLists + removedFavoriteLists).take(3).joinToString(", ") { "#$it" }
            val extra = if (favCount > 3) " ほか${favCount - 3}" else ""
            parts.add("• Favorite List 差分 ($favCount 件): $preview$extra")
        }
        val poolCount = addedPoolTags.size + removedPoolTags.size
        if (poolCount > 0) {
            val preview = (addedPoolTags + removedPoolTags).take(3).joinToString(", ") { "#$it" }
            val extra = if (poolCount > 3) " ほか${poolCount - 3}" else ""
            parts.add("• タグ一覧 差分 ($poolCount 件): $preview$extra")
        }
        if (orderChangedTags.isNotEmpty()) {
            parts.add("• 並び順 差分 (${orderChangedTags.size} 件)")
        }
        if (trackTagChanges.isNotEmpty()) {
            parts.add("• 楽曲メタデータ / タグ 差分 (${trackTagChanges.size} 曲)")
        }
        val total = plan.totalItemCount(this)
        val selected = plan.selectedItemCount(this)
        if (plan.action != TagSyncAction.SKIP && selected < total) {
            parts.add("※ 個別選択中: $selected / $total 件を反映対象")
        }
        val overrideCount = plan.trackSourceOverrides.size + plan.orderSourceOverrides.size
        if (overrideCount > 0) {
            parts.add("※ 個別方向指定: $overrideCount 件")
        }
        if (conflictCount > 0) {
            parts.add("⚠ 両方変更（競合）: $conflictCount 曲")
        }
        return parts.joinToString("\n")
    }

    fun buildSummaryText(): String {
        val sb = StringBuilder()
        if (addedFavoriteLists.isNotEmpty()) {
            sb.append("• Favorite List（クラウドのみ）: ")
                .append(addedFavoriteLists.joinToString(", ") { "#$it" })
                .append("\n")
        }
        if (removedFavoriteLists.isNotEmpty()) {
            sb.append("• Favorite List（端末のみ）: ")
                .append(removedFavoriteLists.joinToString(", ") { "#$it" })
                .append("\n")
        }
        if (addedPoolTags.isNotEmpty()) {
            sb.append("• タグ（クラウドのみ）: ")
                .append(addedPoolTags.joinToString(", ") { "#$it" })
                .append("\n")
        }
        if (removedPoolTags.isNotEmpty()) {
            sb.append("• タグ（端末のみ）: ")
                .append(removedPoolTags.joinToString(", ") { "#$it" })
                .append("\n")
        }
        if (orderChangedTags.isNotEmpty()) {
            sb.append("• 並び順差分: ")
                .append(orderChangedTags.joinToString(", ") { "#$it" })
                .append("\n")
        }
        if (trackTagChanges.isNotEmpty()) {
            sb.append("\n• 楽曲メタデータ / タグ差分 (${trackTagChanges.size} 曲):\n")
            val preview = trackTagChanges.take(15)
            for (ch in preview) {
                sb.append("  - ").append(ch.title).append("\n")
                for (line in ch.formatDiffLines()) {
                    sb.append("    ").append(line).append("\n")
                }
            }
            if (trackTagChanges.size > preview.size) {
                sb.append("  ...ほか ${trackTagChanges.size - preview.size} 曲\n")
            }
        }
        return sb.toString().trim()
    }
}

/**
 * Google Drive 上の user data/music/music_tags_pc.json（未作成時は music_library_latest.json）と
 * 端末ライブラリ間でタグ・Favorite List・お気に入り・並び順・ループ設定・冒頭無音スキップ時間を
 * 双方向に差分検出し、ユーザーの Go サイン後に安全に同期するサービス。
 */
internal object MusicTagCloudSync {

    private const val PREFS_NAME = "music_tag_cloud_sync_prefs"
    private const val KEY_LAST_APPLIED_PC_MS = "last_applied_pc_tags_ms_v2"
    private const val KEY_LAST_SYNC_WALL_MS = "last_sync_wall_ms_v1"
    private const val KEY_LOCAL_TAG_EDITED_MS = "local_tag_edited_ms_v1"
    private const val KEY_GLOBAL_TAG_EDITED_MS = "local_global_tag_edited_ms_v1"
    private const val KEY_TRACK_EDITS_JSON = "local_track_edits_json_v1"
    private const val KEY_ORDER_EDITS_JSON = "local_order_edits_json_v1"
    private const val KEY_LAST_LOCAL_EDIT_LABEL = "local_last_edit_label_v1"
    private const val BASE_SNAPSHOT_FILE = "music_tag_sync_base_v1.json"
    private const val MAX_EDIT_MAP_ENTRIES = 500
    private const val PC_SYNC_FILE = "music_tags_pc.json"
    private const val FALLBACK_LIBRARY_FILE = "music_library_latest.json"
    internal const val INACTIVE_LOG_FILE = "music_inactive_tracks.json"
    internal const val PURGE_QUEUE_FILE = "music_purge_queue.json"
    private const val KEY_LAST_PROCESSED_PURGE_ID = "last_processed_purge_id_v1"
    private const val KEY_PC_UPDATED_AT_MS = "pcUpdatedAtMs"
    private const val KEY_UPDATED_AT_MS = "updatedAtMs"
    private const val KEY_LOOP_ENABLED = "loopEnabled"
    private const val KEY_LOOP_START_MS = "loopStartMs"
    private const val KEY_LOOP_END_MS = "loopEndMs"
    private const val KEY_LEADING_SILENCE_MS = "leadingSilenceMs"
    private const val KEY_ART_DRIVE_FILE_ID = "artDriveFileId"

    private data class RemoteTrackTagEntry(
        val id: String,
        val driveFileId: String?,
        val title: String,
        val artist: String,
        val album: String,
        val tags: List<String>,
        val isFavorite: Boolean,
        val loopEnabled: Boolean? = null,
        val loopStartMs: Long? = null,
        val loopEndMs: Long? = null,
        val leadingSilenceMs: Long? = null,
        val artDriveFileId: String? = null
    )

    private data class BaseTrackState(
        val artist: String,
        val album: String,
        val tags: List<String>,
        val isFavorite: Boolean,
        val loopEnabled: Boolean,
        val loopStartMs: Long,
        val loopEndMs: Long,
        val leadingSilenceMs: Long,
        val artDriveFileId: String?
    )

    private data class BaseSyncSnapshot(
        val savedAtMs: Long,
        val favoriteListTags: List<String>,
        val favoriteTags: List<String>,
        val tagPool: List<String>,
        val tagTrackOrders: Map<String, List<String>>,
        val tracks: Map<String, BaseTrackState>
    )

    /** 端末上で特定楽曲のメタデータ・タグ・ループ・お気に入り・無音設定を編集した時刻を曲単位で記録する */
    fun markLocalTrackEdited(context: Context, trackId: String, kind: String = "楽曲編集") {
        val cleanId = trackId.trim()
        if (cleanId.isEmpty()) {
            markLocalGlobalTagEdited(context, kind)
            return
        }
        val nowMs = System.currentTimeMillis()
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val map = readTimestampMap(prefs, KEY_TRACK_EDITS_JSON).toMutableMap()
        map[cleanId] = nowMs
        prefs.edit()
            .putLong(KEY_LOCAL_TAG_EDITED_MS, nowMs)
            .putString(KEY_LAST_LOCAL_EDIT_LABEL, kind)
            .putString(KEY_TRACK_EDITS_JSON, serializeTimestampMap(map))
            .apply()
    }

    /** 端末上で特定タグの並び順を編集した時刻をタグ単位で記録する */
    fun markLocalOrderEdited(context: Context, tagKey: String) {
        val cleanKey = tagKey.trim().removePrefix("#").trim().lowercase(Locale.ROOT)
        if (cleanKey.isEmpty()) return
        val nowMs = System.currentTimeMillis()
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val map = readTimestampMap(prefs, KEY_ORDER_EDITS_JSON).toMutableMap()
        map[cleanKey] = nowMs
        prefs.edit()
            .putLong(KEY_LOCAL_TAG_EDITED_MS, nowMs)
            .putString(KEY_LAST_LOCAL_EDIT_LABEL, "並び順変更 (#$cleanKey)")
            .putString(KEY_ORDER_EDITS_JSON, serializeTimestampMap(map))
            .apply()
    }

    /** 端末上で Favorite List やタグ一覧（グローバル項目）を編集した時刻を記録する */
    fun markLocalGlobalTagEdited(context: Context, kind: String = "タグ設定変更") {
        val nowMs = System.currentTimeMillis()
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LOCAL_TAG_EDITED_MS, nowMs)
            .putLong(KEY_GLOBAL_TAG_EDITED_MS, nowMs)
            .putString(KEY_LAST_LOCAL_EDIT_LABEL, kind)
            .apply()
    }

    /** 後方互換: 端末上のタグ関連編集を記録する */
    fun markLocalTagEdited(context: Context) {
        markLocalGlobalTagEdited(context, "手動編集")
    }

    fun isLoopDifferent(
        localEnabled: Boolean,
        localStartMs: Long,
        localEndMs: Long,
        remoteEnabled: Boolean,
        remoteStartMs: Long,
        remoteEndMs: Long
    ): Boolean {
        if (!localEnabled && !remoteEnabled) {
            return false
        }
        return localEnabled != remoteEnabled ||
            localStartMs != remoteStartMs ||
            localEndMs != remoteEndMs
    }

    /** 非アクティブ化（実質削除）された楽曲一覧を Google Drive の user data/music/music_inactive_tracks.json へ自動アップロードする */
    suspend fun uploadInactiveTracksLog(context: Context): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val app = context.applicationContext
            MusicLibraryStore.ensureLoaded(app)
            val (gasUrl, gasToken) = MusicLibraryStore.loadDriveSyncConfig(app)
            if (gasUrl.isBlank() || gasToken.isBlank()) {
                throw IllegalStateException("Drive Sync Settings (GAS) が未設定です")
            }
            val inactiveTracks = MusicLibraryStore.snapshot.value.inactiveTracks()
            val nowMs = System.currentTimeMillis()
            val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US)
            val root = JSONObject().apply {
                put("schemaVersion", 1)
                put("updatedAtMs", nowMs)
                put("updatedAtIso", isoFmt.format(Date(nowMs)))
                put("deviceId", DeviceProfileStore.getDeviceId(app))
                put("deviceName", DeviceProfileStore.getDeviceNickname(app))
                put("inactiveCount", inactiveTracks.size)
                put("tracks", JSONArray().apply {
                    for (t in inactiveTracks) {
                        put(JSONObject().apply {
                            put("id", t.id)
                            put("driveFileId", t.driveFileId ?: JSONObject.NULL)
                            put("artDriveFileId", t.artDriveFileId ?: JSONObject.NULL)
                            put("title", t.title)
                            put("artist", t.artist)
                            put("album", t.album)
                            put("fileName", File(t.localPath).name)
                            put("localPath", t.localPath)
                            put("artPath", t.artPath ?: JSONObject.NULL)
                            put("thumbPath", t.thumbPath ?: JSONObject.NULL)
                            put("tags", JSONArray(t.tags))
                            put("isFavorite", t.isFavorite)
                            put("durationMs", t.durationMs)
                            put("inactiveAtMs", t.inactiveAtMs)
                            put(
                                "inactiveAtIso",
                                if (t.inactiveAtMs > 0L) isoFmt.format(Date(t.inactiveAtMs)) else JSONObject.NULL
                            )
                        })
                    }
                })
            }
            DriveSessionCache.withValidSession(app, gasUrl, gasToken) { session ->
                val diaryMediaFolderId = session.folderIds[VaultMediaCategory.DIARY]
                    ?: throw IllegalStateException("Drive の user data フォルダを特定できませんでした")
                GoogleDriveClient.upsertMusicUserDataJsonDirect(
                    accessToken = session.accessToken,
                    diaryMediaFolderId = diaryMediaFolderId,
                    fileName = INACTIVE_LOG_FILE,
                    jsonText = root.toString(2)
                ) ?: throw IllegalStateException("$INACTIVE_LOG_FILE のアップロードに失敗しました")
            }
            inactiveTracks.size
        }
    }

    /**
     * Google Drive の user data/music/music_purge_queue.json に pending の完全削除指示があれば実行し、
     * 端末内の音声・ジャケット・サムネイル・ライブラリ情報を完全に削除して完了ステータスを書き戻す。
     */
    suspend fun processPendingPurgeQueue(context: Context): Int = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        MusicLibraryStore.ensureLoaded(app)
        val (gasUrl, gasToken) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (gasUrl.isBlank() || gasToken.isBlank()) {
            return@withContext 0
        }
        runCatching {
            DriveSessionCache.withValidSession(app, gasUrl, gasToken) { session ->
                val diaryMediaFolderId = session.folderIds[VaultMediaCategory.DIARY]
                    ?: return@withValidSession 0
                val queueInfo = GoogleDriveClient.findMusicLibraryLatestDirect(
                    session.accessToken,
                    diaryMediaFolderId,
                    fileName = PURGE_QUEUE_FILE
                ) ?: return@withValidSession 0
                val raw = GoogleDriveClient.downloadFileTextDirect(session.accessToken, queueInfo.fileId)
                val obj = JSONObject(raw)
                val status = obj.optString("status", "").trim().lowercase(Locale.ROOT)
                val purgeId = obj.optString("purgeId", "").trim()
                if (status != "pending" || purgeId.isEmpty()) {
                    return@withValidSession 0
                }
                val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                if (prefs.getString(KEY_LAST_PROCESSED_PURGE_ID, "") == purgeId) {
                    return@withValidSession 0
                }
                val trackIds = HashSet<String>()
                obj.optJSONArray("trackIds")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let { trackIds.add(it) }
                    }
                }
                val driveFileIds = HashSet<String>()
                obj.optJSONArray("driveFileIds")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let { driveFileIds.add(it) }
                    }
                }
                val purgeAllInactive = obj.optBoolean("purgeAllInactive", false)
                if (purgeAllInactive) {
                    MusicLibraryStore.snapshot.value.inactiveTracks().forEach { t ->
                        trackIds.add(t.id)
                    }
                }
                val result = MusicLibraryStore.purgeTracksCompletely(
                    context = app,
                    trackIds = trackIds,
                    driveFileIds = driveFileIds
                )
                val nowMs = System.currentTimeMillis()
                val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US)
                obj.put("status", "completed")
                obj.put("completedAtMs", nowMs)
                obj.put("completedAtIso", isoFmt.format(Date(nowMs)))
                obj.put("completedDeviceId", DeviceProfileStore.getDeviceId(app))
                obj.put("removedCount", result.removedTracks.size)
                obj.put("deletedAudioFiles", result.deletedAudioFiles)
                obj.put("deletedArtFiles", result.deletedArtFiles)
                obj.put("deletedThumbFiles", result.deletedThumbFiles)
                obj.put("removedTitles", JSONArray(result.removedTracks.map { it.title }))
                GoogleDriveClient.upsertMusicUserDataJsonDirect(
                    accessToken = session.accessToken,
                    diaryMediaFolderId = diaryMediaFolderId,
                    fileName = PURGE_QUEUE_FILE,
                    jsonText = obj.toString(2)
                )
                prefs.edit().putString(KEY_LAST_PROCESSED_PURGE_ID, purgeId).apply()
                uploadInactiveTracksLog(app)
                result.removedTracks.size
            }
        }.getOrDefault(0)
    }

    suspend fun fetchTagDiff(context: Context): Pair<MusicTagSyncDiff?, String?> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        MusicLibraryStore.ensureLoaded(app)
        val (gasUrl, gasToken) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (gasUrl.isBlank() || gasToken.isBlank()) {
            return@withContext null to "Drive Sync Settings (GAS) が未設定です。"
        }
        try {
            DriveSessionCache.withValidSession(app, gasUrl, gasToken) { session ->
                val diaryMediaFolderId = session.folderIds[VaultMediaCategory.DIARY]
                    ?: return@withValidSession null to "Drive の user data フォルダを特定できませんでした。"

                val pcInfo = GoogleDriveClient.findMusicLibraryLatestDirect(
                    session.accessToken,
                    diaryMediaFolderId,
                    fileName = PC_SYNC_FILE
                )
                val remoteInfo = pcInfo ?: GoogleDriveClient.findMusicLibraryLatestDirect(
                    session.accessToken,
                    diaryMediaFolderId,
                    fileName = FALLBACK_LIBRARY_FILE
                ) ?: return@withValidSession null to null

                val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val lastAppliedMs = prefs.getLong(KEY_LAST_APPLIED_PC_MS, 0L)
                val lastSyncWallMs = prefs.getLong(KEY_LAST_SYNC_WALL_MS, 0L)
                val localTagEditedMs = prefs.getLong(KEY_LOCAL_TAG_EDITED_MS, 0L)
                val globalTagEditedMs = prefs.getLong(KEY_GLOBAL_TAG_EDITED_MS, 0L)
                val lastLocalEditLabel = prefs.getString(KEY_LAST_LOCAL_EDIT_LABEL, "").orEmpty()
                val trackEdits = readTimestampMap(prefs, KEY_TRACK_EDITS_JSON)
                val orderEdits = readTimestampMap(prefs, KEY_ORDER_EDITS_JSON)
                val baseSnapshot = loadBaseSnapshot(app)

                val jsonText = GoogleDriveClient.downloadFileTextDirect(session.accessToken, remoteInfo.fileId)
                val local = MusicLibraryStore.snapshot.value
                val rawDiff = computeDiff(local, jsonText, remoteInfo.modifiedTimeMs)
                val diff = enrichDiffWithSmartDecisions(
                    diff = rawDiff,
                    local = local,
                    base = baseSnapshot,
                    lastAppliedMs = lastAppliedMs,
                    lastSyncWallMs = lastSyncWallMs,
                    localTagEditedMs = localTagEditedMs,
                    globalTagEditedMs = globalTagEditedMs,
                    lastLocalEditLabel = lastLocalEditLabel,
                    trackEdits = trackEdits,
                    orderEdits = orderEdits
                )
                diff to null
            }
        } catch (exc: Exception) {
            null to "タグ同期の取得に失敗しました: ${exc.message}"
        }
    }

    suspend fun applyTagDiff(context: Context, diff: MusicTagSyncDiff): Int =
        executeTagSync(context, diff, TagSyncPlan(action = TagSyncAction.CLOUD_TO_PHONE))

    /** ユーザーが確定した TagSyncPlan に従って双方向（クラウド→端末 / 端末→クラウド / 個別混在）同期を実行する */
    suspend fun executeTagSync(
        context: Context,
        diff: MusicTagSyncDiff,
        plan: TagSyncPlan
    ): Int = withContext(Dispatchers.IO) {
        if (!plan.isExecutable(diff)) {
            return@withContext 0
        }
        val app = context.applicationContext
        MusicLibraryStore.ensureLoaded(app)
        val snapshotBefore = MusicLibraryStore.snapshot.value
        val needPull = plan.hasPullItems(diff)
        val needPush = plan.hasPushItems(diff)
        var latestCloudMs = diff.remoteModifiedMs

        if (needPull) {
            val updated = applyDiff(snapshotBefore, diff, plan)
            MusicLibraryStore.applyTagSyncSnapshot(app, updated)
            MusicPlayerController.syncLibrary(MusicLibraryStore.snapshot.value.tracks)
        }

        if (needPush) {
            val (gasUrl, gasToken) = MusicLibraryStore.loadDriveSyncConfig(app)
            if (gasUrl.isBlank() || gasToken.isBlank()) {
                throw IllegalStateException("Drive Sync Settings (GAS) が未設定です。")
            }
            val nowMs = System.currentTimeMillis()
            val pushJson = buildPushJson(snapshotBefore, diff, plan, nowMs)
            DriveSessionCache.withValidSession(app, gasUrl, gasToken) { session ->
                val diaryMediaFolderId = session.folderIds[VaultMediaCategory.DIARY]
                    ?: throw IllegalStateException("Drive の user data フォルダを特定できませんでした。")
                val uploaded = GoogleDriveClient.upsertMusicUserDataJsonDirect(
                    accessToken = session.accessToken,
                    diaryMediaFolderId = diaryMediaFolderId,
                    fileName = PC_SYNC_FILE,
                    jsonText = pushJson
                ) ?: throw IllegalStateException("music_tags_pc.json のアップロードに失敗しました。")
                latestCloudMs = maxOf(latestCloudMs, uploaded.modifiedTimeMs, nowMs)
            }
        }

        val syncedAll = plan.selectedItemCount(diff) >= plan.totalItemCount(diff)
        val syncedTrackIds = diff.trackTagChanges
            .filter { plan.effectiveTrackAction(it.trackId) != TagSyncAction.SKIP }
            .map { it.trackId }
            .toSet()
        val syncedOrderKeys = diff.orderChangedTags
            .filter { plan.effectiveOrderAction(it) != TagSyncAction.SKIP }
            .toSet()

        updateBaseSnapshotAfterSync(
            app = app,
            snapshotBefore = snapshotBefore,
            snapshotAfterPull = MusicLibraryStore.snapshot.value,
            diff = diff,
            plan = plan
        )

        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val remainingTrackEdits = readTimestampMap(prefs, KEY_TRACK_EDITS_JSON).toMutableMap()
        for (tid in syncedTrackIds) {
            remainingTrackEdits.remove(tid)
        }
        val remainingOrderEdits = readTimestampMap(prefs, KEY_ORDER_EDITS_JSON).toMutableMap()
        for (k in syncedOrderKeys) {
            remainingOrderEdits.remove(k)
        }
        prefs.edit()
            .apply {
                // 全項目を同期したか新規アップロードした場合のみクラウド適用済み時刻を進める（スキップ残存時の誤認防止）
                if (latestCloudMs > 0L && (syncedAll || needPush)) {
                    putLong(KEY_LAST_APPLIED_PC_MS, latestCloudMs)
                }
                putLong(KEY_LAST_SYNC_WALL_MS, System.currentTimeMillis())
                putString(KEY_TRACK_EDITS_JSON, serializeTimestampMap(remainingTrackEdits))
                putString(KEY_ORDER_EDITS_JSON, serializeTimestampMap(remainingOrderEdits))
            }
            .apply()
        plan.selectedItemCount(diff)
    }

    /**
     * 新曲ダウンロード直後に、該当の新曲（addedAtMs >= addedSinceMs）だけへ
     * クラウドJSON（music_tags_pc.json）のアーティスト名・アルバム名・タグ等を自動反映する。
     * 既存の他曲やグローバル設定は一切変更しない。
     */
    suspend fun applyCloudMetadataToNewTracks(
        context: Context,
        addedSinceMs: Long,
        cachedRemoteJson: String? = null
    ): Int = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        MusicLibraryStore.ensureLoaded(app)
        val local = MusicLibraryStore.snapshot.value
        val newTrackIds = local.tracks
            .filter { it.addedAtMs >= addedSinceMs }
            .map { it.id }
            .toSet()
        if (newTrackIds.isEmpty()) {
            return@withContext 0
        }

        val jsonText = cachedRemoteJson?.takeIf { it.isNotBlank() } ?: run {
            val (gasUrl, gasToken) = MusicLibraryStore.loadDriveSyncConfig(app)
            if (gasUrl.isBlank() || gasToken.isBlank()) {
                return@withContext 0
            }
            runCatching {
                DriveSessionCache.withValidSession(app, gasUrl, gasToken) { session ->
                    val diaryMediaFolderId = session.folderIds[VaultMediaCategory.DIARY]
                        ?: return@withValidSession null
                    val remoteInfo = GoogleDriveClient.findMusicLibraryLatestDirect(
                        session.accessToken,
                        diaryMediaFolderId,
                        fileName = PC_SYNC_FILE
                    ) ?: GoogleDriveClient.findMusicLibraryLatestDirect(
                        session.accessToken,
                        diaryMediaFolderId,
                        fileName = FALLBACK_LIBRARY_FILE
                    ) ?: return@withValidSession null
                    GoogleDriveClient.downloadFileTextDirect(session.accessToken, remoteInfo.fileId)
                }
            }.getOrNull()
        } ?: return@withContext 0

        val diff = runCatching { computeDiff(local, jsonText, 0L) }.getOrNull()
            ?: return@withContext 0
        val targetChanges = diff.trackTagChanges.filter { it.trackId in newTrackIds }
        if (targetChanges.isEmpty()) {
            return@withContext 0
        }

        val overrides = targetChanges.associate { it.trackId to TagSyncAction.CLOUD_TO_PHONE }
        val newOnlyPlan = TagSyncPlan(
            action = TagSyncAction.SKIP,
            trackSourceOverrides = overrides
        )
        val updated = applyDiff(local, diff, newOnlyPlan)
        MusicLibraryStore.applyTagSyncSnapshot(app, updated)
        MusicPlayerController.syncLibrary(MusicLibraryStore.snapshot.value.tracks)
        targetChanges.size
    }

    fun computeDiff(
        local: MusicLibrarySnapshot,
        remoteJsonText: String,
        remoteModifiedMs: Long
    ): MusicTagSyncDiff {
        val root = JSONObject(remoteJsonText)
        val remoteFavLists = parseTagList(root.optJSONArray("favoriteListTags"))
        val remoteFavTags = parseTagList(root.optJSONArray("favoriteTags"))
        val remotePool = parseTagList(root.optJSONArray("tagPool"))

        val remoteOrders = LinkedHashMap<String, List<String>>()
        val ordersObj = root.optJSONObject("tagTrackOrders")
        if (ordersObj != null) {
            val keys = ordersObj.keys()
            while (keys.hasNext()) {
                val rawKey = keys.next()
                val k = rawKey.trim().lowercase(Locale.ROOT)
                val arr = ordersObj.optJSONArray(rawKey) ?: continue
                val ids = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val id = arr.optString(i).trim()
                    if (id.isNotEmpty()) {
                        ids.add(id)
                    }
                }
                if (k.isNotEmpty()) {
                    remoteOrders[k] = ids
                }
            }
        }

        val remoteEntries = ArrayList<RemoteTrackTagEntry>()
        val tracksArr = root.optJSONArray("tracks")
        if (tracksArr != null) {
            for (i in 0 until tracksArr.length()) {
                val o = tracksArr.optJSONObject(i) ?: continue
                val id = o.optString("id").trim()
                val fid = o.optString("driveFileId").takeIf { it.isNotEmpty() && it != "null" }
                val title = o.optString("title").trim()
                val artist = o.optString("artist").trim()
                val album = o.optString("album").trim()
                val tags = parseTagList(o.optJSONArray("tags"))
                val isFav = o.optBoolean("isFavorite", false)
                val loopEnabled = optNullableBoolean(o, KEY_LOOP_ENABLED)
                val loopStartMs = optNullableNonNegLong(o, KEY_LOOP_START_MS)
                val loopEndMs = optNullableNonNegLong(o, KEY_LOOP_END_MS)
                val leadingSilenceMs = optNullableLong(o, KEY_LEADING_SILENCE_MS)
                val artDriveFileId = optNullableString(o, KEY_ART_DRIVE_FILE_ID)
                remoteEntries.add(
                    RemoteTrackTagEntry(
                        id = id,
                        driveFileId = fid,
                        title = title,
                        artist = artist,
                        album = album,
                        tags = tags,
                        isFavorite = isFav,
                        loopEnabled = loopEnabled,
                        loopStartMs = loopStartMs,
                        loopEndMs = loopEndMs,
                        leadingSilenceMs = leadingSilenceMs,
                        artDriveFileId = artDriveFileId
                    )
                )
            }
        }

        val byDriveId = HashMap<String, RemoteTrackTagEntry>()
        val byId = HashMap<String, RemoteTrackTagEntry>()
        val byTitle = HashMap<String, RemoteTrackTagEntry>()
        for (e in remoteEntries) {
            if (!e.driveFileId.isNullOrBlank()) {
                byDriveId.putIfAbsent(e.driveFileId, e)
            }
            if (e.id.isNotEmpty()) {
                byId.putIfAbsent(e.id, e)
            }
            if (e.title.isNotEmpty()) {
                byTitle.putIfAbsent(e.title.lowercase(Locale.ROOT), e)
            }
        }

        val trackChanges = ArrayList<TrackTagChange>()
        for (t in local.tracks) {
            val matched = (!t.driveFileId.isNullOrBlank()).let { hasFid ->
                if (hasFid) byDriveId[t.driveFileId] else null
            } ?: byId[t.id] ?: byTitle[t.title.trim().lowercase(Locale.ROOT)] ?: continue

            val oldNorm = normalizeTagSet(t.tags)
            val newNorm = normalizeTagSet(matched.tags)
            val nextArtist = if (matched.artist.isNotEmpty()) matched.artist else t.artist
            val nextAlbum = if (matched.album.isNotEmpty()) matched.album else t.album
            val nextLoopEnabled = matched.loopEnabled ?: t.loopEnabled
            val nextLoopStartMs = matched.loopStartMs ?: t.loopStartMs
            val nextLoopEndMs = matched.loopEndMs ?: t.loopEndMs
            val nextLeadingSilenceMs = resolveNextSilenceMs(t.leadingSilenceMs, matched.leadingSilenceMs)
            // 古い JSON に artDriveFileId キーが無い場合は null 扱いとし、端末側の既存紐付けを消さない
            val nextArtDriveFileId = matched.artDriveFileId ?: t.artDriveFileId

            val loopChanged = isLoopDifferent(
                localEnabled = t.loopEnabled,
                localStartMs = t.loopStartMs,
                localEndMs = t.loopEndMs,
                remoteEnabled = nextLoopEnabled,
                remoteStartMs = nextLoopStartMs,
                remoteEndMs = nextLoopEndMs
            )
            val silenceChanged = nextLeadingSilenceMs != t.leadingSilenceMs
            val artLinkChanged = nextArtDriveFileId != t.artDriveFileId

            if (oldNorm != newNorm ||
                t.isFavorite != matched.isFavorite ||
                nextArtist != t.artist ||
                nextAlbum != t.album ||
                loopChanged ||
                silenceChanged ||
                artLinkChanged
            ) {
                trackChanges.add(
                    TrackTagChange(
                        trackId = t.id,
                        title = t.title,
                        oldTags = t.tags,
                        newTags = matched.tags,
                        oldFavorite = t.isFavorite,
                        newFavorite = matched.isFavorite,
                        oldArtist = t.artist,
                        newArtist = nextArtist,
                        oldAlbum = t.album,
                        newAlbum = nextAlbum,
                        oldLoopEnabled = t.loopEnabled,
                        newLoopEnabled = nextLoopEnabled,
                        oldLoopStartMs = t.loopStartMs,
                        newLoopStartMs = nextLoopStartMs,
                        oldLoopEndMs = t.loopEndMs,
                        newLoopEndMs = nextLoopEndMs,
                        oldLeadingSilenceMs = t.leadingSilenceMs,
                        newLeadingSilenceMs = nextLeadingSilenceMs,
                        remoteRawLeadingSilenceMs = matched.leadingSilenceMs,
                        oldArtDriveFileId = t.artDriveFileId,
                        newArtDriveFileId = nextArtDriveFileId
                    )
                )
            }
        }

        val localFavLower = local.favoriteListTags.map { it.lowercase(Locale.ROOT) }.toSet()
        val remoteFavLower = remoteFavLists.map { it.lowercase(Locale.ROOT) }.toSet()
        val addedFav = remoteFavLists.filter { it.lowercase(Locale.ROOT) !in localFavLower }
        val removedFav = local.favoriteListTags.filter { it.lowercase(Locale.ROOT) !in remoteFavLower }

        val localPoolLower = local.tagPool.map { it.lowercase(Locale.ROOT) }.toSet()
        val remotePoolLower = remotePool.map { it.lowercase(Locale.ROOT) }.toSet()
        val addedPool = remotePool.filter { it.lowercase(Locale.ROOT) !in localPoolLower }
        val removedPool = local.tagPool.filter { it.lowercase(Locale.ROOT) !in remotePoolLower }

        val orderChanged = ArrayList<String>()
        val allOrderKeys = (local.tagTrackOrders.keys + remoteOrders.keys).distinct()
        for (k in allOrderKeys) {
            if (local.tagTrackOrders[k].orEmpty() != remoteOrders[k].orEmpty()) {
                orderChanged.add(k)
            }
        }

        return MusicTagSyncDiff(
            remoteModifiedMs = remoteModifiedMs,
            addedFavoriteLists = addedFav,
            removedFavoriteLists = removedFav,
            addedPoolTags = addedPool,
            removedPoolTags = removedPool,
            trackTagChanges = trackChanges,
            orderChangedTags = orderChanged,
            remoteFavoriteListTags = remoteFavLists,
            remoteFavoriteTags = remoteFavTags,
            remoteTagPool = remotePool,
            remoteTagTrackOrders = remoteOrders,
            remoteJsonText = remoteJsonText,
            localTagTrackOrders = local.tagTrackOrders
        )
    }

    fun applyDiff(
        local: MusicLibrarySnapshot,
        diff: MusicTagSyncDiff,
        plan: TagSyncPlan = TagSyncPlan(action = TagSyncAction.CLOUD_TO_PHONE)
    ): MusicLibrarySnapshot {
        val changesById = diff.trackTagChanges.associateBy { it.trackId }
        val nextTracks = local.tracks.map { track ->
            val ch = changesById[track.id]
            if (ch != null && plan.effectiveTrackAction(track.id) == TagSyncAction.CLOUD_TO_PHONE) {
                val artLinkUpdated = ch.artDriveFileIdChanged
                track.copy(
                    artist = ch.newArtist,
                    album = ch.newAlbum,
                    tags = ch.newTags,
                    isFavorite = ch.newFavorite,
                    loopEnabled = ch.newLoopEnabled,
                    loopStartMs = ch.newLoopStartMs,
                    loopEndMs = ch.newLoopEndMs,
                    leadingSilenceMs = ch.newLeadingSilenceMs,
                    artDriveFileId = ch.newArtDriveFileId,
                    artMd5 = if (artLinkUpdated) null else track.artMd5
                )
            } else {
                track
            }
        }

        val applyGlobalPull = plan.action == TagSyncAction.CLOUD_TO_PHONE
        val nextFavLists = if (applyGlobalPull) {
            mergeTagLists(
                targetOrder = diff.remoteFavoriteListTags,
                sourceFallback = local.favoriteListTags,
                toAdd = diff.addedFavoriteLists.filter { it !in plan.excludedFavoriteLists },
                toRemove = diff.removedFavoriteLists.filter { it !in plan.excludedFavoriteLists }
            )
        } else {
            local.favoriteListTags
        }

        val nextPoolBase = if (applyGlobalPull) {
            mergeTagLists(
                targetOrder = diff.remoteTagPool,
                sourceFallback = local.tagPool,
                toAdd = diff.addedPoolTags.filter { it !in plan.excludedPoolTags },
                toRemove = diff.removedPoolTags.filter { it !in plan.excludedPoolTags }
            )
        } else {
            local.tagPool
        }
        val mergedPool = (nextPoolBase + nextFavLists)
            .distinctBy { it.lowercase(Locale.ROOT) }

        val nextOrders = LinkedHashMap<String, List<String>>(local.tagTrackOrders)
        for (k in diff.orderChangedTags) {
            if (plan.effectiveOrderAction(k) != TagSyncAction.CLOUD_TO_PHONE) {
                continue
            }
            val remoteList = diff.remoteTagTrackOrders[k]
            if (remoteList != null) {
                nextOrders[k] = remoteList
            } else {
                nextOrders.remove(k)
            }
        }

        val nextFavTags = if (applyGlobalPull && diff.remoteFavoriteTags.isNotEmpty()) {
            diff.remoteFavoriteTags
        } else {
            local.favoriteTags
        }

        return local.copy(
            tracks = nextTracks,
            favoriteListTags = nextFavLists,
            favoriteTags = nextFavTags,
            tagPool = mergedPool,
            tagTrackOrders = nextOrders
        )
    }

    /**
     * 端末側の変更をクラウド用 JSON（music_tags_pc.json）へ反映した文字列を組み立てる。
     * リモート専用の曲・未定義フィールドは保持し、除外された曲や項目はクラウド側の値を温存する。
     */
    fun buildPushJson(
        local: MusicLibrarySnapshot,
        diff: MusicTagSyncDiff,
        plan: TagSyncPlan = TagSyncPlan(action = TagSyncAction.PHONE_TO_CLOUD),
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val root = runCatching {
            if (diff.remoteJsonText.isNotBlank()) JSONObject(diff.remoteJsonText) else JSONObject()
        }.getOrElse { JSONObject() }

        root.put(KEY_PC_UPDATED_AT_MS, nowMs)
        root.put(KEY_UPDATED_AT_MS, nowMs)

        val applyGlobalPush = plan.action == TagSyncAction.PHONE_TO_CLOUD
        val nextFavLists = if (applyGlobalPush) {
            mergeTagLists(
                targetOrder = local.favoriteListTags,
                sourceFallback = diff.remoteFavoriteListTags,
                toAdd = diff.removedFavoriteLists.filter { it !in plan.excludedFavoriteLists },
                toRemove = diff.addedFavoriteLists.filter { it !in plan.excludedFavoriteLists }
            )
        } else {
            diff.remoteFavoriteListTags
        }

        val nextPoolBase = if (applyGlobalPush) {
            mergeTagLists(
                targetOrder = local.tagPool,
                sourceFallback = diff.remoteTagPool,
                toAdd = diff.removedPoolTags.filter { it !in plan.excludedPoolTags },
                toRemove = diff.addedPoolTags.filter { it !in plan.excludedPoolTags }
            )
        } else {
            diff.remoteTagPool
        }
        val mergedPool = (nextPoolBase + nextFavLists).distinctBy { it.lowercase(Locale.ROOT) }

        root.put("favoriteListTags", toJsonArray(nextFavLists))
        root.put("tagPool", toJsonArray(mergedPool))
        if (applyGlobalPush) {
            root.put("favoriteTags", toJsonArray(local.favoriteTags))
        }

        val nextOrders = LinkedHashMap<String, List<String>>(diff.remoteTagTrackOrders)
        for (k in diff.orderChangedTags) {
            if (plan.effectiveOrderAction(k) != TagSyncAction.PHONE_TO_CLOUD) {
                continue
            }
            val localList = local.tagTrackOrders[k]
            if (localList != null) {
                nextOrders[k] = localList
            } else {
                nextOrders.remove(k)
            }
        }
        val ordersObj = JSONObject()
        for ((k, ids) in nextOrders) {
            ordersObj.put(k, toJsonArray(ids))
        }
        root.put("tagTrackOrders", ordersObj)

        val remoteTracks = ArrayList<JSONObject>()
        val existingArr = root.optJSONArray("tracks")
        if (existingArr != null) {
            for (i in 0 until existingArr.length()) {
                val obj = existingArr.optJSONObject(i) ?: continue
                remoteTracks.add(JSONObject(obj.toString()))
            }
        }
        val byDriveId = HashMap<String, JSONObject>()
        val byId = HashMap<String, JSONObject>()
        val byTitle = HashMap<String, JSONObject>()
        for (obj in remoteTracks) {
            val fid = obj.optString("driveFileId").takeIf { it.isNotEmpty() && it != "null" }
            val id = obj.optString("id").trim()
            val title = obj.optString("title").trim()
            if (!fid.isNullOrBlank()) {
                byDriveId.putIfAbsent(fid, obj)
            }
            if (id.isNotEmpty()) {
                byId.putIfAbsent(id, obj)
            }
            if (title.isNotEmpty()) {
                byTitle.putIfAbsent(title.lowercase(Locale.ROOT), obj)
            }
        }

        val changedIds = diff.trackTagChanges.map { it.trackId }.toSet()
        for (track in local.tracks) {
            val matched = (!track.driveFileId.isNullOrBlank()).let { hasFid ->
                if (hasFid) byDriveId[track.driveFileId] else null
            } ?: byId[track.id] ?: byTitle[track.title.trim().lowercase(Locale.ROOT)]

            val effAction = plan.effectiveTrackAction(track.id)
            val shouldWrite = when {
                track.id in changedIds -> effAction == TagSyncAction.PHONE_TO_CLOUD
                matched == null -> applyGlobalPush
                else -> false
            }
            if (!shouldWrite) {
                continue
            }

            val target = matched ?: JSONObject().also { remoteTracks.add(it) }
            target.put("id", track.id)
            if (!track.driveFileId.isNullOrBlank()) {
                target.put("driveFileId", track.driveFileId)
            }
            target.put("title", track.title)
            target.put("artist", track.artist)
            target.put("album", track.album)
            target.put("tags", toJsonArray(track.tags))
            target.put("isFavorite", track.isFavorite)
            target.put(KEY_LOOP_ENABLED, track.loopEnabled)
            target.put(KEY_LOOP_START_MS, track.loopStartMs)
            target.put(KEY_LOOP_END_MS, track.loopEndMs)
            if (track.leadingSilenceMs >= 0L) {
                target.put(KEY_LEADING_SILENCE_MS, track.leadingSilenceMs)
            }
            if (!track.artDriveFileId.isNullOrBlank()) {
                target.put(KEY_ART_DRIVE_FILE_ID, track.artDriveFileId)
            }
        }

        val outTracks = JSONArray()
        for (obj in remoteTracks) {
            outTracks.put(obj)
        }
        root.put("tracks", outTracks)
        return root.toString(2)
    }

    private fun mergeTagLists(
        targetOrder: List<String>,
        sourceFallback: List<String>,
        toAdd: List<String>,
        toRemove: List<String>
    ): List<String> {
        val removeLower = toRemove.map { it.lowercase(Locale.ROOT) }.toSet()
        val addLower = toAdd.map { it.lowercase(Locale.ROOT) }.toSet()
        val kept = LinkedHashMap<String, String>()
        for (tag in sourceFallback) {
            val key = tag.lowercase(Locale.ROOT)
            if (key !in removeLower) {
                kept.putIfAbsent(key, tag)
            }
        }
        for (tag in toAdd) {
            val key = tag.lowercase(Locale.ROOT)
            if (key in addLower) {
                kept.putIfAbsent(key, tag)
            }
        }
        val ordered = ArrayList<String>(kept.size)
        val emitted = HashSet<String>(kept.size)
        for (tag in targetOrder) {
            val key = tag.lowercase(Locale.ROOT)
            val resolved = kept[key]
            if (resolved != null && emitted.add(key)) {
                ordered.add(resolved)
            }
        }
        for ((key, value) in kept) {
            if (emitted.add(key)) {
                ordered.add(value)
            }
        }
        return ordered
    }

    private fun toJsonArray(values: List<String>): JSONArray {
        val arr = JSONArray()
        for (v in values) {
            arr.put(v)
        }
        return arr
    }

    private fun resolveNextSilenceMs(localMs: Long, remoteMs: Long?): Long {
        if (remoteMs == null || remoteMs < 0L) {
            return localMs
        }
        return remoteMs
    }

    private fun optNullableBoolean(obj: JSONObject, key: String): Boolean? {
        if (!obj.has(key) || obj.isNull(key)) {
            return null
        }
        return obj.optBoolean(key)
    }

    private fun optNullableLong(obj: JSONObject, key: String): Long? {
        if (!obj.has(key) || obj.isNull(key)) {
            return null
        }
        val raw = obj.opt(key)
        return when (raw) {
            is Number -> raw.toLong()
            is String -> raw.toLongOrNull()
            else -> null
        }
    }

    private fun optNullableNonNegLong(obj: JSONObject, key: String): Long? {
        val value = optNullableLong(obj, key) ?: return null
        return if (value >= 0L) value else null
    }

    private fun optNullableString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) {
            return null
        }
        return obj.optString(key).trim().takeIf { it.isNotEmpty() && it != "null" }
    }

    private fun parseTagList(arr: JSONArray?): List<String> {
        if (arr == null) {
            return emptyList()
        }
        val out = ArrayList<String>(arr.length())
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val clean = arr.optString(i).trim().removePrefix("#").trim()
            if (clean.isNotEmpty() && seen.add(clean.lowercase(Locale.ROOT))) {
                out.add(clean)
            }
        }
        return out
    }

    private fun normalizeTagSet(tags: List<String>): Set<String> =
        tags.map { it.trim().removePrefix("#").trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .toSet()

    private fun enrichDiffWithSmartDecisions(
        diff: MusicTagSyncDiff,
        local: MusicLibrarySnapshot,
        base: BaseSyncSnapshot?,
        lastAppliedMs: Long,
        lastSyncWallMs: Long,
        localTagEditedMs: Long,
        globalTagEditedMs: Long,
        lastLocalEditLabel: String,
        trackEdits: Map<String, Long>,
        orderEdits: Map<String, Long>
    ): MusicTagSyncDiff {
        val remoteModifiedMs = diff.remoteModifiedMs
        val cloudUnchangedSinceSync = remoteModifiedMs > 0L && remoteModifiedMs <= lastAppliedMs
        val hasBase = base != null
        var conflictCount = 0
        var destructiveGuardCount = 0
        var cloudVotes = 0
        var phoneVotes = 0

        val enrichedTracks = diff.trackTagChanges.map { ch ->
            val baseTrack = base?.tracks?.get(ch.trackId)
            val trackEditMs = trackEdits[ch.trackId] ?: 0L
            val hasTrackLocalEdit = trackEditMs > 0L && trackEditMs > lastSyncWallMs

            val decision: Triple<TagSyncAction, SyncDecisionKind, String>
            var isConflict = false

            if (baseTrack != null) {
                val localState = BaseTrackState(
                    artist = ch.oldArtist,
                    album = ch.oldAlbum,
                    tags = ch.oldTags,
                    isFavorite = ch.oldFavorite,
                    loopEnabled = ch.oldLoopEnabled,
                    loopStartMs = ch.oldLoopStartMs,
                    loopEndMs = ch.oldLoopEndMs,
                    leadingSilenceMs = ch.oldLeadingSilenceMs,
                    artDriveFileId = ch.oldArtDriveFileId
                )
                val remoteState = BaseTrackState(
                    artist = ch.newArtist,
                    album = ch.newAlbum,
                    tags = ch.newTags,
                    isFavorite = ch.newFavorite,
                    loopEnabled = ch.newLoopEnabled,
                    loopStartMs = ch.newLoopStartMs,
                    loopEndMs = ch.newLoopEndMs,
                    leadingSilenceMs = ch.newLeadingSilenceMs,
                    artDriveFileId = ch.newArtDriveFileId
                )
                val localChanged = !sameTrackState(baseTrack, localState)
                val remoteChanged = !sameTrackState(baseTrack, remoteState)
                decision = when {
                    !localChanged && remoteChanged ->
                        Triple(TagSyncAction.CLOUD_TO_PHONE, SyncDecisionKind.CLOUD_ONLY_CHANGED, "クラウド側のみ変更")
                    localChanged && !remoteChanged ->
                        Triple(TagSyncAction.PHONE_TO_CLOUD, SyncDecisionKind.PHONE_ONLY_CHANGED, "端末側のみ変更")
                    localChanged && remoteChanged -> {
                        isConflict = true
                        conflictCount++
                        if (hasTrackLocalEdit && trackEditMs > remoteModifiedMs && !ch.wouldShrinkCloudTags()) {
                            Triple(TagSyncAction.PHONE_TO_CLOUD, SyncDecisionKind.BOTH_CHANGED_CONFLICT, "両方変更（競合・端末が新しい）")
                        } else {
                            Triple(TagSyncAction.CLOUD_TO_PHONE, SyncDecisionKind.BOTH_CHANGED_CONFLICT, "両方変更（競合・クラウド優先）")
                        }
                    }
                    else ->
                        Triple(TagSyncAction.CLOUD_TO_PHONE, SyncDecisionKind.CLOUD_PREFERRED, "クラウド優先")
                }
            } else {
                val trackLocalNewer = hasTrackLocalEdit && (cloudUnchangedSinceSync || trackEditMs > remoteModifiedMs)
                decision = when {
                    trackLocalNewer ->
                        Triple(TagSyncAction.PHONE_TO_CLOUD, SyncDecisionKind.LOCAL_EDIT_RECORDED, "この曲を端末で編集済み")
                    ch.wouldShrinkCloudTags() -> {
                        destructiveGuardCount++
                        Triple(TagSyncAction.CLOUD_TO_PHONE, SyncDecisionKind.SAFETY_GUARD_CLOUD, "安全ガード（クラウド側タグを保護）")
                    }
                    else ->
                        Triple(TagSyncAction.CLOUD_TO_PHONE, SyncDecisionKind.CLOUD_PREFERRED, "クラウド優先（端末編集履歴なし）")
                }
            }

            if (decision.first == TagSyncAction.PHONE_TO_CLOUD) phoneVotes++ else cloudVotes++
            ch.copy(
                suggestedAction = decision.first,
                decisionKind = decision.second,
                decisionReason = decision.third,
                isConflict = isConflict
            )
        }

        val orderActions = LinkedHashMap<String, TagSyncAction>()
        for (k in diff.orderChangedTags) {
            val localList = local.tagTrackOrders[k].orEmpty()
            val remoteList = diff.remoteTagTrackOrders[k].orEmpty()
            val orderEditMs = orderEdits[k] ?: 0L
            val hasOrderLocalEdit = orderEditMs > 0L && orderEditMs > lastSyncWallMs
            val act = if (base != null && base.tagTrackOrders.containsKey(k)) {
                val baseList = base.tagTrackOrders[k].orEmpty()
                val localChanged = localList != baseList
                val remoteChanged = remoteList != baseList
                when {
                    !localChanged && remoteChanged -> TagSyncAction.CLOUD_TO_PHONE
                    localChanged && !remoteChanged -> TagSyncAction.PHONE_TO_CLOUD
                    localChanged && remoteChanged -> {
                        if (hasOrderLocalEdit && orderEditMs > remoteModifiedMs && localList.size >= remoteList.size) {
                            TagSyncAction.PHONE_TO_CLOUD
                        } else {
                            TagSyncAction.CLOUD_TO_PHONE
                        }
                    }
                    else -> TagSyncAction.CLOUD_TO_PHONE
                }
            } else {
                val orderLocalNewer = hasOrderLocalEdit && (cloudUnchangedSinceSync || orderEditMs > remoteModifiedMs)
                when {
                    orderLocalNewer -> TagSyncAction.PHONE_TO_CLOUD
                    remoteList.size > localList.size -> {
                        destructiveGuardCount++
                        TagSyncAction.CLOUD_TO_PHONE
                    }
                    else -> TagSyncAction.CLOUD_TO_PHONE
                }
            }
            orderActions[k] = act
            if (act == TagSyncAction.PHONE_TO_CLOUD) phoneVotes++ else cloudVotes++
        }

        val globalItemCount = diff.addedFavoriteLists.size + diff.removedFavoriteLists.size +
            diff.addedPoolTags.size + diff.removedPoolTags.size
        if (globalItemCount > 0) {
            val globalLocalNewer = globalTagEditedMs > 0L &&
                globalTagEditedMs > lastSyncWallMs &&
                (cloudUnchangedSinceSync || globalTagEditedMs > remoteModifiedMs)
            val globalAct = if (base != null) {
                val baseFavSet = normalizeTagSet(base.favoriteListTags)
                val localFavSet = normalizeTagSet(local.favoriteListTags)
                val remoteFavSet = normalizeTagSet(diff.remoteFavoriteListTags)
                val basePoolSet = normalizeTagSet(base.tagPool)
                val localPoolSet = normalizeTagSet(local.tagPool)
                val remotePoolSet = normalizeTagSet(diff.remoteTagPool)
                val localChanged = (localFavSet != baseFavSet) || (localPoolSet != basePoolSet)
                val remoteChanged = (remoteFavSet != baseFavSet) || (remotePoolSet != basePoolSet)
                when {
                    localChanged && !remoteChanged -> TagSyncAction.PHONE_TO_CLOUD
                    !localChanged && remoteChanged -> TagSyncAction.CLOUD_TO_PHONE
                    else -> if (globalLocalNewer) TagSyncAction.PHONE_TO_CLOUD else TagSyncAction.CLOUD_TO_PHONE
                }
            } else {
                if (globalLocalNewer && diff.addedFavoriteLists.isEmpty() && diff.addedPoolTags.isEmpty()) {
                    TagSyncAction.PHONE_TO_CLOUD
                } else {
                    TagSyncAction.CLOUD_TO_PHONE
                }
            }
            if (globalAct == TagSyncAction.PHONE_TO_CLOUD) phoneVotes += globalItemCount else cloudVotes += globalItemCount
        }

        val globalSuggested = if (phoneVotes > cloudVotes) {
            TagSyncAction.PHONE_TO_CLOUD
        } else {
            TagSyncAction.CLOUD_TO_PHONE
        }

        val trackOverrides = LinkedHashMap<String, TagSyncAction>()
        for (ch in enrichedTracks) {
            if (ch.suggestedAction != globalSuggested) {
                trackOverrides[ch.trackId] = ch.suggestedAction
            }
        }
        val orderOverrides = LinkedHashMap<String, TagSyncAction>()
        for ((k, act) in orderActions) {
            if (act != globalSuggested) {
                orderOverrides[k] = act
            }
        }

        val suggestedPlan = TagSyncPlan(
            action = globalSuggested,
            trackSourceOverrides = trackOverrides,
            orderSourceOverrides = orderOverrides
        )

        val summaryText = buildDecisionSummary(
            hasBase = hasBase,
            cloudVotes = cloudVotes,
            phoneVotes = phoneVotes,
            conflictCount = conflictCount,
            destructiveGuardCount = destructiveGuardCount,
            remoteModifiedMs = remoteModifiedMs
        )

        return diff.copy(
            trackTagChanges = enrichedTracks,
            suggestedAction = globalSuggested,
            suggestedPlan = suggestedPlan,
            decisionSummary = summaryText,
            hasBaseSnapshot = hasBase,
            conflictCount = conflictCount,
            destructiveGuardCount = destructiveGuardCount,
            orderSuggestedActions = orderActions,
            diagnosticLastAppliedMs = lastAppliedMs,
            diagnosticLastSyncWallMs = lastSyncWallMs,
            diagnosticLocalTagEditedMs = localTagEditedMs,
            diagnosticLastLocalEditLabel = lastLocalEditLabel
        )
    }

    private fun buildDecisionSummary(
        hasBase: Boolean,
        cloudVotes: Int,
        phoneVotes: Int,
        conflictCount: Int,
        destructiveGuardCount: Int,
        remoteModifiedMs: Long
    ): String {
        val modePrefix = if (hasBase) "3点比較" else "項目別判定"
        val directionPart = when {
            cloudVotes > 0 && phoneVotes > 0 ->
                "双方向ミックス（雲→端末 ${cloudVotes}件 / 端末→雲 ${phoneVotes}件）"
            phoneVotes > 0 ->
                "端末 → クラウド推奨（${phoneVotes}件）"
            destructiveGuardCount > 0 ->
                "安全ガード: クラウド側タグ保護（${cloudVotes}件）"
            else ->
                "クラウド → 端末推奨（${cloudVotes}件）"
        }
        val conflictPart = if (conflictCount > 0) " · 競合 ${conflictCount}件" else ""
        val timePart = if (remoteModifiedMs > 0L) {
            " · 雲更新 ${SimpleDateFormat("M/d HH:mm", Locale.US).format(Date(remoteModifiedMs))}"
        } else {
            ""
        }
        return "$modePrefix: $directionPart$conflictPart$timePart"
    }

    private fun sameTrackState(a: BaseTrackState, b: BaseTrackState): Boolean {
        if (normalizeTagSet(a.tags) != normalizeTagSet(b.tags)) return false
        if (a.isFavorite != b.isFavorite) return false
        if (a.artist != b.artist) return false
        if (a.album != b.album) return false
        if (isLoopDifferent(a.loopEnabled, a.loopStartMs, a.loopEndMs, b.loopEnabled, b.loopStartMs, b.loopEndMs)) {
            return false
        }
        if (a.leadingSilenceMs != b.leadingSilenceMs) return false
        if (a.artDriveFileId != b.artDriveFileId) return false
        return true
    }

    private fun baseSnapshotFile(app: Context): File = File(app.filesDir, BASE_SNAPSHOT_FILE)

    private fun loadBaseSnapshot(app: Context): BaseSyncSnapshot? = runCatching {
        val raw = AtomicFiles.readUtf8(baseSnapshotFile(app))?.takeIf { it.isNotBlank() } ?: return null
        val root = JSONObject(raw)
        val favLists = parseTagList(root.optJSONArray("favoriteListTags"))
        val favTags = parseTagList(root.optJSONArray("favoriteTags"))
        val pool = parseTagList(root.optJSONArray("tagPool"))
        val orders = LinkedHashMap<String, List<String>>()
        val ordersObj = root.optJSONObject("tagTrackOrders")
        if (ordersObj != null) {
            val keys = ordersObj.keys()
            while (keys.hasNext()) {
                val k = keys.next().trim().lowercase(Locale.ROOT)
                val arr = ordersObj.optJSONArray(k) ?: continue
                val ids = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val id = arr.optString(i).trim()
                    if (id.isNotEmpty()) ids.add(id)
                }
                if (k.isNotEmpty()) orders[k] = ids
            }
        }
        val tracks = LinkedHashMap<String, BaseTrackState>()
        val tracksObj = root.optJSONObject("tracks")
        if (tracksObj != null) {
            val keys = tracksObj.keys()
            while (keys.hasNext()) {
                val tid = keys.next().trim()
                val o = tracksObj.optJSONObject(tid) ?: continue
                if (tid.isEmpty()) continue
                tracks[tid] = BaseTrackState(
                    artist = o.optString("artist"),
                    album = o.optString("album"),
                    tags = parseTagList(o.optJSONArray("tags")),
                    isFavorite = o.optBoolean("isFavorite", false),
                    loopEnabled = o.optBoolean(KEY_LOOP_ENABLED, false),
                    loopStartMs = o.optLong(KEY_LOOP_START_MS, 0L),
                    loopEndMs = o.optLong(KEY_LOOP_END_MS, 0L),
                    leadingSilenceMs = o.optLong(KEY_LEADING_SILENCE_MS, MusicLeadingSilencePolicy.UNANALYZED_MS),
                    artDriveFileId = optNullableString(o, KEY_ART_DRIVE_FILE_ID)
                )
            }
        }
        BaseSyncSnapshot(
            savedAtMs = root.optLong("savedAtMs", 0L),
            favoriteListTags = favLists,
            favoriteTags = favTags,
            tagPool = pool,
            tagTrackOrders = orders,
            tracks = tracks
        )
    }.getOrNull()

    private fun updateBaseSnapshotAfterSync(
        app: Context,
        snapshotBefore: MusicLibrarySnapshot,
        snapshotAfterPull: MusicLibrarySnapshot,
        diff: MusicTagSyncDiff,
        plan: TagSyncPlan
    ) {
        runCatching {
            val existing = loadBaseSnapshot(app)
            val nextTracks = LinkedHashMap<String, BaseTrackState>(existing?.tracks.orEmpty())
            val changedTrackIds = diff.trackTagChanges.map { it.trackId }.toSet()

            // 差分がなかった曲は一致済みなのでベースを最新状態に揃える
            for (t in snapshotBefore.tracks) {
                if (t.id !in changedTrackIds) {
                    nextTracks[t.id] = BaseTrackState(
                        artist = t.artist,
                        album = t.album,
                        tags = t.tags,
                        isFavorite = t.isFavorite,
                        loopEnabled = t.loopEnabled,
                        loopStartMs = t.loopStartMs,
                        loopEndMs = t.loopEndMs,
                        leadingSilenceMs = t.leadingSilenceMs,
                        artDriveFileId = t.artDriveFileId
                    )
                }
            }

            // 差分があった曲は「実際に同期された曲だけ」ベースを更新し、スキップした曲は旧ベースを温存する
            for (ch in diff.trackTagChanges) {
                when (plan.effectiveTrackAction(ch.trackId)) {
                    TagSyncAction.CLOUD_TO_PHONE -> {
                        nextTracks[ch.trackId] = BaseTrackState(
                            artist = ch.newArtist,
                            album = ch.newAlbum,
                            tags = ch.newTags,
                            isFavorite = ch.newFavorite,
                            loopEnabled = ch.newLoopEnabled,
                            loopStartMs = ch.newLoopStartMs,
                            loopEndMs = ch.newLoopEndMs,
                            leadingSilenceMs = ch.newLeadingSilenceMs,
                            artDriveFileId = ch.newArtDriveFileId
                        )
                    }
                    TagSyncAction.PHONE_TO_CLOUD -> {
                        nextTracks[ch.trackId] = BaseTrackState(
                            artist = ch.oldArtist,
                            album = ch.oldAlbum,
                            tags = ch.oldTags,
                            isFavorite = ch.oldFavorite,
                            loopEnabled = ch.oldLoopEnabled,
                            loopStartMs = ch.oldLoopStartMs,
                            loopEndMs = ch.oldLoopEndMs,
                            leadingSilenceMs = ch.oldLeadingSilenceMs,
                            artDriveFileId = ch.oldArtDriveFileId
                        )
                    }
                    TagSyncAction.SKIP -> Unit
                }
            }

            val nextOrders = LinkedHashMap<String, List<String>>(existing?.tagTrackOrders.orEmpty())
            val orderChangedSet = diff.orderChangedTags.toSet()
            for ((k, list) in snapshotBefore.tagTrackOrders) {
                if (k !in orderChangedSet) {
                    nextOrders[k] = list
                }
            }
            for (k in diff.orderChangedTags) {
                when (plan.effectiveOrderAction(k)) {
                    TagSyncAction.CLOUD_TO_PHONE -> {
                        val remoteList = diff.remoteTagTrackOrders[k]
                        if (remoteList != null) nextOrders[k] = remoteList else nextOrders.remove(k)
                    }
                    TagSyncAction.PHONE_TO_CLOUD -> {
                        val localList = snapshotBefore.tagTrackOrders[k]
                        if (localList != null) nextOrders[k] = localList else nextOrders.remove(k)
                    }
                    TagSyncAction.SKIP -> Unit
                }
            }

            val favSkipped = plan.action == TagSyncAction.SKIP ||
                diff.addedFavoriteLists.any { it in plan.excludedFavoriteLists } ||
                diff.removedFavoriteLists.any { it in plan.excludedFavoriteLists }
            val poolSkipped = plan.action == TagSyncAction.SKIP ||
                diff.addedPoolTags.any { it in plan.excludedPoolTags } ||
                diff.removedPoolTags.any { it in plan.excludedPoolTags }

            val nextFavLists = if (!favSkipped) {
                if (plan.action == TagSyncAction.CLOUD_TO_PHONE) snapshotAfterPull.favoriteListTags else snapshotBefore.favoriteListTags
            } else {
                existing?.favoriteListTags ?: snapshotBefore.favoriteListTags
            }
            val nextPool = if (!poolSkipped) {
                if (plan.action == TagSyncAction.CLOUD_TO_PHONE) snapshotAfterPull.tagPool else snapshotBefore.tagPool
            } else {
                existing?.tagPool ?: snapshotBefore.tagPool
            }
            val nextFavTags = if (plan.action != TagSyncAction.SKIP) {
                if (plan.action == TagSyncAction.CLOUD_TO_PHONE) snapshotAfterPull.favoriteTags else snapshotBefore.favoriteTags
            } else {
                existing?.favoriteTags ?: snapshotBefore.favoriteTags
            }

            val root = JSONObject()
            root.put("schemaVersion", 1)
            root.put("savedAtMs", System.currentTimeMillis())
            root.put("favoriteListTags", toJsonArray(nextFavLists))
            root.put("favoriteTags", toJsonArray(nextFavTags))
            root.put("tagPool", toJsonArray(nextPool))

            val ordersObj = JSONObject()
            for ((k, ids) in nextOrders) {
                ordersObj.put(k, toJsonArray(ids))
            }
            root.put("tagTrackOrders", ordersObj)

            val tracksObj = JSONObject()
            for ((tid, st) in nextTracks) {
                val o = JSONObject()
                o.put("artist", st.artist)
                o.put("album", st.album)
                o.put("tags", toJsonArray(st.tags))
                o.put("isFavorite", st.isFavorite)
                o.put(KEY_LOOP_ENABLED, st.loopEnabled)
                o.put(KEY_LOOP_START_MS, st.loopStartMs)
                o.put(KEY_LOOP_END_MS, st.loopEndMs)
                o.put(KEY_LEADING_SILENCE_MS, st.leadingSilenceMs)
                if (!st.artDriveFileId.isNullOrBlank()) {
                    o.put(KEY_ART_DRIVE_FILE_ID, st.artDriveFileId)
                }
                tracksObj.put(tid, o)
            }
            root.put("tracks", tracksObj)
            AtomicFiles.writeUtf8(baseSnapshotFile(app), root.toString())
        }
    }

    private fun readTimestampMap(prefs: android.content.SharedPreferences, key: String): Map<String, Long> {
        val raw = prefs.getString(key, null)?.takeIf { it.isNotBlank() } ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val out = LinkedHashMap<String, Long>(obj.length())
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optLong(k, 0L)
                if (k.isNotEmpty() && v > 0L) {
                    out[k] = v
                }
            }
            out
        }.getOrElse { emptyMap() }
    }

    private fun serializeTimestampMap(map: Map<String, Long>): String {
        val trimmed = if (map.size > MAX_EDIT_MAP_ENTRIES) {
            map.entries.sortedByDescending { it.value }.take(MAX_EDIT_MAP_ENTRIES)
        } else {
            map.entries.toList()
        }
        val obj = JSONObject()
        for ((k, v) in trimmed) {
            obj.put(k, v)
        }
        return obj.toString()
    }
}
