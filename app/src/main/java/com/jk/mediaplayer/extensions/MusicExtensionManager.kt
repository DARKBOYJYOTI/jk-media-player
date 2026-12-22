package com.jk.mediaplayer.extensions

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import com.jk.mediaplayer.data.AppUpdateChecker
import com.jk.mediaplayer.data.PreferencesManager
import com.jk.mediaplayer.model.AlbumItem
import com.jk.mediaplayer.model.AudioItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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
    private const val METHOD_HOME_ALBUMS = "home_albums"
    private const val METHOD_ALBUM_TRACKS = "album_tracks"
    private const val METHOD_HOME_MOOD_CHIPS = "home_mood_chips"
    private const val METHOD_MOOD_TRACKS = "mood_tracks"
    private const val METHOD_TRENDING_TRACKS = "trending_tracks"

    data class MoodChip(
        val title: String,
        val params: String,
        val authority: String
    )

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
        val artworkUrl: String?,
        val title: String? = null,
        val artist: String? = null
    )

    fun isYouTubeUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val host = try {
            Uri.parse(url.trim()).host?.lowercase() ?: return false
        } catch (_: Exception) {
            return false
        }
        return host == "youtu.be" ||
            host == "youtube.com" ||
            host.endsWith(".youtube.com")
    }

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

    fun syntheticIdFor(authority: String, remoteTrackId: String): Long {
        return -kotlin.math.abs("$authority:$remoteTrackId".hashCode().toLong()).coerceAtLeast(1L)
    }

    fun syntheticIdForPath(path: String): Long? {
        val (authority, remoteId) = parseExtensionPath(path) ?: return null
        return syntheticIdFor(authority, remoteId)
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

    private data class CachedResolvedStream(
        val stream: ResolvedStream,
        val cachedAtMs: Long,
        val expiresAtMs: Long
    )

    private const val STREAM_CACHE_MAX_SIZE = 48
    private const val STREAM_CACHE_TTL_MS = 20 * 60 * 1000L
    private const val STREAM_EXPIRE_SAFETY_MARGIN_MS = 5 * 60 * 1000L
    private val resolvedStreamCache = java.util.concurrent.ConcurrentHashMap<String, CachedResolvedStream>()
    private val inFlightPrefetches = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun computeStreamExpiryMs(streamUrl: String, nowMs: Long): Long {
        val defaultExpiry = nowMs + STREAM_CACHE_TTL_MS
        val expireSec = Regex("[?&]expire=(\\d+)").find(streamUrl)?.groupValues?.getOrNull(1)?.toLongOrNull()
            ?: return defaultExpiry
        val urlExpiryMs = expireSec * 1000L - STREAM_EXPIRE_SAFETY_MARGIN_MS
        return minOf(defaultExpiry, urlExpiryMs).coerceAtLeast(nowMs + 60_000L)
    }

    fun invalidateCachedStream(extensionPath: String) {
        resolvedStreamCache.remove(extensionPath)
    }

    suspend fun prefetchStream(context: Context, extensionPath: String) {
        if (!isExtensionPath(extensionPath)) return
        val nowMs = System.currentTimeMillis()
        resolvedStreamCache[extensionPath]?.let { cached ->
            if (nowMs < cached.expiresAtMs) return
        }
        if (!inFlightPrefetches.add(extensionPath)) return
        try {
            resolveStream(context, extensionPath, forceRefresh = false)
        } catch (_: Throwable) {
        } finally {
            inFlightPrefetches.remove(extensionPath)
        }
    }

    suspend fun resolveStream(
        context: Context,
        extensionPath: String,
        forceRefresh: Boolean = false
    ): ResolvedStream? = withContext(Dispatchers.IO) {
        val (authority, remoteId) = parseExtensionPath(extensionPath) ?: return@withContext null
        val nowMs = System.currentTimeMillis()
        if (forceRefresh) {
            resolvedStreamCache.remove(extensionPath)
        } else {
            resolvedStreamCache[extensionPath]?.let { cached ->
                if (nowMs < cached.expiresAtMs) {
                    return@withContext cached.stream
                } else {
                    resolvedStreamCache.remove(extensionPath)
                }
            }
        }
        withTimeoutOrNull(24_000L) {
            try {
                val uri = Uri.parse("content://$authority")
                val extras = if (forceRefresh) {
                    android.os.Bundle().apply { putBoolean("force_refresh", true) }
                } else {
                    null
                }
                val res = context.contentResolver.call(uri, METHOD_RESOLVE, remoteId, extras)
                    ?: return@withTimeoutOrNull null
                val streamUrl = res.getString("stream_url")?.trim().orEmpty()
                if (!isSafeStreamUrl(streamUrl)) return@withTimeoutOrNull null
                val fallbackUrl = res.getString("fallback_url")?.trim()?.takeIf { isSafeStreamUrl(it) }
                val userAgent = res.getString("user_agent")?.trim()?.takeIf { it.isNotBlank() }
                val durationMs = res.getLong("duration_ms", 0L).coerceAtLeast(0L)
                val artworkUrl = res.getString("artwork_url")?.trim()?.takeIf { isSafeStreamUrl(it) }
                val resolved = ResolvedStream(
                    streamUrl = streamUrl,
                    fallbackUrl = fallbackUrl,
                    userAgent = userAgent,
                    durationMs = durationMs,
                    artworkUrl = artworkUrl,
                    title = res.getString("title")?.trim()?.takeIf { it.isNotBlank() },
                    artist = res.getString("artist")?.trim()?.takeIf { it.isNotBlank() }
                )
                if (resolvedStreamCache.size >= STREAM_CACHE_MAX_SIZE) {
                    val oldestKey = resolvedStreamCache.entries.minByOrNull { it.value.cachedAtMs }?.key
                    if (oldestKey != null) resolvedStreamCache.remove(oldestKey)
                }
                val cacheNow = System.currentTimeMillis()
                resolvedStreamCache[extensionPath] = CachedResolvedStream(
                    stream = resolved,
                    cachedAtMs = cacheNow,
                    expiresAtMs = computeStreamExpiryMs(streamUrl, cacheNow)
                )
                resolved
            } catch (_: Exception) {
                null
            }
        }
    }

    suspend fun resolveYouTubeAudioUrl(context: Context, url: String): ResolvedStream? = withContext(Dispatchers.IO) {
        val enabled = getEnabledExtensions(context)
        if (enabled.isEmpty()) return@withContext null
        for (ext in enabled) {
            val resolved = withTimeoutOrNull(24_000L) {
                try {
                    val uri = Uri.parse("content://${ext.authority}")
                    val res = context.contentResolver.call(uri, METHOD_RESOLVE, url.trim(), null) ?: return@withTimeoutOrNull null
                    val streamUrl = res.getString("stream_url")?.trim().orEmpty()
                    if (!isSafeStreamUrl(streamUrl)) return@withTimeoutOrNull null
                    val fallbackUrl = res.getString("fallback_url")?.trim()?.takeIf { isSafeStreamUrl(it) }
                    val userAgent = res.getString("user_agent")?.trim()?.takeIf { it.isNotBlank() }
                    val durationMs = res.getLong("duration_ms", 0L).coerceAtLeast(0L)
                    val artworkUrl = res.getString("artwork_url")?.trim()?.takeIf { isSafeStreamUrl(it) }
                    val title = res.getString("title")?.trim()?.takeIf { it.isNotBlank() }
                    val artist = res.getString("artist")?.trim()?.takeIf { it.isNotBlank() }
                    ResolvedStream(
                        streamUrl = streamUrl,
                        fallbackUrl = fallbackUrl,
                        userAgent = userAgent,
                        durationMs = durationMs,
                        artworkUrl = artworkUrl,
                        title = title,
                        artist = artist
                    )
                } catch (_: Exception) {
                    null
                }
            }
            if (resolved != null) return@withContext resolved
        }
        null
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


    private fun itemFromTaste(e: com.jk.mediaplayer.data.OnlineTasteEntry): AudioItem? {
        val parsed = parseExtensionPath(e.path) ?: return null
        val (authority, remoteId) = parsed
        val syntheticId = -kotlin.math.abs("$authority:$remoteId".hashCode().toLong()).coerceAtLeast(1L)
        return AudioItem(
            id = syntheticId,
            title = e.title,
            artist = e.artist.ifBlank { "Unknown Artist" },
            album = e.album,
            duration = e.durationMs,
            path = e.path,
            uri = Uri.parse(e.path),
            albumArtUri = null,
            onlineArtUrl = e.artUrl.takeIf { it.isNotBlank() },
            folderName = e.folderName,
            folderPath = "",
            formatBadge = e.formatBadge,
            isFavorite = false,
            dateAdded = 0L
        )
    }

    /**
     * YT-Music-style personalized Online Mix, built client-side on top of extension APIs.
     *
     * Three pools, each with a different emotional job:
     *  - Familiar  (F): tracks you already love, weighted by plays with a 14-day recency decay.
     *  - Similar   (S): "related" radio from a spread of seeds (latest play + an old favourite +
     *                   an older taste) and tracks by artists in your local library.
     *  - Discovery (D): the extension's home mix and artists outside your usual top artists.
     *
     * Pages of 4 follow a pacing plan: page 1 opens with a sure-hit (instant recognition = reward)
     * then drifts toward discovery (variable reward keeps you swiping). Max 2 tracks per artist,
     * never the same artist twice in one page, never the last few songs you just heard.
     */
    suspend fun fetchPersonalizedMix(
        context: Context,
        seedTrackIds: List<String>,
        seedQueries: List<String>,
        history: List<com.jk.mediaplayer.data.OnlineTasteEntry>,
        refreshNonce: Int
    ): List<AudioItem> = withContext(Dispatchers.IO) {
        val enabled = getEnabledExtensions(context)
        if (enabled.isEmpty()) return@withContext emptyList()

        val rnd = java.util.Random(refreshNonce * 7919L + 13L)
        val now = System.currentTimeMillis()
        val halfLifeMs = 14.0 * 24.0 * 3600.0 * 1000.0
        fun weightOf(e: com.jk.mediaplayer.data.OnlineTasteEntry): Double =
            e.plays * Math.exp(-(now - e.lastPlayedAt).coerceAtLeast(0L).toDouble() / halfLifeMs)

        val sorted = history.sortedByDescending { weightOf(it) }
        val latest = history.maxByOrNull { it.lastPlayedAt }
        val recentKeys = history.sortedByDescending { it.lastPlayedAt }.take(3)
            .map { it.title.trim().lowercase() }.toSet()
        val topArtists = sorted.take(8)
            .map { it.artist.trim().lowercase() }
            .filter { it.isNotBlank() && it != "unknown artist" }
            .toSet()
        val historyPaths = history.map { it.path }.toSet()

        // Seed spread: what you play now + an old favourite + an older taste (avoids a one-note feed).
        val seeds = LinkedHashMap<String, com.jk.mediaplayer.data.OnlineTasteEntry>()
        latest?.let { seeds[it.path] = it }
        val favPool = sorted.take(8).filter { it.path !in seeds }
        if (favPool.isNotEmpty()) favPool[rnd.nextInt(favPool.size)].let { seeds[it.path] = it }
        val oldPool = sorted.drop(8).filter { it.path !in seeds }
        if (oldPool.isNotEmpty()) oldPool[rnd.nextInt(oldPool.size)].let { seeds[it.path] = it }

        val (homeTracks, relatedTracks, libraryTracks) = coroutineScope {
            val homeD = async { fetchHomeMix(context, seedTrackIds, seedQueries, refreshNonce) }
            val relatedD = seeds.values.map { e -> async { fetchRelatedTracks(context, e.path) } }
            val libraryD = seedQueries.shuffled(rnd).take(2).map { q ->
                async { searchEnabledExtensions(context, q).flatMap { it.tracks }.take(6) }
            }
            Triple(
                homeD.await(),
                relatedD.flatMap { it.await() },
                libraryD.flatMap { it.await() }
            )
        }

        fun artistOf(t: AudioItem) = t.artist.trim().lowercase()
        fun keyOf(t: AudioItem) = t.title.trim().lowercase()

        val familiar = ArrayList<AudioItem>(
            sorted.filter { it !== latest }.take(14).shuffled(rnd).mapNotNull { itemFromTaste(it) }
        )
        val newOnly = { t: AudioItem -> t.path !in historyPaths }
        val similar = ArrayList<AudioItem>(
            (relatedTracks.shuffled(rnd) + libraryTracks.shuffled(rnd)).filter(newOnly).distinctBy { it.path }
        )
        val similarPaths = similar.map { it.path }.toSet()
        val discovery = ArrayList<AudioItem>(
            (homeTracks.filter(newOnly) + similar.filter { artistOf(it) !in topArtists })
                .distinctBy { it.path }
                .shuffled(rnd)
        )
        // Keep pools meaningful even if filtering removed everything.
        if (similar.isEmpty()) similar.addAll(relatedTracks.distinctBy { it.path })
        if (discovery.isEmpty()) discovery.addAll(homeTracks.distinctBy { it.path })
        if (similarPaths.isEmpty() && similar.isEmpty() && discovery.isEmpty() && familiar.isEmpty()) {
            return@withContext emptyList()
        }

        val used = HashSet<String>(recentKeys)
        val artistCount = HashMap<String, Int>()
        fun take(pool: MutableList<AudioItem>, pageArtists: Set<String>, cap: Int): AudioItem? {
            var i = 0
            while (i < pool.size) {
                val t = pool[i]
                if (keyOf(t) in used) { pool.removeAt(i); continue }
                val a = artistOf(t)
                if ((artistCount[a] ?: 0) >= cap || a in pageArtists) { i++; continue }
                pool.removeAt(i)
                return t
            }
            return null
        }

        // F = familiar hit, S = similar, D = discovery. Opens safe, drifts toward surprise.
        val plan = listOf("FSSD", "SDFD", "DSDF", "SDDS", "FDSD", "DSDS")
        val result = ArrayList<AudioItem>(24)
        for ((pageIndex, page) in plan.withIndex()) {
            val pageArtists = HashSet<String>()
            val pageItems = ArrayList<AudioItem>(4)
            for (slot in page) {
                val order = when (slot) {
                    'F' -> listOf(familiar, similar, discovery)
                    'S' -> listOf(similar, discovery, familiar)
                    else -> listOf(discovery, similar, familiar)
                }
                var picked: AudioItem? = null
                for (pool in order) {
                    picked = take(pool, pageArtists, 2)
                    if (picked != null) break
                }
                picked?.let {
                    pageItems.add(it)
                    used.add(keyOf(it))
                    pageArtists.add(artistOf(it))
                    artistCount[artistOf(it)] = (artistCount[artistOf(it)] ?: 0) + 1
                }
            }
            if (pageIndex > 0) pageItems.shuffle(rnd) // page 1 keeps the hook first
            result.addAll(pageItems)
        }
        // Top up with a looser artist cap if pools were thin.
        if (result.size < 24) {
            for (pool in listOf(similar, discovery, familiar)) {
                while (result.size < 24) {
                    val t = take(pool, emptySet(), 3) ?: break
                    result.add(t)
                    used.add(keyOf(t))
                    artistCount[artistOf(t)] = (artistCount[artistOf(t)] ?: 0) + 1
                }
            }
        }
        if (result.isEmpty()) homeTracks.take(24) else result.take(24)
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
                val syntheticId = syntheticIdFor(ext.authority, remoteId)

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

    private fun onlineAlbumsCacheFile(context: Context): java.io.File {
        return java.io.File(context.cacheDir, "online_albums_cache.json")
    }

    /** Returns cached online albums from cacheDir (0 bytes in User Data) so Home renders immediately. */
    fun getCachedOnlineAlbums(context: Context): List<AlbumItem> {
        val enabled = getEnabledExtensions(context)
        if (enabled.isEmpty()) return emptyList()
        val extByAuthority = enabled.associateBy { it.authority }
        return try {
            val file = onlineAlbumsCacheFile(context)
            if (!file.exists()) return emptyList()
            val arr = JSONArray(file.readText())
            val out = ArrayList<AlbumItem>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val browseId = obj.optString("id").trim()
                val authority = obj.optString("authority").trim()
                val title = obj.optString("title").trim()
                if (browseId.isBlank() || authority.isBlank() || title.isBlank()) continue
                if (authority !in extByAuthority) continue
                val artist = obj.optString("artist").trim().ifBlank { "Various Artists" }
                val artworkUrl = obj.optString("artworkUrl").trim().takeIf { isSafeStreamUrl(it) }
                out.add(
                    AlbumItem(
                        name = title,
                        artist = artist,
                        albumArtUri = null,
                        tracks = emptyList(),
                        onlineArtUrl = artworkUrl,
                        remoteBrowseId = browseId,
                        remoteAuthority = authority
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveCachedOnlineAlbums(context: Context, albums: List<AlbumItem>) {
        try {
            val arr = JSONArray()
            albums.take(24).forEach { a ->
                val browseId = a.remoteBrowseId ?: return@forEach
                val authority = a.remoteAuthority ?: return@forEach
                arr.put(
                    JSONObject()
                        .put("id", browseId)
                        .put("authority", authority)
                        .put("title", a.name)
                        .put("artist", a.artist)
                        .put("artworkUrl", a.onlineArtUrl.orEmpty())
                )
            }
            onlineAlbumsCacheFile(context).writeText(arr.toString())
        } catch (_: Exception) {}
    }

    /** Fetches New Release & Trending online albums from enabled extensions and caches them in cacheDir. */
    suspend fun fetchOnlineAlbums(context: Context, limit: Int = 18): List<AlbumItem> = withContext(Dispatchers.IO) {
        val enabled = getEnabledExtensions(context)
        if (enabled.isEmpty()) return@withContext emptyList()
        val combined = ArrayList<AlbumItem>()
        val seen = HashSet<String>()
        for (ext in enabled) {
            val parsed = withTimeoutOrNull(14_000L) {
                try {
                    val uri = Uri.parse("content://${ext.authority}")
                    val extras = Bundle().apply { putInt("limit", limit) }
                    val res = context.contentResolver.call(uri, METHOD_HOME_ALBUMS, null, extras)
                    val json = res?.getString("albums_json").orEmpty()
                    if (json.isBlank()) emptyList() else parseAlbumsJson(json, ext)
                } catch (_: Exception) {
                    emptyList()
                }
            }.orEmpty()
            for (a in parsed) {
                val key = "${a.remoteAuthority}:${a.remoteBrowseId}"
                if (seen.add(key)) combined.add(a)
                if (combined.size >= limit) break
            }
            if (combined.size >= limit) break
        }
        if (combined.isNotEmpty()) {
            saveCachedOnlineAlbums(context, combined)
        }
        combined
    }

    /** Fetches the full tracklist for an online album via the owning extension's `album_tracks` endpoint. */
    suspend fun fetchOnlineAlbumTracks(
        context: Context,
        authority: String,
        browseId: String
    ): List<AudioItem> = withContext(Dispatchers.IO) {
        val ext = getEnabledExtensions(context).firstOrNull { it.authority == authority }
            ?: return@withContext emptyList()
        withTimeoutOrNull(14_000L) {
            try {
                val uri = Uri.parse("content://${ext.authority}")
                val res = context.contentResolver.call(uri, METHOD_ALBUM_TRACKS, browseId, null)
                val json = res?.getString("tracks_json").orEmpty()
                if (json.isBlank()) emptyList() else parseTracksJson(json, ext)
            } catch (_: Exception) {
                emptyList()
            }
        }.orEmpty()
    }

    private fun parseAlbumsJson(jsonStr: String, ext: InstalledExtension): List<AlbumItem> {
        return try {
            val arr = JSONArray(jsonStr)
            val list = ArrayList<AlbumItem>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val browseId = obj.optString("id").trim()
                val title = obj.optString("title").trim()
                if (browseId.isBlank() || title.isBlank()) continue
                val artist = obj.optString("artist").trim().ifBlank { "Various Artists" }
                val artworkUrl = obj.optString("artworkUrl").trim().takeIf { isSafeStreamUrl(it) }
                list.add(
                    AlbumItem(
                        name = title,
                        artist = artist,
                        albumArtUri = null,
                        tracks = emptyList(),
                        onlineArtUrl = artworkUrl,
                        remoteBrowseId = browseId,
                        remoteAuthority = ext.authority
                    )
                )
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun moodChipsCacheFile(context: Context): java.io.File {
        return java.io.File(context.cacheDir, "online_mood_chips_cache.json")
    }

    private fun trendingCacheFile(context: Context): java.io.File {
        return java.io.File(context.cacheDir, "online_trending_cache.json")
    }

    /** Returns cached Home Mood chips from cacheDir (0 bytes in User Data). */
    fun getCachedMoodChips(context: Context): List<MoodChip> {
        val enabled = getEnabledExtensions(context)
        if (enabled.isEmpty()) return emptyList()
        val validAuthorities = enabled.mapTo(HashSet()) { it.authority }
        return try {
            val file = moodChipsCacheFile(context)
            if (!file.exists()) return emptyList()
            val arr = JSONArray(file.readText())
            val out = ArrayList<MoodChip>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val title = obj.optString("title").trim()
                val params = obj.optString("params").trim()
                val authority = obj.optString("authority").trim()
                if (title.isBlank() || params.isBlank() || authority !in validAuthorities) continue
                out.add(MoodChip(title = title, params = params, authority = authority))
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Fetches dynamic YouTube Music Mood chips from enabled extensions and caches them in cacheDir. */
    suspend fun fetchMoodChips(context: Context): List<MoodChip> = withContext(Dispatchers.IO) {
        val enabled = getEnabledExtensions(context)
        if (enabled.isEmpty()) return@withContext emptyList()
        val combined = ArrayList<MoodChip>()
        val seen = HashSet<String>()
        for (ext in enabled) {
            val chips = withTimeoutOrNull(12_000L) {
                try {
                    val uri = Uri.parse("content://${ext.authority}")
                    val res = context.contentResolver.call(uri, METHOD_HOME_MOOD_CHIPS, null, null)
                    val json = res?.getString("chips_json").orEmpty()
                    if (json.isBlank()) return@withTimeoutOrNull emptyList()
                    val arr = JSONArray(json)
                    val list = ArrayList<MoodChip>(arr.length())
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val title = obj.optString("title").trim()
                        val params = obj.optString("params").trim()
                        if (title.isBlank() || params.isBlank()) continue
                        list.add(MoodChip(title = title, params = params, authority = ext.authority))
                    }
                    list
                } catch (_: Exception) {
                    emptyList()
                }
            }.orEmpty()
            for (c in chips) {
                if (seen.add(c.title.lowercase())) combined.add(c)
            }
            if (combined.isNotEmpty()) break
        }
        if (combined.isNotEmpty()) {
            try {
                val arr = JSONArray()
                combined.forEach { c ->
                    arr.put(
                        JSONObject()
                            .put("title", c.title)
                            .put("params", c.params)
                            .put("authority", c.authority)
                    )
                }
                moodChipsCacheFile(context).writeText(arr.toString())
            } catch (_: Exception) {}
        }
        combined
    }

    /** Fetches curated online tracks for a tapped Mood chip. */
    suspend fun fetchMoodTracks(
        context: Context,
        authority: String,
        params: String,
        limit: Int = 24
    ): List<AudioItem> = withContext(Dispatchers.IO) {
        val ext = getEnabledExtensions(context).firstOrNull { it.authority == authority }
            ?: return@withContext emptyList()
        withTimeoutOrNull(14_000L) {
            try {
                val uri = Uri.parse("content://${ext.authority}")
                val extras = Bundle().apply { putInt("limit", limit) }
                val res = context.contentResolver.call(uri, METHOD_MOOD_TRACKS, params, extras)
                val json = res?.getString("tracks_json").orEmpty()
                if (json.isBlank()) emptyList() else parseTracksJson(json, ext)
            } catch (_: Exception) {
                emptyList()
            }
        }.orEmpty()
    }

    /** Returns cached Trending online tracks from cacheDir (0 bytes in User Data). */
    fun getCachedTrendingTracks(context: Context): List<AudioItem> {
        val enabled = getEnabledExtensions(context)
        if (enabled.isEmpty()) return emptyList()
        val extByAuthority = enabled.associateBy { it.authority }
        return try {
            val file = trendingCacheFile(context)
            if (!file.exists()) return emptyList()
            val obj = JSONObject(file.readText())
            val authority = obj.optString("authority").trim()
            val tracksJson = obj.optString("tracks_json").orEmpty()
            val ext = extByAuthority[authority] ?: return emptyList()
            if (tracksJson.isBlank()) emptyList() else parseTracksJson(tracksJson, ext)
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Fetches regional Trending online tracks from enabled extensions and caches them in cacheDir. */
    suspend fun fetchTrendingTracks(context: Context, limit: Int = 20): List<AudioItem> = withContext(Dispatchers.IO) {
        val enabled = getEnabledExtensions(context)
        if (enabled.isEmpty()) return@withContext emptyList()
        for (ext in enabled) {
            val rawJson = withTimeoutOrNull(14_000L) {
                try {
                    val uri = Uri.parse("content://${ext.authority}")
                    val extras = Bundle().apply { putInt("limit", limit) }
                    val res = context.contentResolver.call(uri, METHOD_TRENDING_TRACKS, null, extras)
                    res?.getString("tracks_json").orEmpty()
                } catch (_: Exception) {
                    ""
                }
            }.orEmpty()
            if (rawJson.isNotBlank() && rawJson != "[]") {
                val parsed = parseTracksJson(rawJson, ext)
                if (parsed.isNotEmpty()) {
                    try {
                        trendingCacheFile(context).writeText(
                            JSONObject()
                                .put("authority", ext.authority)
                                .put("tracks_json", rawJson)
                                .toString()
                        )
                    } catch (_: Exception) {}
                    return@withContext parsed
                }
            }
        }
        emptyList()
    }
}
