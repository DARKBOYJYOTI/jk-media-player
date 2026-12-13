package com.jk.mediaplayer.ui.common

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.jk.mediaplayer.data.AppUpdateChecker
import com.jk.mediaplayer.data.PreferencesManager
import com.jk.mediaplayer.extensions.ExtensionCatalog
import com.jk.mediaplayer.extensions.MusicExtensionManager
import com.jk.mediaplayer.extensions.ServerExtensionManager
import com.jk.mediaplayer.util.NetworkMonitor
import kotlinx.coroutines.launch

private data class InstalledExtRow(
    val packageName: String,
    val authority: String,
    val name: String,
    val description: String,
    val versionName: String,
    val versionCode: Long,
    val enabled: Boolean,
    val isServer: Boolean,
    val musicRef: MusicExtensionManager.InstalledExtension? = null,
    val serverRef: ServerExtensionManager.InstalledServerExtension? = null
)

private data class ExtUpdateInfo(
    val latestVersion: String,
    val apkUrl: String,
    val changelog: String
)

/**
 * Shared Extensions manager screen used by both JK Music (`appTarget = "music"`)
 * and JK Videos (`appTarget = "video"`). Displays Installed extensions (with toggle
 * and update check) and Available extensions from `extensions.json` (with one-tap Download).
 */
@Composable
fun ExtensionsPageContent(
    appTarget: String,
    accentColor: Color,
    isDark: Boolean,
    cardBg: Color,
    cardBorder: Color,
    textPrimary: Color,
    textSecondary: Color,
    onExtensionsChanged: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val prefsManager = remember { PreferencesManager(context) }

    fun loadInstalled(): List<InstalledExtRow> {
        val list = mutableListOf<InstalledExtRow>()
        val seen = mutableSetOf<String>()
        if (appTarget.equals("music", ignoreCase = true)) {
            MusicExtensionManager.discoverExtensions(context).forEach { m ->
                if (seen.add(m.packageName)) {
                    list.add(
                        InstalledExtRow(
                            packageName = m.packageName,
                            authority = m.authority,
                            name = m.name,
                            description = m.description,
                            versionName = m.versionName,
                            versionCode = m.versionCode,
                            enabled = m.enabled,
                            isServer = false,
                            musicRef = m
                        )
                    )
                }
            }
        }
        ServerExtensionManager.discoverServerExtensions(context).forEach { s ->
            if (seen.add(s.packageName)) {
                list.add(
                    InstalledExtRow(
                        packageName = s.packageName,
                        authority = s.authority,
                        name = s.name,
                        description = s.description,
                        versionName = s.versionName,
                        versionCode = s.versionCode,
                        enabled = s.enabled,
                        isServer = true,
                        serverRef = s
                    )
                )
            }
        }
        return list
    }

    var installedList by remember { mutableStateOf(loadInstalled()) }
    var availableList by remember { mutableStateOf<List<ExtensionCatalog.CatalogExtension>>(emptyList()) }
    var isLoadingAvailable by remember { mutableStateOf(true) }
    var updateMap by remember { mutableStateOf<Map<String, ExtUpdateInfo>>(emptyMap()) }
    var isCheckingUpdates by remember { mutableStateOf(false) }
    var hasCheckedUpdates by remember { mutableStateOf(false) }
    var checkNonce by remember { mutableIntStateOf(0) }
    var downloadingPkg by remember { mutableStateOf<String?>(null) }
    var isOnline by remember { mutableStateOf(NetworkMonitor.isOnlineNow(context)) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isOnline = NetworkMonitor.isOnlineNow(context)
                val fresh = loadInstalled()
                installedList = fresh
                AppUpdateChecker.syncExtensionUpdateVisibility(context)
                onExtensionsChanged()
                scope.launch {
                    val pkgs = fresh.map { it.packageName }.toSet()
                    availableList = ExtensionCatalog.getAvailableForTarget(appTarget, pkgs)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(checkNonce, installedList.map { it.packageName to it.versionCode }) {
        isOnline = NetworkMonitor.isOnlineNow(context)
        val force = checkNonce > 0
        val pkgs = installedList.map { it.packageName }.toSet()
        isLoadingAvailable = availableList.isEmpty()
        availableList = ExtensionCatalog.getAvailableForTarget(appTarget, pkgs, forceRefresh = force)
        isLoadingAvailable = false

        if (!isOnline || installedList.isEmpty()) {
            isCheckingUpdates = false
            return@LaunchedEffect
        }
        isCheckingUpdates = true
        val checkStartedAt = System.currentTimeMillis()
        val found = mutableMapOf<String, ExtUpdateInfo>()
        for (item in installedList) {
            if (item.isServer && item.serverRef != null) {
                val upd = ExtensionCatalog.checkForServerExtensionUpdate(item.serverRef, forceRefresh = force)
                if (upd != null) {
                    found[item.packageName] = ExtUpdateInfo(
                        latestVersion = upd.latestVersion,
                        apkUrl = upd.apkUrl,
                        changelog = upd.changelog
                    )
                }
            } else if (!item.isServer && item.musicRef != null) {
                val upd = MusicExtensionManager.checkForExtensionUpdate(context, item.musicRef)
                if (upd != null) {
                    found[item.packageName] = ExtUpdateInfo(
                        latestVersion = upd.latestVersion,
                        apkUrl = upd.apkUrl,
                        changelog = upd.changelog
                    )
                }
            }
        }
        if (force) {
            val elapsed = System.currentTimeMillis() - checkStartedAt
            if (elapsed < 2000L) {
                kotlinx.coroutines.delay(2000L - elapsed)
            }
        }
        updateMap = found
        hasCheckedUpdates = true
        isCheckingUpdates = false
        if (found.isEmpty()) {
            AppUpdateChecker.clearTargetExtensionBanner(context, appTarget)
        } else {
            AppUpdateChecker.syncExtensionUpdateVisibility(context)
        }
        if (checkNonce > 0) {
            if (found.isEmpty()) {
                AppToast.show("All extensions are up to date")
            } else {
                AppToast.show("${found.size} extension update(s) available")
            }
        }
    }

    val switchColors = SwitchDefaults.colors(
        checkedThumbColor = Color.White,
        checkedTrackColor = accentColor,
        uncheckedThumbColor = textSecondary,
        uncheckedTrackColor = if (isDark) Color(0xFF2A2D3A) else Color(0xFFE2E4EB),
        uncheckedBorderColor = Color.Transparent
    )

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // ── INSTALLED HEADER ──
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "INSTALLED (${installedList.size})",
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = accentColor,
                letterSpacing = 1.sp,
                modifier = Modifier.weight(1f)
            )
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = cardBg,
                border = BorderStroke(1.dp, cardBorder),
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(enabled = !isCheckingUpdates) {
                        installedList = loadInstalled()
                        isOnline = NetworkMonitor.isOnlineNow(context)
                        if (isOnline) {
                            checkNonce++
                        } else {
                            AppToast.show("No internet connection to check updates")
                        }
                    }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (isCheckingUpdates) {
                        CircularProgressIndicator(
                            color = accentColor,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(13.dp)
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Check updates",
                            tint = accentColor,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                    Text(
                        text = if (isCheckingUpdates) "Checking..." else "Check updates",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = textPrimary
                    )
                }
            }
        }

        if (installedList.isEmpty()) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = cardBg,
                border = BorderStroke(1.dp, cardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        imageVector = Icons.Default.Extension,
                        contentDescription = null,
                        tint = accentColor,
                        modifier = Modifier.size(36.dp)
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = "No Extensions Installed",
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = textPrimary
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Download an extension below to unlock extra features like local Wi-Fi streaming or online sources.",
                        fontSize = 12.5.sp,
                        color = textSecondary,
                        lineHeight = 18.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }
        } else {
            installedList.forEach { ext ->
                val availableUpdate = updateMap[ext.packageName]
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = cardBg,
                    border = BorderStroke(
                        1.dp,
                        if (availableUpdate != null) accentColor.copy(alpha = 0.45f) else cardBorder
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(42.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(accentColor.copy(alpha = 0.14f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (ext.isServer) Icons.Default.Devices else Icons.Default.Extension,
                                    contentDescription = null,
                                    tint = accentColor,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${ext.name}  v${ext.versionName}",
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (ext.description.isNotBlank()) {
                                    Text(
                                        text = ext.description,
                                        fontSize = 12.5.sp,
                                        color = textSecondary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Text(
                                    text = if (hasCheckedUpdates && availableUpdate == null && isOnline) {
                                        "${ext.packageName} • Up to date"
                                    } else {
                                        ext.packageName
                                    },
                                    fontSize = 11.sp,
                                    color = textSecondary.copy(alpha = 0.75f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Switch(
                                checked = ext.enabled,
                                onCheckedChange = { checked ->
                                    prefsManager.setExtensionEnabled(ext.packageName, checked)
                                    AppUpdateChecker.syncExtensionUpdateVisibility(context)
                                    if (!checked && ext.isServer) {
                                        scope.launch {
                                            ServerExtensionManager.stopServer(context, ext.authority)
                                        }
                                    }
                                    installedList = loadInstalled()
                                    onExtensionsChanged()
                                },
                                colors = switchColors
                            )
                        }

                        if (availableUpdate != null) {
                            Spacer(Modifier.height(12.dp))
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = accentColor.copy(alpha = if (isDark) 0.14f else 0.09f),
                                border = BorderStroke(1.dp, accentColor.copy(alpha = 0.30f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.SystemUpdate,
                                        contentDescription = null,
                                        tint = accentColor,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "Update available: v${availableUpdate.latestVersion}",
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = textPrimary
                                        )
                                        if (availableUpdate.changelog.isNotBlank()) {
                                            Text(
                                                text = availableUpdate.changelog,
                                                fontSize = 11.5.sp,
                                                color = textSecondary,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = accentColor,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(10.dp))
                                            .clickable {
                                                openUpdateDownloadUrl(context, availableUpdate.apkUrl)
                                            }
                                    ) {
                                        Text(
                                            text = "Update",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color.White,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // ── AVAILABLE EXTENSIONS SECTION ──
        if (availableList.isNotEmpty() || isLoadingAvailable) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "AVAILABLE (${availableList.size})",
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = accentColor,
                letterSpacing = 1.sp,
                modifier = Modifier.padding(horizontal = 4.dp)
            )

            if (isLoadingAvailable) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = cardBg,
                    border = BorderStroke(1.dp, cardBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator(
                            color = accentColor,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "Loading available extensions...",
                            fontSize = 13.sp,
                            color = textSecondary
                        )
                    }
                }
            } else {
                availableList.forEach { ext ->
                    val isDownloading = downloadingPkg == ext.packageName
                    val isServer = ext.type.equals("server", ignoreCase = true)
                    val targetLabel = if (ext.targets.size > 1) "Music & Video" else if (ext.targets.firstOrNull()?.equals("video", true) == true) "Video" else "Music"

                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = cardBg,
                        border = BorderStroke(1.dp, cardBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(42.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(accentColor.copy(alpha = 0.14f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (isServer) Icons.Default.Devices else Icons.Default.Extension,
                                    contentDescription = null,
                                    tint = accentColor,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${ext.name}  v${ext.version}",
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (ext.description.isNotBlank()) {
                                    Text(
                                        text = ext.description,
                                        fontSize = 12.5.sp,
                                        color = textSecondary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Text(
                                    text = targetLabel,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = accentColor.copy(alpha = 0.85f)
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = accentColor,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable(enabled = !isDownloading) {
                                        scope.launch {
                                            downloadingPkg = ext.packageName
                                            val url = ExtensionCatalog.resolveDownloadUrl(ext)
                                            downloadingPkg = null
                                            if (url.isNotBlank()) {
                                                openUpdateDownloadUrl(context, url)
                                            } else {
                                                AppToast.show("Download URL not available")
                                            }
                                        }
                                    }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    if (isDownloading) {
                                        CircularProgressIndicator(
                                            color = Color.White,
                                            strokeWidth = 2.dp,
                                            modifier = Modifier.size(14.dp)
                                        )
                                    } else {
                                        Icon(
                                            imageVector = Icons.Default.Download,
                                            contentDescription = "Download",
                                            tint = Color.White,
                                            modifier = Modifier.size(15.dp)
                                        )
                                    }
                                    Text(
                                        text = if (isDownloading) "..." else "Download",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
