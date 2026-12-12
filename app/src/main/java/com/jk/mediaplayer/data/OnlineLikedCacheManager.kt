package com.jk.mediaplayer.data

import android.content.Context
import android.os.Process
import android.util.Log
import com.jk.mediaplayer.extensions.MusicExtensionManager
import com.jk.mediaplayer.model.AudioItem
import com.jk.mediaplayer.util.NetworkMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Smart, idle-aware, sequential offline audio cache for Liked online extension songs (`jkext://`).
 *
 * Design principles:
 * - Stored under `context.filesDir/online_liked_cache` (outside `cacheDir`) so Android OS cache
 *   eviction and JK Music's "Clear Temporary Storage" NEVER delete cached liked online songs.
 * - Strictly 1 download at a time (serialized queue, low background thread priority) with spacing
 *   between tracks so it NEVER competes with active online streaming or app startup.
 * - Automatically yields whenever the user is resolving or starting an online track (10s buffer grace).
 */
object OnlineLikedCacheManager {

    private const val TAG = "OnlineLikedCache"
    private const val DIR_NAME = "online_liked_cache"
    private const val MIN_VALID_BYTES = 16_384L
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 45_000
    private const val PLAYBACK_GRACE_MS = 10_000L
    private const val INTER_TRACK_DELAY_MS = 5_000L
    private const val MIN_IDLE_SYNC_INTERVAL_MS = 15 * 60_000L
    private const val FALLBACK_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private data class CacheTask(
        val appContext: Context,
        val trackPath: String,
        val streamUrl: String? = null,
        val fallbackUrl: String? = null,
        val userAgent: String? = null
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val workerMutex = Mutex()
    private val queuedPaths = ConcurrentHashMap<String, Boolean>()
    private val taskQueue = ConcurrentLinkedQueue<CacheTask>()
    private val _cacheVersion = MutableStateFlow(0)
    val cacheVersion: StateFlow<Int> = _cacheVersion.asStateFlow()

    @Volatile private var onlineStreamResolving = false
    @Volatile private var lastPlaybackActivityMs = 0L
    @Volatile private var lastIdleSyncCompletedMs = 0L
    @Volatile private var idleSyncJob: Job? = null

    data class CacheStats(
        val trackCount: Int,
        val totalBytes: Long
    )

    fun onOnlineStreamResolving(resolving: Boolean) {
        onlineStreamResolving = resolving
        if (resolving) {
            lastPlaybackActivityMs = System.currentTimeMillis()
        }
    }

    fun onUserPlaybackStarted() {
        lastPlaybackActivityMs = System.currentTimeMillis()
    }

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

    /**
     * Enqueues a single newly-liked online track for smart sequential background caching.
     */
    fun cacheTrackInBackground(context: Context, track: AudioItem) {
        if (!MusicExtensionManager.isExtensionPath(track.path)) return
        val appCtx = context.applicationContext
        if (isCached(appCtx, track.path)) return
        if (!NetworkMonitor.isOnlineNow(appCtx)) return
        if (queuedPaths.putIfAbsent(track.path, true) != null) return

        taskQueue.offer(CacheTask(appCtx, track.path))
        kickWorker()
    }

    /**
     * Enqueues an already-resolved liked online track after letting active playback buffer first.
     */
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
        if (queuedPaths.putIfAbsent(trackPath, true) != null) return

        taskQueue.offer(
            CacheTask(
                appContext = appCtx,
                trackPath = trackPath,
                streamUrl = streamUrl.takeIf { it.isNotBlank() },
                fallbackUrl = fallbackUrl?.takeIf { it.isNotBlank() },
                userAgent = userAgent
            )
        )
        kickWorker()
    }

    /**
     * Schedules a gentle, idle-only background sync of uncached liked online songs.
     * Never runs immediately on cold launch, never runs concurrently, and obeys a 15-min cooldown.
     */
    fun scheduleIdleSync(context: Context, initialDelayMs: Long = 20_000L) {
        val appCtx = context.applicationContext
        val now = System.currentTimeMillis()
        if (now - lastIdleSyncCompletedMs < MIN_IDLE_SYNC_INTERVAL_MS) return
        if (idleSyncJob?.isActive == true) return

        idleSyncJob = scope.launch {
            delay(initialDelayMs)
            waitUntilIdleForBackgroundCache()
            if (!NetworkMonitor.isOnlineNow(appCtx)) return@launch
            if (MusicExtensionManager.getEnabledExtensions(appCtx).isEmpty()) return@launch

            val liked = PreferencesManager(appCtx).getLikedRemoteTracks()
            var enqueuedAny = false
            for (track in liked) {
                if (!MusicExtensionManager.isExtensionPath(track.path)) continue
                if (isCached(appCtx, track.path)) continue
                if (queuedPaths.putIfAbsent(track.path, true) == null) {
                    taskQueue.offer(CacheTask(appCtx, track.path))
                    enqueuedAny = true
                }
            }
            lastIdleSyncCompletedMs = System.currentTimeMillis()
            if (enqueuedAny) {
                kickWorker()
            }
        }
    }

    private fun kickWorker() {
        scope.launch {
            if (!workerMutex.tryLock()) return@launch
            try {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                } catch (_: Throwable) {
                }
                while (true) {
                    val task = taskQueue.poll() ?: break
                    try {
                        waitUntilIdleForBackgroundCache()
                        if (!NetworkMonitor.isOnlineNow(task.appContext)) {
                            // Offline now — drop remaining queue cleanly until next online idle sync
                            queuedPaths.remove(task.trackPath)
                            while (true) {
                                val rest = taskQueue.poll() ?: break
                                queuedPaths.remove(rest.trackPath)
                            }
                            break
                        }
                        if (!isCached(task.appContext, task.trackPath)) {
                            val preResolved = listOfNotNull(task.streamUrl, task.fallbackUrl)
                            if (preResolved.isNotEmpty()) {
                                val ok = downloadFromUrls(task.appContext, task.trackPath, preResolved, task.userAgent)
                                if (!ok && NetworkMonitor.isOnlineNow(task.appContext)) {
                                    downloadTrackBlocking(task.appContext, task.trackPath)
                                }
                            } else {
                                downloadTrackBlocking(task.appContext, task.trackPath)
                            }
                        }
                    } finally {
                        queuedPaths.remove(task.trackPath)
                    }
                    // Gentle spacing between sequential tracks so network & CPU stay effortless
                    if (taskQueue.isNotEmpty()) {
                        delay(INTER_TRACK_DELAY_MS)
                    }
                }
            } finally {
                workerMutex.unlock()
                // If a new item arrived right as we unlocked, process it
                if (taskQueue.isNotEmpty()) {
                    kickWorker()
                }
            }
        }
    }

    private suspend fun waitUntilIdleForBackgroundCache() {
        while (true) {
            if (onlineStreamResolving) {
                delay(1_500L)
                continue
            }
            val sincePlay = System.currentTimeMillis() - lastPlaybackActivityMs
            if (sincePlay < PLAYBACK_GRACE_MS) {
                delay((PLAYBACK_GRACE_MS - sincePlay).coerceIn(500L, PLAYBACK_GRACE_MS))
                continue
            }
            return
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
    ): Boolean {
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
                            return true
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
        return false
    }
}
