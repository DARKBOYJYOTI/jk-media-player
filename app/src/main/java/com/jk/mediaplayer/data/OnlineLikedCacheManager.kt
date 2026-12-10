package com.jk.mediaplayer.data

import android.content.Context
import android.util.Log
import com.jk.mediaplayer.extensions.MusicExtensionManager
import com.jk.mediaplayer.model.AudioItem
import com.jk.mediaplayer.util.NetworkMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Persistent offline audio cache for Liked online extension songs (`jkext://`).
 *
 * Stored under `context.filesDir/online_liked_cache` (intentionally outside `cacheDir`)
 * so Android OS cache eviction and JK Music's "Clear Temporary Storage" NEVER delete
 * cached liked online songs. Users clear this separately from Settings when an online
 * music extension is enabled.
 */
object OnlineLikedCacheManager {

    private const val TAG = "OnlineLikedCache"
    private const val DIR_NAME = "online_liked_cache"
    private const val MIN_VALID_BYTES = 16_384L
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 45_000
    private const val FALLBACK_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Boolean>()
    private val _cacheVersion = MutableStateFlow(0)
    val cacheVersion: StateFlow<Int> = _cacheVersion.asStateFlow()

    data class CacheStats(
        val trackCount: Int,
        val totalBytes: Long
    )

    private fun cacheDir(context: Context): File {
        val dir = File(context.applicationContext.filesDir, DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun keyForPath(trackPath: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(trackPath.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(24)
        for (i in 0 until 12) {
            sb.append(String.format("%02x", bytes[i]))
        }
        return sb.toString()
    }

    fun getCachedFile(context: Context, trackPath: String): File? {
        if (!MusicExtensionManager.isExtensionPath(trackPath)) return null
        val file = File(cacheDir(context), "${keyForPath(trackPath)}.audio")
        return if (file.exists() && file.length() >= MIN_VALID_BYTES) file else null
    }

    fun isCached(context: Context, trackPath: String): Boolean =
        getCachedFile(context, trackPath) != null

    fun cacheTrackInBackground(context: Context, track: AudioItem) {
        if (!MusicExtensionManager.isExtensionPath(track.path)) return
        val appCtx = context.applicationContext
        if (isCached(appCtx, track.path)) return
        if (!NetworkMonitor.isOnlineNow(appCtx)) return
        if (inFlight.putIfAbsent(track.path, true) != null) return

        scope.launch {
            try {
                downloadTrackBlocking(appCtx, track.path)
            } finally {
                inFlight.remove(track.path)
            }
        }
    }

    fun syncAllLikedTracksInBackground(context: Context) {
        val appCtx = context.applicationContext
        if (!NetworkMonitor.isOnlineNow(appCtx)) return
        if (MusicExtensionManager.getEnabledExtensions(appCtx).isEmpty()) return

        scope.launch {
            val liked = PreferencesManager(appCtx).getLikedRemoteTracks()
            for (track in liked) {
                if (!NetworkMonitor.isOnlineNow(appCtx)) break
                if (!MusicExtensionManager.isExtensionPath(track.path)) continue
                if (isCached(appCtx, track.path)) continue
                if (inFlight.putIfAbsent(track.path, true) != null) continue
                try {
                    downloadTrackBlocking(appCtx, track.path)
                } finally {
                    inFlight.remove(track.path)
                }
            }
        }
    }

    fun cacheTrackWithResolvedStream(
        context: Context,
        trackPath: String,
        streamUrl: String,
        fallbackUrl: String?,
        userAgent: String?
    ) {
        if (!MusicExtensionManager.isExtensionPath(trackPath)) return
        val appCtx = context.applicationContext
        if (isCached(appCtx, trackPath)) return
        if (!NetworkMonitor.isOnlineNow(appCtx)) return
        if (inFlight.putIfAbsent(trackPath, true) != null) return

        val urls = listOfNotNull(
            streamUrl.takeIf { it.isNotBlank() },
            fallbackUrl?.takeIf { it.isNotBlank() }
        )
        if (urls.isEmpty()) {
            inFlight.remove(trackPath)
            return
        }
        scope.launch {
            try {
                downloadFromUrls(appCtx, trackPath, urls, userAgent)
            } finally {
                inFlight.remove(trackPath)
            }
        }
    }

    fun deleteCachedTrack(context: Context, trackPath: String) {
        if (!MusicExtensionManager.isExtensionPath(trackPath)) return
        val appCtx = context.applicationContext
        val key = keyForPath(trackPath)
        val dir = cacheDir(appCtx)
        try {
            val deleted = File(dir, "$key.audio").delete()
            File(dir, "$key.tmp").delete()
            if (deleted) _cacheVersion.value++
        } catch (_: Throwable) {
        }
    }

    fun getCacheStats(context: Context): CacheStats {
        val dir = File(context.applicationContext.filesDir, DIR_NAME)
        if (!dir.exists() || !dir.isDirectory) return CacheStats(0, 0L)
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".audio") && it.length() >= MIN_VALID_BYTES }
            ?: emptyList()
        return CacheStats(
            trackCount = files.size,
            totalBytes = files.sumOf { it.length() }
        )
    }

    fun clearAllCache(context: Context): Long {
        val dir = File(context.applicationContext.filesDir, DIR_NAME)
        if (!dir.exists() || !dir.isDirectory) return 0L
        var freedBytes = 0L
        dir.listFiles()?.forEach { f ->
            if (f.isFile) {
                val len = f.length()
                if (f.delete()) freedBytes += len
            }
        }
        _cacheVersion.value++
        return freedBytes
    }

    private suspend fun downloadTrackBlocking(context: Context, trackPath: String) {
        val resolved = MusicExtensionManager.resolveStream(context, trackPath)
        if (resolved == null) {
            Log.w(TAG, "resolveStream returned null for $trackPath")
            return
        }
        val urlsToTry = listOfNotNull(
            resolved.streamUrl.takeIf { it.isNotBlank() },
            resolved.fallbackUrl?.takeIf { it.isNotBlank() }
        )
        downloadFromUrls(context, trackPath, urlsToTry, resolved.userAgent)
    }

    private fun downloadFromUrls(
        context: Context,
        trackPath: String,
        urlsToTry: List<String>,
        userAgent: String?
    ) {
        val key = keyForPath(trackPath)
        val dir = cacheDir(context)
        val target = File(dir, "$key.audio")
        val tmp = File(dir, "$key.tmp")
        val ua = userAgent?.takeIf { it.isNotBlank() } ?: FALLBACK_USER_AGENT

        for (streamUrl in urlsToTry) {
            // Try with Range: bytes=0- first (avoids YouTube/googlevideo throttling), then plain GET fallback
            for (useRange in listOf(true, false)) {
                var conn: HttpURLConnection? = null
                try {
                    if (tmp.exists()) tmp.delete()
                    conn = (URL(streamUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        instanceFollowRedirects = true
                        connectTimeout = CONNECT_TIMEOUT_MS
                        readTimeout = READ_TIMEOUT_MS
                        setRequestProperty("User-Agent", ua)
                        setRequestProperty("Accept", "*/*")
                        setRequestProperty("Accept-Encoding", "identity")
                        if (useRange) {
                            setRequestProperty("Range", "bytes=0-")
                        }
                    }
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        Log.w(TAG, "HTTP $code (range=$useRange) caching $trackPath")
                        continue
                    }
                    var written = 0L
                    conn.inputStream.use { input ->
                        FileOutputStream(tmp).use { output ->
                            val buf = ByteArray(32_768)
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                                written += n
                            }
                            output.flush()
                        }
                    }
                    if (written >= MIN_VALID_BYTES) {
                        if (target.exists()) target.delete()
                        if (tmp.renameTo(target)) {
                            _cacheVersion.value++
                            Log.d(TAG, "Cached $trackPath ($written bytes)")
                            return
                        }
                    }
                    tmp.delete()
                } catch (t: Throwable) {
                    Log.w(TAG, "Download error (range=$useRange) for $trackPath: ${t.message}")
                    try { tmp.delete() } catch (_: Throwable) {}
                } finally {
                    try { conn?.disconnect() } catch (_: Throwable) {}
                }
            }
        }
    }
}
