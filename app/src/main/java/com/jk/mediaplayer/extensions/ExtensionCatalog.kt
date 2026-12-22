package com.jk.mediaplayer.extensions

import android.os.Build
import com.jk.mediaplayer.data.AppUpdateChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Fetches and caches the central JK Media Player extension catalog (`extensions.json`)
 * so both JK Music and JK Videos can list Available extensions, download latest builds,
 * and check updates for server/shared extensions.
 */
object ExtensionCatalog {

    const val CATALOG_URL =
        "https://raw.githubusercontent.com/DARKBOYJYOTI/jkm-extension/main/extensions.json"
    private const val RELEASES_API_URL =
        "https://api.github.com/repos/DARKBOYJYOTI/jkm-extension/releases?per_page=10"
    private const val CACHE_TTL_MS = 5 * 60 * 1000L
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 10_000

    data class CatalogExtension(
        val id: String,
        val name: String,
        val description: String,
        val packageName: String,
        val authority: String,
        val type: String, // "music" | "server" | "video"
        val targets: List<String>, // ["music"], ["video"], or ["music", "video"]
        val version: String,
        val versionCode: Long,
        val apkUrl: String,
        val releasePageUrl: String,
        val assetPrefix: String = "",
        val changelog: String = ""
    )

    data class ExtensionUpdateMatch(
        val packageName: String,
        val authority: String,
        val latestVersion: String,
        val latestVersionCode: Long,
        val apkUrl: String,
        val changelog: String
    )

    @Volatile
    private var cachedCatalog: List<CatalogExtension>? = null
    @Volatile
    private var cachedAtMs: Long = 0L

    private val fallbackCatalog = listOf(
        CatalogExtension(
            id = "jkm-online-music",
            name = "JKM Online Music",
            description = "Stream online music, Quick Picks, Mood mixes, Trending charts, and New Releases inside JK Music.",
            packageName = "com.jk.jkmextension",
            authority = "com.jk.jkmextension.provider",
            type = "music",
            targets = listOf("music"),
            version = "1.2.5",
            versionCode = 8L,
            apkUrl = "https://github.com/DARKBOYJYOTI/jkm-extension/releases/download/v1.2.5/jkm-extension-v1.2.5.apk",
            releasePageUrl = "https://github.com/DARKBOYJYOTI/jkm-extension/releases/tag/v1.2.5",
            changelog = "Upgraded InnerTubeX to v0.14.0, replaced DoH with zero-overhead IPv4-first system DNS, and added 20-minute stream URL cache."
        ),
        CatalogExtension(
            id = "jk-media-server",
            name = "JK Media Server",
            description = "Stream your phone's Music & Videos securely to Desktop & Web browsers over local Wi-Fi with unified Svelte Web UI and live remuxing.",
            packageName = "com.jk.serverextension",
            authority = "com.jk.serverextension.provider",
            type = "server",
            targets = listOf("music", "video"),
            version = "1.0.0",
            versionCode = 1L,
            apkUrl = "https://github.com/DARKBOYJYOTI/jkm-extension/releases/tag/server-v1.0.0",
            releasePageUrl = "https://github.com/DARKBOYJYOTI/jkm-extension/releases/tag/server-v1.0.0",
            assetPrefix = "jk-server-extension",
            changelog = "Initial release: Unified Music & Videos Web UI, live fMP4 audio remuxing (MKV/AC3/EAC3/DTS), WebVTT subtitles, mDNS (.local), two-way playback & progress sync, and light/dark themes."
        )
    )

    suspend fun fetchCatalog(forceRefresh: Boolean = false): List<CatalogExtension> =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val prev = cachedCatalog
            if (!forceRefresh && prev != null && (now - cachedAtMs) < CACHE_TTL_MS) {
                return@withContext prev
            }
            val parsed = fetchJsonString(CATALOG_URL)?.let { parseCatalog(it) }
            if (!parsed.isNullOrEmpty()) {
                cachedCatalog = parsed
                cachedAtMs = now
                parsed
            } else {
                prev ?: fallbackCatalog
            }
        }

    suspend fun getAvailableForTarget(
        appTarget: String,
        installedPackages: Set<String>,
        forceRefresh: Boolean = false
    ): List<CatalogExtension> {
        val all = fetchCatalog(forceRefresh)
        return all.filter { ext ->
            ext.targets.any { it.equals(appTarget, ignoreCase = true) } &&
                ext.packageName !in installedPackages
        }
    }

    suspend fun checkForServerExtensionUpdate(
        ext: ServerExtensionManager.InstalledServerExtension,
        forceRefresh: Boolean = false
    ): ExtensionUpdateMatch? = withContext(Dispatchers.IO) {
        val catalog = fetchCatalog(forceRefresh)
        val match = catalog.firstOrNull {
            it.packageName == ext.packageName || it.authority == ext.authority
        } ?: return@withContext null

        val hasNewerCode = match.versionCode > ext.versionCode
        val hasNewerName = AppUpdateChecker.isNewerVersion(match.version, ext.versionName)
        if (!hasNewerCode && !hasNewerName) return@withContext null

        val downloadUrl = resolveDownloadUrl(match)
        if (downloadUrl.isBlank()) return@withContext null

        ExtensionUpdateMatch(
            packageName = ext.packageName,
            authority = ext.authority,
            latestVersion = match.version,
            latestVersionCode = maxOf(match.versionCode, ext.versionCode + 1L),
            apkUrl = downloadUrl,
            changelog = match.changelog
        )
    }

    /**
     * Resolves the best direct APK download URL for a catalog entry.
     * If the entry already points to an `.apk`, returns it immediately; otherwise
     * attempts to locate a matching ABI-specific APK from recent GitHub releases.
     */
    suspend fun resolveDownloadUrl(ext: CatalogExtension): String = withContext(Dispatchers.IO) {
        if (ext.apkUrl.endsWith(".apk", ignoreCase = true)) {
            return@withContext ext.apkUrl
        }
        if (ext.assetPrefix.isNotBlank()) {
            val resolved = findMatchingReleaseApk(ext.assetPrefix)
            if (!resolved.isNullOrBlank()) return@withContext resolved
        }
        ext.apkUrl.ifBlank { ext.releasePageUrl }
    }

    private fun findMatchingReleaseApk(assetPrefix: String): String? {
        val body = fetchJsonString(RELEASES_API_URL, accept = "application/vnd.github+json")
            ?: return null
        return try {
            val releases = JSONArray(body)
            val abis = Build.SUPPORTED_ABIS
            for (i in 0 until releases.length()) {
                val rel = releases.optJSONObject(i) ?: continue
                if (rel.optBoolean("draft", false)) continue
                val assets = rel.optJSONArray("assets") ?: continue
                val urls = mutableListOf<Pair<String, String>>()
                for (j in 0 until assets.length()) {
                    val a = assets.optJSONObject(j) ?: continue
                    val name = a.optString("name", "")
                    val url = a.optString("browser_download_url", "")
                    if (name.endsWith(".apk", ignoreCase = true) &&
                        name.contains(assetPrefix, ignoreCase = true) &&
                        url.isNotBlank()
                    ) {
                        urls.add(name to url)
                    }
                }
                if (urls.isEmpty()) continue
                for (abi in abis) {
                    val hit = urls.firstOrNull { (name, _) -> name.contains(abi, ignoreCase = true) }
                    if (hit != null) return hit.second
                }
                val universal = urls.firstOrNull { (name, _) -> name.contains("universal", ignoreCase = true) }
                return universal?.second ?: urls.first().second
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseCatalog(body: String): List<CatalogExtension> {
        return try {
            val root = JSONObject(body)
            val arr = root.optJSONArray("extensions") ?: return emptyList()
            val out = mutableListOf<CatalogExtension>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val pkg = o.optString("packageName", "").trim()
                val name = o.optString("name", "").trim()
                if (pkg.isEmpty() || name.isEmpty()) continue
                val targetsArr = o.optJSONArray("targets")
                val targets = mutableListOf<String>()
                if (targetsArr != null) {
                    for (t in 0 until targetsArr.length()) {
                        val v = targetsArr.optString(t, "").trim()
                        if (v.isNotEmpty()) targets.add(v)
                    }
                }
                out.add(
                    CatalogExtension(
                        id = o.optString("id", pkg).trim(),
                        name = name,
                        description = o.optString("description", "").trim(),
                        packageName = pkg,
                        authority = o.optString("authority", "").trim(),
                        type = o.optString("type", "music").trim(),
                        targets = targets.ifEmpty { listOf("music") },
                        version = o.optString("version", "1.0.0").trim(),
                        versionCode = o.optLong("versionCode", 1L),
                        apkUrl = o.optString("apkUrl", "").trim(),
                        releasePageUrl = o.optString("releasePageUrl", "").trim(),
                        assetPrefix = o.optString("assetPrefix", "").trim(),
                        changelog = o.optString("changelog", "").trim()
                    )
                )
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun fetchJsonString(urlStr: String, accept: String = "application/json"): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", accept)
                setRequestProperty("User-Agent", "JK-MediaPlayer-ExtensionCatalog")
            }
            if (conn.responseCode !in 200..299) null
            else conn.inputStream.bufferedReader().use { it.readText() }
        } catch (_: Throwable) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }
}
