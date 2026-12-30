package com.jk.mediaplayer.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Bundle
import android.os.PowerManager
import com.jk.mediaplayer.data.MediaScanner
import com.jk.mediaplayer.data.PreferencesManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.widget.Toast
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import com.jk.mediaplayer.R
import com.jk.mediaplayer.model.AudioItem
import com.jk.mediaplayer.player.AudioSession
import com.jk.mediaplayer.player.LibVlcController
import com.jk.mediaplayer.ui.MainActivity
import com.jk.mediaplayer.ui.common.AppToast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class AudioPlayerService : Service() {

    private val binder = LocalBinder()
    private val prefsManager by lazy { PreferencesManager(this) }
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    var playerController: LibVlcController? = null
        private set



    private var wakeLock: PowerManager.WakeLock? = null

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JKMediaPlayer:AudioPlaybackWakeLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld != true) {
                wakeLock?.acquire(6 * 60 * 60 * 1000L) // 6 hours safety timeout
            }
        } catch (e: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (e: Exception) {
        }
    }

    private var mediaSession: MediaSessionCompat? = null
    private val notificationChannelId = "jk_audio_channel"
    private val notificationId = 1001

    private val _currentTrack = MutableStateFlow<AudioItem?>(null)
    val currentTrack: StateFlow<AudioItem?> = _currentTrack.asStateFlow()

    private val _isTrackLoading = MutableStateFlow(false)
    val isTrackLoading: StateFlow<Boolean> = _isTrackLoading.asStateFlow()

    // Debounced loading indicator so quick seeks (<600ms) and fast track starts (<500ms)
    // never flash/blink the play/pause spinner; it only appears on genuine stalls/loads.
    private var loadingSpinnerJob: kotlinx.coroutines.Job? = null
    private var isPendingLoading: Boolean = false

    private fun requestLoadingSpinner(delayMs: Long = 550L) {
        isPendingLoading = true
        if (_isTrackLoading.value || loadingSpinnerJob?.isActive == true) return
        loadingSpinnerJob = scope.launch(Dispatchers.Main) {
            delay(delayMs)
            if (isPendingLoading) {
                _isTrackLoading.value = true
                val playing = playerController?.isPlaying?.value == true
                updatePlaybackState(playing, buffering = true)
            }
        }
    }

    private fun clearLoadingSpinner() {
        isPendingLoading = false
        loadingSpinnerJob?.cancel()
        loadingSpinnerJob = null
        if (_isTrackLoading.value) {
            _isTrackLoading.value = false
        }
    }

    private var pendingFallbackUrl: String? = null
    private var pendingFallbackHeaders: Map<String, String> = emptyMap()
    private var retriedOnlineTrackId: Long = -1L
    private var prefetchNextJob: kotlinx.coroutines.Job? = null
    private var consecutiveAutoSkipCount: Int = 0
    private var allowAutoSkipOnLoadFailure: Boolean = false
    private var partyPrepareJob: Job? = null
    private var partyPlayAtJob: Job? = null
    private var partyWarmFallbackJob: Job? = null
    @Volatile private var activeGuestPrepareId: String = ""
    @Volatile private var activeGuestWarmPrepareId: String = ""
    @Volatile private var activeGuestTrackId: Long = 0L
    @Volatile private var lastGuestSyncSeekMs: Long = 0L
    // prepareId whose media this guest already started (play_at / join / late self-start).
    @Volatile private var guestStartedPrepareId: String = ""
    // Right after a scheduled start, host control msgs race the Playing event: ignore briefly.
    @Volatile private var guestStartGraceUntilMs: Long = 0L
    @Volatile private var partyWarmMuted: Boolean = false
    @Volatile private var hostFirstAudioDeferred: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    private fun restorePartyWarmVolume() {
        partyWarmFallbackJob?.cancel()
        partyWarmFallbackJob = null
        if (partyWarmMuted) {
            partyWarmMuted = false
            playerController?.setVolume(vlcVolume.value)
        }
    }
    private data class PreparedGuestMedia(
        val prepareId: String,
        val path: String,
        val uri: Uri,
        val headers: Map<String, String>,
        val positionMs: Long,
        val autoPlay: Boolean
    )
    @Volatile private var preparedGuestMedia: PreparedGuestMedia? = null
    @Volatile private var suppressNextHostVolumeBroadcast: Boolean = false
    private var volumeReceiverRegistered = false
    private val volumeChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "android.media.VOLUME_CHANGED_ACTION") {
                if (suppressNextHostVolumeBroadcast) {
                    suppressNextHostVolumeBroadcast = false
                    return
                }
                if (com.jk.mediaplayer.party.PlayPartyManager.partyState.value.role == com.jk.mediaplayer.party.PartyRole.HOST) {
                    com.jk.mediaplayer.party.PlayPartyManager.broadcastHostVolume(currentPartyVolumeState())
                }
            }
        }
    }

    private val _playlist = MutableStateFlow<List<AudioItem>>(emptyList())
    val playlist: StateFlow<List<AudioItem>> = _playlist.asStateFlow()

    private val _playbackSource = MutableStateFlow<String>("All Songs")
    val playbackSource: StateFlow<String> = _playbackSource.asStateFlow()

    private val _favoriteTrackIds = MutableStateFlow<Set<String>>(emptySet())
    val favoriteTrackIds: StateFlow<Set<String>> = _favoriteTrackIds.asStateFlow()

    private var currentIndex = 0

    /** Shuffle "previous" needs real history, random previous is wrong. */
    private val playHistory = ArrayDeque<Int>()

    /** Tapping previous after this point restarts the current track. */
    private val previousRestartThresholdMs = 3000L
    private var currentArtBitmap: Bitmap? = null
    /** Last rendered notification state; identical states skip the rebuild and startForeground(). */
    private var lastNotificationKey: String? = null

    val repeatMode = MutableStateFlow(0) // 0 = Off, 1 = Repeat All, 2 = Repeat One
    val isShuffle = MutableStateFlow(false)
    val vlcVolume = MutableStateFlow(100)

    private val _playbackError = MutableStateFlow<String?>(null)
    val playbackError: StateFlow<String?> = _playbackError.asStateFlow()

    fun clearPlaybackError() {
        _playbackError.value = null
        playerController?.clearError()
    }

    inner class LocalBinder : Binder() {
        fun getService(): AudioPlayerService = this@AudioPlayerService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        instance = this
        playerController = LibVlcController(this, enableAudioSession = false).apply {
            onEndReached = {
                acquireWakeLock()
                scope.launch(Dispatchers.Main.immediate) {
                    onTrackEnded()
                }
            }
            onFirstAudioTick = {
                hostFirstAudioDeferred?.complete(Unit)
                val warmId = activeGuestWarmPrepareId
                if (warmId.isNotBlank()) {
                    activeGuestWarmPrepareId = ""
                    com.jk.mediaplayer.party.PlayPartyManager.notifyGuestWarm(warmId)
                }
            }
            onError = { msg ->
                scope.launch(Dispatchers.Main) {
                    if (pendingFallbackUrl.isNullOrBlank()) {
                        clearLoadingSpinner()
                        _playbackError.value = msg
                    }
                }
            }
        }
        createNotificationChannel()
        setupMediaSession()
        _favoriteTrackIds.value = prefsManager.getFavorites()
        registerBecomingNoisyReceiver()
        try {
            val volFilter = IntentFilter("android.media.VOLUME_CHANGED_ACTION")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(volumeChangedReceiver, volFilter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(volumeChangedReceiver, volFilter)
            }
            volumeReceiverRegistered = true
        } catch (_: Exception) {}
        com.jk.mediaplayer.party.PlayPartyManager.hostSeekSettlingProvider = { playerController?.isSeekSettling() == true }
        com.jk.mediaplayer.party.PlayPartyManager.hostSeekLatencyProvider = { playerController?.seekLatencyMs() ?: 100L }
        com.jk.mediaplayer.party.PlayPartyManager.attachServiceCallbacks(
            context = this,
            hostProvider = {
                Triple(
                    _currentTrack.value,
                    playerController?.isPlaying?.value == true,
                    playerController?.exactPositionMs() ?: 0L
                )
            },
            volumeProvider = { currentPartyVolumeState() },
            onPrepare = { prep -> handleGuestPrepare(prep) },
            onPlayAt = { playAt -> handleGuestPlayAt(playAt) },
            onSyncStart = { syncStart -> handleGuestSyncStart(syncStart) },
            onControl = { ctrl -> handleGuestControl(ctrl) },
            onVolume = { vol -> handleGuestVolume(vol) },
            onPartyClosedForGuest = { reason ->
                restorePartyWarmVolume()
                playerController?.setSpeed(1.0f)
                com.jk.mediaplayer.ui.common.AppToast.show(reason)
            }
        )

        scope.launch {
            playerController?.isPlaying?.collect { isPlaying ->
                if (isPlaying) {
                    if (playerController?.isBuffering?.value != true && extensionResolveJob?.isActive != true) {
                        clearLoadingSpinner()
                    }
                    acquireWakeLock()
                } else {
                    // Release the partial wake lock when paused so the device can enter deep sleep.
                    releaseWakeLock()
                }
                val loadingNow = !isPlaying && _isTrackLoading.value
                updatePlaybackState(isPlaying, buffering = loadingNow)
                _currentTrack.value?.let { trk ->
                    showNotification(trk, isPlaying, currentArtBitmap)
                    if (!partyWarmMuted) {
                        broadcastPartyControlIfHost(trk.id, isPlaying, playerController?.currentPositionMs() ?: 0L)
                    }
                }
            }
        }

        scope.launch {
            playerController?.isBuffering?.collect { isBuffering ->
                val curTrack = _currentTrack.value
                if (curTrack?.isRemoteTrack != true) return@collect
                val playing = playerController?.isPlaying?.value == true
                if (isBuffering) {
                    requestLoadingSpinner(delayMs = 600L)
                } else if (extensionResolveJob?.isActive != true) {
                    clearLoadingSpinner()
                    updatePlaybackState(playing, buffering = false)
                }
            }
        }

        scope.launch {
            var lastRemoteTime = -1L
            playerController?.currentTime?.collect { t ->
                val curTrack = _currentTrack.value
                if (curTrack?.isRemoteTrack != true) {
                    lastRemoteTime = -1L
                    return@collect
                }
                // Once time actually advances after a seek/start while playing, clear any pending/visible spinner.
                if ((isPendingLoading || _isTrackLoading.value) &&
                    extensionResolveJob?.isActive != true &&
                    playerController?.isPlaying?.value == true &&
                    playerController?.isBuffering?.value != true &&
                    t > 0L && lastRemoteTime >= 0L && t != lastRemoteTime
                ) {
                    consecutiveAutoSkipCount = 0
                    clearLoadingSpinner()
                    updatePlaybackState(true, t, buffering = false)
                }
                lastRemoteTime = t
            }
        }

        scope.launch {
            playerController?.encounteredError?.collect { err ->
                if (err != null) {
                    val fallback = pendingFallbackUrl
                    val curTrack = _currentTrack.value
                    if (!fallback.isNullOrBlank()) {
                        val fbHeaders = pendingFallbackHeaders
                        pendingFallbackUrl = null
                        pendingFallbackHeaders = emptyMap()
                        requestLoadingSpinner(delayMs = 500L)
                        val proxiedFallback = com.jk.mediaplayer.util.OnlineStreamProxy.wrapIfEligible(
                            fallback,
                            fbHeaders
                        )
                        loadedMediaTrackId = curTrack?.id ?: -1L
                        playerController?.playMedia(proxiedFallback, Uri.parse(proxiedFallback), 0L, null, null, fbHeaders, audioOnly = true)
                    } else if (
                        curTrack != null &&
                        com.jk.mediaplayer.extensions.MusicExtensionManager.isExtensionPath(curTrack.path) &&
                        !(com.jk.mediaplayer.party.PlayPartyManager.partyState.value.role == com.jk.mediaplayer.party.PartyRole.GUEST) &&
                        retriedOnlineTrackId != curTrack.id &&
                        com.jk.mediaplayer.util.NetworkMonitor.isOnlineNow(this@AudioPlayerService)
                    ) {
                        // One-time automatic fresh re-resolve on transient YouTube CDN / 403 / socket errors.
                        retriedOnlineTrackId = curTrack.id
                        loadedMediaTrackId = -1L
                        val resumePosMs = (playerController?.currentTime?.value ?: 0L).coerceAtLeast(0L)
                        requestLoadingSpinner(delayMs = 300L)
                        extensionResolveJob?.cancel()
                        extensionResolveJob = scope.launch(Dispatchers.IO) {
                            com.jk.mediaplayer.extensions.MusicExtensionManager.invalidateCachedStream(curTrack.path)
                            val refreshed = com.jk.mediaplayer.extensions.MusicExtensionManager.resolveStream(
                                this@AudioPlayerService,
                                curTrack.path,
                                forceRefresh = true
                            )
                            withContext(Dispatchers.Main) {
                                if (_currentTrack.value?.id != curTrack.id) return@withContext
                                if (refreshed != null) {
                                    val retryHeaders = buildMap {
                                        refreshed.userAgent?.let { put("User-Agent", it) }
                                    }
                                    pendingFallbackUrl = refreshed.fallbackUrl
                                    pendingFallbackHeaders = retryHeaders
                                    val proxiedRetry = com.jk.mediaplayer.util.OnlineStreamProxy.wrapIfEligible(
                                        refreshed.streamUrl,
                                        retryHeaders
                                    )
                                    loadedMediaTrackId = curTrack.id
                                    playerController?.playMedia(
                                        proxiedRetry,
                                        Uri.parse(proxiedRetry),
                                        resumePosMs,
                                        null,
                                        null,
                                        retryHeaders,
                                        audioOnly = true
                                    )
                                } else {
                                    clearLoadingSpinner()
                                    loadedMediaTrackId = -1L
                                    pendingSyncedTrackReload = true
                                    if (tryAutoSkipUnplayableTrack("Skipped unavailable online track")) {
                                        return@withContext
                                    }
                                    _playbackError.value = err
                                }
                            }
                        }
                    } else {
                        clearLoadingSpinner()
                        loadedMediaTrackId = -1L
                        pendingSyncedTrackReload = true
                        if (curTrack?.isRemoteTrack == true &&
                            tryAutoSkipUnplayableTrack("Skipped unavailable online track")
                        ) {
                            return@collect
                        }
                        _playbackError.value = err
                    }
                }
            }
        }

        scope.launch {
            playerController?.totalDuration?.collect { dur ->
                if (dur > 0L) {
                    val cur = _currentTrack.value
                    if (cur != null && cur.duration != dur) {
                        val updated = cur.copy(duration = dur)
                        _currentTrack.value = updated
                        updateTrackMetadataAndNotification(updated, playerController?.isPlaying?.value == true)
                    }
                }
            }
        }

        restoreLastSession()
        com.jk.mediaplayer.data.OnlineLikedCacheManager.scheduleIdleSync(this, initialDelayMs = 25_000L)

        // PlaybackState is a snapshot, so the QS / lock screen seek bar only stays accurate while
        // the service republishes the live position. One tick per second is enough for the system
        // controls and is cheap.
        scope.launch {
            var sessionSaveTicks = 0
            while (isActive) {
                if (playerController?.isPlaying?.value == true) {
                    val pos = playerController?.currentTime?.value ?: 0L
                    updatePlaybackState(true, pos)
                    sessionSaveTicks++
                    if (sessionSaveTicks >= 5) {
                        sessionSaveTicks = 0
                        persistCurrentPlaybackPosition(pos)
                    }
                }
                delay(1000L)
            }
        }
    }

    /**
     * Rebuilds the last queue from disk when the process was killed. Nothing starts playing: the
     * mini player simply reappears on the previous track, paused, until the user hits play.
     * Online extension tracks (`jkext://`) are restored whenever their owning extension is enabled.
     */
    private fun restoreLastSession() {
        scope.launch(Dispatchers.IO) {
            if (_currentTrack.value != null) return@launch
            val session = prefsManager.getPlaybackSession() ?: return@launch
            val library = MediaScanner.cachedMusic ?: MediaScanner.scanMusic(this@AudioPlayerService)
            val enabledAuthorities = com.jk.mediaplayer.extensions.MusicExtensionManager
                .getEnabledExtensions(this@AudioPlayerService)
                .mapTo(HashSet()) { it.authority }
            val byId = HashMap<Long, AudioItem>(library.size + session.remoteTracks.size)
            for (item in library) {
                byId[item.id] = item
            }
            for ((id, remote) in session.remoteTracks) {
                val authority = com.jk.mediaplayer.extensions.MusicExtensionManager
                    .parseExtensionPath(remote.path)?.first
                if (authority != null && authority in enabledAuthorities) {
                    byId[id] = remote
                }
            }
            val restoredQueue = session.playlistIds.mapNotNull { byId[it] }
            val track = byId[session.trackId] ?: restoredQueue.firstOrNull() ?: return@launch
            val queue = if (restoredQueue.any { it.id == track.id }) restoredQueue else listOf(track)
            val resumePos = session.positionMs.coerceAtLeast(0L).let { pos ->
                if (track.duration > 0L && pos >= track.duration - 5_000L) 0L else pos
            }
            withContext(Dispatchers.Main) {
                if (_currentTrack.value != null) return@withContext
                _playlist.value = queue
                currentIndex = queue.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
                if (session.source.isNotBlank()) _playbackSource.value = session.source
                _currentTrack.value = track
                pendingResumePositionMs = resumePos
                pendingSyncedTrackReload = true
                playerController?.setRestoredProgress(resumePos, track.duration)
                updatePlaybackState(false, customPosition = resumePos)
                showNotification(track, false)
            }
        }
    }

    /**
     * Live two-way sync from JK Media Server Web UI: updates the phone's Now Playing track
     * and queue in paused state whenever the phone isn't actively playing locally, so Desktop
     * and Mobile stay in sync without double-playing audio on both speakers.
     */
    @Volatile private var pendingSyncedTrackReload = false
    @Volatile private var pendingResumePositionMs: Long = 0L
    @Volatile private var loadedMediaTrackId: Long = -1L

    private fun needsTrackReload(): Boolean {
        val cur = _currentTrack.value ?: return false
        return pendingSyncedTrackReload ||
            playerController?.mediaPlayer?.media == null ||
            loadedMediaTrackId != cur.id
    }

    private fun applyExternalSyncedSession() {
        scope.launch(Dispatchers.IO) {
            val session = prefsManager.getPlaybackSession() ?: return@launch
            val library = MediaScanner.cachedMusic ?: MediaScanner.scanMusic(this@AudioPlayerService)
            val enabledAuthorities = com.jk.mediaplayer.extensions.MusicExtensionManager
                .getEnabledExtensions(this@AudioPlayerService)
                .mapTo(HashSet()) { it.authority }
            val byId = HashMap<Long, AudioItem>(library.size + session.remoteTracks.size)
            for (item in library) byId[item.id] = item
            for ((id, remote) in session.remoteTracks) {
                val authority = com.jk.mediaplayer.extensions.MusicExtensionManager
                    .parseExtensionPath(remote.path)?.first
                if (authority != null && authority in enabledAuthorities) {
                    byId[id] = remote
                }
            }
            val restoredQueue = session.playlistIds.mapNotNull { byId[it] }
            val track = byId[session.trackId] ?: restoredQueue.firstOrNull() ?: return@launch
            val queue = if (restoredQueue.any { it.id == track.id }) restoredQueue else listOf(track)
            val resumePos = session.positionMs.coerceAtLeast(0L).let { pos ->
                if (track.duration > 0L && pos >= track.duration - 5_000L) 0L else pos
            }
            withContext(Dispatchers.Main) {
                if (playerController?.isPlaying?.value == true) return@withContext
                val sameTrackAndQueue =
                    _currentTrack.value?.id == track.id && _playlist.value.size == queue.size
                if (sameTrackAndQueue) {
                    val curDisplayed = playerController?.currentTime?.value ?: 0L
                    if (kotlin.math.abs(curDisplayed - resumePos) < 1_500L && !pendingSyncedTrackReload) {
                        return@withContext
                    }
                    pendingResumePositionMs = resumePos
                    if (!pendingSyncedTrackReload && playerController?.mediaPlayer?.media != null) {
                        playerController?.seekTo(resumePos)
                    } else {
                        playerController?.setRestoredProgress(resumePos, track.duration)
                    }
                    updatePlaybackState(false, customPosition = resumePos)
                    return@withContext
                }
                // Cancel any in-flight resolve and detach stale media so pressing Play always loads
                // the newly synced track instead of resuming a previous offline/online track.
                extensionResolveJob?.cancel()
                extensionResolveJob = null
                resumeOnFocusGain = false
                playerController?.clearLoadedMedia()
                _playlist.value = queue
                currentIndex = queue.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
                if (session.source.isNotBlank()) _playbackSource.value = session.source
                _currentTrack.value = track
                pendingResumePositionMs = resumePos
                pendingSyncedTrackReload = true
                playerController?.setRestoredProgress(resumePos, track.duration)
                updatePlaybackState(false, customPosition = resumePos)
                updateTrackMetadataAndNotification(track, false)
            }
        }
    }

    private fun persistCurrentPlaybackSession(positionMs: Long = 0L) {
        val track = _currentTrack.value ?: return
        if (track.isExternalPlayback || track.folderName == "Network Streams") return
        val tracks = _playlist.value
        if (tracks.isEmpty()) return
        val remoteTracks = tracks.filter {
            com.jk.mediaplayer.extensions.MusicExtensionManager.isExtensionPath(it.path)
        }
        prefsManager.savePlaybackSession(
            trackId = track.id,
            playlistIds = tracks.map { it.id },
            index = currentIndex,
            source = _playbackSource.value,
            remoteTracks = remoteTracks,
            positionMs = positionMs
        )
    }

    private fun persistCurrentPlaybackPosition(explicitPosMs: Long? = null) {
        val track = _currentTrack.value ?: return
        if (track.isExternalPlayback || track.folderName == "Network Streams") return
        val pos = (explicitPosMs ?: playerController?.currentTime?.value ?: 0L).coerceAtLeast(0L)
        val dur = (playerController?.totalDuration?.value ?: track.duration).coerceAtLeast(0L)
        prefsManager.savePlaybackPosition(track.id, pos, dur)
    }

    private fun setupMediaSession() {
        mediaSession = MediaSessionCompat(this, "JKMediaSession").apply {
            // Required for headset/Bluetooth buttons and for OEM media surfaces that only bind
            // sessions advertising media button handling.
            @Suppress("DEPRECATION")
            setFlags(
                MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS
            )
            try {
                val mediaButtonIntent = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
                    setClass(this@AudioPlayerService, androidx.media.session.MediaButtonReceiver::class.java)
                }
                setMediaButtonReceiver(
                    PendingIntent.getBroadcast(
                        this@AudioPlayerService,
                        0,
                        mediaButtonIntent,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                )
            } catch (_: Exception) {
            }
            // System media UIs (QS, lock screen, OEM islands) open the full player on tap.
            setSessionActivity(
                PendingIntent.getActivity(
                    this@AudioPlayerService,
                    202,
                    Intent(this@AudioPlayerService, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                        putExtra(EXTRA_OPEN_NOW_PLAYING, true)
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    if (playerController?.isPlaying?.value == true) return
                    resumeOnFocusGain = false
                    if (needsTrackReload()) {
                        val resumePos = pendingResumePositionMs.coerceAtLeast(0L)
                        pendingSyncedTrackReload = false
                        pendingResumePositionMs = 0L
                        playCurrent(startPositionMs = resumePos)
                        return
                    }
                    lastPlayStartTime = System.currentTimeMillis()
                    requestAudioFocus()
                    playerController?.play()
                }

                override fun onPause() {
                    resumeOnFocusGain = false
                    persistCurrentPlaybackPosition()
                    playerController?.pause()
                }

                override fun onSkipToNext() {
                    playNext()
                }

                override fun onSkipToPrevious() {
                    playPrevious()
                }

                override fun onSeekTo(pos: Long) {
                    if (needsTrackReload()) {
                        pendingResumePositionMs = pos.coerceAtLeast(0L)
                        playerController?.setRestoredProgress(pendingResumePositionMs)
                        updatePlaybackState(false, pendingResumePositionMs)
                        persistCurrentPlaybackPosition(pendingResumePositionMs)
                        return
                    }
                    playerController?.seekTo(pos)
                    updatePlaybackState(playerController?.isPlaying?.value == true, pos)
                    persistCurrentPlaybackPosition(pos)
                }

                override fun onCustomAction(action: String?, extras: Bundle?) {
                    if (action == ACTION_LIKE) {
                        toggleLike()
                    }
                }
            })
            isActive = true
        }
    }

    private var audioManager: AudioManager? = null
    private var hasAudioFocus = false
    private var resumeOnFocusGain = false
    private var lastPlayStartTime = 0L
    private val STARTUP_FOCUS_GRACE_MS = 6_000L

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        val msSinceStart = System.currentTimeMillis() - lastPlayStartTime
        // Vendor ROMs and Bluetooth route changes send a transient loss or duck while the media
        // notification/artwork is rebuilt. Acting on it is heard as the song stopping and starting
        // again, so the whole startup window is left alone.
        val withinStartupGrace = msSinceStart < STARTUP_FOCUS_GRACE_MS
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                resumeOnFocusGain = false
                playerController?.pause()
                publishPausedByFocus()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (withinStartupGrace) {
                    return@OnAudioFocusChangeListener
                }
                hasAudioFocus = false
                val wasPlaying = playerController?.isPlaying?.value == true
                resumeOnFocusGain = wasPlaying
                playerController?.pause()
                if (wasPlaying) publishPausedByFocus()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // A duck is not a pause: keep the track running and only dip the level a little.
                if (withinStartupGrace) {
                    return@OnAudioFocusChangeListener
                }
                playerController?.rampVolume(70, 120L)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                if (!partyWarmMuted) {
                    playerController?.rampVolume(vlcVolume.value, 80L)
                }
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false
                    playerController?.play()
                }
            }
        }
    }

    /** Keeps QS and the notification in step when audio focus, not the user, paused playback. */
    private fun publishPausedByFocus() {
        updatePlaybackState(false)
        _currentTrack.value?.let { showNotification(it, false, currentArtBitmap) }
    }

    private var audioFocusRequest: android.media.AudioFocusRequest? = null

    private fun requestAudioFocus(): Boolean {
        if (hasAudioFocus) return true
        val am = audioManager ?: (getSystemService(Context.AUDIO_SERVICE) as AudioManager).also { audioManager = it }
        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // Build the request once: creating a new AudioFocusRequest for every resume makes
            // Android (and MIUI) renegotiate the audio route, which delayed the first sound.
            val focusRequest = audioFocusRequest ?: android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(audioFocusChangeListener)
                .build()
                .also { audioFocusRequest = it }
            am.requestAudioFocus(focusRequest)
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(
                audioFocusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            )
        }
        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return hasAudioFocus
    }

    private fun abandonAudioFocus() {
        hasAudioFocus = false
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            am.abandonAudioFocus(audioFocusChangeListener)
        }
    }

    fun playTrackList(tracks: List<AudioItem>, startIndex: Int = 0, source: String? = null) {
        if (tracks.isEmpty()) return
        consecutiveAutoSkipCount = 0
        allowAutoSkipOnLoadFailure = tracks.size > 1 && source != "Search"
        allowExtensionRadio = source.equals("Search", ignoreCase = true) || source.equals("Quick Picks", ignoreCase = true)
        extensionRelatedJob?.cancel()
        fetchedRelatedSeeds.clear()
        _playlist.value = tracks
        val partySnap = com.jk.mediaplayer.party.PlayPartyManager.partyState.value
        val partySourceLabel = if (partySnap.role != com.jk.mediaplayer.party.PartyRole.NONE && partySnap.hostName.isNotBlank()) {
            "${partySnap.hostName}'s Play Party"
        } else null
        if (!source.isNullOrBlank()) {
            _playbackSource.value = if (partySourceLabel != null && source == "Play Party") partySourceLabel else source
        } else {
            val first = tracks.firstOrNull()
            _playbackSource.value = partySourceLabel ?: when {
                first != null && first.folderName.isNotBlank() && !first.folderName.equals("Music", ignoreCase = true) -> first.folderName
                first != null && first.album.isNotBlank() && first.album != "Unknown Album" -> first.album
                else -> "All Songs"
            }
        }
        currentIndex = startIndex.coerceIn(0, tracks.size - 1)
        playCurrent()
    }

    fun updatePlaylistSilently(tracks: List<AudioItem>) {
        if (tracks.isEmpty()) return
        _playlist.value = tracks
    }

    fun playTrack(track: AudioItem) {
        consecutiveAutoSkipCount = 0
        allowAutoSkipOnLoadFailure = false
        val list = _playlist.value.toMutableList()
        val index = list.indexOfFirst { it.id == track.id }
        if (index != -1) {
            currentIndex = index
        } else {
            list.add(track)
            _playlist.value = list
            currentIndex = list.size - 1
        }
        playCurrent()
    }

    /**
     * Plays the queue entry at [index]. Index based so duplicated tracks in the queue
     * resolve to the exact row the user swiped to instead of the first id match.
     */
    fun playTrackAt(index: Int, track: AudioItem? = null) {
        consecutiveAutoSkipCount = 0
        allowAutoSkipOnLoadFailure = false
        val tracks = _playlist.value
        if (index in tracks.indices && (track == null || tracks[index].id == track.id)) {
            currentIndex = index
            playCurrent()
        } else if (track != null) {
            playTrack(track)
        }
    }

    fun playStream(url: String, username: String? = null, password: String? = null) {
        val trimmedUrl = url.trim()
        val streamUri = Uri.parse(trimmedUrl)
        val host = streamUri.host ?: "Online Stream"
        val rawTitle = streamUri.lastPathSegment?.substringBeforeLast('.') ?: host
        val isYouTube = com.jk.mediaplayer.extensions.MusicExtensionManager.isYouTubeUrl(trimmedUrl)
        val streamItem = AudioItem(
            id = System.currentTimeMillis(),
            title = if (isYouTube) "Loading YouTube Audio..." else if (rawTitle.isNotBlank()) rawTitle else "Live Audio Stream",
            artist = host,
            album = "Network Stream",
            duration = 0L,
            path = trimmedUrl,
            uri = streamUri,
            folderName = "Network Streams",
            isExternalPlayback = true
        )
        _playlist.value = listOf(streamItem)
        currentIndex = 0
        _currentTrack.value = streamItem
        _playbackError.value = null
        lastPlayStartTime = System.currentTimeMillis()
        resumeOnFocusGain = false
        extensionResolveJob?.cancel()
        extensionResolveJob = null
        playerController?.resetProgress()
        requestAudioFocus()

        if (isYouTube && com.jk.mediaplayer.extensions.MusicExtensionManager.getEnabledExtensions(this).isNotEmpty()) {
            playerController?.stop()
            clearLoadingSpinner()
            if (!com.jk.mediaplayer.util.NetworkMonitor.isOnlineNow(this)) {
                com.jk.mediaplayer.ui.common.AppToast.show("No internet — cannot play online link")
                updatePlaybackState(isPlaying = false, buffering = false)
                showNotification(streamItem, isPlaying = false, artBitmap = currentArtBitmap)
                return
            }
            requestLoadingSpinner(delayMs = 400L)
            updatePlaybackState(isPlaying = false, customPosition = 0L, buffering = false)
            updateTrackMetadataAndNotification(streamItem, isPlaying = false)
            extensionResolveJob = scope.launch(Dispatchers.IO) {
                val resolved = com.jk.mediaplayer.extensions.MusicExtensionManager.resolveYouTubeAudioUrl(
                    this@AudioPlayerService,
                    trimmedUrl
                )
                withContext(Dispatchers.Main) {
                    if (_currentTrack.value?.id != streamItem.id) return@withContext
                    clearLoadingSpinner()
                    if (resolved == null) {
                        val failedItem = streamItem.copy(title = "Could not load online stream")
                        _currentTrack.value = failedItem
                        _playlist.value = listOf(failedItem)
                        _playbackError.value = "Could not play this link — webpage or unsupported stream."
                        com.jk.mediaplayer.ui.common.AppToast.show("Could not resolve audio from this link")
                        updatePlaybackState(isPlaying = false, buffering = false)
                        showNotification(failedItem, isPlaying = false, artBitmap = currentArtBitmap)
                        return@withContext
                    }
                    val updatedItem = streamItem.copy(
                        title = resolved.title ?: streamItem.title.takeUnless { it == "Loading YouTube Audio..." } ?: "YouTube Audio",
                        artist = resolved.artist ?: streamItem.artist,
                        duration = if (resolved.durationMs > 0L) resolved.durationMs else streamItem.duration,
                        onlineArtUrl = resolved.artworkUrl ?: streamItem.onlineArtUrl
                    )
                    _currentTrack.value = updatedItem
                    _playlist.value = listOf(updatedItem)
                    val headers = buildMap {
                        resolved.userAgent?.let { put("User-Agent", it) }
                    }
                    updateTrackMetadataAndNotification(updatedItem, isPlaying = true)
                    val proxiedExtUrl = com.jk.mediaplayer.util.OnlineStreamProxy.wrapIfEligible(
                        resolved.streamUrl,
                        headers
                    )
                    loadedMediaTrackId = updatedItem.id
                    playerController?.playMedia(
                        proxiedExtUrl,
                        Uri.parse(proxiedExtUrl),
                        0L,
                        null,
                        null,
                        headers,
                        audioOnly = true
                    )
                }
            }
            return
        }

        loadedMediaTrackId = streamItem.id
        playerController?.playMedia(trimmedUrl, streamUri, 0L, username, password, audioOnly = true)
        updateTrackMetadataAndNotification(streamItem, isPlaying = true)
    }

    private var extensionResolveJob: kotlinx.coroutines.Job? = null
    private var extensionRelatedJob: kotlinx.coroutines.Job? = null
    private val fetchedRelatedSeeds = HashSet<String>()
    private var allowExtensionRadio: Boolean = false

    /**
     * Vendor-neutral radio/Up Next auto-queue for extension tracks: when a single extension track
     * starts playing or playback nears the end of an extension queue, asks the owning extension
     * for related tracks and appends unique items without interrupting current playback.
     */
    private fun maybePopulateExtensionRadioQueue(seedTrack: AudioItem) {
        if (!allowExtensionRadio) return
        if (!com.jk.mediaplayer.extensions.MusicExtensionManager.isExtensionPath(seedTrack.path)) return
        val currentList = _playlist.value
        val shouldFetch = currentList.size <= 1 || currentIndex >= currentList.lastIndex - 1
        if (!shouldFetch) return
        if (!fetchedRelatedSeeds.add(seedTrack.path)) return

        extensionRelatedJob?.cancel()
        extensionRelatedJob = scope.launch(Dispatchers.IO) {
            val related = com.jk.mediaplayer.extensions.MusicExtensionManager.fetchRelatedTracks(
                this@AudioPlayerService,
                seedTrack.path
            )
            if (related.isEmpty()) return@launch
            withContext(Dispatchers.Main) {
                val liveList = _playlist.value
                if (liveList.none { it.path == seedTrack.path }) return@withContext
                val existingPaths = liveList.mapTo(HashSet()) { it.path }
                val toAppend = related.filter { existingPaths.add(it.path) }
                if (toAppend.isNotEmpty()) {
                    _playlist.value = liveList + toAppend
                    persistCurrentPlaybackSession()
                }
            }
        }
    }

    /**
     * Automatically advances to the next track in the queue when an online track fails to load
     * or the device is offline. Uses an iterative O(N) scan when offline so large online queues
     * (1000+ tracks) never recurse or freeze, and caps consecutive online load failures.
     */
    private fun tryAutoSkipUnplayableTrack(toastMessage: String, offlineSkip: Boolean = false): Boolean {
        val tracks = _playlist.value
        if (!allowAutoSkipOnLoadFailure || tracks.size <= 1) {
            consecutiveAutoSkipCount = 0
            com.jk.mediaplayer.ui.common.AppToast.show(
                if (!allowAutoSkipOnLoadFailure) toastMessage.replace(" — skipping to next", "").replace(" — skipped online track", " — could not play online track")
                else toastMessage
            )
            return false
        }
        if (offlineSkip) {
            var nextLocalIndex = -1
            for (offset in 1 until tracks.size) {
                val idx = (currentIndex + offset) % tracks.size
                val candidatePath = tracks[idx].path
                if (!com.jk.mediaplayer.extensions.MusicExtensionManager.isExtensionPath(candidatePath) ||
                    com.jk.mediaplayer.data.OnlineLikedCacheManager.isCached(this, candidatePath)
                ) {
                    nextLocalIndex = idx
                    break
                }
            }
            consecutiveAutoSkipCount = 0
            if (nextLocalIndex == -1) {
                com.jk.mediaplayer.ui.common.AppToast.show("No internet — no offline or cached track available in queue")
                return false
            }
            com.jk.mediaplayer.ui.common.AppToast.show(toastMessage)
            currentIndex = nextLocalIndex
            playCurrent()
            return true
        }
        val maxConsecutiveSkips = (tracks.size - 1).coerceAtMost(20)
        if (consecutiveAutoSkipCount >= maxConsecutiveSkips) {
            consecutiveAutoSkipCount = 0
            com.jk.mediaplayer.ui.common.AppToast.show("No playable tracks available right now")
            return false
        }
        consecutiveAutoSkipCount++
        if (consecutiveAutoSkipCount == 1) {
            com.jk.mediaplayer.ui.common.AppToast.show(toastMessage)
        }
        currentIndex = (currentIndex + 1) % tracks.size
        playCurrent()
        return true
    }

    private fun scheduleNextOnlineTrackPrefetch() {
        if ((com.jk.mediaplayer.party.PlayPartyManager.partyState.value.role == com.jk.mediaplayer.party.PartyRole.GUEST)) return
        prefetchNextJob?.cancel()
        prefetchNextJob = scope.launch(Dispatchers.IO) {
            delay(2_500L)
            if (!com.jk.mediaplayer.util.NetworkMonitor.isOnlineNow(this@AudioPlayerService)) return@launch
            val tracks = _playlist.value
            val nextIdx = currentIndex + 1
            if (nextIdx !in tracks.indices) return@launch
            val nextTrack = tracks[nextIdx]
            if (!com.jk.mediaplayer.extensions.MusicExtensionManager.isExtensionPath(nextTrack.path)) return@launch
            // Skip prefetch if already cached offline as a Liked song
            if (com.jk.mediaplayer.data.OnlineLikedCacheManager.getCachedFile(this@AudioPlayerService, nextTrack.path) != null) {
                return@launch
            }
            com.jk.mediaplayer.extensions.MusicExtensionManager.prefetchStream(
                this@AudioPlayerService,
                nextTrack.path
            )
        }
    }

    private fun playCurrent(startPositionMs: Long = 0L) {
        acquireWakeLock()
        pendingSyncedTrackReload = false
        pendingResumePositionMs = 0L
        loadedMediaTrackId = -1L
        val cleanStartPos = startPositionMs.coerceAtLeast(0L)
        com.jk.mediaplayer.data.OnlineLikedCacheManager.onUserPlaybackStarted()
        val tracks = _playlist.value
        if (tracks.isEmpty() || currentIndex !in tracks.indices) return
        val track = tracks[currentIndex]
        _currentTrack.value = track
        _playbackError.value = null
        pendingFallbackUrl = null
        pendingFallbackHeaders = emptyMap()
        retriedOnlineTrackId = -1L
        prefetchNextJob?.cancel()
        prefetchNextJob = null
        lastPlayStartTime = System.currentTimeMillis()
        extensionResolveJob?.cancel()
        extensionResolveJob = null

        val isExtTrack = com.jk.mediaplayer.extensions.MusicExtensionManager.isExtensionPath(track.path)
        partyPrepareJob?.cancel()
        partyPrepareJob = null
        partyPlayAtJob?.cancel()
        partyPlayAtJob = null
        hostFirstAudioDeferred?.cancel()
        hostFirstAudioDeferred = null
        restorePartyWarmVolume()
        playerController?.setSpeed(1.0f)
        if (!isExtTrack) {
            consecutiveAutoSkipCount = 0
            clearLoadingSpinner()
            prefsManager.recordTrackPlayed(track.id)
        }
        persistCurrentPlaybackSession(cleanStartPos)
        // This explicit track start supersedes any pending focus-gain resume from old media.
        resumeOnFocusGain = false
        // Clear the previous track's position so the UI never shows a stale time/progress
        playerController?.resetProgress()
        if (cleanStartPos > 0L) {
            playerController?.setRestoredProgress(cleanStartPos, track.duration)
        }
        if (playHistory.lastOrNull() != currentIndex) {
            playHistory.addLast(currentIndex)
            if (playHistory.size > 120) playHistory.removeFirst()
        }
        requestAudioFocus()
        if (isExtTrack) {
            // Stop previous track immediately so old audio never keeps playing while resolving.
            playerController?.stop()
            clearLoadingSpinner()

            // Offline-first playback for cached Liked online songs (works 100% offline!)
            val cachedOfflineFile = com.jk.mediaplayer.data.OnlineLikedCacheManager
                .getCachedFile(this, track.path)
            if (cachedOfflineFile != null && !com.jk.mediaplayer.party.PlayPartyManager.hasConnectedGuests()) {
                pendingFallbackUrl = null
                pendingFallbackHeaders = emptyMap()
                updatePlaybackState(isPlaying = true, customPosition = cleanStartPos, buffering = false)
                updateTrackMetadataAndNotification(track, isPlaying = true)
                loadedMediaTrackId = track.id
                playerController?.playMedia(
                    cachedOfflineFile.absolutePath,
                    Uri.fromFile(cachedOfflineFile),
                    cleanStartPos,
                    audioOnly = true
                )
                com.jk.mediaplayer.extensions.MusicExtensionManager.parseExtensionPath(track.path)
                    ?.second
                    ?.let { remoteId ->
                        prefsManager.recordExtensionTrackPlayed(remoteId)
                        prefsManager.recordOnlinePlay(track)
                        prefsManager.recordRemoteTrackPlayed(track)
                    }
                if (com.jk.mediaplayer.util.NetworkMonitor.isOnlineNow(this)) {
                    maybePopulateExtensionRadioQueue(track)
                }
                return
            }

            if (!com.jk.mediaplayer.util.NetworkMonitor.isOnlineNow(this)) {
                loadedMediaTrackId = -1L
                pendingSyncedTrackReload = true
                if (tryAutoSkipUnplayableTrack("No internet — skipped online track", offlineSkip = true)) {
                    return
                }
                updatePlaybackState(isPlaying = false, buffering = false)
                showNotification(track, isPlaying = false, artBitmap = currentArtBitmap)
                return
            }
            requestLoadingSpinner(delayMs = 500L)
            updatePlaybackState(isPlaying = false, customPosition = 0L, buffering = false)
            updateTrackMetadataAndNotification(track, isPlaying = false)
            extensionResolveJob = scope.launch(Dispatchers.IO) {
                com.jk.mediaplayer.data.OnlineLikedCacheManager.onOnlineStreamResolving(true)
                val resolved = try {
                    com.jk.mediaplayer.extensions.MusicExtensionManager.resolveStream(
                        this@AudioPlayerService,
                        track.path
                    )
                } finally {
                    com.jk.mediaplayer.data.OnlineLikedCacheManager.onOnlineStreamResolving(false)
                }
                withContext(Dispatchers.Main) {
                    if (_currentTrack.value?.id != track.id) return@withContext
                    if (resolved == null) {
                        clearLoadingSpinner()
                        loadedMediaTrackId = -1L
                        pendingSyncedTrackReload = true
                        if (tryAutoSkipUnplayableTrack("Could not load online track — skipping to next")) {
                            return@withContext
                        }
                        updatePlaybackState(isPlaying = false, buffering = false)
                        showNotification(track, isPlaying = false, artBitmap = currentArtBitmap)
                        return@withContext
                    }
                    val headers = buildMap {
                        resolved.userAgent?.let { put("User-Agent", it) }
                    }
                    pendingFallbackUrl = resolved.fallbackUrl
                    pendingFallbackHeaders = headers

                    // If this online song is in Liked Music and not cached yet, cache it using the resolved stream!
                    if (prefsManager.isFavorite(track.id)) {
                        com.jk.mediaplayer.data.OnlineLikedCacheManager.cacheTrackWithResolvedStream(
                            context = this@AudioPlayerService,
                            trackPath = track.path,
                            streamUrl = resolved.streamUrl,
                            fallbackUrl = resolved.fallbackUrl,
                            userAgent = resolved.userAgent
                        )
                    }

                    val updatedTrack = track.copy(
                        duration = if (resolved.durationMs > 0L) resolved.durationMs else track.duration,
                        onlineArtUrl = track.onlineArtUrl?.takeIf { it.isNotBlank() } ?: resolved.artworkUrl
                    )
                    if (updatedTrack != track) {
                        _currentTrack.value = updatedTrack
                        val pl = _playlist.value.toMutableList()
                        val idx = pl.indexOfFirst { it.id == track.id }
                        if (idx >= 0) {
                            pl[idx] = updatedTrack
                            _playlist.value = pl
                        }
                        updateTrackMetadataAndNotification(updatedTrack, isPlaying = false)
                    }
                    if (com.jk.mediaplayer.party.PlayPartyManager.hasConnectedGuests()) {
                        partyPrepareJob = scope.launch {
                            try {
                                val slot = com.jk.mediaplayer.party.PlayPartyManager.prepareAndAwaitBarrier(
                                    track = updatedTrack,
                                    positionMs = 0L,
                                    autoPlay = true
                                )
                                val waitMs = (slot.startAtMs - System.currentTimeMillis()).coerceIn(0L, 2_000L)
                                if (waitMs > 0L) delay(waitMs)
                                if (_currentTrack.value?.id != updatedTrack.id) return@launch
                                val warmDef = kotlinx.coroutines.CompletableDeferred<Unit>()
                                hostFirstAudioDeferred = warmDef
                                partyWarmMuted = true
                                playerController?.setVolume(0)
                                val proxiedHostUrl = com.jk.mediaplayer.util.OnlineStreamProxy.wrapIfEligible(
                                    resolved.streamUrl,
                                    headers
                                )
                                loadedMediaTrackId = updatedTrack.id
                                playerController?.playMedia(
                                    proxiedHostUrl,
                                    Uri.parse(proxiedHostUrl),
                                    0L,
                                    null,
                                    null,
                                    headers,
                                    audioOnly = true
                                )
                                val warmed = kotlinx.coroutines.withTimeoutOrNull(1_200L) { warmDef.await() } != null
                                if (_currentTrack.value?.id != updatedTrack.id) return@launch
                                val hostPosNow = playerController?.exactPositionMs() ?: 0L
                                hostRunWarmAlignedStart(slot.prepareId, updatedTrack.id, warmed, hostPosNow)
                            } finally {
                                hostFirstAudioDeferred = null
                                restorePartyWarmVolume()
                            }
                        }
                    } else {
                        val proxiedUrl = com.jk.mediaplayer.util.OnlineStreamProxy.wrapIfEligible(
                            resolved.streamUrl,
                            headers
                        )
                        loadedMediaTrackId = updatedTrack.id
                        playerController?.playMedia(
                            proxiedUrl,
                            Uri.parse(proxiedUrl),
                            cleanStartPos,
                            null,
                            null,
                            headers,
                            audioOnly = true
                        )
                    }
                    com.jk.mediaplayer.extensions.MusicExtensionManager.parseExtensionPath(updatedTrack.path)
                        ?.second
                        ?.let { remoteId ->
                            prefsManager.recordExtensionTrackPlayed(remoteId)
                            prefsManager.recordOnlinePlay(updatedTrack)
                            prefsManager.recordRemoteTrackPlayed(updatedTrack)
                        }
                    maybePopulateExtensionRadioQueue(updatedTrack)
                    scheduleNextOnlineTrackPrefetch()
                }
            }
            return
        }
        if (com.jk.mediaplayer.party.PlayPartyManager.hasConnectedGuests()) {
            playerController?.stop()
            updateTrackMetadataAndNotification(track, isPlaying = false)
            partyPrepareJob = scope.launch {
                try {
                    val slot = com.jk.mediaplayer.party.PlayPartyManager.prepareAndAwaitBarrier(
                        track = track,
                        positionMs = 0L,
                        autoPlay = true
                    )
                    val waitMs = (slot.startAtMs - System.currentTimeMillis()).coerceIn(0L, 2_000L)
                    if (waitMs > 0L) delay(waitMs)
                    if (_currentTrack.value?.id != track.id) return@launch
                    val warmDef = kotlinx.coroutines.CompletableDeferred<Unit>()
                    hostFirstAudioDeferred = warmDef
                    partyWarmMuted = true
                    playerController?.setVolume(0)
                    loadedMediaTrackId = track.id
                    playerController?.playMedia(
                        track.path,
                        track.uri,
                        audioOnly = true
                    )
                    updateTrackMetadataAndNotification(track, isPlaying = true)
                    val warmed = kotlinx.coroutines.withTimeoutOrNull(1_200L) { warmDef.await() } != null
                    if (_currentTrack.value?.id != track.id) return@launch
                    val hostPosNow = playerController?.exactPositionMs() ?: 0L
                    hostRunWarmAlignedStart(slot.prepareId, track.id, warmed, hostPosNow)
                } finally {
                    hostFirstAudioDeferred = null
                    restorePartyWarmVolume()
                }
            }
            return
        }
        loadedMediaTrackId = track.id
        playerController?.playMedia(track.path, track.uri, cleanStartPos, audioOnly = true)
        updateTrackMetadataAndNotification(track, isPlaying = true)

        // Asynchronously fetch online artwork and artist if local art is absent or artist is unknown
        val isArtistUnknown = track.artist.isBlank() || track.artist == "<unknown>" || track.artist.equals("Unknown Artist", ignoreCase = true)
        if ((track.onlineArtUrl.isNullOrEmpty() && !com.jk.mediaplayer.ui.music.AlbumArtColorExtractor.hasValidLocalAlbumArt(this, track)) || isArtistUnknown) {
            scope.launch(Dispatchers.IO) {
                val cached = com.jk.mediaplayer.data.OnlineMetadataFetcher.getCachedAlbumArtUrl(this@AudioPlayerService, track.artist, track.album, track.title)
                val artUrl = cached ?: com.jk.mediaplayer.data.OnlineMetadataFetcher.fetchAlbumArtUrl(this@AudioPlayerService, track.artist, track.album, track.title)
                val onlineArtist = com.jk.mediaplayer.data.OnlineMetadataFetcher.getCachedArtistName(this@AudioPlayerService, track.title)
                val finalArtist = if (isArtistUnknown && !onlineArtist.isNullOrBlank()) onlineArtist else track.artist
                val finalArt = if (!artUrl.isNullOrBlank()) artUrl else track.onlineArtUrl

                if (finalArt != track.onlineArtUrl || finalArtist != track.artist) {
                    val updated = track.copy(onlineArtUrl = finalArt, artist = finalArtist)
                    withContext(Dispatchers.Main) {
                        if (_currentTrack.value?.id == track.id) {
                            _currentTrack.value = updated
                            val pl = _playlist.value.toMutableList()
                            val idx = pl.indexOfFirst { it.id == track.id }
                            if (idx >= 0) {
                                pl[idx] = updated
                                _playlist.value = pl
                            }
                            updateTrackMetadataAndNotification(updated, playerController?.isPlaying?.value == true)
                        }
                    }
                }
            }
        }
    }

    private fun updateTrackMetadataAndNotification(track: AudioItem, isPlaying: Boolean) {
        scope.launch(Dispatchers.IO) {
            val isUnknown = track.artist.isBlank() || track.artist == "<unknown>" || track.artist.equals("Unknown Artist", ignoreCase = true)
            val displayArtist = if (isUnknown) {
                com.jk.mediaplayer.data.OnlineMetadataFetcher.getCachedArtistName(this@AudioPlayerService, track.title) ?: track.artist
            } else track.artist

            val bitmap = loadAlbumArtBitmap(track)
            currentArtBitmap = bitmap

            // Build MediaMetadataCompat on IO thread to keep Binder serialization off Choreographer
            val metadataBuilder = MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, track.title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, displayArtist)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, track.album)
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, track.duration)
            if (bitmap != null) {
                metadataBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, bitmap)
                // Some OEM media surfaces read ART / DISPLAY_ICON instead of ALBUM_ART.
                metadataBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_ART, bitmap)
                metadataBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON, bitmap)
            }
            track.albumArtUri?.let {
                metadataBuilder.putString(MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI, it.toString())
                metadataBuilder.putString(MediaMetadataCompat.METADATA_KEY_ART_URI, it.toString())
            }
            val metadata = metadataBuilder.build()

            withContext(Dispatchers.Main) {
                if (_currentTrack.value?.id != track.id) return@withContext
                mediaSession?.setMetadata(metadata)
                val livePlaying = playerController?.isPlaying?.value ?: isPlaying
                showNotification(track.copy(artist = displayArtist), livePlaying, bitmap)
                // Republish after the metadata lands so lockscreen / QS controls pick up the
                // fresh like state and stay synced with buffering/playing state.
                updatePlaybackState(livePlaying, buffering = !livePlaying && _isTrackLoading.value)
            }
        }
    }

    /**
     * Decodes album art downsampled to notification / lockscreen size (256px).
     * Keeping this at 256px eliminates GC churn, visible swipe stutter,
     * and oversized Binder IPC transactions while retaining crisp notification artwork.
     */
    private suspend fun loadAlbumArtBitmap(track: AudioItem): Bitmap? {
        val targetPx = 256
        try {
            val cachedFile = com.jk.mediaplayer.data.AudioAlbumArtCache.getCachedArtworkFile(this, track)
            if (cachedFile != null && cachedFile.exists()) {
                val bytes = cachedFile.readBytes()
                decodeByteArrayDownsampled(bytes, targetPx)?.let { return it }
            }

            track.albumArtUri?.let { artUri ->
                val bytes = contentResolver.openInputStream(artUri)?.use { it.readBytes() }
                if (bytes != null) {
                    decodeByteArrayDownsampled(bytes, targetPx)?.let { return it }
                }
            }
            val isRemoteOrExt = com.jk.mediaplayer.extensions.MusicExtensionManager.isExtensionPath(track.path) ||
                track.path.startsWith("http://") ||
                track.path.startsWith("https://")
            if (!isRemoteOrExt) {
                val mmr = MediaMetadataRetriever()
                try {
                    if (track.path.isNotEmpty() && File(track.path).exists()) {
                        mmr.setDataSource(track.path)
                    } else {
                        mmr.setDataSource(this, track.uri)
                    }
                    val raw = mmr.embeddedPicture
                    if (raw != null) {
                        decodeByteArrayDownsampled(raw, targetPx)?.let { return it }
                    }
                } catch (_: Exception) {
                } finally {
                    try { mmr.release() } catch (_: Exception) {}
                }
            }
            val onlineArt = track.onlineArtUrl
                ?: com.jk.mediaplayer.data.OnlineMetadataFetcher.getCachedAlbumArtUrl(this, track.artist, track.album, track.title)
            if (!onlineArt.isNullOrEmpty()) {
                val model: Any = if (onlineArt.startsWith("/") || onlineArt.startsWith("file:")) {
                    File(onlineArt.removePrefix("file://"))
                } else onlineArt
                val loader = coil.Coil.imageLoader(this)
                val request = coil.request.ImageRequest.Builder(this)
                    .data(model)
                    .size(targetPx, targetPx)
                    .allowHardware(false)
                    .build()
                val result = (loader.execute(request) as? coil.request.SuccessResult)?.drawable
                val b = (result as? android.graphics.drawable.BitmapDrawable)?.bitmap
                if (b != null) return b
            }
        } catch (_: Exception) {}
        return null
    }

    private fun decodeByteArrayDownsampled(raw: ByteArray, targetPx: Int): Bitmap? {
        // First pass reads bounds only (cheap), second pass decodes at a sampled size
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        while (longest / sample > targetPx) sample *= 2

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(raw, 0, raw.size, opts)
    }

    fun toggleRepeatMode() {
        repeatMode.value = (repeatMode.value + 1) % 3
        // Publish to the system session so QS / lockscreen show the right repeat icon.
        mediaSession?.setRepeatMode(
            when (repeatMode.value) {
                1 -> PlaybackStateCompat.REPEAT_MODE_ALL
                2 -> PlaybackStateCompat.REPEAT_MODE_ONE
                else -> PlaybackStateCompat.REPEAT_MODE_NONE
            }
        )
        updatePlaybackState(playerController?.isPlaying?.value == true)
    }

    fun toggleShuffle() {
        isShuffle.value = !isShuffle.value
        mediaSession?.setShuffleMode(
            if (isShuffle.value) PlaybackStateCompat.SHUFFLE_MODE_ALL
            else PlaybackStateCompat.SHUFFLE_MODE_NONE
        )
        updatePlaybackState(playerController?.isPlaying?.value == true)
    }

    private fun onTrackEnded() {
        val tracks = _playlist.value
        if (tracks.isEmpty()) return
        // Ignore switch-generated end events, but scale the guard for short tracks so their
        // legitimate EndReached event is not discarded by a fixed 1.5 second delay.
        val durationMs = playerController?.totalDuration?.value
            ?.takeIf { it > 0L }
            ?: _currentTrack.value?.duration
            ?: 0L
        val guardMs = if (durationMs > 0L) minOf(1500L, durationMs * 4L / 5L) else 1500L
        if (System.currentTimeMillis() - lastPlayStartTime < guardMs) {
            return
        }
        when (repeatMode.value) {
            2 -> { // Repeat One: replay the same track from beginning
                playCurrent()
            }
            1 -> { // Repeat All: loop infinitely
                playNext()
            }
            else -> { // Off
                if (isShuffle.value) {
                    playNext()
                } else if (currentIndex < tracks.size - 1) {
                    playNext()
                } else {
                    // Reached end of playlist
                    playerController?.seekTo(0L)
                    updatePlaybackState(false, 0L)
                }
            }
        }
    }

    fun seekTo(timeMs: Long) {
        if (needsTrackReload()) {
            pendingResumePositionMs = timeMs.coerceAtLeast(0L)
            playerController?.setRestoredProgress(pendingResumePositionMs)
            updatePlaybackState(false, pendingResumePositionMs, buffering = false)
            persistCurrentPlaybackPosition(pendingResumePositionMs)
            return
        }
        val isRemote = _currentTrack.value?.isRemoteTrack == true
        if (isRemote && playerController?.isPlaying?.value == true) {
            requestLoadingSpinner(delayMs = 600L)
        }
        playerController?.seekTo(timeMs)
        updatePlaybackState(playerController?.isPlaying?.value == true, timeMs, buffering = _isTrackLoading.value)
        persistCurrentPlaybackPosition(timeMs)
        _currentTrack.value?.let { trk ->
            broadcastPartyControlIfHost(trk.id, playerController?.isPlaying?.value == true, timeMs, forceSeek = true)
        }
    }

    fun seekBy(deltaMs: Long) {
        val isRemote = _currentTrack.value?.isRemoteTrack == true
        if (isRemote && playerController?.isPlaying?.value == true) {
            requestLoadingSpinner(delayMs = 600L)
        }
        playerController?.seekBy(deltaMs)
        val pos = playerController?.currentPositionMs() ?: 0L
        updatePlaybackState(playerController?.isPlaying?.value == true, buffering = _isTrackLoading.value)
        _currentTrack.value?.let { trk ->
            broadcastPartyControlIfHost(trk.id, playerController?.isPlaying?.value == true, pos, forceSeek = true)
        }
    }

    private fun currentPartyVolumeState(): com.jk.mediaplayer.party.PartyVolumeState {
        return com.jk.mediaplayer.party.PartyVolumeState(
            systemVolumePercent = com.jk.mediaplayer.party.PlayPartyManager.readSystemVolumePercent(this),
            vlcVolume = vlcVolume.value
        )
    }

    private fun broadcastPartyControlIfHost(
        trackId: Long,
        isPlaying: Boolean,
        positionMs: Long,
        forceSeek: Boolean = false
    ) {
        if (com.jk.mediaplayer.party.PlayPartyManager.partyState.value.role == com.jk.mediaplayer.party.PartyRole.HOST) {
            com.jk.mediaplayer.party.PlayPartyManager.broadcastHostControl(trackId, isPlaying, positionMs, forceSeek)
        }
    }

    /**
     * Host side of the synchronized start. Everyone is already decoding (muted). Aligned case:
     * pause -> seek(0) while paused (no audio-device flush glitch) -> play() exactly at syncAt.
     * Slow-stream case: host keeps running muted as the reference clock and unmutes at syncAt;
     * guests align to the host position stamped at syncAt.
     */
    private suspend fun hostRunWarmAlignedStart(prepareId: String, trackId: Long, warmed: Boolean, hostPosNow: Long) {
        val aligned = warmed && hostPosNow < 1_500L
        if (aligned) {
            val syncAt = com.jk.mediaplayer.party.PlayPartyManager.awaitWarmSyncStart(prepareId, 0L)
            if (_currentTrack.value?.id != trackId) return
            playerController?.pause(immediate = true)
            playerController?.seekTo(0L)
            val wait = (syncAt - System.currentTimeMillis()).coerceIn(0L, 1_000L)
            if (wait > 0L) delay(wait)
            if (_currentTrack.value?.id != trackId) return
            restorePartyWarmVolume()
            playerController?.play()
        } else {
            val syncAt = com.jk.mediaplayer.party.PlayPartyManager.awaitWarmSyncStart(
                prepareId,
                hostPosNow,
                livePositionProvider = { playerController?.exactPositionMs() ?: 0L }
            )
            if (_currentTrack.value?.id != trackId) return
            val wait = (syncAt - System.currentTimeMillis()).coerceIn(0L, 1_000L)
            if (wait > 0L) delay(wait)
            restorePartyWarmVolume()
        }
    }

    private fun handleGuestPrepare(prep: com.jk.mediaplayer.party.RemotePartyPrepare) {
        partyPrepareJob?.cancel()
        partyPlayAtJob?.cancel()
        restorePartyWarmVolume()
        activeGuestPrepareId = prep.prepareId
        activeGuestWarmPrepareId = ""
        guestStartedPrepareId = ""
        activeGuestTrackId = prep.track.id
        preparedGuestMedia = null
        lastGuestSyncSeekMs = System.currentTimeMillis()
        prep.volume?.let { handleGuestVolume(it) }

        val hostLabel = com.jk.mediaplayer.party.PlayPartyManager.partyState.value.hostName
            .takeIf { it.isNotBlank() }?.let { "$it's Play Party" } ?: "Play Party"
        if (prep.isExtensionTrack &&
            com.jk.mediaplayer.extensions.MusicExtensionManager.getEnabledExtensions(this).isEmpty()
        ) {
            playerController?.stop()
            _currentTrack.value = prep.track
            _playlist.value = listOf(prep.track)
            currentIndex = 0
            _playbackSource.value = hostLabel
            updatePlaybackState(false, 0L)
            showNotification(prep.track, false)
            com.jk.mediaplayer.ui.common.AppToast.show("Extension not installed — online party song skipped")
            com.jk.mediaplayer.party.PlayPartyManager.notifyGuestReady(prep.prepareId)
            com.jk.mediaplayer.party.PlayPartyManager.notifyGuestWarm(prep.prepareId)
            return
        }

        _currentTrack.value = prep.track
        _playlist.value = listOf(prep.track)
        currentIndex = 0
        _playbackSource.value = hostLabel
        _playbackError.value = null
        playerController?.stop()
        playerController?.resetProgress()
        updateTrackMetadataAndNotification(prep.track, isPlaying = false)

        val isMidSongJoin = prep.prepareId.startsWith("join_")
        partyPrepareJob = scope.launch(Dispatchers.IO) {
            val media: PreparedGuestMedia? = if (prep.isExtensionTrack) {
                val resolved = com.jk.mediaplayer.extensions.MusicExtensionManager.resolveStream(
                    this@AudioPlayerService,
                    prep.track.path
                )
                if (resolved == null) {
                    withContext(Dispatchers.Main) {
                        com.jk.mediaplayer.ui.common.AppToast.show("Could not load online party track")
                    }
                    null
                } else {
                    val headers = buildMap {
                        resolved.userAgent?.let { put("User-Agent", it) }
                    }
                    val proxiedGuestUrl = com.jk.mediaplayer.util.OnlineStreamProxy.wrapIfEligible(
                        resolved.streamUrl,
                        headers
                    )
                    PreparedGuestMedia(
                        prepareId = prep.prepareId,
                        path = proxiedGuestUrl,
                        uri = Uri.parse(proxiedGuestUrl),
                        headers = headers,
                        positionMs = prep.positionMs,
                        autoPlay = prep.autoPlay
                    )
                }
            } else {
                val cachedPath = com.jk.mediaplayer.party.PlayPartyManager.cachePartyAudioFile(
                    this@AudioPlayerService,
                    prep.track.id,
                    prep.track.path,
                    prep.fileExt
                )
                val playPath = cachedPath ?: prep.track.path
                val playUri = if (cachedPath != null) Uri.fromFile(java.io.File(cachedPath)) else prep.track.uri
                PreparedGuestMedia(
                    prepareId = prep.prepareId,
                    path = playPath,
                    uri = playUri,
                    headers = emptyMap(),
                    positionMs = prep.positionMs,
                    autoPlay = prep.autoPlay
                )
            }

            if (activeGuestPrepareId != prep.prepareId) return@launch
            preparedGuestMedia = media
            if (isMidSongJoin && media != null && prep.autoPlay) {
                withContext(Dispatchers.Main) {
                    if (activeGuestPrepareId != prep.prepareId) return@withContext
                    requestAudioFocus()
                    lastGuestSyncSeekMs = System.currentTimeMillis()
                    guestStartedPrepareId = prep.prepareId
                    playerController?.playMedia(
                        media.path,
                        media.uri,
                        media.positionMs,
                        null,
                        null,
                        media.headers,
                        audioOnly = true
                    )
                }
            } else {
                com.jk.mediaplayer.party.PlayPartyManager.notifyGuestReady(prep.prepareId)
            }
        }
    }

    private fun handleGuestPlayAt(playAt: com.jk.mediaplayer.party.RemotePartyPlayAt) {
        if (playAt.prepareId != activeGuestPrepareId) return
        val media = preparedGuestMedia?.takeIf { it.prepareId == playAt.prepareId } ?: return
        partyPlayAtJob?.cancel()
        partyPlayAtJob = scope.launch {
            val localTargetMs = playAt.startAtServerMs - playAt.estimatedOffsetMs
            val waitMs = (localTargetMs - System.currentTimeMillis()).coerceIn(0L, 2_000L)
            if (waitMs > 0L) delay(waitMs)
            if (activeGuestPrepareId != playAt.prepareId) return@launch
            requestAudioFocus()
            lastGuestSyncSeekMs = System.currentTimeMillis()
            // Silent warm-up so LibVLC opens decoder + AudioTrack before the synchronized seekTo(0).
            activeGuestWarmPrepareId = playAt.prepareId
            guestStartedPrepareId = playAt.prepareId
            partyWarmMuted = true
            playerController?.setVolume(0)
            playerController?.playMedia(
                media.path,
                media.uri,
                playAt.positionMs,
                null,
                null,
                media.headers,
                audioOnly = true
            )
            // Safety fallback: restore volume automatically if an older Host doesn't send sync_start.
            partyWarmFallbackJob?.cancel()
            partyWarmFallbackJob = scope.launch {
                delay(3_000L)
                restorePartyWarmVolume()
            }
        }
    }

    private fun handleGuestSyncStart(syncStart: com.jk.mediaplayer.party.RemotePartyPlayAt) {
        if (syncStart.prepareId != activeGuestPrepareId) return
        partyWarmFallbackJob?.cancel()
        partyWarmFallbackJob = null
        partyPlayAtJob?.cancel()
        partyPlayAtJob = scope.launch {
            try {
                val localTargetMs = syncStart.startAtServerMs - syncStart.estimatedOffsetMs
                // positionMs = host position AT syncAt. Pause + seek while paused now (muted),
                // then resume exactly at syncAt: no seek/unmute race, no audio-device flush glitch.
                val targetPos = syncStart.positionMs.coerceAtLeast(0L)
                val curPos = playerController?.exactPositionMs() ?: 0L
                // Never yank an already-audible song back if it has already played > 2.2s
                val realign = targetPos > 0L || partyWarmMuted || curPos < 2_200L
                if (realign) {
                    playerController?.pause(immediate = true)
                    lastGuestSyncSeekMs = System.currentTimeMillis()
                    playerController?.seekTo(targetPos)
                }
                val waitMs = (localTargetMs - System.currentTimeMillis()).coerceIn(0L, 1_000L)
                if (waitMs > 0L) delay(waitMs)
                if (activeGuestPrepareId != syncStart.prepareId) return@launch
                restorePartyWarmVolume()
                if (realign) {
                    lastGuestSyncSeekMs = System.currentTimeMillis()
                    guestStartGraceUntilMs = lastGuestSyncSeekMs + 700L
                    playerController?.play()
                }
            } finally {
                restorePartyWarmVolume()
            }
        }
    }

    private var guestDriftStreak: Int = 0
    private var guestLastDrift: Long = 0L

    private fun handleGuestControl(ctrl: com.jk.mediaplayer.party.RemotePartyControl) {
        if (ctrl.trackId != activeGuestTrackId ||
            partyPrepareJob?.isActive == true ||
            partyPlayAtJob?.isActive == true ||
            (partyWarmMuted && !ctrl.forceSeek)
        ) return
        val elapsedMs = if (ctrl.isPlaying) {
            ((System.currentTimeMillis() + ctrl.estimatedOffsetMs) - ctrl.serverTimeMs).coerceAtLeast(0L)
        } else 0L
        val targetPos = (ctrl.positionMs + elapsedMs).coerceAtLeast(0L)

        // Late guest: its download finished after the host already sent play_at, so it never
        // started (silent). Start now from the host's live position instead of staying silent.
        val lateMedia = preparedGuestMedia
        if (ctrl.isPlaying &&
            lateMedia != null &&
            lateMedia.prepareId == activeGuestPrepareId &&
            guestStartedPrepareId != activeGuestPrepareId
        ) {
            guestStartedPrepareId = activeGuestPrepareId
            requestAudioFocus()
            lastGuestSyncSeekMs = System.currentTimeMillis()
            guestStartGraceUntilMs = lastGuestSyncSeekMs + 700L
            playerController?.playMedia(
                lateMedia.path,
                lateMedia.uri,
                targetPos,
                null,
                null,
                lateMedia.headers,
                audioOnly = true
            )
            return
        }
        if (!ctrl.forceSeek && System.currentTimeMillis() < guestStartGraceUntilMs) return
        val currentlyPlaying = playerController?.isPlaying?.value == true

        val now = System.currentTimeMillis()
        val guestLat = playerController?.seekLatencyMs() ?: 100L

        if (ctrl.isPlaying && !currentlyPlaying) {
            // Resume: seek while paused to host's live position, then play. No blind play().
            requestAudioFocus()
            lastGuestSyncSeekMs = now
            guestDriftStreak = 0
            playerController?.seekTo(targetPos)
            playerController?.play()
            return
        }
        if (!ctrl.isPlaying && currentlyPlaying) {
            // Pause: hard pause, no fade, so guest stops on same beat as host.
            playerController?.pause(immediate = true)
            lastGuestSyncSeekMs = now
            guestDriftStreak = 0
            playerController?.seekTo(ctrl.positionMs.coerceAtLeast(0L))
            return
        }
        if (!ctrl.isPlaying) {
            // Both paused: keep position locked to host (host seek while paused always applies).
            val curPos = playerController?.exactPositionMs() ?: 0L
            if (ctrl.forceSeek ||
                (kotlin.math.abs(curPos - ctrl.positionMs) > PARTY_PAUSED_DRIFT_MS &&
                    (now - lastGuestSyncSeekMs) >= PARTY_SYNC_SEEK_INTERVAL_MS &&
                    playerController?.isSeekSettling() != true)
            ) {
                lastGuestSyncSeekMs = now
                playerController?.seekTo(ctrl.positionMs.coerceAtLeast(0L))
            }
            return
        }

        if (ctrl.forceSeek) {
            restorePartyWarmVolume()
            lastGuestSyncSeekMs = now
            guestDriftStreak = 0
            // Host and guest both lose seek-latency before audio returns; cancel the difference.
            val bias = (guestLat - ctrl.hostSeekLatencyMs).coerceIn(-300L, 500L)
            playerController?.seekTo((targetPos + bias).coerceAtLeast(0L))
            return
        }

        // Position reads are not trustworthy while a seek is still settling.
        if (playerController?.isSeekSettling() == true) {
            guestDriftStreak = 0
            return
        }
        val curPos = playerController?.exactPositionMs() ?: 0L
        val drift = targetPos - curPos
        if (kotlin.math.abs(drift) > PARTY_DRIFT_THRESHOLD_MS && (now - lastGuestSyncSeekMs) >= PARTY_SYNC_SEEK_INTERVAL_MS) {
            // Seek only when the same drift shows up on two ticks in a row (rejects jitter).
            val consistent = guestDriftStreak > 0 &&
                (drift > 0L) == (guestLastDrift > 0L) &&
                kotlin.math.abs(drift - guestLastDrift) < 50L
            if (consistent) {
                guestDriftStreak = 0
                lastGuestSyncSeekMs = now
                // Audio returns after seek latency: aim that far ahead.
                playerController?.seekTo((targetPos + guestLat).coerceAtLeast(0L))
            } else {
                guestDriftStreak = 1
                guestLastDrift = drift
            }
        } else {
            guestDriftStreak = 0
        }
    }

    private fun handleGuestVolume(vol: com.jk.mediaplayer.party.PartyVolumeState) {
        suppressNextHostVolumeBroadcast = true
        com.jk.mediaplayer.party.PlayPartyManager.applySystemVolumePercent(this, vol.systemVolumePercent)
        val applied = vol.vlcVolume.coerceIn(0, 200)
        if (vlcVolume.value != applied) {
            vlcVolume.value = applied
            playerController?.setVolume(applied)
        }
    }

    fun setVolume(volume: Int) {
        val applied = volume.coerceIn(0, 200)
        vlcVolume.value = applied
        playerController?.setVolume(applied)
        if (com.jk.mediaplayer.party.PlayPartyManager.partyState.value.role == com.jk.mediaplayer.party.PartyRole.HOST) {
            com.jk.mediaplayer.party.PlayPartyManager.broadcastHostVolume(currentPartyVolumeState())
        }
    }

    fun getVolume(): Int {
        return vlcVolume.value
    }

    fun toggleLike() {
        val track = _currentTrack.value ?: return
        if (!track.canLike) return
        prefsManager.toggleFavoriteTrack(track)
        _favoriteTrackIds.value = prefsManager.getFavorites()
        updateTrackMetadataAndNotification(track, playerController?.isPlaying?.value == true)
        updatePlaybackState(playerController?.isPlaying?.value == true)
    }

    fun toggleFavorite(trackId: Long) {
        prefsManager.toggleFavorite(trackId)
        _favoriteTrackIds.value = prefsManager.getFavorites()
        val curTrack = _currentTrack.value
        if (curTrack != null && curTrack.id == trackId) {
            updateTrackMetadataAndNotification(curTrack, playerController?.isPlaying?.value == true)
        }
        updatePlaybackState(playerController?.isPlaying?.value == true)
    }

    fun addToQueue(track: AudioItem) {
        val list = _playlist.value.toMutableList()
        list.add(track)
        _playlist.value = list
    }

    fun playNextInQueue(track: AudioItem) {
        val list = _playlist.value.toMutableList()
        val curTrackId = _currentTrack.value?.id
        val existingIndex = list.indexOfFirst { it.id == track.id }
        if (existingIndex >= 0) {
            list.removeAt(existingIndex)
        }
        val curIdx = if (curTrackId != null) list.indexOfFirst { it.id == curTrackId } else currentIndex
        val insertIdx = if (curIdx >= 0) (curIdx + 1).coerceAtMost(list.size) else (currentIndex + 1).coerceAtMost(list.size)
        list.add(insertIdx, track)
        if (curIdx >= 0) {
            currentIndex = curIdx
        }
        _playlist.value = list
    }

    fun playNext() {
        consecutiveAutoSkipCount = 0
        val tracks = _playlist.value
        if (tracks.isEmpty()) return
        allowAutoSkipOnLoadFailure = tracks.size > 1
        if (tracks.size == 1) {
            if (repeatMode.value != 0) {
                playerController?.seekTo(0L)
                if (playerController?.isPlaying?.value != true) {
                    playerController?.play()
                }
            } else {
                AppToast.show("No next song in queue")
            }
            return
        }
        if (isShuffle.value && tracks.size > 1) {
            var nextIndex = currentIndex
            var attempts = 0
            while (nextIndex == currentIndex && attempts < 10) {
                nextIndex = kotlin.random.Random.nextInt(tracks.size)
                attempts++
            }
            currentIndex = nextIndex
        } else if (currentIndex < tracks.size - 1) {
            currentIndex++
        } else if (repeatMode.value != 0) {
            // Repeat All (and Repeat One) wrap back to the first track
            currentIndex = 0
        } else {
            AppToast.show("No next song in queue")
            return
        }
        playCurrent()
    }

    fun playPrevious() {
        consecutiveAutoSkipCount = 0
        val tracks = _playlist.value
        if (tracks.isEmpty()) return
        // Standard player behavior: past the restart threshold, restart the current track silently
        // before attempting to step backward in the queue.
        val currentPos = playerController?.currentPositionMs() ?: 0L
        if (currentPos > previousRestartThresholdMs) {
            playerController?.seekTo(0L)
            if (playerController?.isPlaying?.value != true) {
                playerController?.play()
            }
            return
        }
        if (tracks.size == 1) {
            if (repeatMode.value != 0) {
                playerController?.seekTo(0L)
                if (playerController?.isPlaying?.value != true) {
                    playerController?.play()
                }
            } else {
                AppToast.show("No previous song in queue")
            }
            return
        }
        if (isShuffle.value && playHistory.size >= 2) {
            playHistory.removeLast() // drop current entry
            val previous = playHistory.removeLast()
            if (previous in tracks.indices) {
                currentIndex = previous
                playCurrent()
                return
            }
        }
        currentIndex = when {
            currentIndex - 1 >= 0 -> currentIndex - 1
            // Repeat All / Repeat One wrap to the last track
            repeatMode.value != 0 -> tracks.size - 1
            else -> {
                AppToast.show("No previous song in queue")
                return
            }
        }
        playCurrent()
    }

    fun removeFromPlaylist(trackId: Long) {
        val list = _playlist.value.toMutableList()
        val removeIndex = list.indexOfFirst { it.id == trackId }
        if (removeIndex == -1) return
        val isCurrent = removeIndex == currentIndex
        list.removeAt(removeIndex)
        _playlist.value = list
        if (list.isEmpty()) {
            _currentTrack.value = null
            playerController?.stop()
            updatePlaybackState(false)
        } else if (isCurrent) {
            currentIndex = removeIndex.coerceIn(0, list.size - 1)
            playCurrent()
        } else if (removeIndex < currentIndex) {
            currentIndex--
        }
    }

    fun movePlaylistItem(fromIndex: Int, toIndex: Int) {
        val list = _playlist.value.toMutableList()
        if (fromIndex !in list.indices || toIndex !in list.indices || fromIndex == toIndex) return
        val cur = currentIndex
        val item = list.removeAt(fromIndex)
        list.add(toIndex, item)
        _playlist.value = list
        // Index based update: looking the track up by id used to snap the current index to the
        // first duplicate of the same song after a reorder.
        currentIndex = when {
            cur == fromIndex -> toIndex
            fromIndex < cur && toIndex >= cur -> cur - 1
            fromIndex > cur && toIndex <= cur -> cur + 1
            else -> cur
        }
    }

    fun togglePlayPause() {
        // A direct user command supersedes any automatic focus-gain resume, including pause.
        resumeOnFocusGain = false
        // Restored or web-synced session: load the active track instead of resuming stale media.
        if (needsTrackReload()) {
            val resumePos = pendingResumePositionMs.coerceAtLeast(0L)
            pendingSyncedTrackReload = false
            pendingResumePositionMs = 0L
            playCurrent(startPositionMs = resumePos)
            return
        }
        val isCurrentlyPlaying = playerController?.isPlaying?.value == true
        if (isCurrentlyPlaying) {
            // Save exact paused position for app restart & Media Server sync.
            persistCurrentPlaybackPosition()
            // Keep audio focus while paused. Abandoning it made Android/MIUI tear the audio route
            // down (Bluetooth especially), so the next play needed ~0.5s before any sound.
            playerController?.togglePlayPause()
        } else {
            lastPlayStartTime = System.currentTimeMillis()
            requestAudioFocus()
            if (playerController?.hasEnded == true || playerController?.playerState == 6) {
                playCurrent()
            } else {
                playerController?.togglePlayPause()
            }
        }
    }

    private fun updatePlaybackState(
        isPlaying: Boolean,
        customPosition: Long = -1L,
        buffering: Boolean = false
    ) {
        val state = when {
            buffering -> PlaybackStateCompat.STATE_BUFFERING
            isPlaying -> PlaybackStateCompat.STATE_PLAYING
            else -> PlaybackStateCompat.STATE_PAUSED
        }
        val position = if (customPosition >= 0L) customPosition else (playerController?.currentTime?.value ?: 0L)
        val track = _currentTrack.value
        val canLike = track?.canLike == true
        val isFav = if (track != null && canLike) prefsManager.isFavorite(track.id) else false

        var actions = PlaybackStateCompat.ACTION_PLAY or
                PlaybackStateCompat.ACTION_PAUSE or
                PlaybackStateCompat.ACTION_PLAY_PAUSE or
                PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
        // Disable QS seekbar while a remote track is loading/buffering, matching the in-app timebar.
        if (!(track?.isRemoteTrack == true && buffering)) {
            actions = actions or PlaybackStateCompat.ACTION_SEEK_TO
        }

        val builder = PlaybackStateCompat.Builder()
            .setActions(actions)
            .setState(state, position, if (isPlaying) 1.0f else 0.0f, android.os.SystemClock.elapsedRealtime())
        if (canLike) {
            val likeIcon = if (isFav) R.drawable.ic_notif_favorite else R.drawable.ic_notif_favorite_border
            val likeCustomAction = PlaybackStateCompat.CustomAction.Builder(
                ACTION_LIKE,
                if (isFav) "Unlike" else "Like",
                likeIcon
            ).build()
            builder.addCustomAction(likeCustomAction)
        }

        mediaSession?.isActive = true
        mediaSession?.setPlaybackState(builder.build())
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                notificationChannelId,
                "Music Playback",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows active music playback notification"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun showNotification(track: AudioItem, isPlaying: Boolean, artBitmap: Bitmap? = currentArtBitmap) {
        // Rebuilding the notification on every isPlaying emission called startForeground() and
        // re-read the favourite state on the main thread for nothing. The key covers everything
        // the visible card renders, so identical states skip the whole update.
        val canLike = track.canLike
        val isFav = if (canLike) prefsManager.isFavorite(track.id) else false
        val notificationKey = buildString {
            append(track.id).append('|')
            append(track.title).append('|')
            append(track.artist).append('|')
            append(track.album).append('|')
            append(isPlaying).append('|')
            append(canLike).append('|')
            append(isFav).append('|')
            append(track.isRemoteTrack).append('|')
            append(artBitmap?.let { System.identityHashCode(it) } ?: 0)
        }
        if (notificationKey == lastNotificationKey) return
        lastNotificationKey = notificationKey

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            // Tapping the QS / lock screen player should land directly on the full player.
            putExtra(EXTRA_OPEN_NOW_PLAYING, true)
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this, 0, openAppIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val playPauseIcon = if (isPlaying) R.drawable.ic_notif_pause else R.drawable.ic_notif_play
        val playPauseAction = NotificationCompat.Action(
            playPauseIcon,
            if (isPlaying) "Pause" else "Play",
            buildMediaPendingIntent(ACTION_TOGGLE)
        )

        val nextAction = NotificationCompat.Action(
            R.drawable.ic_notif_next,
            "Next",
            buildMediaPendingIntent(ACTION_NEXT)
        )

        val prevAction = NotificationCompat.Action(
            R.drawable.ic_notif_prev,
            "Previous",
            buildMediaPendingIntent(ACTION_PREV)
        )

        val builder = NotificationCompat.Builder(this, notificationChannelId)
            .setContentTitle(track.title)
            .setContentText(track.artist)
            .setSubText(track.album)
            // Monochrome status bar icon: origin-style media surfaces reject/blank adaptive
            // launcher icons used as small icons.
            .setSmallIcon(R.drawable.ic_notif_play)
            .setContentIntent(contentPendingIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            // TRANSPORT category and single-alert updates help OEM media surfaces recognise and
            // refresh the player instead of caching the first frame.
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setOnlyAlertOnce(true)
            .setColorized(false)
            .setShowWhen(false)
            .addAction(prevAction)
            .addAction(playPauseAction)
            .addAction(nextAction)
            .apply {
                if (canLike) {
                    val likeIcon = if (isFav) R.drawable.ic_notif_favorite else R.drawable.ic_notif_favorite_border
                    addAction(
                        NotificationCompat.Action(
                            likeIcon,
                            if (isFav) "Unlike" else "Like",
                            buildMediaPendingIntent(ACTION_LIKE)
                        )
                    )
                }
            }
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(mediaSession?.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            // Keep the media card alive while paused: several OEM media surfaces (OriginOS
            // Origin Island included) drop non-ongoing media notifications when playback stops.
            .setOngoing(true)

        if (artBitmap != null) {
            builder.setLargeIcon(artBitmap)
        }

        val notification: Notification = builder.build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(notificationId, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(notificationId, notification)
        }
    }

    private fun buildMediaPendingIntent(action: String): PendingIntent {
        val intent = Intent(this, AudioPlayerService::class.java).apply { this.action = action }
        return PendingIntent.getService(this, action.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE -> togglePlayPause()
            ACTION_NEXT -> playNext()
            ACTION_PREV -> playPrevious()
            ACTION_LIKE -> toggleLike()
        }
        return START_NOT_STICKY
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                if (playerController?.isPlaying?.value == true) {
                    playerController?.togglePlayPause()
                }
            }
        }
    }

    private var isNoisyReceiverRegistered = false

    private fun registerBecomingNoisyReceiver() {
        if (!isNoisyReceiverRegistered) {
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    androidx.core.content.ContextCompat.registerReceiver(
                        this,
                        noisyReceiver,
                        filter,
                        androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
                    )
                } else {
                    registerReceiver(noisyReceiver, filter)
                }
                isNoisyReceiverRegistered = true
            } catch (_: Exception) {}
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app out of recents must stop playback and the service.
        // Without this the foreground service kept the process (and audio) alive indefinitely.
        try { persistCurrentPlaybackPosition() } catch (_: Exception) {}
        try { playerController?.stop() } catch (_: Exception) {}
        abandonAudioFocus()
        AudioSession.close(this)
        mediaSession?.isActive = false
        releaseWakeLock()
        com.jk.mediaplayer.party.PlayPartyManager.stopParty()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {}
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        try { persistCurrentPlaybackPosition() } catch (_: Exception) {}
        super.onDestroy()
        if (instance == this) instance = null
        // A restarted service must post its notification again.
        lastNotificationKey = null
        AudioSession.close(this)
        abandonAudioFocus()
        if (isNoisyReceiverRegistered) {
            try {
                unregisterReceiver(noisyReceiver)
            } catch (_: Exception) {}
            isNoisyReceiverRegistered = false
        }
        if (volumeReceiverRegistered) {
            try {
                unregisterReceiver(volumeChangedReceiver)
            } catch (_: Exception) {}
            volumeReceiverRegistered = false
        }
        mediaSession?.isActive = false
        mediaSession?.release()
        playerController?.release()
        playerController = null
        releaseWakeLock()
        com.jk.mediaplayer.party.PlayPartyManager.stopParty()
    }

    companion object {
        private const val PARTY_DRIFT_THRESHOLD_MS = 60L
        private const val PARTY_PAUSED_DRIFT_MS = 20L
        private const val PARTY_SYNC_SEEK_INTERVAL_MS = 1_500L
        @Volatile
        var instance: AudioPlayerService? = null
            private set

        fun syncSessionFromExternal() {
            instance?.applyExternalSyncedSession()
        }

        const val ACTION_TOGGLE = "com.jk.mediaplayer.ACTION_TOGGLE"
        const val ACTION_NEXT = "com.jk.mediaplayer.ACTION_NEXT"
        const val ACTION_PREV = "com.jk.mediaplayer.ACTION_PREV"
        const val ACTION_LIKE = "com.jk.mediaplayer.ACTION_LIKE"
    const val EXTRA_OPEN_NOW_PLAYING = "com.jk.mediaplayer.EXTRA_OPEN_NOW_PLAYING"
    }
}
