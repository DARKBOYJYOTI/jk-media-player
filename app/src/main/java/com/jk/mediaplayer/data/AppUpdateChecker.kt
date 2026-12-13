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
    private val checkedMusicExtThisSession = AtomicBoolean(false)
    private val checkedVideoExtThisSession = AtomicBoolean(false)

    val hasPlayedMusicHeaderBlink = AtomicBoolean(false)
    val hasPlayedVideoHeaderBlink = AtomicBoolean(false)

    private val _availableAppUpdate = MutableStateFlow<AppUpdateInfo?>(null)
    val availableAppUpdate: StateFlow<AppUpdateInfo?> = _availableAppUpdate.asStateFlow()

    /** Music-app extension update banner (Online Music + Media Server extensions). */
    private val _availableExtUpdate = MutableStateFlow<ExtensionUpdateBanner?>(null)
    val availableExtUpdate: StateFlow<ExtensionUpdateBanner?> = _availableExtUpdate.asStateFlow()

    /** Video-app extension update banner (Media Server extension only). */
    private val _availableVideoExtUpdate = MutableStateFlow<ExtensionUpdateBanner?>(null)
    val availableVideoExtUpdate: StateFlow<ExtensionUpdateBanner?> = _availableVideoExtUpdate.asStateFlow()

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
        val isMusicTarget = appTarget.equals("music", ignoreCase = true)
        val targetFlow = if (isMusicTarget) _availableExtUpdate else _availableVideoExtUpdate
        val sessionFlag = if (isMusicTarget) checkedMusicExtThisSession else checkedVideoExtThisSession

        val enabledMusic = if (isMusicTarget) {
            MusicExtensionManager.getEnabledExtensions(context)
        } else {
            emptyList()
        }
        val enabledServer = com.jk.mediaplayer.extensions.ServerExtensionManager
            .getEnabledServerExtensions(context)

        if (enabledMusic.isEmpty() && enabledServer.isEmpty()) {
            targetFlow.value = null
            return null
        }

        val cached = prefsManager.getCachedExtensionUpdate()
        if (cached != null) {
            val installedMusic = enabledMusic.firstOrNull { it.authority == cached.authority }
            val installedServer = enabledServer.firstOrNull { it.authority == cached.authority }
            val installedVerCode = installedMusic?.versionCode ?: installedServer?.versionCode
            val installedVerName = installedMusic?.versionName ?: installedServer?.versionName
            if (installedVerCode != null && installedVerName != null &&
                isExtensionBannerStillNewer(installedVerCode, installedVerName, cached)
            ) {
                targetFlow.value = cached.copy(
                    currentVersion = normalizeDisplayVersion(installedVerName)
                )
                if (installedServer != null) {
                    _availableVideoExtUpdate.value = targetFlow.value
                }
            } else {
                val belongsToMusicOnly = MusicExtensionManager.discoverExtensions(context)
                    .any { it.authority == cached.authority }
                if (!belongsToMusicOnly || isMusicTarget) {
                    prefsManager.saveCachedExtensionUpdate(null)
                    if (_availableExtUpdate.value?.authority == cached.authority) {
                        _availableExtUpdate.value = null
                    }
                    if (_availableVideoExtUpdate.value?.authority == cached.authority) {
                        _availableVideoExtUpdate.value = null
                    }
                }
            }
        }

        if (sessionFlag.compareAndSet(false, true)) {
            val shouldFetch = prefsManager.shouldCheckExtensionUpdateDaily() || targetFlow.value == null
            if (shouldFetch) {
                var foundMusic: ExtensionUpdateBanner? = null
                var foundServer: ExtensionUpdateBanner? = null
                var anyChecked = false
                for (ext in enabledMusic) {
                    if (ext.updateUrl.isNullOrBlank()) continue
                    anyChecked = true
                    val upd = MusicExtensionManager.checkForExtensionUpdate(context, ext)
                    if (upd != null) {
                        foundMusic = ExtensionUpdateBanner(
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
                for (ext in enabledServer) {
                    anyChecked = true
                    val upd = com.jk.mediaplayer.extensions.ExtensionCatalog
                        .checkForServerExtensionUpdate(ext)
                    if (upd != null) {
                        foundServer = ExtensionUpdateBanner(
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
                if (anyChecked) {
                    prefsManager.markExtensionUpdateCheckedNow()
                }
                _availableVideoExtUpdate.value = foundServer
                if (isMusicTarget) {
                    val primary = foundMusic ?: foundServer
                    if (primary != null) {
                        prefsManager.saveCachedExtensionUpdate(primary)
                        _availableExtUpdate.value = primary
                    } else if (anyChecked) {
                        prefsManager.saveCachedExtensionUpdate(null)
                        _availableExtUpdate.value = null
                    }
                } else {
                    if (foundServer != null) {
                        prefsManager.saveCachedExtensionUpdate(foundServer)
                        if (_availableExtUpdate.value == null) {
                            _availableExtUpdate.value = foundServer
                        }
                    } else if (anyChecked) {
                        val curCached = prefsManager.getCachedExtensionUpdate()
                        if (curCached != null && enabledServer.any { it.authority == curCached.authority }) {
                            prefsManager.saveCachedExtensionUpdate(null)
                        }
                        if (_availableExtUpdate.value != null &&
                            enabledServer.any { it.authority == _availableExtUpdate.value?.authority }
                        ) {
                            _availableExtUpdate.value = null
                        }
                    }
                }
            }
        }
        return if (prefsManager.isExtensionUpdateSnoozed()) null else targetFlow.value
    }

    private fun isExtensionBannerStillNewer(
        installedVerCode: Long,
        installedVerName: String,
        banner: ExtensionUpdateBanner
    ): Boolean {
        if (banner.latestVersionCode > 0L && installedVerCode >= banner.latestVersionCode) {
            return false
        }
        if (banner.latestVersion.isNotBlank() && !isNewerVersion(banner.latestVersion, installedVerName)) {
            return false
        }
        return true
    }

    /**
     * Re-validates all extension update banners immediately against live PackageManager versions
     * (called on ON_RESUME, toggle change, and manual check) so updated extensions clear the
     * header/Settings badge immediately without requiring an app restart.
     */
    fun syncExtensionUpdateVisibility(context: Context, prefsManager: PreferencesManager? = null) {
        val enabledMusic = MusicExtensionManager.getEnabledExtensions(context)
        val enabledServer = com.jk.mediaplayer.extensions.ServerExtensionManager
            .getEnabledServerExtensions(context)

        fun isBannerStillValid(banner: ExtensionUpdateBanner?): Boolean {
            if (banner == null) return false
            val m = enabledMusic.firstOrNull { it.authority == banner.authority }
            val s = enabledServer.firstOrNull { it.authority == banner.authority }
            val verCode = m?.versionCode ?: s?.versionCode ?: return false
            val verName = m?.versionName ?: s?.versionName ?: return false
            return isExtensionBannerStillNewer(verCode, verName, banner)
        }

        val musicBanner = _availableExtUpdate.value
        if (musicBanner != null && !isBannerStillValid(musicBanner)) {
            _availableExtUpdate.value = null
            val pm = prefsManager ?: PreferencesManager(context)
            if (pm.getCachedExtensionUpdate()?.authority == musicBanner.authority) {
                pm.saveCachedExtensionUpdate(null)
            }
        }

        val videoBanner = _availableVideoExtUpdate.value
        if (videoBanner != null && !isBannerStillValid(videoBanner)) {
            _availableVideoExtUpdate.value = null
            val pm = prefsManager ?: PreferencesManager(context)
            if (pm.getCachedExtensionUpdate()?.authority == videoBanner.authority) {
                pm.saveCachedExtensionUpdate(null)
            }
        }
    }

    /**
     * Syncs header/Settings banners when the user runs a manual "Check updates" in Extensions page.
     */
    fun clearTargetExtensionBanner(context: Context, appTarget: String) {
        val pm = PreferencesManager(context)
        if (appTarget.equals("music", ignoreCase = true)) {
            _availableExtUpdate.value = null
            _availableVideoExtUpdate.value = null
            pm.saveCachedExtensionUpdate(null)
        } else {
            val videoAuth = _availableVideoExtUpdate.value?.authority
            _availableVideoExtUpdate.value = null
            if (videoAuth != null) {
                if (_availableExtUpdate.value?.authority == videoAuth) {
                    _availableExtUpdate.value = null
                }
                if (pm.getCachedExtensionUpdate()?.authority == videoAuth) {
                    pm.saveCachedExtensionUpdate(null)
                }
            }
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
