package com.jk.mediaplayer.extensions

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import com.jk.mediaplayer.data.AppUpdateChecker
import com.jk.mediaplayer.data.PreferencesManager
import com.jk.mediaplayer.model.AudioItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Generic, vendor-neutral discovery and IPC client for external JK Music provider extensions.
 *
 * Extensions declare an exported service with action [ACTION_MUSIC_EXTENSION] and metadata
 * pointing to an exported ContentProvider authority implementing `call()` methods:
 * `info`, `search`, and `resolve`.
 */
object MusicExtensionManager {

    const val ACTION_MUSIC_EXTENSION = "com.jk.mediaplayer.MUSIC_EXTENSION"
    const val META_AUTHORITY = "com.jk.mediaplayer.extension.authority"
    const val META_NAME = "com.jk.mediaplayer.extension.name"
    const val META_DESCRIPTION = "com.jk.mediaplayer.extension.description"
    const val META_API_VERSION = "com.jk.mediaplayer.extension.api_version"
    const val META_UPDATE_URL = "com.jk.mediaplayer.extension.update_url"
    const val SUPPORTED_API_VERSION = 1

    const val SCHEME_EXTENSION = "jkext"

    private const val METHOD_INFO = "info"
    private const val METHOD_SEARCH = "search"
    private const val METHOD_RESOLVE = "resolve"
    private const val METHOD_RELATED = "related"
    private const val METHOD_HOME_MIX = "home_mix"

    data class InstalledExtension(
        val packageName: String,
        val authority: String,
        val name: String,
        val description: String,
        val versionName: String,
        val versionCode: Long,
        val apiVersion: Int,
        val enabled: Boolean,
        val updateUrl: String? = null
    )

    data class ExtensionUpdateInfo(
        val latestVersion: String,
        val latestVersionCode: Long,
        val apkUrl: String,
        val changelog: String
    )

    data class SearchOutcome(
        val extensionName: String,
        val tracks: List<AudioItem>,
        val error: String? = null
    )

    data class ResolvedStream(
        val streamUrl: String,
        val fallbackUrl: String?,
        val userAgent: String?,
        val durationMs: Long,
        val artworkUrl: String?
    )

    fun isExtensionPath(path: String?): Boolean {
        return path != null && path.startsWith("$SCHEME_EXTENSION://")
    }

    fun buildExtensionPath(authority: String, remoteTrackId: String): String {
        return "$SCHEME_EXTENSION://$authority/${Uri.encode(remoteTrackId)}"
    }

    fun parseExtensionPath(path: String): Pair<String, String>? {
        if (!isExtensionPath(path)) return null
        val uri = try { Uri.parse(path) } catch (_: Exception) { return null }
        val authority = uri.authority?.takeIf { it.isNotBlank() } ?: return null
        val encodedId = uri.encodedPath?.removePrefix("/")?.takeIf { it.isNotBlank() } ?: return null
        val remoteId = Uri.decode(encodedId)
        return authority to remoteId
    }

    fun discoverExtensions(context: Context): List<InstalledExtension> {
        val pm = context.packageManager
        val prefs = PreferencesManager(context)
        val disabledSet = prefs.getDisabledExtensionPackages()
        val intent = Intent(ACTION_MUSIC_EXTENSION)

        val resolveInfos = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentServices(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.GET_META_DATA.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentServices(intent, PackageManager.GET_META_DATA)
            }
        } catch (_: Exception) {
            emptyList()
        }

        val seenPackages = HashSet<String>()
        val results = mutableListOf<InstalledExtension>()

        for (info in resolveInfos) {
            val svc = info.serviceInfo ?: continue
            val pkg = svc.packageName ?: continue
            if (!seenPackages.add(pkg)) continue

            val meta = svc.metaData ?: continue
            val authority = meta.getString(META_AUTHORITY)?.trim().orEmpty()
            if (authority.isBlank()) continue

            val apiVersion = meta.getInt(META_API_VERSION, SUPPORTED_API_VERSION)
            if (apiVersion != SUPPORTED_API_VERSION) continue

            val fallbackName = meta.getString(META_NAME)?.trim().orEmpty().ifBlank {
                info.loadLabel(pm)?.toString().orEmpty().ifBlank { pkg }
            }
            val fallbackDesc = meta.getString(META_DESCRIPTION)?.trim().orEmpty()
            val manifestUpdateUrl = meta.getString(META_UPDATE_URL)?.trim()?.takeIf { it.startsWith("https://") }

            val (versionName, versionCode) = try {
                val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(pkg, 0)
                }
                val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    pkgInfo.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    pkgInfo.versionCode.toLong()
                }
                (pkgInfo.versionName ?: "1.0") to code
            } catch (_: Exception) {
                "1.0" to 0L
            }

            results.add(
                InstalledExtension(
                    packageName = pkg,
                    authority = authority,
                    name = fallbackName,
                    description = fallbackDesc,
                    versionName = versionName,
                    versionCode = versionCode,
                    apiVersion = apiVersion,
                    enabled = pkg !in disabledSet,
                    updateUrl = manifestUpdateUrl
                )
            )
        }

        return results.sortedBy { it.name.lowercase() }
    }

    fun getEnabledExtensions(context: Context): List<InstalledExtension> {
        return discoverExtensions(context).filter { it.enabled }
    }

    suspend fun queryExtensionInfo(context: Context, authority: String): Bundle? = withContext(Dispatchers.IO) {
        try {
            val uri = Uri.parse("content://$authority")
            context.contentResolver.call(uri, METHOD_INFO, null, null)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Checks an extension's declared Magisk-style `update.json` URL (or GitHub Releases API URL)
     * from either its manifest metadata (`com.jk.mediaplayer.extension.update_url`) or `info` IPC.
     * Returns [ExtensionUpdateInfo] if a newer version with an HTTPS download URL is available.
     */
    suspend fun checkForExtensionUpdate(
        context: Context,
        ext: InstalledExtension
    ): ExtensionUpdateInfo? = withContext(Dispatchers.IO) {
        val updateUrl = ext.updateUrl?.takeIf { it.startsWith("https://") }
            ?: queryExtensionInfo(context, ext.authority)
                ?.getString("update_url")
                ?.trim()
                ?.takeIf { it.startsWith("https://") }
            ?: return@withContext null

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(updateUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6_000
                readTimeout = 6_000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "JK-MediaPlayer-ExtUpdater")
            }
            if (conn.responseCode !in 200..299) return@withContext null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)

            // Support Magisk-style update.json (version, versionCode, apkUrl/zipUrl/downloadUrl, changelog)
            // as well as GitHub Releases latest API JSON (tag_name, assets, html_url, body).
            val remoteVersion = json.optString("version", "").trim()
                .ifBlank { json.optString("tag_name", "").trim() }
            val remoteVersionCode = json.optLong("versionCode", -1L)
                .takeIf { it > 0L }
                ?: json.optLong("version_code", -1L).takeIf { it > 0L }
                ?: -1L

            val isNewer = when {
                remoteVersionCode > 0L && ext.versionCode > 0L && remoteVersionCode != ext.versionCode ->
                    remoteVersionCode > ext.versionCode
                remoteVersion.isNotBlank() ->
                    AppUpdateChecker.isNewerVersion(remoteVersion, ext.versionName)
                else -> false
            }
            if (!isNewer) return@withContext null

            val directUrl = listOf(
                json.optString("apkUrl", "").trim(),
                json.optString("apk_url", "").trim(),
                json.optString("downloadUrl", "").trim(),
                json.optString("download_url", "").trim(),
                json.optString("zipUrl", "").trim(),
                AppUpdateChecker.selectBestApkUrl(json.optJSONArray("assets"), Build.SUPPORTED_ABIS).orEmpty(),
                json.optString("html_url", "").trim()
            ).firstOrNull { it.startsWith("https://") } ?: return@withContext null

            val changelog = json.optString("changelog", "").trim()
                .ifBlank { json.optString("body", "").trim() }
                .take(220)

            val displayVersion = remoteVersion.ifBlank { "v$remoteVersionCode" }
                .let { if (it.startsWith("v", ignoreCase = true)) it else "v$it" }

            ExtensionUpdateInfo(
                latestVersion = displayVersion,
                latestVersionCode = remoteVersionCode.coerceAtLeast(0L),
                apkUrl = directUrl,
                changelog = changelog
            )
        } catch (_: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    suspend fun searchEnabledExtensions(context: Context, query: String): List<SearchOutcome> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()

        val enabled = getEnabledExtensions(context)
        if (enabled.isEmpty()) return@withContext emptyList()

        enabled.map { ext ->
            val outcome = withTimeoutOrNull(14_000L) {
                try {
                    val uri = Uri.parse("content://${ext.authority}")
                    val res = context.contentResolver.call(uri, METHOD_SEARCH, trimmed, null)
                    val err = res?.getString("error")?.takeIf { it.isNotBlank() }
                    val jsonStr = res?.getString("tracks_json").orEmpty()
                    val items = parseTracksJson(jsonStr, ext)
                    SearchOutcome(
                        extensionName = ext.name,
                        tracks = items,
                        error = if (items.isEmpty()) err else null
                    )
                } catch (e: Exception) {
                    SearchOutcome(
                        extensionName = ext.name,
                        tracks = emptyList(),
                        error = e.message ?: "Extension search failed"
                    )
                }
            }
            outcome ?: SearchOutcome(
                extensionName = ext.name,
                tracks = emptyList(),
                error = "Search timed out. Please try again."
            )
        }
    }

    suspend fun resolveStream(context: Context, extensionPath: String): ResolvedStream? = withContext(Dispatchers.IO) {
        val (authority, remoteId) = parseExtensionPath(extensionPath) ?: return@withContext null
        withTimeoutOrNull(14_000L) {
            try {
                val uri = Uri.parse("content://$authority")
                val res = context.contentResolver.call(uri, METHOD_RESOLVE, remoteId, null) ?: return@withTimeoutOrNull null
                val streamUrl = res.getString("stream_url")?.trim().orEmpty()
                if (!isSafeStreamUrl(streamUrl)) return@withTimeoutOrNull null
                val fallbackUrl = res.getString("fallback_url")?.trim()?.takeIf { isSafeStreamUrl(it) }
                val userAgent = res.getString("user_agent")?.trim()?.takeIf { it.isNotBlank() }
                val durationMs = res.getLong("duration_ms", 0L).coerceAtLeast(0L)
                val artworkUrl = res.getString("artwork_url")?.trim()?.takeIf { isSafeStreamUrl(it) }
                ResolvedStream(
                    streamUrl = streamUrl,
                    fallbackUrl = fallbackUrl,
                    userAgent = userAgent,
                    durationMs = durationMs,
                    artworkUrl = artworkUrl
                )
            } catch (_: Exception) {
                null
            }
        }
    }

    /**
     * Fetches related / Up Next radio tracks from the extension that owns [extensionPath].
     * Returns an empty list if the extension is disabled or does not implement `related`.
     */
    suspend fun fetchRelatedTracks(context: Context, extensionPath: String): List<AudioItem> = withContext(Dispatchers.IO) {
        val (authority, remoteId) = parseExtensionPath(extensionPath) ?: return@withContext emptyList()
        val ext = discoverExtensions(context).firstOrNull { it.authority == authority && it.enabled }
            ?: return@withContext emptyList()
        withTimeoutOrNull(10_000L) {
            try {
                val uri = Uri.parse("content://$authority")
                val res = context.contentResolver.call(uri, METHOD_RELATED, remoteId, null)
                    ?: return@withTimeoutOrNull emptyList()
                val jsonStr = res.getString("tracks_json").orEmpty()
                parseTracksJson(jsonStr, ext)
            } catch (_: Exception) {
                emptyList()
            }
        } ?: emptyList()
    }

    /**
     * Loads the last cached Online Mix from enabled extensions synchronously/instantly so
     * the Home screen renders with zero layout jump on cold start.
     */
    fun getCachedHomeMix(context: Context): List<AudioItem> {
        val enabled = getEnabledExtensions(context)
        if (enabled.isEmpty()) return emptyList()
        val prefs = PreferencesManager(context)
        val merged = mutableListOf<AudioItem>()
        for (ext in enabled) {
            val json = prefs.getCachedOnlineMix(ext.authority) ?: continue
            merged.addAll(parseTracksJson(json, ext))
        }
        return merged.distinctBy { it.path }
    }

    /**
     * Fetches a fresh personalized Online Mix from enabled extensions using the user's
     * recently played remote track IDs and top artist taste seeds.
     */
    suspend fun fetchHomeMix(
        context: Context,
        seedTrackIds: List<String>,
        seedQueries: List<String>,
        refreshNonce: Int
    ): List<AudioItem> = withContext(Dispatchers.IO) {
        val enabled = getEnabledExtensions(context)
        if (enabled.isEmpty()) return@withContext emptyList()
        val prefs = PreferencesManager(context)
        val merged = mutableListOf<AudioItem>()
        for (ext in enabled) {
            val tracks = withTimeoutOrNull(12_000L) {
                try {
                    val uri = Uri.parse("content://${ext.authority}")
                    val extras = Bundle().apply {
                        putStringArrayList("seed_ids", ArrayList(seedTrackIds))
                        putStringArrayList("seed_queries", ArrayList(seedQueries))
                        putInt("refresh_nonce", refreshNonce)
                    }
                    val res = context.contentResolver.call(uri, METHOD_HOME_MIX, null, extras)
                        ?: return@withTimeoutOrNull emptyList()
                    val jsonStr = res.getString("tracks_json").orEmpty()
                    val parsed = parseTracksJson(jsonStr, ext)
                    if (parsed.isNotEmpty()) {
                        prefs.saveCachedOnlineMix(ext.authority, jsonStr)
                    }
                    parsed
                } catch (_: Exception) {
                    emptyList()
                }
            }.orEmpty()
            merged.addAll(tracks)
        }
        merged.distinctBy { it.path }
    }

    private fun isSafeStreamUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.startsWith("https://") || lower.startsWith("http://")
    }

    private fun parseTracksJson(jsonStr: String, ext: InstalledExtension): List<AudioItem> {
        if (jsonStr.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(jsonStr)
            val list = ArrayList<AudioItem>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val remoteId = obj.optString("id").trim()
                val title = obj.optString("title").trim()
                if (remoteId.isBlank() || title.isBlank()) continue

                val artist = obj.optString("artist").trim().ifBlank { "Unknown Artist" }
                val album = obj.optString("album").trim().ifBlank { ext.name }
                val durationMs = obj.optLong("durationMs", 0L).coerceAtLeast(0L)
                val artworkUrl = obj.optString("artworkUrl").trim().takeIf { isSafeStreamUrl(it) }
                val extPath = buildExtensionPath(ext.authority, remoteId)
                // Negative deterministic ID so extension items never collide with local MediaStore IDs.
                val syntheticId = -kotlin.math.abs("${ext.authority}:$remoteId".hashCode().toLong()).coerceAtLeast(1L)

                list.add(
                    AudioItem(
                        id = syntheticId,
                        title = title,
                        artist = artist,
                        album = album,
                        duration = durationMs,
                        path = extPath,
                        uri = Uri.parse(extPath),
                        albumArtUri = null,
                        onlineArtUrl = artworkUrl,
                        folderName = ext.name,
                        folderPath = "",
                        formatBadge = ext.name,
                        isFavorite = false,
                        dateAdded = 0L
                    )
                )
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }
}
