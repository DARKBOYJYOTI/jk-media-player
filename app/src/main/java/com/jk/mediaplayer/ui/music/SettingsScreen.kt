package com.jk.mediaplayer.ui.music

import com.jk.mediaplayer.ui.common.AboutTosHelpView
import com.jk.mediaplayer.ui.common.AppToast
import kotlinx.coroutines.launch


import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.ui.res.painterResource
import com.jk.mediaplayer.R
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack

import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jk.mediaplayer.data.OnlineMetadataFetcher
import com.jk.mediaplayer.data.MediaScanner
import com.jk.mediaplayer.data.PreferencesManager
import kotlin.math.roundToInt
import com.jk.mediaplayer.model.AudioItem
import com.jk.mediaplayer.service.AudioPlayerService
import com.jk.mediaplayer.ui.common.*
import com.jk.mediaplayer.ui.theme.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    currentThemeMode: String,
    onThemeChange: (String) -> Unit,
    onRescanLibrary: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    tracks: List<AudioItem> = emptyList(),
    audioService: AudioPlayerService? = null
) {
    val context = LocalContext.current
    val prefsManager = remember { PreferencesManager(context) }
    var filterShortAudio by remember { mutableStateOf(prefsManager.isFilterShortAudio()) }
    var showPlayerVolumeBar by remember { mutableStateOf(prefsManager.isShowPlayerVolumeBar()) }
    var musicVolumeBoostEnabled by remember { mutableStateOf(prefsManager.isMusicVolumeBoostEnabled()) }
    var networkIconEnabled by remember { mutableStateOf(prefsManager.isNetworkStreamIconEnabled()) }
    val settingsVersion = PreferencesManager.settingsVersion
    var musicLauncherLabel by remember(settingsVersion) { mutableStateOf(prefsManager.getMusicLauncherLabel()) }
    var useSystemFont by remember(settingsVersion) { mutableStateOf(prefsManager.isUseSystemFont()) }

    var activeBlacklistSubScreen by remember { mutableStateOf<String?>(null) }
    var settingsCategory by remember { mutableStateOf<String?>(null) }
    var aboutTab by remember { mutableIntStateOf(0) }
    var showClearCacheConfirm by remember { mutableStateOf(false) }
    val blacklistVersion = PreferencesManager.blacklistVersion
    val musicBlacklistedFolders = remember(blacklistVersion) { prefsManager.getMusicBlacklistedFolders() }
    val musicBlacklistedFiles = remember(blacklistVersion) { prefsManager.getMusicBlacklistedFiles() }

    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val cardBg = if (isDark) Color(0xFF14151B) else Color.White
    val cardBorder = if (isDark) Color(0xFF232532) else Color(0xFFE5E7EB)
    val textPrimary = if (isDark) Color.White else Color(0xFF111216)
    val textSecondary = if (isDark) Color(0xFFA0A3B5) else Color(0xFF6B7280)


    // Pulsing heart animation
    val infiniteTransition = rememberInfiniteTransition(label = "heartPulse")
    val heartScale by infiniteTransition.animateFloat(
        initialValue = 0.88f,
        targetValue = 1.22f,
        animationSpec = infiniteRepeatable(
            animation = tween(650, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "scale"
    )
    // Blinking heart animation
    val heartAlpha by infiniteTransition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(700, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "alpha"
    )

    var showPlayPartyHelpDialog by remember { mutableStateOf(false) }
    val mainSettingsScrollState = rememberScrollState()
    val settingsScope = rememberCoroutineScope()
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var hasEnabledServerExt by remember {
        mutableStateOf(
            com.jk.mediaplayer.extensions.ServerExtensionManager.getEnabledServerExtensions(context).isNotEmpty()
        )
    }
    var hasEnabledMusicExt by remember {
        mutableStateOf(
            com.jk.mediaplayer.extensions.MusicExtensionManager.getEnabledExtensions(context).isNotEmpty()
        )
    }
    val onlineLikedCacheVersion by com.jk.mediaplayer.data.OnlineLikedCacheManager.cacheVersion.collectAsState()
    var onlineLikedCacheStats by remember {
        mutableStateOf(com.jk.mediaplayer.data.OnlineLikedCacheManager.getCacheStats(context))
    }
    LaunchedEffect(onlineLikedCacheVersion, hasEnabledMusicExt) {
        onlineLikedCacheStats = com.jk.mediaplayer.data.OnlineLikedCacheManager.getCacheStats(context)
        if (hasEnabledMusicExt) {
            com.jk.mediaplayer.data.OnlineLikedCacheManager.syncAllLikedTracksInBackground(context)
        }
    }
    var showClearOnlineLikedCacheConfirm by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                hasEnabledServerExt = com.jk.mediaplayer.extensions.ServerExtensionManager
                    .getEnabledServerExtensions(context).isNotEmpty()
                hasEnabledMusicExt = com.jk.mediaplayer.extensions.MusicExtensionManager
                    .getEnabledExtensions(context).isNotEmpty()
                onlineLikedCacheStats = com.jk.mediaplayer.data.OnlineLikedCacheManager.getCacheStats(context)
                if (!hasEnabledServerExt && settingsCategory == "MEDIA SERVER") {
                    settingsCategory = null
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Box(modifier = modifier.fillMaxSize()) {
        BackHandler(enabled = activeBlacklistSubScreen == null) {
            if (settingsCategory != null) settingsCategory = null else onBack()
        }

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = {
                Surface(
                    color = if (isDark) Color(0xFF0F1015) else Color.White,
                    tonalElevation = 0.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .statusBarsPadding()
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(onClick = {
                                if (settingsCategory != null) settingsCategory = null else onBack()
                            }) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "Back",
                                    tint = textPrimary
                                )
                            }
                            Spacer(modifier = Modifier.width(4.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = settingsCategory ?: "Settings",
                                        fontSize = 22.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = textPrimary
                                    )
                                    if (settingsCategory == "PLAY PARTY") {
                                        Spacer(Modifier.width(8.dp))
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = MusicRed.copy(alpha = 0.16f),
                                            border = BorderStroke(1.dp, MusicRed.copy(alpha = 0.45f))
                                        ) {
                                            Text(
                                                text = "BETA",
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = MusicRed,
                                                letterSpacing = 0.6.sp,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = if (settingsCategory == null) "Organized music settings" else "Back to settings",
                                    fontSize = 13.sp,
                                    color = textSecondary
                                )
                            }
                            if (settingsCategory == "PLAY PARTY") {
                                IconButton(onClick = { showPlayPartyHelpDialog = true }) {
                                    Icon(
                                        imageVector = Icons.Default.Info,
                                        contentDescription = "How to use Play Party",
                                        tint = textPrimary
                                    )
                                }
                            }
                        }
                        HorizontalDivider(thickness = 0.5.dp, color = cardBorder)
                    }
                }
            }
        ) { innerPadding ->
            androidx.compose.animation.AnimatedContent(
                targetState = settingsCategory,
                transitionSpec = {
                    if (initialState == null && targetState != null) {
                        com.jk.mediaplayer.ui.common.PageTransitions.drillForwardTransform()
                    } else if (initialState != null && targetState == null) {
                        com.jk.mediaplayer.ui.common.PageTransitions.drillBackwardTransform()
                    } else {
                        com.jk.mediaplayer.ui.common.PageTransitions.drillForwardTransform()
                    }
                },
                label = "musicSettingsCategoryTransition"
            ) { activeCategory ->
            if (activeCategory == "ABOUT") {
                AboutTosHelpView(
                    accentColor = MusicRed,
                    innerPadding = innerPadding,
                    initialTab = aboutTab
                )
            } else {
                val pageScrollState = if (activeCategory == null) mainSettingsScrollState else rememberScrollState()
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .background(MaterialTheme.colorScheme.background)
                        .navigationBarsPadding()
                        .verticalScroll(pageScrollState)
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                ) {
                if (activeCategory == null) {
                    Surface(
                        shape = RoundedCornerShape(22.dp),
                        color = cardBg,
                        border = BorderStroke(1.dp, cardBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 18.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Image(
                                painter = painterResource(R.drawable.ic_launcher_media_round),
                                contentDescription = "JK Media Player",
                                modifier = Modifier
                                    .size(60.dp)
                                    .clip(CircleShape)
                            )
                            Spacer(Modifier.height(12.dp))
                            Row(verticalAlignment = Alignment.Top) {
                                Text(
                                    "JK Media Player",
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = textPrimary
                                )
                                Spacer(Modifier.width(3.dp))
                                Text(
                                    "(v${com.jk.mediaplayer.BuildConfig.VERSION_NAME})",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = textSecondary,
                                    modifier = Modifier.offset(y = (-2).dp)
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Made with", fontSize = 13.sp, color = textSecondary)
                                Spacer(Modifier.width(5.dp))
                                Icon(
                                    imageVector = Icons.Default.Favorite,
                                    contentDescription = null,
                                    tint = MusicRed,
                                    modifier = Modifier
                                        .size(15.dp)
                                        .graphicsLayer {
                                            alpha = heartAlpha
                                            scaleX = heartScale
                                            scaleY = heartScale
                                        }
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    "by DARKBOYJYOTI",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = textSecondary
                                )
                            }
                            val settingsAppUpdate by com.jk.mediaplayer.data.AppUpdateChecker.availableAppUpdate.collectAsState()
                            val settingsExtUpdate by com.jk.mediaplayer.data.AppUpdateChecker.availableExtUpdate.collectAsState()
                            val settingsUpdateLabel = when {
                                settingsAppUpdate != null -> "App update available"
                                settingsExtUpdate != null -> "Ext. update available"
                                else -> null
                            }
                            val settingsUpdateUrl = settingsAppUpdate?.downloadUrl ?: settingsExtUpdate?.downloadUrl
                            if (settingsUpdateLabel != null && settingsUpdateUrl != null) {
                                Spacer(Modifier.height(10.dp))
                                com.jk.mediaplayer.ui.common.SettingsCardUpdateNotice(
                                    label = settingsUpdateLabel,
                                    downloadUrl = settingsUpdateUrl,
                                    isDark = isDark
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(24.dp))
                    Text(
                        "PREFERENCES",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = MusicRed,
                        letterSpacing = 1.sp,
                        modifier = Modifier.padding(start = 4.dp, bottom = 10.dp)
                    )
                    val preferenceRows = buildList {
                        add(Triple("APPEARANCE", "Theme, launcher name, font, player volume bar", "APPEARANCE"))
                        add(Triple("SOUND", "System equalizer, 200% volume boost", "SOUND"))
                        add(Triple("LIBRARY", "Filters, blacklists, network stream", "LIBRARY"))
                        if (hasEnabledServerExt) {
                            add(Triple("MEDIA SERVER", "Stream music & videos to desktop & web", "MEDIA SERVER"))
                        }
                        add(Triple("EXTENSIONS", "Installed & available extensions, updates", "EXTENSIONS"))
                        add(Triple("PLAY PARTY", "Host or join a local party, display name", "PLAY PARTY"))
                        add(Triple("ABOUT", "About, terms of service, help", "ABOUT"))
                    }
                    preferenceRows.forEach { (title, subtitle, key) ->
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = cardBg,
                            border = BorderStroke(1.dp, cardBorder),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .clickable {
                                    settingsCategory = key
                                }
                        ) {
                            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(title, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = textPrimary)
                                        if (key == "PLAY PARTY") {
                                            Spacer(Modifier.width(8.dp))
                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = MusicRed.copy(alpha = 0.16f),
                                                border = BorderStroke(1.dp, MusicRed.copy(alpha = 0.45f))
                                            ) {
                                                Text(
                                                    text = "BETA",
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = MusicRed,
                                                    letterSpacing = 0.6.sp,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                )
                                            }
                                        }
                                    }
                                    Text(subtitle, fontSize = 13.sp, color = textSecondary)
                                }
                                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = textSecondary)
                            }
                        }
                        Spacer(Modifier.height(9.dp))
                    }
                    Spacer(Modifier.height(16.dp))
                    Text(
                        "QUICK ACTIONS",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = MusicRed,
                        letterSpacing = 1.sp,
                        modifier = Modifier.padding(start = 4.dp, bottom = 10.dp)
                    )
                    SettingsQuickAction(
                        title = "Rescan Library",
                        subtitle = "Scan device storage for new songs",
                        icon = Icons.Default.Refresh,
                        isDark = isDark,
                        cardBg = cardBg,
                        cardBorder = cardBorder,
                        textPrimary = textPrimary,
                        textSecondary = textSecondary,
                        onClick = {
                            MediaScanner.cachedMusic = null
                            onRescanLibrary()
                            AppToast.show("Rescanning music library...")
                        }
                    )
                    Spacer(Modifier.height(9.dp))
                    SettingsQuickAction(
                        title = "Clear Temporary Storage",
                        subtitle = "Remove cached artwork, lyrics and thumbnails",
                        icon = Icons.Default.DeleteOutline,
                        isDark = isDark,
                        cardBg = cardBg,
                        cardBorder = cardBorder,
                        textPrimary = textPrimary,
                        textSecondary = textSecondary,
                        onClick = { showClearCacheConfirm = true }
                    )
                    if (hasEnabledMusicExt) {
                        Spacer(Modifier.height(9.dp))
                        val cachedMb = onlineLikedCacheStats.totalBytes / (1024.0 * 1024.0)
                        val onlineCacheSubtitle = if (onlineLikedCacheStats.trackCount > 0) {
                            String.format(
                                java.util.Locale.US,
                                "%d liked online song%s cached offline (%.1f MB)",
                                onlineLikedCacheStats.trackCount,
                                if (onlineLikedCacheStats.trackCount == 1) "" else "s",
                                cachedMb
                            )
                        } else {
                            "No liked online songs cached offline yet"
                        }
                        SettingsQuickAction(
                            title = "Clear Online Liked Cache",
                            subtitle = onlineCacheSubtitle,
                            icon = Icons.Default.DeleteSweep,
                            isDark = isDark,
                            cardBg = cardBg,
                            cardBorder = cardBorder,
                            textPrimary = textPrimary,
                            textSecondary = textSecondary,
                            onClick = { showClearOnlineLikedCacheConfirm = true }
                        )
                    }
                } else when (activeCategory) {
                    "APPEARANCE" -> {
                        SettingsGroup(cardBg, cardBorder) {
                            Text("Theme Mode", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = textPrimary)
                            Spacer(Modifier.height(12.dp))
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                                    .background(if (isDark) Color(0xFF0F1015) else Color(0xFFF3F4F6)).padding(4.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                listOf("SYSTEM" to "Auto", "LIGHT" to "Light", "DARK" to "Dark").forEach { (mode, label) ->
                                    val selected = currentThemeMode == mode
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = if (selected) MusicRed else Color.Transparent,
                                        modifier = Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).clickable {
                                            onThemeChange(mode)
                                            prefsManager.saveMusicThemeMode(mode)
                                        }
                                    ) {
                                        Text(label, textAlign = TextAlign.Center, color = if (selected) Color.White else textSecondary,
                                            fontSize = 13.sp, modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp))
                                    }
                                }
                            }
                            HorizontalDivider(Modifier.padding(vertical = 14.dp), color = cardBorder)
                            Text("Launcher App Name", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = textPrimary)
                            Text("Home screen icon label: $musicLauncherLabel", fontSize = 13.sp, color = textSecondary)
                            Spacer(Modifier.height(10.dp))
                            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(if (isDark) Color(0xFF0F1015) else Color(0xFFF3F4F6)).padding(4.dp)) {
                                listOf("JK Music", "Music").forEach { label ->
                                    val selected = musicLauncherLabel == label
                                    Surface(
                                        shape = RoundedCornerShape(10.dp), color = if (selected) MusicRed else Color.Transparent,
                                        modifier = Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).clickable {
                                            musicLauncherLabel = label
                                            prefsManager.setMusicLauncherLabel(label)
                                            com.jk.mediaplayer.util.LauncherIconHelper.updateMusicLauncherLabel(context, label)
                                        }
                                    ) { Text(label, textAlign = TextAlign.Center, color = if (selected) Color.White else textSecondary, modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp)) }
                                }
                            }
                            HorizontalDivider(Modifier.padding(vertical = 14.dp), color = cardBorder)
                            SettingsToggleRow("Use System Font", "Use device default font", useSystemFont, textPrimary, textSecondary, isDark) {
                                useSystemFont = it
                                prefsManager.setUseSystemFont(it)
                            }
                            HorizontalDivider(Modifier.padding(vertical = 12.dp), color = cardBorder)
                            SettingsToggleRow("Player Volume Bar", "Show volume slider in player screen", showPlayerVolumeBar, textPrimary, textSecondary, isDark) {
                                showPlayerVolumeBar = it
                                prefsManager.setShowPlayerVolumeBar(it)
                            }
                        }
                    }
                    "SOUND" -> {
                        SettingsGroup(cardBg, cardBorder) {
                            SettingsNavigationRow(
                                title = "System Equalizer",
                                subtitle = "Open the device audio effects panel",
                                icon = Icons.Default.GraphicEq,
                                isDark = isDark,
                                textPrimary = textPrimary,
                                textSecondary = textSecondary
                            ) {
                                val act = context as? android.app.Activity
                                if (act != null) {
                                    com.jk.mediaplayer.player.AudioSession.openSystemEqualizer(act) {
                                        AppToast.show("No system equalizer found. Configure audio effects in phone settings.", 2500L)
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        SettingsGroup(cardBg, cardBorder) {
                            SettingsToggleRow(
                                title = "200% Volume Boost",
                                subtitle = "Software gain above full volume",
                                checked = musicVolumeBoostEnabled,
                                textPrimary = textPrimary,
                                textSecondary = textSecondary,
                                isDark = isDark
                            ) {
                                musicVolumeBoostEnabled = it
                                prefsManager.setMusicVolumeBoostEnabled(it)
                            }
                        }
                    }
                    "LIBRARY" -> {
                        SettingsGroup(cardBg, cardBorder) {
                            SettingsToggleRow("Ignore audio under 30s", "Filter voice notes and notification sounds", filterShortAudio, textPrimary, textSecondary, isDark) {
                                filterShortAudio = it
                                prefsManager.setFilterShortAudio(it)
                            }
                            HorizontalDivider(Modifier.padding(vertical = 12.dp), color = cardBorder)
                            SettingsNavigationRow("Blacklisted Folders", "${musicBlacklistedFolders.size} folder(s) blacklisted", Icons.Default.FolderOff, isDark, textPrimary, textSecondary) { activeBlacklistSubScreen = "FOLDERS" }
                            HorizontalDivider(Modifier.padding(vertical = 12.dp), color = cardBorder)
                            SettingsNavigationRow("Blacklisted Files", "Manage songs hidden from library", Icons.Default.MusicOff, isDark, textPrimary, textSecondary) { activeBlacklistSubScreen = "FILES" }
                            HorizontalDivider(Modifier.padding(vertical = 12.dp), color = cardBorder)
                            SettingsToggleRow("Network Stream in Header", "Show network streaming icon on header", networkIconEnabled, textPrimary, textSecondary, isDark) {
                                networkIconEnabled = it
                                prefsManager.setNetworkStreamIconEnabled(it)
                            }
                        }
                    }
                    "MEDIA SERVER" -> {
                        com.jk.mediaplayer.ui.common.ServerExtensionSection(
                            accentColor = MusicRed,
                            isDark = isDark,
                            cardBg = cardBg,
                            cardBorder = cardBorder,
                            textPrimary = textPrimary,
                            textSecondary = textSecondary
                        )
                    }
                    "EXTENSIONS" -> {
                        com.jk.mediaplayer.ui.common.ExtensionsPageContent(
                            appTarget = "music",
                            accentColor = MusicRed,
                            isDark = isDark,
                            cardBg = cardBg,
                            cardBorder = cardBorder,
                            textPrimary = textPrimary,
                            textSecondary = textSecondary,
                            onExtensionsChanged = {
                                hasEnabledServerExt = com.jk.mediaplayer.extensions.ServerExtensionManager
                                    .getEnabledServerExtensions(context).isNotEmpty()
                                hasEnabledMusicExt = com.jk.mediaplayer.extensions.MusicExtensionManager
                                    .getEnabledExtensions(context).isNotEmpty()
                                onlineLikedCacheStats = com.jk.mediaplayer.data.OnlineLikedCacheManager
                                    .getCacheStats(context)
                            }
                        )
                    }
                    "PLAY PARTY" -> {
                        PlayPartySettingsPageContent(
                            prefsManager = prefsManager,
                            isDark = isDark,
                            cardBg = cardBg,
                            cardBorder = cardBorder,
                            textPrimary = textPrimary,
                            textSecondary = textSecondary
                        )
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
            }
            if (showPlayPartyHelpDialog) {
                val maxModalHeight = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * 0.78f).dp
                androidx.compose.ui.window.Dialog(
                    onDismissRequest = { showPlayPartyHelpDialog = false },
                    properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)
                ) {
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = if (isDark) Color(0xFF1A1B22) else Color.White,
                        border = BorderStroke(1.dp, cardBorder),
                        tonalElevation = 6.dp,
                        modifier = Modifier
                            .fillMaxWidth(0.92f)
                            .widthIn(max = 520.dp)
                            .padding(vertical = 28.dp)
                            .heightIn(max = maxModalHeight)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 22.dp, vertical = 20.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = "How to Use Play Party",
                                    fontSize = 19.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = textPrimary,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                Spacer(Modifier.width(8.dp))
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = MusicRed.copy(alpha = 0.16f),
                                    border = BorderStroke(1.dp, MusicRed.copy(alpha = 0.40f))
                                ) {
                                    Text(
                                        text = "BETA",
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = MusicRed,
                                        letterSpacing = 0.6.sp,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                            }
                            Spacer(Modifier.height(12.dp))
                            HorizontalDivider(thickness = 0.5.dp, color = cardBorder)
                            Spacer(Modifier.height(12.dp))
                            Column(
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(
                                    text = "Listen to music together across multiple Android phones over local Wi-Fi or Mobile Hotspot.",
                                    fontSize = 13.sp,
                                    lineHeight = 19.sp,
                                    color = textSecondary
                                )
                                Text(
                                    text = "1. Same Network",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = textPrimary
                                )
                                Text(
                                    text = "Connect all phones to the same Wi-Fi router, or turn on Mobile Hotspot on one phone and connect the others to it.",
                                    fontSize = 13.sp,
                                    lineHeight = 19.sp,
                                    color = textSecondary
                                )
                                Text(
                                    text = "2. Host a Party",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = textPrimary
                                )
                                Text(
                                    text = "Tap 'Host a Play Party' to generate a 4-digit pairing code. Start playing any local or online song. Hosting auto-ends after 60 seconds if nobody joins.",
                                    fontSize = 13.sp,
                                    lineHeight = 19.sp,
                                    color = textSecondary
                                )
                                Text(
                                    text = "3. Join from Guest Phones",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = textPrimary
                                )
                                Text(
                                    text = "Open Settings -> Play Party on guest phones. Tap the discovered room (or tap the Refresh icon / Manual Connect) and enter the host's 4-digit code.",
                                    fontSize = 13.sp,
                                    lineHeight = 19.sp,
                                    color = textSecondary
                                )
                                Text(
                                    text = "4. Sync & Controls",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = textPrimary
                                )
                                Text(
                                    text = "The Host controls play, pause, seek, queue, and optional Volume Sync (off by default). Guest playback controls stay locked while connected; tapping another song lets you disconnect.",
                                    fontSize = 13.sp,
                                    lineHeight = 19.sp,
                                    color = textSecondary
                                )
                                Text(
                                    text = "5. Online Songs & Extensions",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = textPrimary
                                )
                                Text(
                                    text = "Local songs stream automatically from Host to Guests with zero internet. For online tracks, install the JKM Extension on guest phones too (Host gets a warning if a guest doesn't have it).",
                                    fontSize = 13.sp,
                                    lineHeight = 19.sp,
                                    color = textSecondary
                                )
                            }
                            Spacer(Modifier.height(14.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                TextButton(onClick = { showPlayPartyHelpDialog = false }) {
                                    Text("Got it", color = MusicRed, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                                }
                            }
                        }
                    }
                }
            }
            if (showClearCacheConfirm) {
                AlertDialog(
                    onDismissRequest = { showClearCacheConfirm = false },
                    title = { Text("Clear temporary storage?") },
                    text = { Text("This removes cached artwork, lyrics and thumbnails. Your music files, offline liked online songs, and settings stay safe.") },
                    confirmButton = {
                        TextButton(onClick = {
                            showClearCacheConfirm = false
                            settingsScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                val freedBytes = clearAppTemporaryStorage(context, prefsManager, includeLyrics = true)
                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                    val mb = freedBytes / (1024.0 * 1024.0)
                                    val msg = if (mb >= 0.1) {
                                        String.format(java.util.Locale.US, "Cleared %.1f MB of temporary storage", mb)
                                    } else {
                                        "Temporary storage cleared"
                                    }
                                    AppToast.show(msg)
                                }
                            }
                        }) { Text("Clear", color = MusicRed) }
                    },
                    dismissButton = {
                        TextButton(onClick = { showClearCacheConfirm = false }) { Text("Cancel", color = textSecondary) }
                    }
                )
            }
            if (showClearOnlineLikedCacheConfirm) {
                AlertDialog(
                    onDismissRequest = { showClearOnlineLikedCacheConfirm = false },
                    title = { Text("Clear online liked cache?") },
                    text = {
                        val mb = onlineLikedCacheStats.totalBytes / (1024.0 * 1024.0)
                        val detail = if (onlineLikedCacheStats.trackCount > 0) {
                            String.format(
                                java.util.Locale.US,
                                "This removes %d cached offline online song%s (%.1f MB). Your Liked Music list stays untouched and can re-cache when online.",
                                onlineLikedCacheStats.trackCount,
                                if (onlineLikedCacheStats.trackCount == 1) "" else "s",
                                mb
                            )
                        } else {
                            "No liked online songs are currently cached offline."
                        }
                        Text(detail)
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            showClearOnlineLikedCacheConfirm = false
                            settingsScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                val freedBytes = com.jk.mediaplayer.data.OnlineLikedCacheManager.clearAllCache(context)
                                val updatedStats = com.jk.mediaplayer.data.OnlineLikedCacheManager.getCacheStats(context)
                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                    onlineLikedCacheStats = updatedStats
                                    val mb = freedBytes / (1024.0 * 1024.0)
                                    val msg = if (mb >= 0.1) {
                                        String.format(java.util.Locale.US, "Cleared %.1f MB of online liked cache", mb)
                                    } else {
                                        "Online liked cache cleared"
                                    }
                                    AppToast.show(msg)
                                }
                            }
                        }) { Text("Clear", color = MusicRed) }
                    },
                    dismissButton = {
                        TextButton(onClick = { showClearOnlineLikedCacheConfirm = false }) { Text("Cancel", color = textSecondary) }
                    }
                )
            }
        }
    }

    var lastBlacklistSubScreen by remember { mutableStateOf<String?>(null) }
    if (activeBlacklistSubScreen != null) {
        lastBlacklistSubScreen = activeBlacklistSubScreen
    }

    androidx.compose.animation.AnimatedVisibility(
        visible = activeBlacklistSubScreen != null,
        enter = com.jk.mediaplayer.ui.common.PageTransitions.overlayDrillEnter(),
        exit = com.jk.mediaplayer.ui.common.PageTransitions.overlayDrillExit()
    ) {
        if (lastBlacklistSubScreen == "FOLDERS") {
        val folderCandidates = remember(tracks) {
            tracks.groupBy { it.folderPath.ifBlank { try { java.io.File(it.path).parent ?: "" } catch (_: Exception) { "" } } }
                .filter { it.key.isNotBlank() }
                .map { (fPath, fTracks) ->
                    val fName = fTracks.firstOrNull()?.folderName?.ifBlank { try { java.io.File(fPath).name } catch (_: Exception) { "Music" } } ?: "Music"
                    BlacklistCandidateItem(
                        id = fPath,
                        title = fName,
                        subtitle = "${fTracks.size} tracks \\u2022 $fPath",
                        path = fPath,
                        isFolder = true
                    )
                }.sortedBy { it.title.lowercase() }
        }
        BlacklistManagerScreen(
            title = "Blacklisted Folders",
            isFolderMode = true,
            isVideoMode = false,
            accentColor = MusicRed,
            blacklistedPaths = musicBlacklistedFolders,
            candidates = folderCandidates,
            onAddPaths = { paths ->
                prefsManager.addMusicBlacklistedFolders(paths)
                MediaScanner.cachedMusic = null
                onRescanLibrary()
                AppToast.show("Added ${paths.size} folder(s) to blacklist")
            },
            onRemovePath = { path ->
                prefsManager.removeMusicBlacklistedFolder(path)
                MediaScanner.cachedMusic = null
                onRescanLibrary()
                AppToast.show("Restored folder to library")
            },
            onClearAll = {
                prefsManager.clearMusicBlacklistedFolders()
                MediaScanner.cachedMusic = null
                onRescanLibrary()
                AppToast.show("Restored all folders to library")
            },
            onBack = { activeBlacklistSubScreen = null }
        )
        } else if (lastBlacklistSubScreen == "FILES") {
        val fileCandidates = remember(tracks) {
            tracks.map { track ->
                BlacklistCandidateItem(
                    id = track.path,
                    title = track.title,
                    subtitle = "${track.artist} \\u2022 ${track.path}",
                    path = track.path,
                    isFolder = false,
                    isVideo = false,
                    albumArtUri = track.albumArtUri
                )
            }.sortedBy { it.title.lowercase() }
        }
        BlacklistManagerScreen(
            title = "Blacklisted Files",
            isFolderMode = false,
            isVideoMode = false,
            accentColor = MusicRed,
            blacklistedPaths = musicBlacklistedFiles,
            candidates = fileCandidates,
            onAddPaths = { paths ->
                prefsManager.addMusicBlacklistedFiles(paths)
                MediaScanner.cachedMusic = null
                onRescanLibrary()
                AppToast.show("Added ${paths.size} song(s) to blacklist")
            },
            onRemovePath = { path ->
                prefsManager.removeMusicBlacklistedFile(path)
                MediaScanner.cachedMusic = null
                onRescanLibrary()
                AppToast.show("Restored song to library")
            },
            onClearAll = {
                prefsManager.clearMusicBlacklistedFiles()
                MediaScanner.cachedMusic = null
                onRescanLibrary()
                AppToast.show("Restored all songs to library")
            },
            onBack = { activeBlacklistSubScreen = null }
        )
        }
    }
}

@Composable
private fun MusicExtensionsPageContent(
    prefsManager: PreferencesManager,
    isDark: Boolean,
    cardBg: Color,
    cardBorder: Color,
    textPrimary: Color,
    textSecondary: Color
) {
    val context = LocalContext.current
    val isOnline by com.jk.mediaplayer.util.rememberIsOnline()
    var extensions by remember {
        mutableStateOf(com.jk.mediaplayer.extensions.MusicExtensionManager.discoverExtensions(context))
    }
    var updateMap by remember {
        mutableStateOf<Map<String, com.jk.mediaplayer.extensions.MusicExtensionManager.ExtensionUpdateInfo>>(emptyMap())
    }
    var isCheckingUpdates by remember { mutableStateOf(false) }
    var hasCheckedUpdates by remember { mutableStateOf(false) }
    var checkNonce by remember { mutableIntStateOf(0) }

    LaunchedEffect(extensions, isOnline, checkNonce) {
        if (extensions.isEmpty() || !isOnline) {
            isCheckingUpdates = false
            return@LaunchedEffect
        }
        isCheckingUpdates = true
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val found = mutableMapOf<String, com.jk.mediaplayer.extensions.MusicExtensionManager.ExtensionUpdateInfo>()
        for (ext in extensions) {
            val info = com.jk.mediaplayer.extensions.MusicExtensionManager.checkForExtensionUpdate(context, ext)
            if (info != null) {
                found[ext.packageName] = info
            }
        }
        val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
        val minDisplayMs = if (checkNonce > 0) 2_000L else 700L
        if (elapsed < minDisplayMs) {
            kotlinx.coroutines.delay(minDisplayMs - elapsed)
        }
        updateMap = found
        hasCheckedUpdates = true
        isCheckingUpdates = false
        if (checkNonce > 0) {
            if (found.isEmpty()) {
                AppToast.show("All extensions are up to date")
            } else {
                AppToast.show("${found.size} extension update(s) available")
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "INSTALLED (${extensions.size})",
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = MusicRed,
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
                        extensions = com.jk.mediaplayer.extensions.MusicExtensionManager.discoverExtensions(context)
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
                            color = MusicRed,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(13.dp)
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Check updates",
                            tint = MusicRed,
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

        if (extensions.isEmpty()) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = cardBg,
                border = BorderStroke(1.dp, cardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        imageVector = Icons.Default.Extension,
                        contentDescription = null,
                        tint = MusicRed,
                        modifier = Modifier.size(40.dp)
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = "No Extensions Installed",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = textPrimary
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Install a compatible JK Music extension APK to search and play external audio sources inside JK Music.",
                        fontSize = 13.sp,
                        color = textSecondary,
                        lineHeight = 19.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }
        } else {
            extensions.forEach { ext ->
                val availableUpdate = updateMap[ext.packageName]
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = cardBg,
                    border = BorderStroke(
                        1.dp,
                        if (availableUpdate != null) MusicRed.copy(alpha = 0.45f) else cardBorder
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
                                    .background(MusicRed.copy(alpha = 0.14f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Extension,
                                    contentDescription = null,
                                    tint = MusicRed,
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
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                )
                                if (ext.description.isNotBlank()) {
                                    Text(
                                        text = ext.description,
                                        fontSize = 12.5.sp,
                                        color = textSecondary,
                                        maxLines = 2,
                                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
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
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Switch(
                                checked = ext.enabled,
                                onCheckedChange = { checked ->
                                    prefsManager.setExtensionEnabled(ext.packageName, checked)
                                    com.jk.mediaplayer.data.AppUpdateChecker.syncExtensionUpdateVisibility(context)
                                    extensions = com.jk.mediaplayer.extensions.MusicExtensionManager.discoverExtensions(context)
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.White,
                                    checkedTrackColor = MusicRed,
                                    uncheckedThumbColor = if (isDark) Color(0xFFB0B3C0) else Color.White,
                                    uncheckedTrackColor = if (isDark) Color(0xFF2B2D3A) else Color(0xFFD5D9E2)
                                )
                            )
                        }

                        if (availableUpdate != null) {
                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 12.dp),
                                color = cardBorder
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Update available • ${availableUpdate.latestVersion}",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = MusicRed
                                    )
                                    if (availableUpdate.changelog.isNotBlank()) {
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            text = availableUpdate.changelog,
                                            fontSize = 11.5.sp,
                                            color = textSecondary,
                                            maxLines = 2,
                                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                Spacer(Modifier.width(10.dp))
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MusicRed,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable {
                                            try {
                                                val intent = android.content.Intent(
                                                    android.content.Intent.ACTION_VIEW,
                                                    android.net.Uri.parse(availableUpdate.apkUrl)
                                                ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                                context.startActivity(intent)
                                            } catch (_: Exception) {
                                                AppToast.show("No browser found to open download link")
                                            }
                                        }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Download,
                                            contentDescription = "Download update",
                                            tint = Color.White,
                                            modifier = Modifier.size(15.dp)
                                        )
                                        Text(
                                            text = "Download",
                                            fontSize = 12.5.sp,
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
}


@Composable
private fun SettingsGroup(
    background: Color,
    border: Color,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = background,
        border = BorderStroke(1.dp, border),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp), content = content)
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    textPrimary: Color,
    textSecondary: Color,
    isDark: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = textPrimary)
            Text(subtitle, fontSize = 13.sp, color = textSecondary)
        }
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = MusicRed,
                uncheckedThumbColor = textSecondary,
                uncheckedTrackColor = if (isDark) Color(0xFF2A2D3A) else Color(0xFFE2E4EB)
            )
        )
    }
}

@Composable
private fun SettingsNavigationRow(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    isDark: Boolean,
    textPrimary: Color,
    textSecondary: Color,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            shape = CircleShape,
            color = if (isDark) Color(0xFF222432) else Color(0xFFF0F2F6),
            modifier = Modifier.size(40.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = null, tint = MusicRed, modifier = Modifier.size(20.dp))
            }
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = textPrimary)
            Text(subtitle, fontSize = 13.sp, color = textSecondary)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = textSecondary)
    }
}

@Composable
private fun SettingsQuickAction(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    isDark: Boolean,
    cardBg: Color,
    cardBorder: Color,
    textPrimary: Color,
    textSecondary: Color,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = cardBg,
        border = BorderStroke(1.dp, cardBorder),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
    ) {
        Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = CircleShape, color = MusicRed.copy(alpha = 0.15f), modifier = Modifier.size(40.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(icon, contentDescription = null, tint = MusicRed, modifier = Modifier.size(20.dp))
                }
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = textPrimary)
                Text(subtitle, fontSize = 13.sp, color = textSecondary)
            }
        }
    }
}

@Composable
private fun PlayPartySettingsPageContent(
    prefsManager: PreferencesManager,
    isDark: Boolean,
    cardBg: Color,
    cardBorder: Color,
    textPrimary: Color,
    textSecondary: Color
) {
    val context = LocalContext.current
    val isVolumeSyncEnabled by com.jk.mediaplayer.party.PlayPartyManager.isVolumeSyncEnabled.collectAsState()
    val volumeSyncContext = androidx.compose.ui.platform.LocalContext.current
    androidx.compose.runtime.LaunchedEffect(Unit) {
        com.jk.mediaplayer.party.PlayPartyManager.restoreVolumeSyncPref(volumeSyncContext)
    }
    val partyState by com.jk.mediaplayer.party.PlayPartyManager.partyState.collectAsState()
    val discoveredRooms by com.jk.mediaplayer.party.PlayPartyManager.discoveredRooms.collectAsState()

    var displayName by remember { mutableStateOf(prefsManager.getPlayPartyName()) }
    var showNameDialog by remember { mutableStateOf(false) }
    var nameInput by remember { mutableStateOf(displayName) }
    var pendingAfterName by remember { mutableStateOf<(() -> Unit)?>(null) }

    var selectedRoomForJoin by remember { mutableStateOf<com.jk.mediaplayer.party.DiscoveredRoom?>(null) }
    var pairingCodeInput by remember { mutableStateOf("") }
    var isJoining by remember { mutableStateOf(false) }
    var versionMismatchPrompt by remember {
        mutableStateOf<Pair<com.jk.mediaplayer.party.VersionMismatchInfo, () -> Unit>?>(null)
    }

    var scanNonce by remember { mutableIntStateOf(1) }
    var isScanningRooms by remember { mutableStateOf(false) }

    var showManualJoin by remember { mutableStateOf(false) }
    var manualIpInput by remember { mutableStateOf("") }
    var manualPortInput by remember { mutableStateOf("") }
    var manualCodeInput by remember { mutableStateOf("") }

    LaunchedEffect(scanNonce, partyState.role) {
        if (partyState.role != com.jk.mediaplayer.party.PartyRole.NONE) {
            isScanningRooms = false
            return@LaunchedEffect
        }
        isScanningRooms = true
        com.jk.mediaplayer.party.PlayPartyManager.startRoomDiscovery(context)
        try {
            kotlinx.coroutines.delay(5_000L)
        } finally {
            com.jk.mediaplayer.party.PlayPartyManager.stopRoomDiscovery()
            isScanningRooms = false
        }
    }

    fun requireNameThen(action: () -> Unit) {
        val current = prefsManager.getPlayPartyName()
        if (current.isBlank()) {
            nameInput = android.os.Build.MODEL?.takeIf { it.isNotBlank() } ?: ""
            pendingAfterName = action
            showNameDialog = true
        } else {
            displayName = current
            action()
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. User Display Name Card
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
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(MusicRed.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.Person, contentDescription = null, tint = MusicRed, modifier = Modifier.size(20.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text("Your Play Party Name", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = textPrimary)
                    Text(
                        text = displayName.ifBlank { "Not set yet" },
                        fontSize = 13.sp,
                        color = if (displayName.isBlank()) MusicRed else textSecondary
                    )
                }
                TextButton(
                    onClick = {
                        nameInput = displayName
                        pendingAfterName = null
                        showNameDialog = true
                    }
                ) {
                    Text(if (displayName.isBlank()) "Set Name" else "Change", color = MusicRed, fontWeight = FontWeight.Bold)
                }
            }
        }

        when (partyState.role) {
            com.jk.mediaplayer.party.PartyRole.HOST -> {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = cardBg,
                    border = BorderStroke(1.dp, MusicRed.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "HOSTING PLAY PARTY",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = MusicRed,
                            letterSpacing = 1.2.sp
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "${partyState.hostName}'s Party",
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            color = textPrimary
                        )
                        Spacer(Modifier.height(12.dp))
                        Text("4-Digit Pairing Code", fontSize = 12.sp, color = textSecondary)
                        Spacer(Modifier.height(4.dp))
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MusicRed.copy(alpha = 0.12f),
                            border = BorderStroke(1.dp, MusicRed.copy(alpha = 0.35f))
                        ) {
                            Text(
                                text = partyState.pairingCode,
                                fontSize = 30.sp,
                                fontWeight = FontWeight.ExtraBold,
                                letterSpacing = 6.sp,
                                color = MusicRed,
                                modifier = Modifier.padding(horizontal = 24.dp, vertical = 10.dp)
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "IP: ${partyState.hostIp}:${partyState.serverPort} • ${partyState.statusMessage}",
                            fontSize = 12.sp,
                            color = textSecondary,
                            textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(14.dp))
                        Button(
                            onClick = {
                                com.jk.mediaplayer.party.PlayPartyManager.stopParty()
                                AppToast.show("Play Party ended")
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = MusicRed),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text("End Party", color = Color.White, fontWeight = FontWeight.Bold)
                        }
                        HorizontalDivider(Modifier.padding(vertical = 12.dp), color = cardBorder)
                        SettingsToggleRow(
                            title = "Sync Volume with Guests",
                            subtitle = "Mirror your volume level on connected phones",
                            checked = isVolumeSyncEnabled,
                            textPrimary = textPrimary,
                            textSecondary = textSecondary,
                            isDark = isDark
                        ) { enabled ->
                            com.jk.mediaplayer.party.PlayPartyManager.setVolumeSyncEnabled(enabled)
                        }
                    }
                }

                if (partyState.guests.isNotEmpty()) {
                    Text(
                        text = "LISTENERS (${partyState.guests.size})",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = MusicRed,
                        letterSpacing = 1.sp,
                        modifier = Modifier.padding(start = 4.dp, top = 4.dp)
                    )
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = cardBg,
                        border = BorderStroke(1.dp, cardBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            partyState.guests.forEachIndexed { idx, guest ->
                                if (idx > 0) HorizontalDivider(Modifier.padding(vertical = 8.dp), color = cardBorder)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(guest.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = textPrimary)
                                        Text(
                                            text = if (guest.hasExtension) "Extension ready (Local + Online)" else "No extension (Local only)",
                                            fontSize = 11.5.sp,
                                            color = if (guest.hasExtension) textSecondary else MusicRed
                                        )
                                    }
                                    IconButton(onClick = { com.jk.mediaplayer.party.PlayPartyManager.kickGuest(guest.id) }) {
                                        Icon(Icons.Default.Close, contentDescription = "Remove", tint = textSecondary, modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            com.jk.mediaplayer.party.PartyRole.GUEST -> {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = cardBg,
                    border = BorderStroke(1.dp, MusicRed.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "CONNECTED TO PARTY",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = MusicRed,
                            letterSpacing = 1.2.sp
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "${partyState.hostName}'s Play Party",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = textPrimary
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(partyState.statusMessage, fontSize = 12.5.sp, color = textSecondary)
                        Spacer(Modifier.height(14.dp))
                        Button(
                            onClick = {
                                com.jk.mediaplayer.party.PlayPartyManager.stopParty()
                                AppToast.show("Left Play Party")
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = MusicRed),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text("Leave Party", color = Color.White, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            com.jk.mediaplayer.party.PartyRole.NONE -> {
                // Host Button Card
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = cardBg,
                    border = BorderStroke(1.dp, cardBorder),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .clickable {
                            requireNameThen {
                                val ok = com.jk.mediaplayer.party.PlayPartyManager.startHosting(
                                    context,
                                    prefsManager.getPlayPartyName()
                                )
                                if (!ok) AppToast.show("Could not start Play Party server")
                            }
                        }
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MusicRed.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Default.Groups, contentDescription = null, tint = MusicRed, modifier = Modifier.size(22.dp))
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Host a Play Party", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = textPrimary)
                            Text("Generate a 4-digit code for friends on Wi-Fi or Hotspot", fontSize = 12.5.sp, color = textSecondary)
                        }
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = textSecondary)
                    }
                }

                // Available Rooms on Wi-Fi / Hotspot (5s auto-scan + manual Refresh button)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "AVAILABLE ROOMS (${discoveredRooms.size})",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = MusicRed,
                        letterSpacing = 1.sp,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = { if (!isScanningRooms) scanNonce++ },
                        modifier = Modifier.size(32.dp)
                    ) {
                        if (isScanningRooms) {
                            CircularProgressIndicator(
                                color = MusicRed,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(16.dp)
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "Scan for rooms",
                                tint = MusicRed,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }

                if (discoveredRooms.isEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = cardBg,
                        border = BorderStroke(1.dp, cardBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(Icons.Default.Wifi, contentDescription = null, tint = textSecondary, modifier = Modifier.size(28.dp))
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = if (isScanningRooms) "Searching for nearby rooms..." else "No active rooms found",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = textPrimary
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = if (isScanningRooms) {
                                    "Make sure both phones are on the same Wi-Fi or Hotspot."
                                } else {
                                    "Tap the refresh icon above to scan again for 5 seconds."
                                },
                                fontSize = 12.sp,
                                color = textSecondary,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                } else {
                    discoveredRooms.forEach { room ->
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = cardBg,
                            border = BorderStroke(1.dp, cardBorder),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .clickable {
                                    requireNameThen {
                                        pairingCodeInput = ""
                                        selectedRoomForJoin = room
                                    }
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(MusicRed.copy(alpha = 0.14f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(Icons.Default.Radio, contentDescription = null, tint = MusicRed, modifier = Modifier.size(20.dp))
                                }
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("${room.hostName}'s Party", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = textPrimary)
                                    Text("${room.ip} • ${room.listenerCount} listener(s)", fontSize = 12.sp, color = textSecondary)
                                }
                                Text("Join", color = MusicRed, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                // Manual IP + Code Fallback
                TextButton(
                    onClick = { showManualJoin = !showManualJoin },
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                ) {
                    Text(
                        text = if (showManualJoin) "Hide manual IP join" else "Room not showing? Join by IP & code",
                        color = textSecondary,
                        fontSize = 12.5.sp
                    )
                }

                if (showManualJoin) {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = cardBg,
                        border = BorderStroke(1.dp, cardBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        val dialogFieldColors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MusicRed,
                            unfocusedBorderColor = if (isDark) Color.White.copy(alpha = 0.28f) else Color(0xFFC8CDD6),
                            focusedLabelColor = MusicRed,
                            focusedTextColor = textPrimary,
                            unfocusedTextColor = textPrimary,
                            focusedContainerColor = if (isDark) Color(0xFF1A1B24) else Color(0xFFF3F4F6),
                            unfocusedContainerColor = if (isDark) Color(0xFF1A1B24) else Color(0xFFF3F4F6)
                        )
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = manualIpInput,
                                onValueChange = { manualIpInput = it },
                                label = { Text("Host IP (e.g. 192.168.43.1)") },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                colors = dialogFieldColors,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = manualPortInput,
                                    onValueChange = { manualPortInput = it.filter(Char::isDigit) },
                                    label = { Text("Port") },
                                    singleLine = true,
                                    shape = RoundedCornerShape(14.dp),
                                    colors = dialogFieldColors,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedTextField(
                                    value = manualCodeInput,
                                    onValueChange = { if (it.length <= 4) manualCodeInput = it.filter(Char::isDigit) },
                                    label = { Text("4-Digit Code") },
                                    singleLine = true,
                                    shape = RoundedCornerShape(14.dp),
                                    colors = dialogFieldColors,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            Button(
                                onClick = {
                                    val p = manualPortInput.toIntOrNull() ?: 0
                                    if (manualIpInput.isBlank() || p <= 0 || manualCodeInput.length != 4) {
                                        AppToast.show("Enter valid IP, port, and 4-digit code")
                                        return@Button
                                    }
                                    requireNameThen {
                                        fun attemptManualJoin(allowMismatch: Boolean) {
                                            isJoining = true
                                            com.jk.mediaplayer.party.PlayPartyManager.joinParty(
                                                context = context,
                                                roomIp = manualIpInput.trim(),
                                                roomPort = p,
                                                pairingCode = manualCodeInput,
                                                guestName = prefsManager.getPlayPartyName(),
                                                allowVersionMismatch = allowMismatch,
                                                onVersionMismatch = { mismatch ->
                                                    isJoining = false
                                                    versionMismatchPrompt = mismatch to { attemptManualJoin(true) }
                                                }
                                            ) { ok, msg ->
                                                isJoining = false
                                                AppToast.show(msg)
                                                if (ok) showManualJoin = false
                                            }
                                        }
                                        attemptManualJoin(false)
                                    }
                                },
                                enabled = !isJoining,
                                colors = ButtonDefaults.buttonColors(containerColor = MusicRed),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(if (isJoining) "Connecting..." else "Connect", color = Color.White)
                            }
                        }
                    }
                }
            }
        }
    }

    val dialogFieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = MusicRed,
        unfocusedBorderColor = if (isDark) Color.White.copy(alpha = 0.28f) else Color(0xFFC8CDD6),
        focusedTextColor = textPrimary,
        unfocusedTextColor = textPrimary,
        focusedContainerColor = if (isDark) Color(0xFF1A1B24) else Color(0xFFF3F4F6),
        unfocusedContainerColor = if (isDark) Color(0xFF1A1B24) else Color(0xFFF3F4F6)
    )

    // Display Name Prompt Dialog
    if (showNameDialog) {
        AlertDialog(
            onDismissRequest = {
                showNameDialog = false
                pendingAfterName = null
            },
            title = { Text("Play Party Name") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Enter your name so friends can see who is hosting or listening.", fontSize = 13.sp, color = textSecondary)
                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = { if (it.length <= 24) nameInput = it },
                        placeholder = { Text("Your name", color = textSecondary.copy(alpha = 0.7f)) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        colors = dialogFieldColors,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val cleaned = nameInput.trim()
                        if (cleaned.isBlank()) {
                            AppToast.show("Please enter a name")
                            return@TextButton
                        }
                        prefsManager.setPlayPartyName(cleaned)
                        displayName = cleaned
                        showNameDialog = false
                        val next = pendingAfterName
                        pendingAfterName = null
                        next?.invoke()
                    }
                ) { Text("Save", color = MusicRed, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = {
                    showNameDialog = false
                    pendingAfterName = null
                }) { Text("Cancel", color = textSecondary) }
            }
        )
    }

    // 4-Digit Pairing Code Dialog
    val roomToJoin = selectedRoomForJoin
    if (roomToJoin != null) {
        AlertDialog(
            onDismissRequest = { if (!isJoining) selectedRoomForJoin = null },
            title = { Text("Join ${roomToJoin.hostName}'s Party") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Enter the 4-digit pairing code shown on ${roomToJoin.hostName}'s screen.", fontSize = 13.sp, color = textSecondary)
                    OutlinedTextField(
                        value = pairingCodeInput,
                        onValueChange = { if (it.length <= 4) pairingCodeInput = it.filter(Char::isDigit) },
                        placeholder = { Text("4-digit code", color = textSecondary.copy(alpha = 0.7f)) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        colors = dialogFieldColors,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !isJoining && pairingCodeInput.length == 4,
                    onClick = {
                        fun attemptRoomJoin(allowMismatch: Boolean) {
                            isJoining = true
                            com.jk.mediaplayer.party.PlayPartyManager.joinParty(
                                context = context,
                                roomIp = roomToJoin.ip,
                                roomPort = roomToJoin.port,
                                pairingCode = pairingCodeInput,
                                guestName = prefsManager.getPlayPartyName(),
                                allowVersionMismatch = allowMismatch,
                                onVersionMismatch = { mismatch ->
                                    isJoining = false
                                    selectedRoomForJoin = null
                                    versionMismatchPrompt = mismatch to { attemptRoomJoin(true) }
                                }
                            ) { ok, msg ->
                                isJoining = false
                                AppToast.show(msg)
                                if (ok) selectedRoomForJoin = null
                            }
                        }
                        attemptRoomJoin(false)
                    }
                ) { Text(if (isJoining) "Joining..." else "Join", color = MusicRed, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(enabled = !isJoining, onClick = { selectedRoomForJoin = null }) {
                    Text("Cancel", color = textSecondary)
                }
            }
        )
    }

    // App Version Mismatch Warning Dialog
    versionMismatchPrompt?.let { (mismatch, onConfirmConnect) ->
        val comparisonText = when {
            mismatch.hostVersionCode > 0 && mismatch.hostVersionCode > mismatch.localVersionCode ->
                "Host (${mismatch.hostName}) is using a newer app version (v${mismatch.hostVersion}) than yours (v${mismatch.localVersion})."
            mismatch.hostVersionCode > 0 && mismatch.hostVersionCode < mismatch.localVersionCode ->
                "Host (${mismatch.hostName}) is using an older app version (v${mismatch.hostVersion}) than yours (v${mismatch.localVersion})."
            mismatch.hostVersion == "Older build" ->
                "Host (${mismatch.hostName}) is using an older build than yours (v${mismatch.localVersion})."
            else ->
                "Host (${mismatch.hostName}) is using a different app version (v${mismatch.hostVersion}) than yours (v${mismatch.localVersion})."
        }
        AlertDialog(
            onDismissRequest = { versionMismatchPrompt = null },
            title = { Text("App Version Mismatch", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    text = "$comparisonText Sync or playback issues may occur. Do you still want to connect?",
                    fontSize = 13.5.sp,
                    color = textSecondary,
                    lineHeight = 19.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        versionMismatchPrompt = null
                        onConfirmConnect()
                    }
                ) { Text("Yes", color = MusicRed, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { versionMismatchPrompt = null }) {
                    Text("No", color = textSecondary)
                }
            }
        )
    }
}

private fun directorySizeBytes(dir: java.io.File): Long {
    if (!dir.exists()) return 0L
    if (dir.isFile) return dir.length()
    var sum = 0L
    dir.listFiles()?.forEach { child ->
        sum += directorySizeBytes(child)
    }
    return sum
}

internal fun clearAppTemporaryStorage(
    context: android.content.Context,
    prefsManager: PreferencesManager,
    includeLyrics: Boolean
): Long {
    val appCtx = context.applicationContext
    var freedBytes = 0L
    try {
        appCtx.cacheDir.listFiles()?.forEach { child ->
            // Lyrics live in cache now, but stay behind their own "include lyrics" choice.
            if (child.name == "lyrics" && !includeLyrics) return@forEach
            freedBytes += directorySizeBytes(child)
            try { child.deleteRecursively() } catch (_: Exception) {}
        }
    } catch (_: Exception) {}
    if (includeLyrics) {
        try {
            val lyricsDir = java.io.File(appCtx.filesDir, "lyrics")
            freedBytes += directorySizeBytes(lyricsDir)
            if (lyricsDir.exists()) lyricsDir.deleteRecursively()
        } catch (_: Exception) {}
    }
    try {
        // Also clear any legacy filesDir artwork folders if still present
        listOf("album_art", "artist_images", "video_posters", "video_metadata").forEach { name ->
            val legacy = java.io.File(appCtx.filesDir, name)
            if (legacy.exists()) {
                freedBytes += directorySizeBytes(legacy)
                legacy.deleteRecursively()
            }
        }
    } catch (_: Exception) {}
    try {
        appCtx.getSharedPreferences("album_art_color_cache", android.content.Context.MODE_PRIVATE)
            .edit().clear().apply()
    } catch (_: Exception) {}
    try {
        coil.Coil.imageLoader(appCtx).memoryCache?.clear()
    } catch (_: Exception) {}
    prefsManager.clearMetadataCache()
    OnlineMetadataFetcher.clearMemoryCache()
    return freedBytes
}
