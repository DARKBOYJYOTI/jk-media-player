package com.jk.mediaplayer.player

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import com.jk.mediaplayer.data.PreferencesManager
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IVLCVout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class LibVlcController(
    private val context: Context,
    private val enableAudioSession: Boolean = true,
    private val customAudioSessionId: Int? = null,
    private val isVideoFlow: Boolean = false
) {

    private var libVLC: LibVLC? = null
    var mediaPlayer: MediaPlayer? = null
        private set
    private var currentPfd: android.os.ParcelFileDescriptor? = null

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _currentTime = MutableStateFlow(0L)
    val currentTime: StateFlow<Long> = _currentTime.asStateFlow()

    private val _totalDuration = MutableStateFlow(0L)
    val totalDuration: StateFlow<Long> = _totalDuration.asStateFlow()

    private val _videoSize = MutableStateFlow<Pair<Int, Int>>(Pair(0, 0))
    val videoSize: StateFlow<Pair<Int, Int>> = _videoSize.asStateFlow()

    private val _buffering = MutableStateFlow(0f)
    val buffering: StateFlow<Float> = _buffering.asStateFlow()

    private val _isBuffering = MutableStateFlow(true)
    val isBuffering: StateFlow<Boolean> = _isBuffering.asStateFlow()

    private val _isResyncingVideo = MutableStateFlow(false)
    val isResyncingVideo: StateFlow<Boolean> = _isResyncingVideo.asStateFlow()

    private val _encounteredError = MutableStateFlow<String?>(null)
    val encounteredError: StateFlow<String?> = _encounteredError.asStateFlow()

    var onError: ((String) -> Unit)? = null

    fun clearError() {
        _encounteredError.value = null
    }

    /** True when an HDMI sink is connected that can keep a real 5.1 / 7.1 layout. */
    private fun hasMultichannelOutput(): Boolean {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                ?: return false
            am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).any { device ->
                val isHdmi = device.type == android.media.AudioDeviceInfo.TYPE_HDMI ||
                    device.type == android.media.AudioDeviceInfo.TYPE_HDMI_ARC ||
                    (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
                        device.type == android.media.AudioDeviceInfo.TYPE_HDMI_EARC)
                isHdmi && device.channelCounts.any { it > 2 }
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun reportError(msg: String) {
        isSwitchingMedia = false
        playbackWatchdogJob?.cancel()
        playbackWatchdogJob = null
        firstFrameWatchdogJob?.cancel()
        firstFrameWatchdogJob = null
        resumeWatchdogJob?.cancel()
        resumeWatchdogJob = null
        bufferingJob?.cancel()
        bufferingJob = null
        _isPlaying.value = false
        _isBuffering.value = false
        stopProgressUpdates()
        _encounteredError.value = msg
        onError?.invoke(msg)
    }

    private var pendingResumePositionMs: Long = 0L
    private var pendingSeekTargetMs: Long? = null
    // Live offline-video scrubbing state (throttled keyframe seeks via setTime(target, fast = true))
    @Volatile private var isScrubbingActive: Boolean = false
    @Volatile private var isScrubMuted: Boolean = false
    @Volatile private var scrubWasPlaying: Boolean = false
    private var scrubUnmuteJob: Job? = null
    private var scrubTrailingJob: Job? = null
    private var lastScrubIssuedRt: Long = 0L
    private var lastScrubTargetMs: Long = -1L
    // Seek latency tracking for Play Party: VLC setTime() is async, audio reappears later.
    @Volatile private var lastSeekIssuedRt: Long = 0L
    @Volatile private var seekMeasureRt: Long = 0L
    @Volatile private var seekMeasureTarget: Long = 0L
    @Volatile private var seekLatencyEmaMs: Long = 0L
    private var pendingSeekStartedAtMs: Long = 0L
    private var lastTimeChangedPosMs: Long = -1L
    private var lastTimeChangedAtRealtimeMs: Long = 0L
    private val progressScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var progressJob: Job? = null
    private var lastPlayedPath: String = ""
    private var lastPlayedUri: Uri? = null
    var onEndReached: (() -> Unit)? = null
    var onFirstAudioTick: (() -> Unit)? = null
    @Volatile var isSwitchingMedia: Boolean = false
    var hasEnded: Boolean = false
        private set

    val playerState: Int get() = mediaPlayer?.playerState ?: 0

    var hasUserSelectedSubtitle: Boolean = false
    var userSelectedSubtitleTrackId: Int = -1

    init {
        initLibVLC()
    }

    private var lastRequestedVolume: Int = 100
    private var volumeRampJob: Job? = null
    private var pendingPause: Boolean = false
    /** True while paused after a fade-out left the native AudioTrack at volume 0. */
    private var isPausedAtZeroVolume: Boolean = false
    /** Bumped whenever playback state changes, so a stale pause fade cannot touch new media. */
    private var pauseGeneration: Long = 0L
    /** Music fades in and out softly; video starts and stops instantly. */
    private val musicFadeInMs: Long = if (isVideoFlow) 0L else 180L
    private val musicFadeOutMs: Long = if (isVideoFlow) 0L else 180L
    private var targetAudioSessionId: Int = 0

    private var bufferingJob: kotlinx.coroutines.Job? = null
    private var playbackWatchdogJob: kotlinx.coroutines.Job? = null
    private var resyncSeekJob: kotlinx.coroutines.Job? = null
    private var resyncClearJob: kotlinx.coroutines.Job? = null
    private var awaitResyncFrame: Boolean = false
    private var hasEverPlayed: Boolean = false
    // First TimeChanged>0 of this media. hasEverPlayed can't be used: Playing sets it before any TimeChanged.
    private var firstTimeChangedSeen: Boolean = false
    private var playbackStartTimeMs: Long = 0L
    private var pausedAtRealtimeMs: Long = 0L
    private var resumeWatchdogJob: kotlinx.coroutines.Job? = null
    private var lastHttpUsername: String? = null
    private var lastHttpPassword: String? = null
    private var lastHttpHeaders: Map<String, String> = emptyMap()
    // Stall recovery (video): bounded reopen attempts, software-decode fallback for the 2nd try.
    private var stallRecoveryAttempts: Int = 0
    private var isRecoveryReopen: Boolean = false
    private var softwareFallbackPath: String? = null
    private var firstFrameWatchdogJob: kotlinx.coroutines.Job? = null

    private val playerEventListener = MediaPlayer.EventListener { event ->
        when (event.type) {
            MediaPlayer.Event.Playing -> {
                isSwitchingMedia = false
                hasEnded = false
                hasEverPlayed = true
                bufferingJob?.cancel()
                bufferingJob = null
                playbackWatchdogJob?.cancel()
                playbackWatchdogJob = null
                _isPlaying.value = true
                _isBuffering.value = false
                _encounteredError.value = null
                armFirstFrameWatchdog()
                val currentVol = mediaPlayer?.volume ?: -1
                val rampRunning = volumeRampJob?.isActive == true
                if (!rampRunning && !isPausedAtZeroVolume && !isScrubMuted && currentVol >= 0 && currentVol != lastRequestedVolume) {
                    // Enforce mute immediately when requested (e.g. silent Play Party warm-up),
                    // otherwise ignore small deltas on the first PCM frame to prevent clicks.
                    if (lastRequestedVolume == 0 || kotlin.math.abs(currentVol - lastRequestedVolume) > 20) {
                        mediaPlayer?.volume = lastRequestedVolume
                    }
                }
                startProgressUpdates()
                if (pendingResumePositionMs > 0L) {
                    val target = pendingResumePositionMs
                    pendingResumePositionMs = 0L
                    mediaPlayer?.time = target
                    _currentTime.value = target
                }
                if (attachedLayout != null) {
                    applyResizeMode()
                    // Subtitle/vout juggling is video-only.
                    if (hasUserSelectedSubtitle && userSelectedSubtitleTrackId >= 0) {
                        mediaPlayer?.spuTrack = userSelectedSubtitleTrackId
                    } else {
                        enforceSubtitleOff()
                    }
                    val curW = getVideoWidth()
                    val curH = getVideoHeight()
                    if (curW > 0 && curH > 0) {
                        _videoSize.value = Pair(curW, curH)
                    }
                }
            }
            MediaPlayer.Event.Paused -> {
                bufferingJob?.cancel()
                bufferingJob = null
                playbackWatchdogJob?.cancel()
                playbackWatchdogJob = null
                resumeWatchdogJob?.cancel()
                resumeWatchdogJob = null
                firstFrameWatchdogJob?.cancel()
                firstFrameWatchdogJob = null
                if (pausedAtRealtimeMs == 0L) {
                    pausedAtRealtimeMs = SystemClock.elapsedRealtime()
                }
                _isBuffering.value = false
                lastTimeChangedPosMs = -1L
                lastTimeChangedAtRealtimeMs = 0L
                if (!isSwitchingMedia && !isScrubbingActive) {
                    _isPlaying.value = false
                    stopProgressUpdates()
                    mediaPlayer?.time?.takeIf { it >= 0L }?.let { _currentTime.value = it }
                }
            }
            MediaPlayer.Event.Stopped -> {
                bufferingJob?.cancel()
                bufferingJob = null
                playbackWatchdogJob?.cancel()
                playbackWatchdogJob = null
                resumeWatchdogJob?.cancel()
                resumeWatchdogJob = null
                pausedAtRealtimeMs = 0L
                _isBuffering.value = false
                lastTimeChangedPosMs = -1L
                lastTimeChangedAtRealtimeMs = 0L
                if (!isSwitchingMedia) {
                    _isPlaying.value = false
                    stopProgressUpdates()
                    mediaPlayer?.time?.takeIf { it >= 0L }?.let { _currentTime.value = it }
                }
            }
            MediaPlayer.Event.TimeChanged -> {
                if (event.timeChanged > 0L) {
                    val nowRt = SystemClock.elapsedRealtime()
                    val pos = event.timeChanged
                    val wasFirstFrame = !hasEverPlayed
                    hasEverPlayed = true
                    bufferingJob?.cancel()
                    bufferingJob = null
                    playbackWatchdogJob?.cancel()
                    playbackWatchdogJob = null
                    resumeWatchdogJob?.cancel()
                    resumeWatchdogJob = null
                    pausedAtRealtimeMs = 0L
                    _isBuffering.value = false
                    lastTimeChangedPosMs = pos
                    lastTimeChangedAtRealtimeMs = nowRt
                    val measureAt = seekMeasureRt
                    if (measureAt > 0L && kotlin.math.abs(pos - seekMeasureTarget) < 700L) {
                        val lat = (nowRt - measureAt).coerceIn(0L, 800L)
                        seekLatencyEmaMs = if (seekLatencyEmaMs == 0L) lat else (seekLatencyEmaMs * 2L + lat) / 3L
                        seekMeasureRt = 0L
                    }
                    if (!firstTimeChangedSeen) {
                        firstTimeChangedSeen = true
                        firstFrameWatchdogJob?.cancel()
                        firstFrameWatchdogJob = null
                        onFirstAudioTick?.invoke()
                    }
                    if (awaitResyncFrame && resyncSeekJob?.isActive != true) {
                        awaitResyncFrame = false
                        resyncClearJob?.cancel()
                        resyncClearJob = null
                        _isResyncingVideo.value = false
                    }
                    if (wasFirstFrame && attachedLayout != null) {
                        applyResizeMode()
                    }
                }
            }
            MediaPlayer.Event.Vout -> {
                applyResizeMode()
                if (hasUserSelectedSubtitle && userSelectedSubtitleTrackId >= 0) {
                    mediaPlayer?.spuTrack = userSelectedSubtitleTrackId
                } else {
                    enforceSubtitleOff()
                }
                val curW = getVideoWidth()
                val curH = getVideoHeight()
                if (curW > 0 && curH > 0) {
                    _videoSize.value = Pair(curW, curH)
                }
                if (awaitResyncFrame && mediaPlayer?.isPlaying != true && resyncSeekJob?.isActive != true) {
                    awaitResyncFrame = false
                    resyncClearJob?.cancel()
                    resyncClearJob = null
                    _isResyncingVideo.value = false
                }
            }
            MediaPlayer.Event.ESAdded -> {
                // Audio/Subtitle/Video track discovered; resize and subtitle checks are video-only.
                if (attachedLayout != null) {
                    applyResizeMode()
                    if (hasUserSelectedSubtitle && userSelectedSubtitleTrackId >= 0) {
                        mediaPlayer?.spuTrack = userSelectedSubtitleTrackId
                    } else {
                        enforceSubtitleOff()
                    }
                    val curW = getVideoWidth()
                    val curH = getVideoHeight()
                    if (curW > 0 && curH > 0) {
                        _videoSize.value = Pair(curW, curH)
                    }
                }
            }
            MediaPlayer.Event.LengthChanged -> _totalDuration.value = event.lengthChanged
            MediaPlayer.Event.Buffering -> {
                _buffering.value = event.buffering
                if (event.buffering >= 100f) {
                    bufferingJob?.cancel()
                    bufferingJob = null
                    _isBuffering.value = false
                } else if (!isScrubbingActive && !_isBuffering.value && bufferingJob == null) {
                    // Debounce buffering indicator by 500ms (matching online music) so quick
                    // seeks/prerolls (<0.5s) never flicker a loading overlay.
                    bufferingJob = progressScope.launch {
                        delay(500L)
                        if (mediaPlayer?.isPlaying == true || isSwitchingMedia) {
                            _isBuffering.value = true
                        }
                    }
                }
            }
            MediaPlayer.Event.EndReached -> {
                val currentPos = mediaPlayer?.time ?: 0L
                val totalLen = mediaPlayer?.length ?: 0L
                playbackWatchdogJob?.cancel()
                playbackWatchdogJob = null
                bufferingJob?.cancel()
                bufferingJob = null
                _isPlaying.value = false
                _isBuffering.value = false
                stopProgressUpdates()

                // If EndReached fired without ever playing or 0 duration, LibVLC failed to decode or open the file/stream
                if (!hasEverPlayed || (currentPos <= 1000L && totalLen <= 0L)) {
                    val err = "Cannot play this video. The codec or container format is unsupported, or the file is corrupted."
                    reportError(err)
                    return@EventListener
                }

                if (isSwitchingMedia) {
                    return@EventListener
                }

                hasEnded = true
                _currentTime.value = 0L
                onEndReached?.invoke()
            }
            MediaPlayer.Event.EncounteredError -> {
                val err = "Cannot play this media. The format or stream may be corrupted or unsupported."
                reportError(err)
            }
        }
    }

    /**
     * Builds the `--sub-margin` option.
     *
     * LibVLC counts the margin in pixels of the video output, which is the rendered video, not the
     * screen. A value derived from the screen therefore drifts: a fixed 72 dp became 18% of the
     * picture height and pushed the cue far up, while 50 raw pixels sat under the seek bar on a
     * 440 dpi panel. The margin is now a small share of the video height: in landscape the video
     * fills the screen height, in portrait it is a 16:9 letterbox, so both orientations land at
     * roughly 8% above the bottom of the picture.
     *
     * The option is global to the libVLC instance, so the value is fixed for the orientation the
     * player was created in. Rotating mid-playback keeps it until the next video opens.
     */
    private fun subtitleMarginOption(): String {
        val metrics = context.resources.displayMetrics
        val isLandscape = context.resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val screenShort = minOf(metrics.widthPixels, metrics.heightPixels)
        val videoHeightPx = if (isLandscape) {
            // A normal 16:9 file fills the screen height and is pillarboxed horizontally.
            screenShort
        } else {
            // Portrait playback letterboxes a 16:9 file across the screen width.
            (screenShort * 9f / 16f).toInt()
        }
        val floorPx = (14f * metrics.density).toInt()
        val capPx = (screenShort * 0.16f).toInt()
        // 13% keeps subtitles above the 10% bottom crop line on 20:9 displays in Cropped mode.
        val marginPx = (videoHeightPx * 0.13f).toInt().coerceIn(floorPx, capPx)
        return "--sub-margin=$marginPx"
    }

    private fun initLibVLC() {
        targetAudioSessionId = customAudioSessionId ?: if (enableAudioSession) AudioSession.id(context) else 0
        // Every option in this list must exist in the bundled libvlc build: one unknown option
        // makes libvlc_new() return null and the whole list is thrown away. "sub-autodetect-caching"
        // is not part of VLC 3.6 and used to force the safe fallback on every launch.
        // This libvlc build (3.0.22) has no AAudio module, only audiotrack and opensles.
        // Keep the AudioTrack output explicit so the list is not silently downgraded.
        val audioOutputOption = "--aout=android_audiotrack"
        val stretchOption = if (isVideoFlow) "--audio-time-stretch" else "--no-audio-time-stretch"
        val hwDecodeOption = if (isVideoFlow) "--avcodec-hw=any" else "--avcodec-hw=none"
        // Give local video 900 ms preroll so MediaCodec's first keyframe aligns cleanly with
        // AudioTrack's initial PTS and prevents read underruns on high-bitrate MKVs.
        val localFileCachingMs = if (isVideoFlow) 900 else 1200
        val primaryOptions = arrayListOf(
            audioOutputOption,
            hwDecodeOption,            // Software audio decoding for music avoids MediaCodec init clicks
            "--file-caching=$localFileCachingMs",
            "--network-caching=1000",
            stretchOption              // Pitch correction only where speed control exists
        )
        if (isVideoFlow) {
            primaryOptions.addAll(
                listOf(
                    "--no-video-title-show",   // Prevents freetype/Fontconfig init on frame 1 when subtitles are off
                    "--no-avcodec-corrupted",  // Drop unreferenced/corrupted frames instead of showing gray macroblocks
                    "--drop-late-frames",      // Drop late frames after buffering/seek instead of glitching
                    "--skip-frames",           // Allow decoder to skip to next clean keyframe on underruns
                    "--sub-text-scale=100",    // Crisp high-resolution subtitles
                    "--subsdec-encoding=UTF-8",// Universal UTF-8 subtitle decoding (prevents boxes/tofu on non-English scripts)
                    subtitleMarginOption(),    // Density-aware bottom margin keeps cues clear of the seek bar
                    "--sub-autodetect-fuzzy=3" // Automatic subtitle file detection (.srt, .vtt, .sub, .ass)
                )
            )
        } else {
            primaryOptions.add("--no-sub-autodetect-file")
        }
        // Cached positions are not worth the crash: if the rich list is ever rejected by a future
        // bundled build, retry without the optional media options before giving up on them.
        val mediaOnlyOptions = arrayOf(
            "--avcodec-hw=any",
            "--avcodec-hw=none",
            "--no-avcodec-corrupted",
            "--drop-late-frames",
            "--skip-frames",
            "--network-caching=1000",
            "--audio-time-stretch",
            "--no-audio-time-stretch",
            "--no-sub-autodetect-file"
        )
        val fallbackOptions = arrayListOf(
            "--aout=android_audiotrack",
            "--file-caching=$localFileCachingMs"
        ).apply {
            if (isVideoFlow) {
                add("--no-video-title-show")
                add("--subsdec-encoding=UTF-8")
                add("--sub-margin=50")
            }
        }
        // The session id must be a global libVLC option. It is registered with change_private()
        // in VLC, so passing it as a per-media ":audiotrack-session-id=" option is silently
        // ignored and the AudioTrack ends up on a different session than our AudioEffects.
        if (targetAudioSessionId > 0) {
            val sessionOption = "--audiotrack-session-id=$targetAudioSessionId"
            primaryOptions.add(sessionOption)
            fallbackOptions.add(sessionOption)
        }
        libVLC = tryCreateLibVlc(primaryOptions)
            ?: tryCreateLibVlc(primaryOptions.filterNot { it in mediaOnlyOptions }.toMutableList())
            ?: tryCreateLibVlc(fallbackOptions)
            // Last resort: drop the session option too, so audio always starts even if a future
            // build rejects it. Without it only the effects are lost, never playback.
            ?: tryCreateLibVlc(
                fallbackOptions.filterNot { it.startsWith("--audiotrack-session-id") }.toMutableList()
            )
        if (libVLC == null) {
            reportError("Audio engine could not start on this device.")
            return
        }
        mediaPlayer = MediaPlayer(libVLC).apply {
            if (lastRequestedVolume != 100) {
                volume = lastRequestedVolume
            }
            if (currentPlaybackSpeed != 1.0f) {
                rate = currentPlaybackSpeed
            }
            setEventListener(playerEventListener)
        }
    }

    /** Retries libvlc_new with a smaller option list; returns null when the list is rejected. */
    private fun tryCreateLibVlc(options: MutableList<String>): LibVLC? {
        return try {
            LibVLC(context.applicationContext, options)
        } catch (e: Throwable) {
            null
        }
    }

    private var attachedLayout: VideoSurfaceContainer? = null
    var currentResizeMode: ResizeMode = ResizeMode.ORIGINAL
    var currentDisplayWidth: Int = 0
    var currentDisplayHeight: Int = 0

    private val videoLayoutListener = IVLCVout.OnNewVideoLayoutListener { _, width, height, visibleWidth, visibleHeight, sarNum, sarDen ->
        val w = if (visibleWidth > 0) visibleWidth else width
        val h = if (visibleHeight > 0) visibleHeight else height
        if (w > 0 && h > 0) {
            val safeNum = if (sarNum > 0) sarNum else 1
            val safeDen = if (sarDen > 0) sarDen else 1
            val displayW = if (safeNum != safeDen) (w * safeNum) / safeDen else w
            _videoSize.value = Pair(displayW, h)
            attachedLayout?.setVideoDimensions(w, h, safeNum, safeDen)
        }
    }

    private fun bindContainerToVout(container: VideoSurfaceContainer, player: MediaPlayer) {
        val vout = player.vlcVout
        container.onBoundsUpdated = { fitW, fitH ->
            try {
                if (vout.areViewsAttached() && fitW > 0 && fitH > 0) {
                    vout.setWindowSize(fitW, fitH)
                }
            } catch (_: Throwable) {}
        }
        vout.setVideoView(container.videoSurface)
        vout.setSubtitlesView(container.subtitleSurface)
        vout.attachViews(videoLayoutListener)
        val curSize = _videoSize.value
        if (curSize.first > 0 && curSize.second > 0) {
            container.setVideoDimensions(curSize.first, curSize.second)
        }
        container.applyFittedLayout()
    }

    fun attachVideoLayout(container: VideoSurfaceContainer) {
        val player = mediaPlayer ?: return
        val vout = player.vlcVout
        if (attachedLayout === container && vout.areViewsAttached()) {
            player.setVideoTrackEnabled(true)
            container.applyFittedLayout()
            applyResizeMode()
            return
        }
        attachedLayout = container
        try {
            if (vout.areViewsAttached()) {
                vout.detachViews()
            }
            bindContainerToVout(container, player)
            player.setVideoTrackEnabled(true)
            applyResizeMode()
        } catch (_: Throwable) {
        }
    }

    fun detachVideoLayout(onlyIfLayout: VideoSurfaceContainer? = null) {
        if (onlyIfLayout != null && attachedLayout !== onlyIfLayout) {
            return
        }
        try {
            attachedLayout?.onBoundsUpdated = null
            val vout = mediaPlayer?.vlcVout
            if (vout != null && vout.areViewsAttached()) {
                vout.detachViews()
            } else {
                mediaPlayer?.detachViews()
            }
        } catch (_: Throwable) {
        }
    }

    fun reattachVideoLayout(resyncKeyframe: Boolean = false): Boolean {
        val layout = attachedLayout ?: return false
        val player = mediaPlayer ?: return false
        if (!layout.isSurfaceValid) {
            return false
        }
        val vout = player.vlcVout
        try {
            val wasDetached = !vout.areViewsAttached()
            if (wasDetached) {
                bindContainerToVout(layout, player)
            } else {
                layout.applyFittedLayout()
            }
            player.setVideoTrackEnabled(true)
            applyResizeMode()
            // Re-attaching a surface mid-GOP (e.g. returning from background audio or app switch)
            // makes hardware decoders paint gray/green P/B-frames until the next natural I-frame.
            // Wait briefly for setVideoTrackEnabled(true) to re-open MediaCodec, then snap to the
            // nearest keyframe while keeping the resync veil up until a clean frame arrives.
            if (resyncKeyframe || (wasDetached && hasEverPlayed)) {
                val curTime = player.time
                if (curTime > 0L) {
                    awaitResyncFrame = true
                    _isResyncingVideo.value = true
                    resyncSeekJob?.cancel()
                    resyncClearJob?.cancel()
                    resyncSeekJob = progressScope.launch {
                        delay(80L)
                        try {
                            val liveTime = player.time.takeIf { it > 0L } ?: curTime
                            player.time = liveTime
                        } catch (_: Throwable) {}
                    }
                    resyncClearJob = progressScope.launch {
                        delay(900L)
                        awaitResyncFrame = false
                        _isResyncingVideo.value = false
                    }
                }
            }
            return true
        } catch (_: Throwable) {
            return false
        }
    }

    /**
     * After PiP exit: replaces the video SurfaceView instance with a fresh one so any native
     * SurfaceControl crop/leash locked by RealmeUI/ColorOS (Oppo/Realme) or FuntouchOS/OriginOS
     * (Vivo) during PiP is discarded, then re-attaches LibVLC vout and snaps to a clean keyframe.
     */
    fun recoverPipSurfaceOnExit(): Boolean {
        val layout = attachedLayout ?: return false
        val player = mediaPlayer ?: return false
        if (layout.isInPipMode) return false
        awaitResyncFrame = true
        _isResyncingVideo.value = true
        resyncClearJob?.cancel()
        resyncClearJob = progressScope.launch {
            delay(950L)
            awaitResyncFrame = false
            _isResyncingVideo.value = false
        }
        try {
            val vout = player.vlcVout
            if (vout.areViewsAttached()) {
                vout.detachViews()
            }
        } catch (_: Throwable) {}
        layout.replaceVideoSurface {
            try {
                if (!layout.isInPipMode) {
                    val wasPlaying = _isPlaying.value
                    reattachVideoLayout(resyncKeyframe = wasPlaying)
                    if (!wasPlaying && player.media != null) {
                        val curTime = player.time.takeIf { it > 0L } ?: _currentTime.value
                        val savedVol = player.volume
                        player.volume = 0
                        player.play()
                        if (curTime > 0L) {
                            player.time = curTime
                        }
                        layout.postDelayed({
                            try {
                                player.pause()
                                _isPlaying.value = false
                                if (savedVol >= 0) player.volume = savedVol
                                applyResizeMode()
                                awaitResyncFrame = false
                                _isResyncingVideo.value = false
                            } catch (_: Throwable) {}
                        }, 140L)
                    }
                }
            } catch (_: Throwable) {}
        }
        return true
    }

    /** Updates whether the container is currently in PiP mode so PiP resizing stays MATCH_PARENT smooth. */
    fun setPipMode(inPip: Boolean) {
        attachedLayout?.isInPipMode = inPip
    }

    /** Updates LibVLC's output window dimensions whenever the video container resizes (e.g. PiP or rotation). */
    fun updateVideoWindowSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        attachedLayout?.applyFittedLayout(width, height)
    }

    /**
     * Re-computes centered fitted bounds on the live SurfaceView without ever tearing down
     * the active MediaCodec surface (zero black screen, zero gray glitch, zero top-left stuck).
     */
    fun syncVideoSurfaceBounds(explicitWidth: Int = 0, explicitHeight: Int = 0) {
        val layout = attachedLayout ?: return
        val player = mediaPlayer ?: return
        try {
            val vout = player.vlcVout
            if (!vout.areViewsAttached()) {
                bindContainerToVout(layout, player)
            } else {
                layout.forceSurfaceResync(explicitWidth, explicitHeight)
            }
            player.setVideoTrackEnabled(true)
            applyResizeMode()
        } catch (_: Throwable) {
        }
    }

    /**
     * Cleanly flushes and stops the active MediaCodec video decoder before detaching for
     * background audio playback so its DPB does not smear when returning to the player.
     */
    fun prepareForSurfaceRecreate() {
        try {
            mediaPlayer?.setVideoTrackEnabled(false)
        } catch (_: Throwable) {
        }
    }

    fun refreshPausedFrame() {
        val mp = mediaPlayer ?: return
        if (_isPlaying.value) return
        val layout = attachedLayout ?: return
        layout.post {
            try {
                if (!_isPlaying.value && mp.media != null) {
                    applyResizeMode()
                }
            } catch (e: Throwable) {
            }
        }
    }

    fun playMedia(
        path: String,
        uri: Uri? = null,
        resumePositionMs: Long = 0L,
        username: String? = null,
        password: String? = null,
        httpHeaders: Map<String, String> = emptyMap(),
        audioOnly: Boolean = false,
        lowLatencySync: Boolean = false
    ) {
        val vlc = libVLC ?: return
        // A reopen triggered by stall recovery keeps its attempt counter; any other start resets it.
        val isRecovering = isRecoveryReopen
        isRecoveryReopen = false
        if (!isRecovering) stallRecoveryAttempts = 0
        if (softwareFallbackPath != null && softwareFallbackPath != path) softwareFallbackPath = null
        firstFrameWatchdogJob?.cancel()
        firstFrameWatchdogJob = null
        // A pause fade left running by the previous track must never act on the media that is
        // about to start: it would drop the volume to zero and pause the new song, which is heard
        // as "play, duck, play" while the UI still says playing.
        pauseGeneration++
        pendingPause = false
        isPausedAtZeroVolume = false
        cancelVolumeRamp()
        stopProgressUpdates()
        playbackWatchdogJob?.cancel()
        playbackWatchdogJob = null
        resumeWatchdogJob?.cancel()
        resumeWatchdogJob = null
        pausedAtRealtimeMs = 0L
        isSwitchingMedia = true
        hasEnded = false
        hasEverPlayed = false
        firstTimeChangedSeen = false
        pendingSeekTargetMs = null
        isScrubbingActive = false
        isScrubMuted = false
        scrubUnmuteJob?.cancel()
        scrubUnmuteJob = null
        lastScrubIssuedRt = 0L
        lastScrubTargetMs = -1L
        lastTimeChangedPosMs = -1L
        lastTimeChangedAtRealtimeMs = 0L
        hasUserSelectedSubtitle = false
        userSelectedSubtitleTrackId = -1
        lastHttpUsername = username
        lastHttpPassword = password
        lastHttpHeaders = httpHeaders
        // Elapsed-realtime clock: pause() compares this value against SystemClock.elapsedRealtime()
        // to decide whether a fade is safe. Mixing it with the wall clock made the difference a
        // large negative number, so the fade branch never ran.
        playbackStartTimeMs = SystemClock.elapsedRealtime()
        bufferingJob?.cancel()
        bufferingJob = null
        if (isVideoFlow) {
            _isBuffering.value = false
            bufferingJob = progressScope.launch {
                delay(500L)
                if (!firstTimeChangedSeen && _encounteredError.value == null && !hasEnded) {
                    _isBuffering.value = true
                    // Never spin forever: if no frame ever ticks, recover (bounded) or report.
                    delay(stallLimitMs())
                    if (!firstTimeChangedSeen && _encounteredError.value == null && !hasEnded) {
                        recoverStalledPlayback()
                    }
                }
            }
        } else {
            _isBuffering.value = true
        }
        _encounteredError.value = null
        lastPlayedPath = path
        lastPlayedUri = uri
        _videoSize.value = Pair(0, 0)
        if (isVideoFlow) {
            try {
                val prefs = PreferencesManager(context)
                val mediaKey = path.ifEmpty { uri?.toString() ?: "" }
                val savedModeStr = if (mediaKey.isNotEmpty()) prefs.getVideoResizeMode(mediaKey) ?: prefs.getDefaultResizeMode() else prefs.getDefaultResizeMode()
                currentResizeMode = ResizeMode.fromString(savedModeStr)
            } catch (_: Throwable) {}
        }
        val previousPfd = currentPfd
        var newPfd: android.os.ParcelFileDescriptor? = null
        try {
            val isOnlineStream = path.startsWith("http://", true) ||
                path.startsWith("https://", true) ||
                path.startsWith("rtsp://", true) ||
                path.startsWith("rtmp://", true) ||
                path.startsWith("mms://", true) ||
                path.startsWith("ftp://", true) ||
                path.startsWith("udp://", true) ||
                (uri != null && (uri.scheme == "http" || uri.scheme == "https" || uri.scheme == "rtsp" || uri.scheme == "rtmp" || uri.scheme == "ftp" || uri.scheme == "udp"))

            // Validate local file integrity upfront
            if (path.isNotEmpty() && !isOnlineStream) {
                val file = java.io.File(path)
                if (!file.exists()) {
                    reportError("Video file not found. It may have been moved, deleted, or unmounted.")
                    return
                }
                if (file.length() == 0L) {
                    reportError("Cannot play video. File is empty (0 bytes) or corrupted.")
                    return
                }
            }

            val forcedDemux = detectDemuxer(path, uri)
            val media = when {
                isOnlineStream -> {
                    val streamUri = uri ?: Uri.parse(path)
                    Media(vlc, streamUri)
                }
                path.isNotEmpty() && java.io.File(path).exists() -> {
                    val file = java.io.File(path)
                    if (forcedDemux != null) {
                        val pfd = try {
                            android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
                        } catch (_: Exception) { null }
                        if (pfd != null) {
                            newPfd = pfd
                            Media(vlc, pfd.fileDescriptor)
                        } else {
                            Media(vlc, path)
                        }
                    } else {
                        Media(vlc, path)
                    }
                }
                uri != null -> {
                    val pfd = try { context.contentResolver.openFileDescriptor(uri, "r") } catch (e: Exception) { null }
                    if (pfd != null) {
                        if (pfd.statSize == 0L) {
                            try { pfd.close() } catch (_: Exception) {}
                            reportError("Cannot play video. File is empty (0 bytes) or corrupted.")
                            return
                        }
                        newPfd = pfd
                        Media(vlc, pfd.fileDescriptor)
                    } else {
                        if (uri.scheme == "content") {
                            reportError("Cannot open video. Storage access denied or file was deleted.")
                            return
                        }
                        Media(vlc, uri)
                    }
                }
                else -> {
                    reportError("Cannot access or open media file.")
                    return
                }
            }
            val isOggOrOpus = !isOnlineStream && (
                forcedDemux == "ogg" ||
                    path.endsWith(".opus", true) ||
                    path.endsWith(".ogg", true) ||
                    path.endsWith(".oga", true)
                )
            if (forcedDemux != null) {
                // VLC's native ogg demuxer only timestamps at page boundaries (1 s on Opus),
                // triggering AudioTrack flushes and underruns after pause/resume. Use FFmpeg's
                // avformat demuxer for Ogg/Opus music so every 20 ms packet gets an exact PTS.
                val effectiveDemux = if (!isVideoFlow && forcedDemux == "ogg") "avformat" else forcedDemux
                media.addOption(":demux=$effectiveDemux,any")
            } else if (!isVideoFlow && isOggOrOpus) {
                media.addOption(":demux=avformat,any")
            }

            if (isVideoFlow) {
                // Accurate keyframe seek for all seeks, buffering recoveries, and resyncs prevents
                // gray/green P-frame smearing on both local MKV/MP4 files and HTTP streams.
                media.addOption(":no-input-fast-seek")
            }
            if (resumePositionMs > 1000L) {
                val startSec = resumePositionMs / 1000L
                media.addOption(":start-time=$startSec")
                pendingResumePositionMs = 0L
            } else {
                pendingResumePositionMs = resumePositionMs
            }
            val isLocalAudioFile = !isOnlineStream && listOf(
                ".mp3", ".flac", ".wav", ".ogg", ".m4a", ".aac", ".opus", ".wma", ".alac", ".dsd"
            ).any { path.endsWith(it, true) }
            if (isOnlineStream) {
                // Symmetric audio caching (900ms) across Host & Guest gives faster online start
                // while keeping speaker-to-clock pipeline delay identical; HD online videos keep 5000ms.
                media.addOption(":network-caching=${if (audioOnly) 900 else 5000}")
                media.addOption(":http-reconnect")
                httpHeaders["User-Agent"]?.let { media.addOption(":http-user-agent=$it") }
                httpHeaders["Referer"]?.let { media.addOption(":http-referrer=$it") }
                if (!username.isNullOrBlank()) {
                    media.addOption(":http-user=$username")
                    media.addOption(":rtsp-user=$username")
                }
                if (!password.isNullOrBlank()) {
                    media.addOption(":http-pwd=$password")
                    media.addOption(":rtsp-pwd=$password")
                }
            } else {
                if (isLocalAudioFile) {
                    media.addOption(":no-video")
                }
                // Keep caching 100% symmetric between solo Host and Play Party Guest:
                // Ogg/Opus needs 1200ms for 1s pages; MP3/M4A/FLAC/AAC use fast 400ms.
                val localFileCachingMs = when {
                    isVideoFlow -> 900
                    isOggOrOpus -> 1200
                    else -> 400
                }
                media.addOption(":file-caching=$localFileCachingMs")
            }
            if (isVideoFlow) {
                // Subtitles are off unless this viewer already chose a track for this playback.
                // Passing both :sub-track=-1 and :sub-track-id=-1 prevents libass from opening
                // during initial video start while keeping all tracks selectable on demand.
                if (userSelectedSubtitleTrackId >= 0) {
                    media.addOption(":sub-track=$userSelectedSubtitleTrackId")
                } else {
                    media.addOption(":sub-track=-1")
                    media.addOption(":sub-track-id=-1")
                }
                // Multichannel soundtracks (AC-3, E-AC-3, DTS, TrueHD) are decoded in software and
                // must be folded into the stereo track this device actually plays. Some 5.1 mixes
                // drop the centre channel without an explicit stereo target, so dialogue vanishes.
                // HDMI outputs keep their native layout, everything else is downmixed to stereo.
                if (!hasMultichannelOutput()) {
                    media.addOption(":audio-channels=2")
                }
                val prefs = PreferencesManager(context)
                val hwMode = prefs.getVideoHwDecoder()
                val profileMode = prefs.getVideoEnhancerMode()
                val highColor = prefs.isVideoHighColorQuality()
                val deint = prefs.getVideoDeinterlaceMode()

                // LibVLC's pixel-level filters (adjust picture profile, RV32 32-bit chroma, and
                // yadif/blend deinterlacing) operate on decoded software frames, not opaque
                // MediaCodec HW surfaces. Automatically switch to software rendering whenever any
                // of those filters is active so every option applies natively with zero emulation.
                val needsSoftwarePipeline =
                    profileMode == "VIVID" ||
                    profileMode == "CINEMA" ||
                    highColor ||
                    deint == "YADIF" ||
                    deint == "BLEND"

                val (hwEnabled, forceHW) = when {
                    isLocalAudioFile || hwMode == "SOFTWARE" || needsSoftwarePipeline ||
                        (softwareFallbackPath != null && softwareFallbackPath == path) -> Pair(false, false)
                    hwMode == "FORCE_HW" -> Pair(true, true)
                    else -> Pair(true, false)
                }
                media.setHWDecoderEnabled(hwEnabled, forceHW)
                if (hwEnabled) {
                    // Prefer MediaCodec JNI over NdkMediaCodec to avoid Qualcomm OMX
                    // NdkMediaCodec flush error (-38) macroblocks on seek/buffering/resume,
                    // while keeping NDK and software decoders as automatic fallbacks.
                    media.addOption(":codec=mediacodec_jni,mediacodec_ndk,all")
                }

                when (deint) {
                    "YADIF" -> {
                        media.addOption(":deinterlace=1")
                        media.addOption(":deinterlace-mode=yadif")
                    }
                    "BLEND" -> {
                        media.addOption(":deinterlace=1")
                        media.addOption(":deinterlace-mode=blend")
                    }
                    "OFF" -> {
                        media.addOption(":deinterlace=0")
                    }
                }
                when (profileMode) {
                    "VIVID" -> {
                        media.addOption(":video-filter=adjust")
                        media.addOption(":contrast=1.10")
                        media.addOption(":saturation=1.18")
                        media.addOption(":gamma=0.98")
                        media.addOption(":brightness=1.02")
                    }
                    "CINEMA" -> {
                        media.addOption(":video-filter=adjust")
                        media.addOption(":contrast=1.06")
                        media.addOption(":saturation=0.94")
                        media.addOption(":gamma=1.06")
                        media.addOption(":brightness=0.98")
                    }
                }
                if (highColor) {
                    media.addOption(":android-display-chroma=RV32")
                }
                // Reset stale dimensions and probe local video dimensions off the UI thread so
                // Fit / Stretch / Cropped work reliably even on MKVs where currentVideoTrack lags or returns 0.
                _videoSize.value = Pair(0, 0)
                if (!isOnlineStream) {
                    probeLocalVideoSizeAsync(path, uri)
                }
            } else {
                // Keep MediaCodec disabled for music playback: probing vendor hardware audio
                // decoders before falling back to software causes a startup click on local tracks.
                media.setHWDecoderEnabled(false, false)
                if (isOggOrOpus) {
                    // Pair avformat with FFmpeg's software Opus/Vorbis decoder to avoid libopus
                    // PTS drift flushes in libVLC 3.0.x on Android AudioTrack resume.
                    media.addOption(":codec=avcodec,all")
                }
            }
            mediaPlayer?.apply {
                setEventListener(null)
                this.media = media
                media.release()
                currentPfd = newPfd
                if (previousPfd != null && previousPfd !== newPfd) {
                    try { previousPfd.close() } catch (_: Exception) {}
                }
                setEventListener(playerEventListener)
                val currentVol = volume
                if ((currentVol >= 0 && currentVol != lastRequestedVolume) || lastRequestedVolume != 100) {
                    volume = lastRequestedVolume
                }
                if (currentPlaybackSpeed != 1.0f) {
                    rate = currentPlaybackSpeed
                }
                play()
            }

            // Watchdog: a network stream can spend a long time opening and buffering before the
            // first frame, so one fixed deadline is not a failure signal. The check repeats and
            // only reports when the player itself is silent — nothing playing, nothing buffering,
            // no open in progress. An explicit player error is reported at once.
            val watchdogStepMs = if (isOnlineStream) 4000L else 2500L
            playbackWatchdogJob = progressScope.launch {
                var silentChecks = 0
                while (isActive) {
                    delay(watchdogStepMs)
                    if (_isPlaying.value || hasEverPlayed || _encounteredError.value != null) return@launch
                    val player = mediaPlayer ?: return@launch
                    // Hard ceiling: "Opening"/switching must not be treated as progress forever.
                    if (SystemClock.elapsedRealtime() - playbackStartTimeMs > (if (isOnlineStream) 45_000L else 25_000L)) {
                        reportError(
                            if (isOnlineStream) {
                                "Cannot connect to video stream. The link may be offline, invalid, or unreachable."
                            } else {
                                "Video playback timed out. The format or codec may be unsupported."
                            }
                        )
                        return@launch
                    }
                    val state = player.playerState
                    if (state == org.videolan.libvlc.interfaces.IMedia.State.Error) {
                        reportError(
                            if (isOnlineStream) {
                                "Cannot connect to video stream. The link may be offline, invalid, or unreachable."
                            } else {
                                "Video playback timed out. The format or codec may be unsupported."
                            }
                        )
                        return@launch
                    }
                    val waiting = isSwitchingMedia ||
                        _isBuffering.value ||
                        _buffering.value > 0f ||
                        player.isPlaying ||
                        state == org.videolan.libvlc.interfaces.IMedia.State.Opening ||
                        state == org.videolan.libvlc.interfaces.IMedia.State.Playing
                    if (waiting) {
                        silentChecks = 0
                        continue
                    }
                    silentChecks++
                    if (silentChecks < if (isOnlineStream) 3 else 2) continue
                    reportError(
                        if (isOnlineStream) {
                            "Cannot connect to video stream. The link may be offline, invalid, or unreachable."
                        } else {
                            "Video playback timed out. The format or codec may be unsupported."
                        }
                    )
                    return@launch
                }
            }
        } catch (e: Exception) {
            if (newPfd != null && newPfd !== currentPfd) {
                try { newPfd.close() } catch (_: Exception) {}
            }
            val err = "Cannot play this media: ${e.localizedMessage ?: "Playback error"}"
            reportError(err)
        }
    }

    fun togglePlayPause() {
        val player = mediaPlayer ?: return
        // While the short fade-out before a pause is still running the stream is technically
        // playing, so a fast second tap must resume instead of queueing another pause.
        if (pendingPause) {
            play()
            return
        }
        if (player.isPlaying) {
            pause()
        } else {
            play()
        }
    }

    fun play() {
        val player = mediaPlayer ?: return
        cancelVolumeRamp()
        val wasPendingPause = pendingPause
        val wasZeroPaused = isPausedAtZeroVolume
        pendingPause = false
        isPausedAtZeroVolume = false
        pauseGeneration++
        val logical = lastRequestedVolume
        if (wasPendingPause && player.isPlaying) {
            // Resumed while the pause fade-out was still running: ramp smoothly back up from the
            // current level instead of snapping the volume.
            if (musicFadeInMs > 0L) {
                val start = currentPlayerVolume(0)
                if (start != logical) {
                    volumeRampJob = progressScope.launch {
                        rampVolumeInternal(start, logical, musicFadeInMs)
                    }
                }
            }
            return
        }
        if (player.isPlaying) return
        val state = player.playerState
        val isAtEnd = _totalDuration.value > 0L && _currentTime.value >= _totalDuration.value - 1000L
        // Reload only when the media is genuinely finished. A transient Stopped/NothingSpecial
        // state while opening or seeking used to reload the file from 0:00, which is heard as
        // the song stopping and then playing again.
        if (hasEnded || state == 6 || isAtEnd) {
            hasEnded = false
            if (lastPlayedPath.isNotEmpty() || lastPlayedUri != null) {
                playMedia(lastPlayedPath, lastPlayedUri, 0L)
                return
            }
            player.time = 0L
        }
        if (wasZeroPaused && musicFadeInMs > 0L) {
            // The AudioTrack was paused at volume 0, so resuming starts silently and ramps up
            // after a short settle delay without any gain snap or click.
            player.play()
            if (attachedLayout != null) {
                applyResizeMode()
            }
            volumeRampJob = progressScope.launch {
                delay(25L)
                rampVolumeInternal(0, logical, musicFadeInMs)
            }
            return
        }
        // Plain resume without a prior fade-out: keep the AudioTrack volume untouched.
        val pausedDurationMs = if (pausedAtRealtimeMs > 0L) {
            SystemClock.elapsedRealtime() - pausedAtRealtimeMs
        } else {
            0L
        }
        pausedAtRealtimeMs = 0L
        val resumeTargetMs = _currentTime.value.coerceAtLeast(player.time.coerceAtLeast(0L))
        val playTriggeredAtRt = SystemClock.elapsedRealtime()
        if (isVideoFlow && pausedDurationMs >= 15_000L && attachedLayout != null) {
            try {
                if (!player.vlcVout.areViewsAttached()) {
                    bindContainerToVout(attachedLayout!!, player)
                }
            } catch (_: Throwable) {}
        }
        player.play()
        if (attachedLayout != null) {
            applyResizeMode()
        }
        if (isVideoFlow && hasEverPlayed) {
            scheduleVideoResumeWatchdog(playTriggeredAtRt, resumeTargetMs)
        }
    }

    /**
     * Recovers transparently if Android's MediaCodec or AudioTrack was reclaimed/stalled while
     * the video sat paused for a long time: first tries a lightweight keyframe nudge, then
     * silently re-opens the media at the exact saved timestamp if playback still does not tick.
     */
    private fun scheduleVideoResumeWatchdog(playTriggeredAtRt: Long, resumeTargetMs: Long) {
        resumeWatchdogJob?.cancel()
        // Generous deadlines: a slow device or a network stream can need well over a second for
        // the first tick after resume. A short deadline turned normal resumes into reopen + spinner.
        val online = isOnlineMedia()
        val stage1Ms = if (online) 4_500L else 2_500L
        val stage2Ms = if (online) 5_000L else 3_000L
        resumeWatchdogJob = progressScope.launch {
            delay(stage1Ms)
            val p1 = mediaPlayer ?: return@launch
            if (!p1.isPlaying || lastTimeChangedAtRealtimeMs >= playTriggeredAtRt || isSwitchingMedia) {
                return@launch
            }
            // A stream that is genuinely buffering is slow, not stuck: wait longer first.
            if (online && _buffering.value in 1f..99f) {
                delay(3_000L)
                if (!p1.isPlaying || lastTimeChangedAtRealtimeMs >= playTriggeredAtRt || isSwitchingMedia) {
                    return@launch
                }
            }
            // Stage 1: nudge MediaCodec/AudioTrack with a keyframe resync at the current position.
            try {
                if (attachedLayout != null) {
                    reattachVideoLayout(resyncKeyframe = true)
                } else if (resumeTargetMs > 0L) {
                    p1.time = resumeTargetMs
                }
            } catch (_: Throwable) {}

            delay(stage2Ms)
            val p2 = mediaPlayer ?: return@launch
            if (!p2.isPlaying || lastTimeChangedAtRealtimeMs >= playTriggeredAtRt || isSwitchingMedia) {
                return@launch
            }
            // Stage 2: decoder was reclaimed/deadlocked by the OS during the pause.
            recoverStalledPlayback()
        }
    }

    private fun isOnlineMedia(): Boolean {
        val p = lastPlayedPath
        val scheme = lastPlayedUri?.scheme?.lowercase()
        return p.startsWith("http://", true) || p.startsWith("https://", true) ||
            p.startsWith("rtsp://", true) || p.startsWith("rtmp://", true) ||
            scheme == "http" || scheme == "https" || scheme == "rtsp" || scheme == "rtmp"
    }

    private fun stallLimitMs(): Long = if (isOnlineMedia()) 20_000L else 8_000L

    /** Playing event arrived but no frame ever ticks: same bounded recovery, never a silent spinner. */
    private fun armFirstFrameWatchdog() {
        firstFrameWatchdogJob?.cancel()
        firstFrameWatchdogJob = null
        if (!isVideoFlow || firstTimeChangedSeen) return
        firstFrameWatchdogJob = progressScope.launch {
            delay(stallLimitMs())
            if (!firstTimeChangedSeen && _encounteredError.value == null && mediaPlayer?.isPlaying == true) {
                recoverStalledPlayback()
            }
        }
    }

    /**
     * Bounded stall recovery for video: attempt 1 reopens at the saved position (hardware
     * decode), attempt 2 reopens with software decoding (hardware decoder reclaimed/dead on some
     * Realme/Oppo/Vivo builds). After that, report a real error instead of spinning forever.
     */
    private fun recoverStalledPlayback() {
        if (!isVideoFlow) return
        val path = lastPlayedPath
        val uri = lastPlayedUri
        if (path.isEmpty() && uri == null) return
        if (stallRecoveryAttempts >= 2) {
            reportError("Playback stalled. The video decoder or connection stopped responding. Please try again.")
            return
        }
        stallRecoveryAttempts++
        val target = _currentTime.value.coerceAtLeast(0L)
        if (stallRecoveryAttempts >= 2) softwareFallbackPath = path
        isRecoveryReopen = true
        playMedia(
            path = path,
            uri = uri,
            resumePositionMs = target,
            username = lastHttpUsername,
            password = lastHttpPassword,
            httpHeaders = lastHttpHeaders
        )
    }

    fun pause(immediate: Boolean = false) {
        val player = mediaPlayer ?: return
        resumeWatchdogJob?.cancel()
        resumeWatchdogJob = null
        if (pausedAtRealtimeMs == 0L) {
            pausedAtRealtimeMs = SystemClock.elapsedRealtime()
        }
        if (immediate && pendingPause) {
            // Cut a running fade-out short: party pause must land on the host's beat.
            cancelVolumeRamp()
            pendingPause = false
            isPausedAtZeroVolume = false
            pauseGeneration++
            try { player.volume = lastRequestedVolume } catch (_: Throwable) {}
            try { player.pause() } catch (_: Throwable) {}
            _isPlaying.value = false
            return
        }
        if (!player.isPlaying || pendingPause) return
        // A pause in the first moment of playback skips the fade: the AudioTrack is still settling
        // and a volume ramp makes the output restart audibly.
        val sinceStart = SystemClock.elapsedRealtime() - playbackStartTimeMs
        if (immediate || sinceStart < 600L || musicFadeOutMs <= 0L) {
            cancelVolumeRamp()
            pendingPause = false
            isPausedAtZeroVolume = false
            pauseGeneration++
            try { player.pause() } catch (_: Throwable) {}
            _isPlaying.value = false
            return
        }
        cancelVolumeRamp()
        pendingPause = true
        pauseGeneration++
        val generation = pauseGeneration
        volumeRampJob = progressScope.launch {
            val start = currentPlayerVolume(lastRequestedVolume)
            rampVolumeInternal(start, 0, musicFadeOutMs.coerceAtLeast(1L))
            // A new track or resume started while this fade was running: leave its audio alone.
            if (!pendingPause || generation != pauseGeneration) return@launch
            // Let the AudioTrack render true silence before pausing asynchronously.
            delay(35L)
            if (!pendingPause || generation != pauseGeneration) return@launch
            // Keep volume at 0 while paused instead of restoring it right after async pause():
            // writing volume back to 100 before the native AudioTrack finishes pausing caused a
            // pop/snap (especially on Ogg Opus's 1 s pages) and left AudioFlinger gain dirty.
            isPausedAtZeroVolume = true
            try { player.pause() } catch (_: Throwable) {}
            pendingPause = false
            _isPlaying.value = false
            if (attachedLayout != null) {
                applyResizeMode()
            }
        }
    }

    /** Fast temporary level change (audio focus ducking) that keeps the user's logical volume. */
    fun rampVolume(targetVolume: Int, durationMs: Long = 90L) {
        val player = mediaPlayer ?: return
        if (pendingPause || isPausedAtZeroVolume || isScrubMuted) return
        cancelVolumeRamp()
        val target = targetVolume.coerceIn(0, 200)
        val start = currentPlayerVolume(target)
        if (start == target) return
        volumeRampJob = progressScope.launch {
            rampVolumeInternal(start, target, durationMs)
        }
    }

    private fun currentPlayerVolume(fallback: Int): Int {
        val raw = try { mediaPlayer?.volume ?: -1 } catch (_: Throwable) { -1 }
        return if (raw >= 0) raw else fallback
    }

    private suspend fun rampVolumeInternal(from: Int, to: Int, durationMs: Long) {
        val steps = (durationMs / 10L).coerceAtLeast(1L).toInt()
        val stepDelayMs = (durationMs / steps).coerceAtLeast(1L)
        var lastWritten = -1
        for (i in 1..steps) {
            val progress = i.toDouble() / steps.toDouble()
            // Cosine ease-in-out gives a smooth perceptual transition near silence.
            val eased = 0.5 * (1.0 - kotlin.math.cos(kotlin.math.PI * progress))
            val level = (from + (to - from) * eased).toInt().coerceIn(0, 200)
            if (level != lastWritten) {
                try { mediaPlayer?.volume = level } catch (_: Throwable) {}
                lastWritten = level
            }
            delay(stepDelayMs)
        }
        val finalLevel = to.coerceIn(0, 200)
        if (lastWritten != finalLevel) {
            try { mediaPlayer?.volume = finalLevel } catch (_: Throwable) {}
        }
    }

    private fun cancelVolumeRamp() {
        volumeRampJob?.cancel()
        volumeRampJob = null
    }

    /** Fade the current audio out before stopping it, used when a new track takes over. */
    fun stopWithFade() {
        val player = mediaPlayer ?: return
        // Too early to fade: the output is still settling and a ramp would restart it audibly.
        if (!player.isPlaying || musicFadeOutMs <= 0L ||
            SystemClock.elapsedRealtime() - playbackStartTimeMs < 600L) {
            stop()
            return
        }
        pauseGeneration++
        val generation = pauseGeneration
        cancelVolumeRamp()
        pendingPause = true
        volumeRampJob = progressScope.launch {
            rampVolumeInternal(currentPlayerVolume(lastRequestedVolume), 0, musicFadeOutMs.coerceAtLeast(1L))
            if (generation != pauseGeneration) return@launch
            delay(35L)
            if (generation != pauseGeneration) return@launch
            try { player.stop() } catch (_: Throwable) {}
            isPausedAtZeroVolume = true
            pendingPause = false
            _isPlaying.value = false
        }
    }

    fun stop() {
        val player = mediaPlayer ?: return
        // Stopping invalidates any fade that is still in flight.
        pauseGeneration++
        pendingPause = false
        isPausedAtZeroVolume = false
        pendingSeekTargetMs = null
        isScrubbingActive = false
        isScrubMuted = false
        scrubUnmuteJob?.cancel()
        scrubUnmuteJob = null
        lastScrubIssuedRt = 0L
        lastScrubTargetMs = -1L
        lastTimeChangedPosMs = -1L
        lastTimeChangedAtRealtimeMs = 0L
        cancelVolumeRamp()
        if (player.isPlaying || player.media != null) {
            try { player.stop() } catch (_: Throwable) {}
        }
        _isPlaying.value = false
        try { currentPfd?.close() } catch (_: Exception) {}
        currentPfd = null
    }

    /**
     * Stops playback and detaches any loaded media so a subsequent play/resume can never
     * accidentally restart the previous track (e.g. after syncing a new track from Web Server).
     */
    fun clearLoadedMedia() {
        stop()
        val player = mediaPlayer
        if (player != null) {
            try {
                player.media?.release()
            } catch (_: Throwable) {}
            try {
                player.media = null
            } catch (_: Throwable) {}
        }
        lastPlayedPath = ""
        lastPlayedUri = null
        hasEnded = false
        resetProgress()
    }

    /**
     * Live keyframe scrub for offline/local videos during active finger drag (horizontal gesture or
     * bottom timebar). Pauses native playback while dragging so background decoding never races with
     * keyframe seeks (prevents frame blinking on HEVC/x265 MKV), mutes native LibVLC audio output
     * without touching [lastRequestedVolume], throttles fast seeks (`setTime(target, true)`) with a
     * trailing catch-up seek, suppresses the buffering overlay mid-drag, and avoids polluting Play
     * Party seek-latency telemetry. Call [endScrub] when the drag finishes or cancels.
     */
    fun scrubSeek(timeMs: Long) {
        val player = mediaPlayer ?: return
        if (player.media == null) return
        val dur = if (player.length > 0L) player.length else _totalDuration.value
        val target = if (dur > 0L) timeMs.coerceIn(0L, dur) else timeMs.coerceAtLeast(0L)
        val nowRt = SystemClock.elapsedRealtime()

        scrubUnmuteJob?.cancel()
        scrubUnmuteJob = null
        if (!isScrubMuted) {
            isScrubMuted = true
            cancelVolumeRamp()
            try { player.volume = 0 } catch (_: Throwable) {}
        } else {
            try {
                if (player.volume != 0) player.volume = 0
            } catch (_: Throwable) {}
        }

        if (!isScrubbingActive) {
            val wasPlayingNow = try { player.isPlaying && !pendingPause } catch (_: Exception) { false }
            scrubWasPlaying = wasPlayingNow
            isScrubbingActive = true
            if (wasPlayingNow) {
                try { player.pause() } catch (_: Throwable) {}
            }
        }
        pendingSeekTargetMs = target
        pendingSeekStartedAtMs = nowRt
        _currentTime.value = target
        bufferingJob?.cancel()
        bufferingJob = null
        _isBuffering.value = false

        val elapsed = nowRt - lastScrubIssuedRt
        val shouldDispatch = lastScrubIssuedRt == 0L ||
            (elapsed >= 280L && kotlin.math.abs(target - lastScrubTargetMs) >= 900L)
        if (shouldDispatch) {
            scrubTrailingJob?.cancel()
            scrubTrailingJob = null
            dispatchScrubPreviewSeek(player, target, nowRt)
        } else if (kotlin.math.abs(target - lastScrubTargetMs) >= 350L) {
            // Trailing catch-up so stopping the finger mid-drag still shows the latest frame.
            scrubTrailingJob?.cancel()
            val waitMs = (280L - elapsed).coerceIn(60L, 280L)
            scrubTrailingJob = progressScope.launch {
                delay(waitMs)
                if (!isScrubbingActive) return@launch
                val latestTarget = pendingSeekTargetMs ?: return@launch
                val p = mediaPlayer ?: return@launch
                if (p.media == null) return@launch
                if (kotlin.math.abs(latestTarget - lastScrubTargetMs) >= 350L) {
                    dispatchScrubPreviewSeek(p, latestTarget, SystemClock.elapsedRealtime())
                }
            }
        }
    }

    private fun dispatchScrubPreviewSeek(player: MediaPlayer, target: Long, nowRt: Long) {
        lastScrubIssuedRt = nowRt
        lastScrubTargetMs = target
        lastSeekIssuedRt = nowRt
        seekMeasureRt = 0L
        lastTimeChangedPosMs = -1L
        lastTimeChangedAtRealtimeMs = 0L
        try {
            player.setTime(target, true)
        } catch (_: Exception) {}
    }

    /**
     * Ends an active live scrub session. When [finalTimeMs] is provided, issues a final exact seek
     * (`fast = false`), resumes native playback if the video was playing before the drag started,
     * and unmutes audio cleanly once the seek buffer flushes (~90ms).
     */
    fun endScrub(finalTimeMs: Long? = null) {
        val wasMuted = isScrubMuted
        val shouldResume = scrubWasPlaying && !pendingPause
        scrubWasPlaying = false
        isScrubbingActive = false
        scrubTrailingJob?.cancel()
        scrubTrailingJob = null
        lastScrubIssuedRt = 0L
        lastScrubTargetMs = -1L
        scrubUnmuteJob?.cancel()
        scrubUnmuteJob = null
        val player = mediaPlayer
        val isPlayingNow = shouldResume || (player?.isPlaying == true)
        if (finalTimeMs != null) {
            seekToInternal(finalTimeMs, keepScrubMute = wasMuted && isPlayingNow)
            if (shouldResume && player != null && player.media != null) {
                try { player.play() } catch (_: Throwable) {}
            }
            if (wasMuted) {
                if (isPlayingNow) {
                    scrubUnmuteJob = progressScope.launch {
                        delay(90L)
                        if (!isScrubbingActive) {
                            isScrubMuted = false
                            if (!pendingPause && !isPausedAtZeroVolume) {
                                try { mediaPlayer?.volume = lastRequestedVolume } catch (_: Throwable) {}
                            }
                        }
                    }
                } else {
                    isScrubMuted = false
                    if (!pendingPause && !isPausedAtZeroVolume) {
                        try { mediaPlayer?.volume = lastRequestedVolume } catch (_: Throwable) {}
                    }
                }
            }
        } else {
            if (shouldResume && player != null && player.media != null) {
                try { player.play() } catch (_: Throwable) {}
            }
            if (wasMuted) {
                isScrubMuted = false
                if (!pendingPause && !isPausedAtZeroVolume) {
                    try { mediaPlayer?.volume = lastRequestedVolume } catch (_: Throwable) {}
                }
            }
        }
    }

    fun seekTo(timeMs: Long) {
        seekToInternal(timeMs, keepScrubMute = false)
    }

    private fun seekToInternal(timeMs: Long, keepScrubMute: Boolean) {
        isScrubbingActive = false
        scrubWasPlaying = false
        scrubTrailingJob?.cancel()
        scrubTrailingJob = null
        lastScrubIssuedRt = 0L
        lastScrubTargetMs = -1L
        if (!keepScrubMute && isScrubMuted) {
            scrubUnmuteJob?.cancel()
            scrubUnmuteJob = null
            isScrubMuted = false
            if (!pendingPause && !isPausedAtZeroVolume) {
                try { mediaPlayer?.volume = lastRequestedVolume } catch (_: Throwable) {}
            }
        }
        val target = timeMs.coerceAtLeast(0L)
        val nowRt = SystemClock.elapsedRealtime()
        lastSeekIssuedRt = nowRt
        // Only big jumps give a clean latency sample (old vs new position is distinguishable).
        val fromPos = currentPositionMs()
        seekMeasureRt = if (kotlin.math.abs(target - fromPos) > 1500L && mediaPlayer?.isPlaying == true) nowRt else 0L
        seekMeasureTarget = target
        pendingSeekTargetMs = target
        pendingSeekStartedAtMs = nowRt
        lastTimeChangedPosMs = -1L
        lastTimeChangedAtRealtimeMs = 0L
        mediaPlayer?.time = target
        _currentTime.value = target
        if (isVideoFlow && mediaPlayer?.isPlaying == true) {
            bufferingJob?.cancel()
            _isBuffering.value = false
            bufferingJob = progressScope.launch {
                delay(500L)
                if (mediaPlayer?.isPlaying == true) {
                    _isBuffering.value = true
                }
            }
        }
    }

    /** True while a recent seek has not settled yet: position reads are not trustworthy. */
    fun isSeekSettling(): Boolean {
        val issued = lastSeekIssuedRt
        if (issued <= 0L) return false
        return SystemClock.elapsedRealtime() - issued < (seekLatencyMs() + 450L)
    }

    /** Smoothed time from seekTo() until audio is heard at the new spot (default 100 ms). */
    fun seekLatencyMs(): Long {
        val v = seekLatencyEmaMs
        return if (v > 0L) v.coerceIn(20L, 600L) else 100L
    }

    /** Clears the cached position/duration when a new track is loaded. */
    fun resetProgress() {
        pendingResumePositionMs = 0L
        pendingSeekTargetMs = null
        isScrubbingActive = false
        scrubWasPlaying = false
        isScrubMuted = false
        scrubTrailingJob?.cancel()
        scrubTrailingJob = null
        scrubUnmuteJob?.cancel()
        scrubUnmuteJob = null
        lastScrubIssuedRt = 0L
        lastScrubTargetMs = -1L
        lastTimeChangedPosMs = -1L
        lastTimeChangedAtRealtimeMs = 0L
        _currentTime.value = 0L
        _totalDuration.value = 0L
    }

    /** Displays a restored/synced paused position in the mini & big player before playback starts. */
    fun setRestoredProgress(positionMs: Long, durationMs: Long = 0L) {
        _currentTime.value = positionMs.coerceAtLeast(0L)
        if (durationMs > 0L) {
            _totalDuration.value = durationMs
        }
    }

    private fun startProgressUpdates() {
        progressJob?.cancel()
        progressJob = progressScope.launch {
            while (isActive) {
                val player = mediaPlayer ?: break
                if (!player.isPlaying) break
                if (isScrubbingActive) {
                    delay(100L)
                    continue
                }
                val position = player.time
                if (position >= 0L) {
                    val seekTarget = pendingSeekTargetMs
                    val seekIsStillPending = seekTarget != null &&
                        SystemClock.elapsedRealtime() - pendingSeekStartedAtMs < 800L &&
                        kotlin.math.abs(position - seekTarget) > 1000L
                    if (seekIsStillPending) {
                        _currentTime.value = seekTarget!!
                    } else {
                        pendingSeekTargetMs = null
                        _currentTime.value = position
                    }
                }
                delay(100L)
            }
        }
    }

    private fun stopProgressUpdates() {
        progressJob?.cancel()
        progressJob = null
    }

    /** Live player position (falls back to the cached tick when the player is not ready). */
    fun currentPositionMs(): Long {
        val live = mediaPlayer?.time ?: -1L
        return if (live > 0L) live else _currentTime.value
    }

    /**
     * Sub-frame interpolated playback position anchored to the latest LibVLC TimeChanged event.
     * Eliminates LibVLC's ~250ms polling quantization jitter for high-precision Play Party sync.
     */
    fun exactPositionMs(): Long {
        val player = mediaPlayer
        if (player?.isPlaying == true && lastTimeChangedAtRealtimeMs > 0L && pendingSeekTargetMs == null) {
            val elapsed = (SystemClock.elapsedRealtime() - lastTimeChangedAtRealtimeMs).coerceIn(0L, 1200L)
            return (lastTimeChangedPosMs + elapsed).coerceAtLeast(0L)
        }
        val live = player?.time ?: -1L
        return if (live > 0L) live else _currentTime.value
    }

    fun seekBy(deltaMs: Long) {
        val player = mediaPlayer ?: return
        val curTime = player.time
        val dur = if (player.length > 0) player.length else _totalDuration.value
        val safeDur = if (dur > 0) dur else Long.MAX_VALUE
        val target = (curTime + deltaMs).coerceIn(0L, safeDur)
        seekTo(target)
    }

    private var currentPlaybackSpeed: Float = 1.0f

    fun setSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.25f, 4.0f)
        currentPlaybackSpeed = clamped
        try {
            mediaPlayer?.rate = clamped
        } catch (e: Exception) {
        }
    }

    fun getSpeed(): Float {
        return currentPlaybackSpeed
    }

    fun setVolume(volumeLevel: Int) {
        // LibVLC native volume scale is 0 to 200 (200% native software boost)
        val appliedVolume = volumeLevel.coerceIn(0, 200)
        lastRequestedVolume = appliedVolume
        if (pendingPause || isPausedAtZeroVolume || isScrubMuted) return
        cancelVolumeRamp()
        try {
            mediaPlayer?.volume = appliedVolume
        } catch (_: Throwable) {
        }
    }

    fun getVolume(): Int {
        if (isScrubMuted) return lastRequestedVolume
        return mediaPlayer?.volume?.takeIf { it >= 0 } ?: lastRequestedVolume
    }

    fun setAspectRatio(ratio: String?) {
        mediaPlayer?.aspectRatio = ratio
    }

    // Audio & Subtitle Track Management
    fun getAudioTracks(): List<Pair<Int, String>> {
        val tracks = mediaPlayer?.audioTracks ?: return emptyList()
        return tracks.map { Pair(it.id, it.name ?: "Track ${it.id}") }
    }

    fun getCurrentAudioTrack(): Int {
        return mediaPlayer?.audioTrack ?: -1
    }

    fun setAudioTrack(trackId: Int) {
        mediaPlayer?.audioTrack = trackId
    }

    fun getSubtitleTracks(): List<Pair<Int, String>> {
        val tracks = mediaPlayer?.spuTracks ?: return emptyList()
        return tracks.map { Pair(it.id, it.name ?: "Track ${it.id}") }
    }

    fun getCurrentSubtitleTrack(): Int {
        return mediaPlayer?.spuTrack ?: -1
    }

    /**
     * Subtitles start off and stay off until the viewer picks a track.
     *
     * The per-media option alone is not enough: a sidecar file discovered while opening, or a
     * subtitle stream that arrives late, is selected by the demuxer after that option is applied.
     * Re-asserting the off state whenever playback starts or a track shows up keeps the default
     * clean, and a real choice (including an explicit Off) wins because it sets the user flag.
     */
    private fun enforceSubtitleOff() {
        if (hasUserSelectedSubtitle) return
        try {
            mediaPlayer?.spuTrack = -1
        } catch (e: Throwable) {
        }
    }

    fun setSubtitleTrack(trackId: Int) {
        hasUserSelectedSubtitle = true
        userSelectedSubtitleTrackId = trackId
        val player = mediaPlayer ?: return
        player.spuTrack = trackId
        if (trackId >= 0) {
            val curTime = player.time
            if (curTime > 0L) {
                // Micro-seek to current timestamp flushes demuxer buffer so LibVLC immediately
                // decodes and renders the active subtitle cue for this moment
                player.time = curTime
            }
        }
    }


    private var videoSizeProbeJob: Job? = null

    private fun probeLocalVideoSizeAsync(path: String, uri: Uri?) {
        videoSizeProbeJob?.cancel()
        videoSizeProbeJob = progressScope.launch(Dispatchers.IO) {
            val mmr = android.media.MediaMetadataRetriever()
            try {
                if (path.isNotEmpty() && java.io.File(path).exists()) {
                    mmr.setDataSource(path)
                } else if (uri != null) {
                    mmr.setDataSource(context, uri)
                } else {
                    return@launch
                }
                val rawW = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val rawH = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rot = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                if (rawW > 0 && rawH > 0) {
                    val (w, h) = if (rot == 90 || rot == 270) rawH to rawW else rawW to rawH
                    if (_videoSize.value.first <= 0 || _videoSize.value.second <= 0) {
                        _videoSize.value = Pair(w, h)
                        attachedLayout?.setVideoDimensions(w, h)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                try { mmr.release() } catch (_: Throwable) {}
            }
        }
    }

    fun getVideoWidth(): Int {
        return try {
            val track = mediaPlayer?.currentVideoTrack
            if (track != null && track.width > 0) {
                val sarNum = track.sarNum
                val sarDen = track.sarDen
                if (sarNum > 0 && sarDen > 0 && sarNum != sarDen) {
                    return (track.width * sarNum) / sarDen
                }
                return track.width
            }
            val media = mediaPlayer?.media
            if (media != null) {
                for (i in 0 until media.trackCount) {
                    val t = media.getTrack(i)
                    if (t is org.videolan.libvlc.interfaces.IMedia.VideoTrack && t.width > 0) {
                        val sarNum = t.sarNum
                        val sarDen = t.sarDen
                        if (sarNum > 0 && sarDen > 0 && sarNum != sarDen) {
                            return (t.width * sarNum) / sarDen
                        }
                        return t.width
                    }
                }
            }
            0
        } catch (_: Throwable) { 0 }
    }

    fun getVideoHeight(): Int {
        return try {
            val track = mediaPlayer?.currentVideoTrack
            if (track != null && track.height > 0) return track.height
            val media = mediaPlayer?.media
            if (media != null) {
                for (i in 0 until media.trackCount) {
                    val t = media.getTrack(i)
                    if (t is org.videolan.libvlc.interfaces.IMedia.VideoTrack && t.height > 0) {
                        return t.height
                    }
                }
            }
            0
        } catch (_: Throwable) { 0 }
    }

    enum class ResizeMode(val label: String) {
        ORIGINAL("Original"),
        STRETCH("Stretch"),
        CROPPED("Cropped");

        companion object {
            fun fromString(value: String?): ResizeMode {
                return when (value?.uppercase()) {
                    "ORIGINAL", "FIT" -> ORIGINAL
                    "STRETCH" -> STRETCH
                    "CROPPED", "ZOOM" -> CROPPED
                    else -> ORIGINAL
                }
            }
        }
    }

    fun setResizeMode(mode: ResizeMode, displayWidth: Int = 0, displayHeight: Int = 0) {
        val sameMode = (currentResizeMode == mode)
        val sameWidth = (displayWidth <= 0 || currentDisplayWidth == displayWidth)
        val sameHeight = (displayHeight <= 0 || currentDisplayHeight == displayHeight)
        if (sameMode && sameWidth && sameHeight) {
            return
        }
        currentResizeMode = mode
        if (displayWidth > 0) currentDisplayWidth = displayWidth
        if (displayHeight > 0) currentDisplayHeight = displayHeight
        applyResizeMode()
    }

    fun applyResizeMode() {
        val player = mediaPlayer ?: return
        try {
            // The surface always renders the video fitted. Stretch, crop and the pinch zoom are
            // applied by the player as a transform of the picture view alone (see the video
            // activity), which is the only way to keep the cue out of it: the Android video output
            // silently ignores runtime zoom/fill changes (display.c returns VLC_SUCCESS for
            // VOUT_DISPLAY_CHANGE_ZOOM without applying anything), so asking LibVLC to crop does
            // nothing, while a texture-path resize would drag the cue along.
            player.aspectRatio = null
            player.scale = 0f
            player.videoScale = MediaPlayer.ScaleType.SURFACE_BEST_FIT
            attachedLayout?.post { attachedLayout?.requestLayout() }
        } catch (e: Throwable) {
        }
    }

    private fun detectDemuxer(path: String, uri: Uri?): String? {
        try {
            val header = ByteArray(12)
            var bytesRead = 0
            if (path.isNotEmpty()) {
                val f = java.io.File(path)
                if (f.exists() && f.length() >= 12) {
                    java.io.FileInputStream(f).use { bytesRead = it.read(header) }
                    val ext = f.extension.lowercase()
                    return detectDemuxerFromHeader(header, bytesRead, ext)
                }
            }
            if (uri != null) {
                context.contentResolver.openInputStream(uri)?.use { bytesRead = it.read(header) }
                val ext = path.substringAfterLast('.', "").ifEmpty { uri.lastPathSegment?.substringAfterLast('.', "") ?: "" }.lowercase()
                return detectDemuxerFromHeader(header, bytesRead, ext)
            }
        } catch (_: Exception) {}
        return null
    }

    private fun detectDemuxerFromHeader(header: ByteArray, bytesRead: Int, ext: String): String? {
        if (bytesRead < 4) return null
        val lowerExt = ext.lowercase()

        // EBML (Matroska / WebM) -> e.g. Opus or Vorbis WebM disguised/misnamed as .mp3
        if (header[0] == 0x1A.toByte() && header[1] == 0x45.toByte() && header[2] == 0xDF.toByte() && header[3] == 0xA3.toByte()) {
            return if (lowerExt != "mkv" && lowerExt != "webm") "mkv" else null
        }
        // Ogg (Ogg Opus / Ogg Vorbis)
        if (header[0] == 'O'.code.toByte() && header[1] == 'g'.code.toByte() && header[2] == 'g'.code.toByte() && header[3] == 'S'.code.toByte()) {
            return if (lowerExt != "ogg" && lowerExt != "opus" && lowerExt != "oga") "ogg" else null
        }
        // MP4 / M4A (ftyp at offset 4)
        if (bytesRead >= 8 && header[4] == 'f'.code.toByte() && header[5] == 't'.code.toByte() && header[6] == 'y'.code.toByte() && header[7] == 'p'.code.toByte()) {
            return if (lowerExt != "mp4" && lowerExt != "m4a" && lowerExt != "m4v") "mp4" else null
        }
        // FLAC
        if (header[0] == 'f'.code.toByte() && header[1] == 'L'.code.toByte() && header[2] == 'a'.code.toByte() && header[3] == 'C'.code.toByte()) {
            return if (lowerExt != "flac") "flac" else null
        }
        // RIFF (WAV)
        if (header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() && header[2] == 'F'.code.toByte() && header[3] == 'F'.code.toByte()) {
            return if (lowerExt != "wav") "wav" else null
        }
        return null
    }

    fun release() {
        playbackWatchdogJob?.cancel()
        playbackWatchdogJob = null
        resyncSeekJob?.cancel()
        resyncSeekJob = null
        resyncClearJob?.cancel()
        resyncClearJob = null
        awaitResyncFrame = false
        _isResyncingVideo.value = false
        stopProgressUpdates()
        cancelVolumeRamp()
        pendingPause = false
        progressScope.coroutineContext[Job]?.cancelChildren()
        try { currentPfd?.close() } catch (_: Exception) {}
        currentPfd = null
        mediaPlayer?.stop()
        mediaPlayer?.detachViews()
        mediaPlayer?.release()
        libVLC?.release()
        mediaPlayer = null
        libVLC = null
    }
}
