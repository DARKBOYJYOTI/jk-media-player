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

        return Bundle().apply {
            putString("json", root.toString())
        }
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
        val trackId = obj.optLong("trackId", 0L)
        if (trackId == 0L) return Bundle().apply { putBoolean("ok", false) }
        val index = obj.optInt("index", 0)
        val source = obj.optString("source", "Web Server").ifBlank { "Web Server" }
        val pIds = mutableListOf<Long>()
        val idsArr = obj.optJSONArray("playlistIds")
        if (idsArr != null) {
            for (i in 0 until idsArr.length()) {
                val v = idsArr.optLong(i, 0L)
                if (v != 0L) pIds.add(v)
            }
        }
        val remotes = mutableListOf<AudioItem>()
        val remArr = obj.optJSONArray("remoteTracks")
        if (remArr != null) {
            for (i in 0 until remArr.length()) {
                val rObj = remArr.optJSONObject(i) ?: continue
                parseRemoteAudioItem(rObj)?.let { remotes.add(it) }
            }
        }
        prefs.savePlaybackSession(
            trackId = trackId,
            playlistIds = if (pIds.isEmpty()) listOf(trackId) else pIds,
            index = index.coerceAtLeast(0),
            source = source,
            remoteTracks = remotes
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
            authority.isNotBlank() && trackKey.isNotBlank() -> "jkext://$authority/$trackKey"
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
