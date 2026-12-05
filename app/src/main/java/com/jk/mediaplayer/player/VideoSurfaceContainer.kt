package com.jk.mediaplayer.player

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout

/**
 * Direct-vout video + subtitle SurfaceView host that replaces LibVLC's VideoHelper.
 *
 * Unlike VLCVideoLayout (whose internal VideoHelper overwrites LayoutParams with stale PiP
 * pixel sizes and setFixedSize() during PiP exit on RealmeUI/ColorOS and MIUI), this container
 * always computes the centered fitted bounds directly from its own live width/height and never
 * tears down the active SurfaceView during PiP transitions.
 */
class VideoSurfaceContainer(context: Context) : FrameLayout(context) {
    val videoSurface: SurfaceView = SurfaceView(context)
    val subtitleSurface: SurfaceView = SurfaceView(context).apply {
        setZOrderMediaOverlay(true)
        holder.setFormat(PixelFormat.TRANSLUCENT)
    }

    private var videoWidth: Int = 0
    private var videoHeight: Int = 0
    private var sarNum: Int = 1
    private var sarDen: Int = 1
    private val relayoutRunnable = Runnable { applyFittedLayout(this.width, this.height) }

    val isSurfaceValid: Boolean
        get() = videoSurface.holder.surface?.isValid == true

    var isInPipMode: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                removeCallbacks(relayoutRunnable)
                post(relayoutRunnable)
            }
        }

    var onBoundsUpdated: ((fitW: Int, fitH: Int) -> Unit)? = null
    var onSurfaceAvailable: (() -> Unit)? = null
    var onSurfaceLost: (() -> Unit)? = null

    init {
        setBackgroundColor(Color.BLACK)
        addView(
            videoSurface,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER)
        )
        addView(
            subtitleSurface,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER)
        )
        videoSurface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                onSurfaceAvailable?.invoke()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                if (width > 0 && height > 0) {
                    removeCallbacks(relayoutRunnable)
                    post(relayoutRunnable)
                }
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                onSurfaceLost?.invoke()
            }
        })
    }

    fun setVideoDimensions(width: Int, height: Int, sarNum: Int = 1, sarDen: Int = 1) {
        if (width <= 0 || height <= 0) return
        val safeNum = if (sarNum > 0) sarNum else 1
        val safeDen = if (sarDen > 0) sarDen else 1
        if (this.videoWidth == width &&
            this.videoHeight == height &&
            this.sarNum == safeNum &&
            this.sarDen == safeDen
        ) {
            return
        }
        this.videoWidth = width
        this.videoHeight = height
        this.sarNum = safeNum
        this.sarDen = safeDen
        removeCallbacks(relayoutRunnable)
        post(relayoutRunnable)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            // Never mutate child LayoutParams synchronously inside onSizeChanged (which runs
            // during View.layout()): Android ViewRootImpl and Compose AndroidView drop
            // requestLayout() calls issued mid-layout, leaving SurfaceView stuck at stale PiP
            // top-left bounds on RealmeUI/ColorOS and Android 14+ (androidx/media#1237).
            removeCallbacks(relayoutRunnable)
            post(relayoutRunnable)
        }
    }

    /**
     * Forces a fresh measure/layout pass and SurfaceFlinger geometry update after PiP exit or
     * configuration changes so SurfaceView never stays stuck at stale top-left PiP bounds.
     */
    fun forceSurfaceResync(explicitWidth: Int = 0, explicitHeight: Int = 0) {
        val w = if (explicitWidth > 0) explicitWidth else width
        val h = if (explicitHeight > 0) explicitHeight else height
        if (w <= 0 || h <= 0) {
            removeCallbacks(relayoutRunnable)
            post(relayoutRunnable)
            return
        }
        applyFittedLayout(w, h, forceRelayout = true)
    }

    fun applyFittedLayout(
        containerW: Int = width,
        containerH: Int = height,
        forceRelayout: Boolean = false
    ) {
        if (containerW <= 0 || containerH <= 0) return
        // Ensure the SurfaceHolder buffer always tracks View layout size rather than a stale
        // fixed size from PiP mode.
        try {
            videoSurface.holder.setSizeFromLayout()
        } catch (_: Throwable) {
        }
        if (isInPipMode) {
            // In PiP mode keep the SurfaceView MATCH_PARENT so Android 12+ seamless PiP
            // pinch-to-resize scales smoothly in SurfaceFlinger without relayout jitter.
            val lp = videoSurface.layoutParams as? LayoutParams
                ?: LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER)
            val lpChanged = lp.width != LayoutParams.MATCH_PARENT ||
                lp.height != LayoutParams.MATCH_PARENT ||
                lp.gravity != Gravity.CENTER
            if (lpChanged) {
                lp.width = LayoutParams.MATCH_PARENT
                lp.height = LayoutParams.MATCH_PARENT
                lp.gravity = Gravity.CENTER
                videoSurface.layoutParams = lp
            }
            if ((lpChanged || forceRelayout || videoSurface.width != containerW || videoSurface.height != containerH) && !isInLayout) {
                forceMeasureAndLayoutChildren(containerW, containerH)
            }
            onBoundsUpdated?.invoke(containerW, containerH)
            return
        }
        val fitW: Int
        val fitH: Int
        if (videoWidth > 0 && videoHeight > 0) {
            val videoAspect = (videoWidth.toDouble() * sarNum.toDouble()) /
                (videoHeight.toDouble() * sarDen.toDouble())
            val containerAspect = containerW.toDouble() / containerH.toDouble()
            if (containerAspect > videoAspect) {
                fitH = containerH
                fitW = (containerH * videoAspect).toInt().coerceIn(1, containerW)
            } else {
                fitW = containerW
                fitH = (containerW / videoAspect).toInt().coerceIn(1, containerH)
            }
        } else {
            fitW = containerW
            fitH = containerH
        }
        val lp = videoSurface.layoutParams as? LayoutParams
            ?: LayoutParams(fitW, fitH, Gravity.CENTER)
        val lpChanged = lp.width != fitW || lp.height != fitH || lp.gravity != Gravity.CENTER
        if (lpChanged) {
            lp.width = fitW
            lp.height = fitH
            lp.gravity = Gravity.CENTER
            videoSurface.layoutParams = lp
        }
        val subLp = subtitleSurface.layoutParams as? LayoutParams
            ?: LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER)
        val subChanged = subLp.width != LayoutParams.MATCH_PARENT ||
            subLp.height != LayoutParams.MATCH_PARENT ||
            subLp.gravity != Gravity.CENTER
        if (subChanged) {
            subLp.width = LayoutParams.MATCH_PARENT
            subLp.height = LayoutParams.MATCH_PARENT
            subLp.gravity = Gravity.CENTER
            subtitleSurface.layoutParams = subLp
        }
        val expectedLeft = (containerW - fitW) / 2
        val expectedTop = (containerH - fitH) / 2
        val boundsMismatch = kotlin.math.abs(videoSurface.width - fitW) > 2 ||
            kotlin.math.abs(videoSurface.height - fitH) > 2 ||
            kotlin.math.abs(videoSurface.left - expectedLeft) > 2 ||
            kotlin.math.abs(videoSurface.top - expectedTop) > 2
        if ((lpChanged || subChanged || forceRelayout || boundsMismatch) && !isInLayout) {
            forceMeasureAndLayoutChildren(containerW, containerH)
        }
        onBoundsUpdated?.invoke(fitW, fitH)
    }

    /**
     * True when the video SurfaceView is clearly not where a fitted video should be: its surface
     * buffer disagrees with its view size, it is off-center (stuck top-left), or it fills neither
     * axis of the container (still PiP-sized after PiP exit).
     */
    fun isSurfaceGeometryStale(): Boolean {
        if (!isAttachedToWindow || width <= 0 || height <= 0) return false
        val sw = videoSurface.width
        val sh = videoSurface.height
        if (sw <= 0 || sh <= 0) return false
        val frame = videoSurface.holder.surfaceFrame
        if (frame.width() > 0 && frame.height() > 0 &&
            (kotlin.math.abs(frame.width() - sw) > 4 || kotlin.math.abs(frame.height() - sh) > 4)
        ) return true
        val cx = videoSurface.left + sw / 2
        val cy = videoSurface.top + sh / 2
        if (kotlin.math.abs(cx - width / 2) > 6 || kotlin.math.abs(cy - height / 2) > 6) return true
        val fillsAnAxis = kotlin.math.abs(sw - width) <= 6 || kotlin.math.abs(sh - height) <= 6
        return !fillsAnAxis
    }

    /** Destroys and recreates the video Surface (INVISIBLE -> VISIBLE), then calls [onRecreated]. */
    fun recreateVideoSurface(onRecreated: () -> Unit) {
        videoSurface.visibility = INVISIBLE
        subtitleSurface.visibility = INVISIBLE
        postDelayed({
            videoSurface.visibility = VISIBLE
            subtitleSurface.visibility = VISIBLE
            removeCallbacks(relayoutRunnable)
            post(relayoutRunnable)
            postDelayed({ onRecreated() }, 120L)
        }, 60L)
    }

    private fun forceMeasureAndLayoutChildren(containerW: Int, containerH: Int) {
        if (containerW <= 0 || containerH <= 0 || !isAttachedToWindow) return
        val wSpec = MeasureSpec.makeMeasureSpec(containerW, MeasureSpec.EXACTLY)
        val hSpec = MeasureSpec.makeMeasureSpec(containerH, MeasureSpec.EXACTLY)
        measure(wSpec, hSpec)
        layout(left, top, left + containerW, top + containerH)
        videoSurface.requestLayout()
        videoSurface.invalidate()
        requestLayout()
    }
}
