package com.jk.mediaplayer.extensions

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import com.jk.mediaplayer.data.PreferencesManager
import com.jk.mediaplayer.model.AudioItem
import org.json.JSONArray
import org.json.JSONObject

/**
 * Trusted IPC ContentProvider exposing two-way sync between JK Media Player
 * and JK Media Server Extension (Liked, Recents, Most Played, Playlists,
 * Last Played session, and Blacklisted folders/files).
 */
class MediaSyncProvider : ContentProvider() {

    companion object {
        private val ALLOWED_PACKAGES = setOf(
            "com.jk.serverextension",
            "com.jk.mediaplayer"
        )
    }

    override fun onCreate(): Boolean = true

    private fun isCallerAllowed(): Boolean {
        val ctx = context ?: return false
        val callingUid = Binder.getCallingUid()
        if (callingUid == android.os.Process.myUid()) return true
        val pkgs = ctx.packageManager.getPackagesForUid(callingUid) ?: return false
        return pkgs.any { it in ALLOWED_PACKAGES }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = context ?: return Bundle().apply { putString("error", "No context") }
        if (!isCallerAllowed()) {
            return Bundle().apply { putString("error", "Unauthorized caller") }
        }
        val prefs = PreferencesManager(ctx)
        return when (method) {
            "get_sync_state" -> buildSyncState(prefs)
            "toggle_favorite" -> handleToggleFavorite(prefs, arg)
            "record_play" -> handleRecordPlay(prefs, arg)
            "save_playback_session" -> handleSavePlaybackSession(prefs, arg)
            "save_video_progress" -> handleSaveVideoProgress(prefs, arg)
            else -> Bundle().apply { putString("error", "Unknown method: $method") }
        }
    }

    private fun buildSyncState(prefs: PreferencesManager): Bundle {
        val root = JSONObject()

        val favArr = JSONArray()
        prefs.getFavorites().forEach { idStr ->
            idStr.toLongOrNull()?.let { favArr.put(it) }
        }
        root.put("favoriteIds", favArr)

        val likedRemoteArr = JSONArray()
        prefs.getLikedRemoteTracks().forEach { t ->
            likedRemoteArr.put(audioItemToJson(t))
        }
        root.put("likedRemoteTracks", likedRemoteArr)

        val recentArr = JSONArray()
        prefs.getRecentlyPlayedTrackIds().forEach { recentArr.put(it) }
        root.put("recentlyPlayedIds", recentArr)

        val historyRemoteArr = JSONArray()
        prefs.getHistoryRemoteTracks().forEach { t ->
            historyRemoteArr.put(audioItemToJson(t))
        }
        root.put("historyRemoteTracks", historyRemoteArr)

        val playCountsObj = JSONObject()
        prefs.getAllTrackPlayCounts().forEach { (id, count) ->
            if (count > 0) playCountsObj.put(id.toString(), count)
        }
        root.put("playCounts", playCountsObj)

        val playlistsArr = JSONArray()
        prefs.getCustomPlaylists().forEach { pl ->
            playlistsArr.put(
                JSONObject().apply {
                    put("id", pl.id)
                    put("name", pl.name)
                    put("createdAt", pl.createdAt)
                    val ids = JSONArray()
                    pl.trackIds.forEach { ids.put(it) }
                    put("trackIds", ids)
                }
            )
        }
        root.put("customPlaylists", playlistsArr)

        val session = prefs.getPlaybackSession()
        if (session != null) {
            root.put(
                "playbackSession",
                JSONObject().apply {
                    put("trackId", session.trackId)
                    put("index", session.index)
                    put("source", session.source)
                    put("positionMs", session.positionMs)
                    put("updatedAt", session.updatedAt)
                    val pIds = JSONArray()
                    session.playlistIds.forEach { pIds.put(it) }
                    put("playlistIds", pIds)
                    val remArr = JSONArray()
                    session.remoteTracks.values.forEach { t ->
                        remArr.put(audioItemToJson(t))
                    }
                    put("remoteTracks", remArr)
                }
            )
        }

        val mBlFolders = JSONArray()
        prefs.getMusicBlacklistedFolders().forEach { mBlFolders.put(it) }
        root.put("musicBlacklistedFolders", mBlFolders)

        val mBlFiles = JSONArray()
        prefs.getMusicBlacklistedFiles().forEach { mBlFiles.put(it) }
        root.put("musicBlacklistedFiles", mBlFiles)

        val vBlFolders = JSONArray()
        prefs.getVideoBlacklistedFolders().forEach { vBlFolders.put(it) }
        root.put("videoBlacklistedFolders", vBlFolders)

        val vBlFiles = JSONArray()
        prefs.getVideoBlacklistedFiles().forEach { vBlFiles.put(it) }
        root.put("videoBlacklistedFiles", vBlFiles)

        root.put("filterShortAudio", prefs.isFilterShortAudio())

        val disabledExtArr = JSONArray()
        prefs.getDisabledExtensionPackages().forEach { disabledExtArr.put(it) }
        root.put("disabledExtensionPackages", disabledExtArr)

        val videoProgressObj = JSONObject()
        prefs.getAllVideoResumePositions().forEach { (path, posMs) ->
            videoProgressObj.put(path, posMs)
        }
        root.put("videoProgress", videoProgressObj)

        return Bundle().apply {
            putString("json", root.toString())
        }
    }

    private fun handleSaveVideoProgress(prefs: PreferencesManager, arg: String?): Bundle {
        val obj = try { JSONObject(arg ?: "{}") } catch (_: Throwable) { JSONObject() }
        val path = obj.optString("path", "").trim()
        if (path.isBlank()) return Bundle().apply { putBoolean("ok", false) }
        val positionMs = obj.optLong("positionMs", 0L).coerceAtLeast(0L)
        val durationMs = obj.optLong("durationMs", 0L).coerceAtLeast(0L)
        val effectivePos = if (durationMs > 0L && positionMs >= durationMs - 5_000L) 0L else positionMs
        prefs.saveVideoResumePosition(path, effectivePos)
        return Bundle().apply { putBoolean("ok", true) }
    }

    private fun handleToggleFavorite(prefs: PreferencesManager, arg: String?): Bundle {
        val obj = try { JSONObject(arg ?: "{}") } catch (_: Throwable) { JSONObject() }
        val isOnline = obj.optBoolean("isOnline", false)
        val isFav = if (isOnline) {
            val item = parseRemoteAudioItem(obj)
            if (item != null) prefs.toggleFavoriteTrack(item) else false
        } else {
            val id = obj.optLong("id", 0L)
            if (id != 0L) prefs.toggleFavorite(id) else false
        }
        return Bundle().apply {
            putBoolean("ok", true)
            putBoolean("isFavorite", isFav)
        }
    }

    private fun handleRecordPlay(prefs: PreferencesManager, arg: String?): Bundle {
        val obj = try { JSONObject(arg ?: "{}") } catch (_: Throwable) { JSONObject() }
        val isOnline = obj.optBoolean("isOnline", false)
        if (isOnline) {
            val item = parseRemoteAudioItem(obj)
            if (item != null) {
                prefs.recordRemoteTrackPlayed(item)
                prefs.recordOnlinePlay(item)
            }
        } else {
            val id = obj.optLong("id", 0L)
            if (id > 0L) prefs.recordTrackPlayed(id)
        }
        return Bundle().apply { putBoolean("ok", true) }
    }

    private fun handleSavePlaybackSession(prefs: PreferencesManager, arg: String?): Bundle {
        val obj = try { JSONObject(arg ?: "{}") } catch (_: Throwable) { JSONObject() }
        val index = obj.optInt("index", 0).coerceAtLeast(0)
        val source = obj.optString("source", "Web Server").ifBlank { "Web Server" }

        val remotesById = LinkedHashMap<Long, AudioItem>()
        val remArr = obj.optJSONArray("remoteTracks")
        if (remArr != null) {
            for (i in 0 until remArr.length()) {
                val rObj = remArr.optJSONObject(i) ?: continue
                parseRemoteAudioItem(rObj)?.let { remotesById[it.id] = it }
            }
        }

        // Resolve activeTrack first so online tracks with string web IDs ("online:...") get
        // their exact deterministic synthetic Long ID instead of failing with trackId == 0.
        var trackId = obj.optLong("trackId", 0L)
        val activeObj = obj.optJSONObject("activeTrack")
        if (activeObj != null) {
            if (activeObj.optBoolean("isOnline", false)) {
                parseRemoteAudioItem(activeObj)?.let { item ->
                    remotesById[item.id] = item
                    trackId = item.id
                }
            } else {
                val localId = activeObj.optLong("id", 0L)
                if (localId != 0L) trackId = localId
            }
        }

        // Prefer ordered queueItems (preserves mixed offline + online queue order),
        // falling back to legacy numeric playlistIds for older web bundles.
        val pIds = mutableListOf<Long>()
        val queueArr = obj.optJSONArray("queueItems")
        if (queueArr != null && queueArr.length() > 0) {
            for (i in 0 until queueArr.length()) {
                val qObj = queueArr.optJSONObject(i) ?: continue
                if (qObj.optBoolean("isOnline", false)) {
                    parseRemoteAudioItem(qObj)?.let { item ->
                        remotesById[item.id] = item
                        pIds.add(item.id)
                    }
                } else {
                    val v = qObj.optLong("id", 0L)
                    if (v != 0L) pIds.add(v)
                }
            }
        } else {
            val idsArr = obj.optJSONArray("playlistIds")
            if (idsArr != null) {
                for (i in 0 until idsArr.length()) {
                    val v = idsArr.optLong(i, 0L)
                    if (v != 0L) pIds.add(v)
                }
            }
        }

        if (trackId == 0L) {
            trackId = pIds.getOrNull(index)
                ?: remotesById.values.elementAtOrNull(index)?.id
                ?: remotesById.values.firstOrNull()?.id
                ?: 0L
        }
        if (trackId == 0L) return Bundle().apply { putBoolean("ok", false) }

        val finalPlaylistIds = if (pIds.isEmpty()) listOf(trackId) else pIds
        val resolvedIndex = finalPlaylistIds.indexOf(trackId).takeIf { it >= 0 } ?: index
        val positionMs = obj.optLong("positionMs", 0L).coerceAtLeast(0L)
        prefs.savePlaybackSession(
            trackId = trackId,
            playlistIds = finalPlaylistIds,
            index = resolvedIndex,
            source = source,
            remoteTracks = remotesById.values.toList(),
            positionMs = positionMs
        )
        com.jk.mediaplayer.service.AudioPlayerService.syncSessionFromExternal()
        return Bundle().apply { putBoolean("ok", true) }
    }

    private fun parseRemoteAudioItem(obj: JSONObject): AudioItem? {
        val authority = obj.optString("authority", "").trim()
        val trackKey = obj.optString("trackKey", "").trim()
        val rawPath = obj.optString("path", "").trim()
        val path = when {
            rawPath.startsWith("jkext://") -> rawPath
            authority.isNotBlank() && trackKey.isNotBlank() -> MusicExtensionManager.buildExtensionPath(authority, trackKey)
            else -> return null
        }
        val id = MusicExtensionManager.syntheticIdForPath(path) ?: obj.optLong("id", path.hashCode().toLong())
        return AudioItem(
            id = id,
            title = obj.optString("title", "Unknown Track"),
            artist = obj.optString("artist", "Unknown Artist"),
            album = obj.optString("album", "Online"),
            duration = obj.optLong("durationMs", 0L).coerceAtLeast(0L),
            path = path,
            uri = Uri.parse(path),
            albumArtUri = null,
            onlineArtUrl = obj.optString("artUrl", "").takeIf { it.isNotBlank() },
            folderName = obj.optString("folderName", "Online"),
            folderPath = "",
            formatBadge = obj.optString("formatBadge", "Online")
        )
    }

    private fun audioItemToJson(t: AudioItem): JSONObject {
        val parsed = MusicExtensionManager.parseExtensionPath(t.path)
        return JSONObject().apply {
            put("id", t.id)
            put("title", t.title)
            put("artist", t.artist)
            put("album", t.album)
            put("durationMs", t.duration)
            put("path", t.path)
            put("artUrl", t.onlineArtUrl.orEmpty())
            put("folderName", t.folderName)
            put("formatBadge", t.formatBadge)
            put("isOnline", t.isRemoteTrack)
            if (parsed != null) {
                put("authority", parsed.first)
                put("trackKey", parsed.second)
            }
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
