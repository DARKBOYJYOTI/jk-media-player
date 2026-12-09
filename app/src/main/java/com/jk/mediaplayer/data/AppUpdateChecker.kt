package com.jk.mediaplayer.data

import android.content.Context
import android.os.Build
import com.jk.mediaplayer.BuildConfig
import com.jk.mediaplayer.extensions.MusicExtensionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/** Describes an available GitHub release update with a direct browser download link. */
data class AppUpdateInfo(
    val currentVersion: String,
    val latestVersion: String,
    val downloadUrl: String,
    val releasePageUrl: String
)

/** Describes an available update for an enabled JK Music extension. */
data class ExtensionUpdateBanner(
    val authority: String,
    val extensionName: String,
    val currentVersion: String,
    val latestVersion: String,
    val latestVersionCode: Long,
    val downloadUrl: String,
    val changelog: String = ""
)

/**
 * Lightweight GitHub Releases update checker.
 * Runs at most once per app process on a background thread and fails silently on network errors.
 */
object AppUpdateChecker {

    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/DARKBOYJYOTI/jk-media-player/releases/latest"
    private const val CONNECT_TIMEOUT_MS = 6_000
    private const val READ_TIMEOUT_MS = 6_000

    private val checkedThisSession = AtomicBoolean(false)
    private val checkedExtThisSession = AtomicBoolean(false)

    val hasPlayedMusicHeaderBlink = AtomicBoolean(false)
    val hasPlayedVideoHeaderBlink = AtomicBoolean(false)

    private val _availableAppUpdate = MutableStateFlow<AppUpdateInfo?>(null)
    val availableAppUpdate: StateFlow<AppUpdateInfo?> = _availableAppUpdate.asStateFlow()

    private val _availableExtUpdate = MutableStateFlow<ExtensionUpdateBanner?>(null)
    val availableExtUpdate: StateFlow<ExtensionUpdateBanner?> = _availableExtUpdate.asStateFlow()

    suspend fun checkForUpdateIfNeeded(
        currentVersion: String = BuildConfig.VERSION_NAME,
        onCheckCompleted: () -> Unit = {}
    ): AppUpdateInfo? {
        if (!checkedThisSession.compareAndSet(false, true)) return _availableAppUpdate.value
        val result = withContext(Dispatchers.IO) {
            fetchLatestUpdate(currentVersion, onCheckCompleted)
        }
        if (result != null) {
            _availableAppUpdate.value = result
        }
        return result
    }

    /**
     * Hydrates any cached App update for the subtle header/Settings banner (even while snoozed
     * for 7 days) and runs a fresh check once per day. Returns non-null only when the update
     * dialog itself should pop up (i.e. not snoozed).
     */
    suspend fun checkAppUpdateWithBanner(
        prefsManager: PreferencesManager,
        currentVersion: String = BuildConfig.VERSION_NAME
    ): AppUpdateInfo? {
        val cached = prefsManager.getCachedAppUpdate()
        if (cached != null) {
            if (isNewerVersion(cached.latestVersion, currentVersion)) {
                _availableAppUpdate.value = cached.copy(currentVersion = normalizeDisplayVersion(currentVersion))
            } else {
                prefsManager.saveCachedAppUpdate(null)
                _availableAppUpdate.value = null
            }
        }
        val shouldFetch = prefsManager.shouldCheckForUpdateDaily() ||
            (_availableAppUpdate.value == null && !prefsManager.isUpdateSnoozed())
        if (shouldFetch && checkedThisSession.compareAndSet(false, true)) {
            val fresh = withContext(Dispatchers.IO) {
                fetchLatestUpdate(currentVersion) { prefsManager.markUpdateCheckedNow() }
            }
            if (fresh != null) {
                prefsManager.saveCachedAppUpdate(fresh)
                _availableAppUpdate.value = fresh
            } else if (_availableAppUpdate.value != null) {
                // Keep cached only if still newer than currentVersion
                val cur = _availableAppUpdate.value
                if (cur != null && !isNewerVersion(cur.latestVersion, currentVersion)) {
                    prefsManager.saveCachedAppUpdate(null)
                    _availableAppUpdate.value = null
                }
            }
        }
        return if (prefsManager.isUpdateSnoozed()) null else _availableAppUpdate.value
    }

    /**
     * Hydrates any cached Extension update for the subtle header/Settings banner (even while
     * snoozed for 7 days) and checks enabled extensions once per session/day. Returns non-null
     * only when the Extension update dialog itself should pop up (i.e. not snoozed).
     */
    suspend fun checkExtensionUpdateWithBanner(
        context: Context,
        prefsManager: PreferencesManager,
        appTarget: String = "music"
    ): ExtensionUpdateBanner? {
        val enabledMusic = if (appTarget.equals("music", ignoreCase = true)) {
            MusicExtensionManager.getEnabledExtensions(context)
        } else {
            emptyList()
        }
        val enabledServer = com.jk.mediaplayer.extensions.ServerExtensionManager
            .getEnabledServerExtensions(context)

        if (enabledMusic.isEmpty() && enabledServer.isEmpty()) {
            _availableExtUpdate.value = null
            return null
        }
        val cached = prefsManager.getCachedExtensionUpdate()
        if (cached != null) {
            val installedMusic = enabledMusic.firstOrNull { it.authority == cached.authority }
            val installedServer = enabledServer.firstOrNull { it.authority == cached.authority }
            val installedVerCode = installedMusic?.versionCode ?: installedServer?.versionCode
            val installedVerName = installedMusic?.versionName ?: installedServer?.versionName
            if (installedVerCode != null && installedVerName != null && cached.latestVersionCode > installedVerCode) {
                _availableExtUpdate.value = cached.copy(
                    currentVersion = normalizeDisplayVersion(installedVerName)
                )
            } else if (appTarget.equals("music", ignoreCase = true) || installedServer != null) {
                // Only clear cached update if it belongs to a target we checked
                val belongsToMusicOnly = MusicExtensionManager.discoverExtensions(context)
                    .any { it.authority == cached.authority }
                if (!belongsToMusicOnly || appTarget.equals("music", ignoreCase = true)) {
                    prefsManager.saveCachedExtensionUpdate(null)
                    _availableExtUpdate.value = null
                }
            }
        }
        if (checkedExtThisSession.compareAndSet(false, true)) {
            val shouldFetch = prefsManager.shouldCheckExtensionUpdateDaily() || _availableExtUpdate.value == null
            if (shouldFetch) {
                var found: ExtensionUpdateBanner? = null
                var anyChecked = false
                for (ext in enabledMusic) {
                    if (ext.updateUrl.isNullOrBlank()) continue
                    anyChecked = true
                    val upd = MusicExtensionManager.checkForExtensionUpdate(context, ext)
                    if (upd != null) {
                        found = ExtensionUpdateBanner(
                            authority = ext.authority,
                            extensionName = ext.name,
                            currentVersion = normalizeDisplayVersion(ext.versionName),
                            latestVersion = normalizeDisplayVersion(upd.latestVersion),
                            latestVersionCode = upd.latestVersionCode,
                            downloadUrl = upd.apkUrl,
                            changelog = upd.changelog
                        )
                        break
                    }
                }
                if (found == null) {
                    for (ext in enabledServer) {
                        anyChecked = true
                        val upd = com.jk.mediaplayer.extensions.ExtensionCatalog
                            .checkForServerExtensionUpdate(ext)
                        if (upd != null) {
                            found = ExtensionUpdateBanner(
                                authority = ext.authority,
                                extensionName = ext.name,
                                currentVersion = normalizeDisplayVersion(ext.versionName),
                                latestVersion = normalizeDisplayVersion(upd.latestVersion),
                                latestVersionCode = upd.latestVersionCode,
                                downloadUrl = upd.apkUrl,
                                changelog = upd.changelog
                            )
                            break
                        }
                    }
                }
                if (anyChecked) {
                    prefsManager.markExtensionUpdateCheckedNow()
                }
                if (found != null) {
                    prefsManager.saveCachedExtensionUpdate(found)
                    _availableExtUpdate.value = found
                } else if (anyChecked) {
                    // Check succeeded with no newer version available
                    prefsManager.saveCachedExtensionUpdate(null)
                    _availableExtUpdate.value = null
                }
            }
        }
        return if (prefsManager.isExtensionUpdateSnoozed()) null else _availableExtUpdate.value
    }

    /** Hides extension update banner immediately if its extension is disabled or already updated. */
    fun syncExtensionUpdateVisibility(context: Context) {
        val current = _availableExtUpdate.value ?: return
        val installedMusic = MusicExtensionManager.getEnabledExtensions(context)
            .firstOrNull { it.authority == current.authority }
        val installedServer = com.jk.mediaplayer.extensions.ServerExtensionManager
            .getEnabledServerExtensions(context)
            .firstOrNull { it.authority == current.authority }
        val verCode = installedMusic?.versionCode ?: installedServer?.versionCode
        if (verCode == null || verCode >= current.latestVersionCode) {
            _availableExtUpdate.value = null
        }
    }

    private fun fetchLatestUpdate(
        currentVersion: String,
        onCheckCompleted: () -> Unit
    ): AppUpdateInfo? {
        var connection: HttpURLConnection? = null
        return try {
            val url = URL(LATEST_RELEASE_API)
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "JK-MediaPlayer/$currentVersion")
            }
            if (connection.responseCode !in 200..299) return null
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            // Record the daily check timestamp once a valid GitHub response is received,
            // so offline launches do not consume today's update check.
            onCheckCompleted()
            val json = JSONObject(body)
            if (json.optBoolean("draft", false) || json.optBoolean("prerelease", false)) {
                return null
            }
            val tagName = json.optString("tag_name", "").trim()
            val htmlUrl = json.optString("html_url", "").trim()
            if (tagName.isBlank() || htmlUrl.isBlank()) return null
            if (!isNewerVersion(remoteVersion = tagName, currentVersion = currentVersion)) {
                return null
            }
            val assets = json.optJSONArray("assets")
            val directApkUrl = selectBestApkUrl(assets, Build.SUPPORTED_ABIS) ?: htmlUrl
            AppUpdateInfo(
                currentVersion = normalizeDisplayVersion(currentVersion),
                latestVersion = normalizeDisplayVersion(tagName),
                downloadUrl = directApkUrl,
                releasePageUrl = htmlUrl
            )
        } catch (_: Throwable) {
            null
        } finally {
            try {
                connection?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    internal fun isNewerVersion(remoteVersion: String, currentVersion: String): Boolean {
        val remoteParts = parseVersionParts(remoteVersion)
        val currentParts = parseVersionParts(currentVersion)
        if (remoteParts.isEmpty() || currentParts.isEmpty()) return false
        val maxLen = maxOf(remoteParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }

    private fun parseVersionParts(raw: String): List<Int> {
        val cleaned = raw.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
        if (cleaned.isBlank()) return emptyList()
        return cleaned.split('.').mapNotNull { it.trim().toIntOrNull() }
    }

    private fun normalizeDisplayVersion(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("v", ignoreCase = true)) trimmed else "v$trimmed"
    }

    /**
     * Picks the release APK matching the device's highest-priority ABI (for example arm64-v8a),
     * falling back to any release APK asset if an ABI-specific build is not present.
     */
    internal fun selectBestApkUrl(assets: JSONArray?, supportedAbis: Array<String>): String? {
        if (assets == null || assets.length() == 0) return null
        val apkAssets = mutableListOf<Pair<String, String>>()
        for (i in 0 until assets.length()) {
            val obj = assets.optJSONObject(i) ?: continue
            val name = obj.optString("name", "").trim()
            val url = obj.optString("browser_download_url", "").trim()
            if (name.endsWith(".apk", ignoreCase = true) && url.startsWith("https://")) {
                apkAssets.add(name.lowercase() to url)
            }
        }
        if (apkAssets.isEmpty()) return null

        for (abi in supportedAbis) {
            val lowerAbi = abi.lowercase()
            // Match exact ABI token bounded by hyphen/dot/start/end so "x86" never matches "x86_64".
            val abiPattern = Regex("(^|[-.])${Regex.escape(lowerAbi)}([-.]|$)")
            val releaseMatch = apkAssets.firstOrNull { (name, _) ->
                abiPattern.containsMatchIn(name) && !name.contains("debug")
            }
            if (releaseMatch != null) return releaseMatch.second
            val anyAbiMatch = apkAssets.firstOrNull { (name, _) -> abiPattern.containsMatchIn(name) }
            if (anyAbiMatch != null) return anyAbiMatch.second
        }
        return apkAssets.firstOrNull { (name, _) -> !name.contains("debug") }?.second
            ?: apkAssets.first().second
    }
}
