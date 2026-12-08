package com.pestpoint.radioauto.tvcam.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.pestpoint.radioauto.tvcam.R
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Owns the actual floating window(s): video/photo/title/message content added directly via
 * WindowManager, not an Activity. TYPE_APPLICATION_OVERLAY composites above whatever app
 * currently has focus (in particular, the TV's own live-broadcast app) without taking focus away
 * from it — FLAG_NOT_FOCUSABLE/FLAG_NOT_TOUCHABLE are what make that true; without them this small
 * window could still intercept D-pad input and fight the broadcast app for the remote.
 *
 * Each distinct [slot] (a freeform string key — see [CameraOverlayService.EXTRA_SLOT]) gets its
 * own, fully independent window: a new SHOW for a given slot replaces only that slot's own window,
 * completely untouched by whatever's showing in any other slot — that's what lets a live camera
 * stream, a separate message notification, and any number of small permanent widgets (weather,
 * temperature, ...) all be up on screen at once.
 */
@UnstableApi
class OverlayWindowController(private val context: Context) {

    private val scope = CoroutineScope(Dispatchers.Main)

    private class SlotViews {
        var rootView: View? = null
        var player: ExoPlayer? = null
        var probe: LatencyProbe? = null
        var catchUp: LiveCatchUp? = null
        var poster: ImageView? = null
        var posterDone = false
        var webRtc: NativeWebRtcView? = null
        var mjpegJob: Job? = null
        var imageJob: Job? = null
        var iconJob: Job? = null
        var iconView: ImageView? = null
        var imageView: ImageView? = null
        /** Remembered purely so [teardown] can animate the exit in the same direction the window
         *  entered from, without needing the caller to pass [OverlayContent] again just to hide it. */
        var position: OverlayPosition = OverlayPosition.BOTTOM_END

        // Only populated/used for a photo whose box should free-size to its own natural aspect
        // ratio once loaded (see the imageUrl branch of buildVisualBox) — a live-updated window
        // needs its own WindowManager + LayoutParams handle, unlike everything else here which is
        // only ever set up once per show().
        var windowManager: WindowManager? = null
        var layoutParams: WindowManager.LayoutParams? = null
        var isStackBelow: Boolean = false
    }

    private val slotViews = mutableMapOf<String, SlotViews>()
    private fun viewsFor(slot: String): SlotViews = slotViews.getOrPut(slot) { SlotViews() }

    // This TV box's hardware video decoder is already busy decoding the live broadcast program
    // running in a completely separate app — a second concurrent hardware decoder instance for
    // the camera stream fails at the driver level (confirmed: MediaCodec starts, then errors with
    // "Codec reported err 0x80001000" the moment it tries to actually decode a frame), leaving the
    // overlay window visible but showing nothing. Forcing a software-only decoder sidesteps that
    // hardware contention entirely, at the cost of some extra CPU for this small overlay surface.
    // Confirmed fixed live on-device (both over a normal broadcast and over YouTube playback).
    private fun softwareDecoderPreferringRenderersFactory(lowLatency: Boolean) =
        LowLatencyRenderersFactory(context, lowLatency).setMediaCodecSelector(
            MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                val all = MediaCodecUtil.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
                val softwareOnly = all.filter { it.softwareOnly }
                softwareOnly.ifEmpty { all }
            },
        )

    /** Hardware decoders first, software ones only as the fallback (and if a hardware one can't
     *  even be created, ExoPlayer moves on to the next — see setEnableDecoderFallback). */
    private fun hardwareDecoderPreferringRenderersFactory(lowLatency: Boolean) =
        LowLatencyRenderersFactory(context, lowLatency)
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(
                MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                    val all = MediaCodecUtil.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
                    all.filter { it.hardwareAccelerated && !it.softwareOnly } + all.filter { !it.hardwareAccelerated || it.softwareOnly }
                },
            )

    /** Waits for only [startMs] of media before starting (and after a stall) — ExoPlayer's
     *  default 2.5 s/5 s is meant for VOD, and on a real-time live stream it never catches up. */
    private fun lowLatencyLoadControl(startMs: Int) = DefaultLoadControl.Builder()
        .setBufferDurationsMs(maxOf(startMs, 1_000), maxOf(startMs * 4, 4_000), startMs, startMs)
        .setPrioritizeTimeOverSizeThresholds(true)
        .build()

    /** Starts (or, after a decoder failure, restarts) the live video in [playerView] with [cfg].
     *  Two failures get one automatic retry with safer settings: the audio decoder failing (a
     *  camera's own AAC over RTSP does that: one frame, then the whole player stops) → again
     *  without audio; the hardware video decoder failing (on these TVs, while the broadcast
     *  holds it) → again with the software one, remembered for [HW_RETRY_AFTER_MS]. */
    private fun startVideo(content: OverlayContent, views: SlotViews, playerView: PlayerView, box: FrameLayout, spinner: View, requested: PlaybackTuning.Resolved) {
        val url = content.hlsUrl ?: return
        val useHardware = when (requested.decoder) {
            PlaybackTuning.Decoder.SOFTWARE -> false
            PlaybackTuning.Decoder.HARDWARE -> true
            PlaybackTuning.Decoder.AUTO -> System.currentTimeMillis() - hardwareFailedAt() > HW_RETRY_AFTER_MS
        }
        // The software decoder holds ~0.5 s of frames itself (measured on both TVs), so that's as
        // close to live as it gets anyway: starting with that much buffered costs no delay and
        // spares the first seconds the short stalls a 100 ms start gives it.
        val cfg = if (!useHardware && requested.startBufferMs != null && content.tuning.startBufferMs == null) {
            requested.copy(
                startBufferMs = maxOf(requested.startBufferMs, SOFTWARE_START_BUFFER_MS),
                catchUpMs = requested.catchUpMs?.let { maxOf(it, SOFTWARE_CATCH_UP_MS) },
            )
        } else {
            requested
        }
        val renderers = if (useHardware) hardwareDecoderPreferringRenderersFactory(cfg.lowLatencyDecoder)
        else softwareDecoderPreferringRenderersFactory(cfg.lowLatencyDecoder)
        val exo = ExoPlayer.Builder(context, renderers)
            .setMediaSourceFactory(CameraMediaSourceFactory(context, rtspForceTcp = cfg.rtspTcp))
            .apply { cfg.startBufferMs?.let { setLoadControl(lowLatencyLoadControl(it)) } }
            .build()
        if (!cfg.audioOn) {
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
        }
        if (content.latencyLog) {
            views.probe = LatencyProbe(exo, "${url.substringBefore('?').takeLast(40)} hw=$useHardware $cfg").also { it.start() }
        }
        if (cfg.catchUpMs != null && (content.muted || !cfg.audioOn)) {
            views.catchUp = LiveCatchUp(exo, cfg.catchUpMs).also { it.start() }
        }
        exo.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                box.background = null
                spinner.visibility = View.GONE
                views.posterDone = true
                views.poster?.let { box.removeView(it) }
                views.poster = null
            }

            override fun onPlayerError(error: PlaybackException) {
                if (views.player !== exo || error.errorCode !in DECODER_ERRORS) return
                val renderer = (error as? ExoPlaybackException)?.rendererName.orEmpty()
                val retry = when {
                    cfg.audioOn && renderer.contains("Audio") -> cfg.copy(audioOn = false)
                    useHardware && cfg.decoder != PlaybackTuning.Decoder.SOFTWARE && !renderer.contains("Audio") -> {
                        prefs.edit().putLong(PREF_HW_FAILED_AT, System.currentTimeMillis()).apply()
                        cfg.copy(decoder = PlaybackTuning.Decoder.SOFTWARE)
                    }
                    else -> null
                } ?: return
                Log.w(TAG, "video: ${error.errorCodeName} in ${renderer.ifBlank { "?" }} — retrying with $retry")
                stopVideo(views)
                startVideo(content, views, playerView, box, spinner, retry)
            }
        })
        exo.setMediaItem(MediaItem.fromUri(url))
        exo.volume = if (content.muted) 0f else 1f
        exo.prepare()
        exo.playWhenReady = true
        playerView.player = exo
        views.player = exo
    }

    // When the hardware decoder last failed on this TV — kept across app restarts, so the first
    // video after one doesn't lose ~2.5 s finding out again while the broadcast holds it.
    private val prefs by lazy { context.getSharedPreferences("tvcam_video", Context.MODE_PRIVATE) }
    private fun hardwareFailedAt(): Long = prefs.getLong(PREF_HW_FAILED_AT, 0L)

    private fun stopVideo(views: SlotViews) {
        views.probe?.stop()
        views.probe = null
        views.catchUp?.stop()
        views.catchUp = null
        views.player?.release()
        views.player = null
    }

    /** No-op if the "draw over other apps" permission isn't granted — some Android TV boxes'
     *  canDrawOverlays() and their real appops-granted state can disagree, so the addView() call
     *  itself is also wrapped defensively. Always tears down [slot]'s own previous window first
     *  (only that slot — the other slot's window, if any, is left completely alone), so rapid
     *  re-triggers of the same slot (even for different content) can never stack two windows there.
     *
     *  [onOkPressed]/[onDismiss] only ever fire for an interactive overlay (one with
     *  [OverlayContent.okWebhookUrl] set) — [onOkPressed] when OK/Enter was pressed (after the
     *  webhook itself already fired), [onDismiss] when BACK was pressed instead. Neither fires for
     *  a plain [teardown] from an external HIDE/new SHOW or the duration timeout, since the caller
     *  already knows about those. */
    fun show(slot: String, content: OverlayContent, onOkPressed: (() -> Unit)? = null, onDismiss: (() -> Unit)? = null) {
        teardown(slot)
        if (content.isEmpty) return
        Log.d(TAG, "show: slot=$slot canDrawOverlays=${Settings.canDrawOverlays(context)} content=$content")
        if (!Settings.canDrawOverlays(context)) return
        runCatching {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val density = context.resources.displayMetrics.density
            val cornerRadiusPx = if (content.roundedCorners) CORNER_RADIUS_DP * density else 0f
            val views = viewsFor(slot)

            val visualBox = if (content.hasVisual) buildVisualBox(content, density, cornerRadiusPx, views) else null
            val textBlock = if (content.hasText) buildTextBlock(content, density, cornerRadiusPx, views) else null

            val widthPx = (content.size.widthDp * density).toInt()
            val heightPx = (content.size.heightDp * density).toInt()

            // BELOW only makes sense (and only differs from OVERLAY) when there's a visual box to
            // sit apart from — title/message alone always renders as its own standalone block.
            val stackBelow = content.textPosition == TextPosition.BELOW && visualBox != null && textBlock != null

            val outer: View
            val windowWidth: Int
            val windowHeight: Int
            if (stackBelow) {
                outer = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    // MATCH_PARENT width (not an explicit widthPx copy) on both — a photo box that
                    // later free-resizes to its own natural aspect ratio (see
                    // resizeVisualToNaturalAspect) only has to change the WINDOW's own width for
                    // both this box and the text strip below it to follow automatically, instead
                    // of needing their own LayoutParams updated individually and kept in sync.
                    addView(visualBox, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heightPx))
                    addView(textBlock, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                }
                windowWidth = widthPx
                windowHeight = ViewGroup.LayoutParams.WRAP_CONTENT
            } else {
                val frame = FrameLayout(context)
                visualBox?.let { frame.addView(it, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT) }
                textBlock?.let {
                    val gravity = if (visualBox != null) Gravity.BOTTOM else Gravity.CENTER
                    frame.addView(it, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, gravity))
                }
                outer = frame
                windowWidth = if (visualBox != null) widthPx else ViewGroup.LayoutParams.WRAP_CONTENT
                windowHeight = if (visualBox != null) heightPx else ViewGroup.LayoutParams.WRAP_CONTENT
            }

            // An interactive overlay (ok_webhook_url set) deliberately takes D-pad focus away from
            // whatever's underneath for as long as it's showing — the one Android mechanism that
            // reliably sees a remote-control key press on this hardware turned out to be plain
            // window focus; an AccessibilityService with canRequestFilterKeyEvents (which doesn't
            // need focus at all) was tried first and confirmed NOT to receive key events on this
            // TCL firmware, real remote included. A plain informational overlay (no ok_webhook_url)
            // stays exactly as non-focusable/non-intrusive as before.
            val interactive = content.okWebhookUrl != null
            val flags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                if (interactive) 0 else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            val params = WindowManager.LayoutParams(
                windowWidth,
                windowHeight,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                flags,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = content.position.toGravity()
                if (content.position != OverlayPosition.CENTER) {
                    x = (content.marginDp * density).toInt()
                    y = (content.marginDp * density).toInt()
                }
            }

            if (interactive) {
                outer.isFocusable = true
                outer.isFocusableInTouchMode = true
                outer.setOnKeyListener { _, keyCode, event ->
                    if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener true
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                            Log.d(TAG, "show: OK pressed, firing ok_webhook_url")
                            OkButtonListener.fire(content.okWebhookUrl!!)
                            teardown(slot)
                            onOkPressed?.invoke()
                        }
                        KeyEvent.KEYCODE_BACK -> {
                            teardown(slot)
                            onDismiss?.invoke()
                        }
                        // Anything else (D-pad direction, etc.) is simply swallowed — there's
                        // nothing in this small box to navigate, and the underlying app can't see
                        // it anyway while this window holds focus.
                        else -> Unit
                    }
                    true
                }
            }

            // Set BEFORE addView so the very first composited frame is already in the "just
            // entering" state (invisible/offset) — no one-frame flash of the fully-shown content.
            applyEnterState(outer, content.position, density)

            wm.addView(outer, params)
            views.rootView = outer
            views.position = content.position
            views.windowManager = wm
            views.layoutParams = params
            views.isStackBelow = stackBelow
            if (interactive) outer.requestFocus()
            animateEnter(outer)
            Log.d(TAG, "show: addView succeeded")
        }.onFailure { Log.e(TAG, "show: failed", it) }
    }

    /** The video/photo box: content view + a spinner over an almost-transparent placeholder
     *  background while it's still loading, both cleared the moment there's something real to
     *  show. */
    private fun buildVisualBox(content: OverlayContent, density: Float, cornerRadiusPx: Float, views: SlotViews): FrameLayout {
        val box = FrameLayout(context)
        applyRoundedBackground(box, loadingColor(content.loadingOpacityPercent), cornerRadiusPx)
        applyRoundedClip(box, cornerRadiusPx)

        val spinner = ProgressBar(context).apply { isIndeterminate = true }
        box.addView(spinner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        if (content.webrtcUrl != null) {
            // WebRTC from go2rtc (new in 0.4.0, used only when webrtc_url is given — every other
            // branch below is unchanged). Poster (camera_entity snapshot) underneath until it plays.
            // The main TV can't decode WebRTC H.264 while live TV holds its hardware decoder
            // (WebView logs "NullVideoDecoder" — no software H.264 there): if nothing has played
            // after WEBRTC_FALLBACK_MS the same go2rtc stream is shown as MJPEG instead (software
            // JPEG decode, works on top of live TV), and that is remembered for WEBRTC_RETRY_MS so
            // the next show goes straight to MJPEG.
            val mjpegFallback = content.webrtcUrl.replace("/api/webrtc?", "/api/stream.mjpeg?")
            fun startMjpeg() {
                val imageView = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
                box.addView(imageView, 0, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                views.mjpegJob?.cancel()
                views.mjpegJob = scope.launch {
                    var first = true
                    MjpegStreamReader.play(mjpegFallback, null) { bitmap ->
                        imageView.setImageBitmap(bitmap)
                        if (first) {
                            first = false
                            views.posterDone = true
                            views.poster?.let { box.removeView(it) }
                            Log.d(TAG, "show: first go2rtc MJPEG frame ${bitmap.width}x${bitmap.height}")
                            box.background = null
                            spinner.visibility = View.GONE
                        }
                    }
                }
            }
            if (content.posterUrl != null) {
                val poster = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
                box.addView(poster, 0, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                views.imageJob = scope.launch {
                    val bitmap = ImageFetcher.fetch(content.posterUrl, content.posterToken) ?: return@launch
                    if (views.posterDone) return@launch
                    poster.setImageBitmap(bitmap)
                    box.background = null
                    spinner.visibility = View.GONE
                }
                views.poster = poster
            }
            val failedAgo = System.currentTimeMillis() - prefs.getLong(PREF_WEBRTC_FAILED_AT, 0L)
            if (failedAgo in 0 until WEBRTC_RETRY_MS) {
                Log.d(TAG, "show: WebRTC failed ${failedAgo / 60000} min ago on this TV, going straight to go2rtc MJPEG")
                startMjpeg()
            } else {
                val web = NativeWebRtcView(context, content.webrtcUrl, content.muted) {
                    views.posterDone = true
                    views.poster?.let { box.removeView(it) }
                    box.background = null
                    spinner.visibility = View.GONE
                    prefs.edit().remove(PREF_WEBRTC_FAILED_AT).apply()
                }
                box.addView(web, 0, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                views.webRtc = web
                views.mjpegJob = scope.launch {
                    kotlinx.coroutines.delay(WEBRTC_FALLBACK_MS)
                    if (views.webRtc !== web || views.posterDone) return@launch
                    Log.i(TAG, "show: no WebRTC frame after ${WEBRTC_FALLBACK_MS}ms, falling back to go2rtc MJPEG")
                    prefs.edit().putLong(PREF_WEBRTC_FAILED_AT, System.currentTimeMillis()).apply()
                    views.webRtc = null
                    web.stopStream()
                    box.removeView(web)
                    web.release()
                    startMjpeg()
                }
            }
        } else if (content.hlsUrl != null) {
            // Inflated (not `PlayerView(context)` directly) — surface_type=texture_view can only
            // be set via this XML attribute at construction, there's no post-hoc setter for it.
            // texture_view is load-bearing here, not cosmetic: the default SurfaceView is
            // composited as its own opaque hardware layer and completely ignores this box's own
            // (semi-transparent, possibly rounded-corner-clipped) background — confirmed live, it
            // stayed a solid black rectangle regardless of shutter color. TextureView participates
            // in normal View compositing instead.
            val playerView = (LayoutInflater.from(context).inflate(R.layout.overlay_player_view, box, false) as PlayerView).apply {
                useController = false
                setShutterBackgroundColor(Color.TRANSPARENT)
            }
            box.addView(playerView, 0)
            if (content.posterUrl != null) {
                // Beneath the (still transparent) video until its first frame covers it.
                val poster = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
                box.addView(poster, 0, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                views.imageJob = scope.launch {
                    val bitmap = ImageFetcher.fetch(content.posterUrl, content.posterToken) ?: return@launch
                    if (views.posterDone) return@launch
                    poster.setImageBitmap(bitmap)
                    box.background = null
                    spinner.visibility = View.GONE
                    Log.d(TAG, "show: poster ${bitmap.width}x${bitmap.height}")
                }
                views.poster = poster
            }
            val isRtsp = content.hlsUrl.startsWith("rtsp", ignoreCase = true)
            startVideo(content, views, playerView, box, spinner, content.tuning.resolve(isRtsp, content.muted, content.legacyPlayer))
        } else if (content.snapshotUrl != null) {
            // Same box behavior as MJPEG, fed by fetching the latest snapshot over and over: each
            // fetch starts as soon as the last one is shown (never two at once), at most
            // snapshotFps a second — a slow fetch just means a lower rate, never a backlog.
            val imageView = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
            box.addView(imageView, 0, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            val intervalMs = 1000L / content.snapshotFps.coerceAtLeast(1)
            // Asked for at the box's own height: a smaller JPEG is quicker to make, send and decode.
            val heightPx = (content.size.heightDp * density).toInt()
            val snapshotUrl = content.snapshotUrl + (if ('?' in content.snapshotUrl) "&" else "?") + "height=$heightPx"
            // Two fetchers, staggered by half a period, each starting its next fetch as soon as
            // its last one is back (never a backlog): one round trip (~120 ms here) no longer caps
            // the rate. Only a picture newer than the one on screen is shown.
            views.imageJob = scope.launch {
                var first = true
                var lastShownStart = 0L
                var shown = 0
                var fresh = 0
                var previous: android.graphics.Bitmap? = null
                var since = android.os.SystemClock.elapsedRealtime()
                val t0 = since
                repeat(SNAPSHOT_FETCHERS) { worker ->
                    launch {
                        kotlinx.coroutines.delay(intervalMs * worker / SNAPSHOT_FETCHERS)
                        while (true) {
                            val started = android.os.SystemClock.elapsedRealtime()
                            val bitmap = ImageFetcher.fetch(snapshotUrl, content.snapshotToken)
                            if (bitmap != null && started > lastShownStart) {
                                lastShownStart = started
                                if (previous?.sameAs(bitmap) != true) fresh++
                                previous = bitmap
                                imageView.setImageBitmap(bitmap)
                                shown++
                                if (first) {
                                    first = false
                                    Log.d(TAG, "show: first snapshot ${bitmap.width}x${bitmap.height} after ${android.os.SystemClock.elapsedRealtime() - t0}ms")
                                    resizeVisualToNaturalAspect(views, box, bitmap.width, bitmap.height, content, density)
                                    box.background = null
                                    spinner.visibility = View.GONE
                                }
                            }
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (content.latencyLog && now - since >= 5_000) {
                                Log.i("TvcamLatency", "snapshots: ${shown * 1000 / (now - since)} fps shown, ${fresh * 1000 / (now - since)} fps new pictures")
                                shown = 0
                                fresh = 0
                                since = now
                            }
                            kotlinx.coroutines.delay((intervalMs * SNAPSHOT_FETCHERS - (now - started)).coerceAtLeast(10))
                        }
                    }
                }
            }
        } else if (content.mjpegUrl != null) {
            // Same box behavior as a photo (natural-aspect resize on the first frame), just fed
            // continuously; teardown cancels imageJob, which closes the HTTP stream.
            val imageView = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
            box.addView(imageView, 0, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            views.imageJob = scope.launch {
                var first = true
                MjpegStreamReader.play(content.mjpegUrl, content.mjpegToken) { bitmap ->
                    imageView.setImageBitmap(bitmap)
                    if (first) {
                        first = false
                        Log.d(TAG, "show: first MJPEG frame ${bitmap.width}x${bitmap.height}")
                        resizeVisualToNaturalAspect(views, box, bitmap.width, bitmap.height, content, density)
                        box.background = null
                        spinner.visibility = View.GONE
                    }
                }
                if (first) {
                    box.setBackgroundColor(Color.BLACK)
                    spinner.visibility = View.GONE
                }
            }
        } else if (content.imageUrl != null) {
            // FIT_CENTER, not CENTER_CROP — the whole photo always stays visible. The box itself
            // then gets resized to the photo's own natural aspect ratio once it's loaded (see
            // below), so FIT_CENTER's own letterboxing is normally never actually visible — it
            // only matters as a fallback while still loading (fixed placeholder size) or if the
            // fetch fails (box stays at its original fixed size either way).
            val imageView = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
            box.addView(imageView, 0, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            views.imageView = imageView
            views.imageJob = scope.launch {
                // fetchDrawable keeps animation: an animated WebP/GIF image plays (looping), a photo
                // is a plain static drawable exactly as before.
                val drawable = ImageFetcher.fetchDrawable(content.imageUrl, context.resources)
                    ?.takeIf { it.intrinsicWidth > 0 && it.intrinsicHeight > 0 }
                if (drawable != null) {
                    imageView.setImageDrawable(drawable)
                    ImageFetcher.startIfAnimated(drawable)
                    // Free-size the box to the photo's own natural aspect ratio (still capped by
                    // content.size as a MAX, not a forced exact size) instead of leaving it
                    // letterboxed inside a fixed-aspect box — a deliberate one-time resize "pop"
                    // once the real dimensions are known, traded for never needing letterbox bars
                    // at all for a photo. No longer letterboxed, so the loading placeholder's
                    // background is simply cleared, same as the video case.
                    resizeVisualToNaturalAspect(views, box, drawable.intrinsicWidth, drawable.intrinsicHeight, content, density)
                    box.background = null
                } else {
                    // Fetch failed — solid black, not null, so a non-matching-aspect box (still at
                    // its original fixed size, since we never learned a real size to resize to)
                    // doesn't leave transparent letterbox bars with an invisible rounded clip; see
                    // the video case just above, which gets this for free from PlayerView itself.
                    box.setBackgroundColor(Color.BLACK)
                }
                spinner.visibility = View.GONE
            }
        }
        return box
    }

    /** Resizes an already-showing photo box to its own natural aspect ratio, scaled down (never
     *  up) to fit within [OverlayContent.size]'s dp values used as a MAX bound rather than a
     *  forced exact size — a portrait photo ends up narrow-and-tall, a panorama ends up
     *  wide-and-short, instead of either being letterboxed or cropped inside a fixed 16:9-ish box.
     *  A one-time live resize (via WindowManager.updateViewLayout, not a rebuild) once the photo's
     *  real pixel dimensions are known, which is unavoidably after it's already visible at its
     *  original placeholder size — the trade-off for never needing letterbox bars at all. */
    private fun resizeVisualToNaturalAspect(views: SlotViews, box: View, bitmapWidthPx: Int, bitmapHeightPx: Int, content: OverlayContent, density: Float) {
        if (bitmapWidthPx <= 0 || bitmapHeightPx <= 0) return
        val maxWidthPx = (content.size.widthDp * density).toInt()
        val maxHeightPx = (content.size.heightDp * density).toInt()
        val scale = minOf(maxWidthPx.toFloat() / bitmapWidthPx, maxHeightPx.toFloat() / bitmapHeightPx)
        val fitWidthPx = (bitmapWidthPx * scale).toInt().coerceAtLeast(1)
        val fitHeightPx = (bitmapHeightPx * scale).toInt().coerceAtLeast(1)

        if (views.isStackBelow) {
            // The box's WIDTH is MATCH_PARENT here (see show()) specifically so it — and the text
            // strip stacked below it, sharing the same MATCH_PARENT — both just follow the
            // window's own width once that's updated below, with nothing to touch on the box's
            // own LayoutParams for that axis. HEIGHT is the one dimension genuinely the box's own
            // (a fixed pixel value, not derived from its parent), so that's the one to update here.
            val boxParams = box.layoutParams ?: return
            boxParams.height = fitHeightPx
            box.layoutParams = boxParams
        }

        val wm = views.windowManager ?: return
        val rootView = views.rootView ?: return
        val params = views.layoutParams ?: return
        params.width = fitWidthPx
        // Not in the stackBelow case — the window's own height there stays WRAP_CONTENT (visual
        // box height + text strip height), never a fixed pixel value to overwrite here.
        if (!views.isStackBelow) {
            params.height = fitHeightPx
        }
        runCatching { wm.updateViewLayout(rootView, params) }
    }

    private fun buildTextBlock(content: OverlayContent, density: Float, cornerRadiusPx: Float, views: SlotViews): LinearLayout {
        val horizontal = content.textLayout == TextLayout.HORIZONTAL
        val block = LinearLayout(context).apply {
            orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            if (horizontal) gravity = Gravity.CENTER_VERTICAL
            val padHorizontal = (12 * density).toInt()
            val padVertical = (4 * density).toInt()
            setPadding(padHorizontal, padVertical, padHorizontal, padVertical)
        }
        applyRoundedBackground(block, textBackgroundColor(content.textBackgroundOpacityPercent), cornerRadiusPx)

        val titleView = if (!content.title.isNullOrBlank()) {
            TextView(context).apply {
                text = content.title
                setTextColor(Color.WHITE)
                textSize = 18f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
        } else {
            null
        }
        val messageView = if (!content.message.isNullOrBlank()) {
            TextView(context).apply {
                text = content.message
                setTextColor(Color.WHITE)
                textSize = 16f
            }
        } else {
            null
        }

        // The icon's box is reserved at its final size up front (empty until loaded), so the block
        // doesn't jump in width once the image arrives — and a failed fetch just leaves a small gap.
        if (content.iconUrl != null) {
            val iconPx = (content.iconSizeDp * density).toInt()
            val iconView = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
            val lp = LinearLayout.LayoutParams(iconPx, iconPx)
            if (titleView != null || messageView != null) {
                if (horizontal) lp.marginEnd = (6 * density).toInt() else lp.gravity = Gravity.CENTER_HORIZONTAL
            }
            block.addView(iconView, lp)
            views.iconView = iconView
            views.iconJob = scope.launch {
                val drawable = ImageFetcher.fetchDrawable(content.iconUrl, context.resources)
                Log.d(TAG, "show: icon loaded=${drawable?.javaClass?.simpleName}")
                if (drawable == null) return@launch
                iconView.setImageDrawable(drawable)
                ImageFetcher.startIfAnimated(drawable)
            }
        }

        // In HORIZONTAL layout, a small gap between title and message keeps them from touching —
        // in VERTICAL, each just stacks on its own line as before, no gap needed.
        if (titleView != null) {
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            if (horizontal && messageView != null) lp.marginEnd = (6 * density).toInt()
            block.addView(titleView, lp)
        }
        if (messageView != null) {
            // Explicit WRAP_CONTENT, not the no-LayoutParams overload — LinearLayout's own
            // generateDefaultLayoutParams() returns MATCH_PARENT width for VERTICAL orientation
            // (WRAP_CONTENT is only the default for HORIZONTAL), a well-known gotcha that bit us
            // for real here: a MATCH_PARENT message inside a WRAP_CONTENT block gets excluded from
            // that block's first sizing pass entirely, so the block's resolved width came ONLY
            // from the title — then the message got force-remeasured into that title-sized box in
            // the second pass and wrapped into a tall column of tiny lines. Confirmed live via
            // per-child measuredWidth logging (both title and message came back with the exact
            // same, title-sized width) before this fix.
            block.addView(messageView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        return block
    }

    private fun applyRoundedBackground(view: View, color: Int, cornerRadiusPx: Float) {
        view.background = GradientDrawable().apply {
            setColor(color)
            cornerRadius = cornerRadiusPx
        }
    }

    private fun applyRoundedClip(view: View, cornerRadiusPx: Float) {
        view.clipToOutline = true
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, cornerRadiusPx)
            }
        }
    }

    /** A one-shot alert sound, independent of either overlay slot entirely — plays on every
     *  trigger that asks for it, even one that's a no-op for the visual (the same camera/message
     *  already showing just renews its timer, but a second doorbell press should still audibly
     *  chime). [soundUrl] takes priority if given; otherwise plays the bundled default chime.
     *  Self-releases on completion/error — nothing to track or tear down later. */
    fun playSound(soundUrl: String?) {
        runCatching {
            if (soundUrl != null) {
                val player = MediaPlayer()
                player.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                player.setDataSource(soundUrl)
                player.setOnPreparedListener { it.start() }
                player.setOnCompletionListener { it.release() }
                player.setOnErrorListener { mp, _, _ -> mp.release(); true }
                player.prepareAsync()
            } else {
                val player = MediaPlayer.create(context, R.raw.chime) ?: return@runCatching
                player.setOnCompletionListener { it.release() }
                player.start()
            }
        }.onFailure { Log.e(TAG, "playSound: failed", it) }
    }

    /** Tears down only [slot]'s own window — every other slot's window (if any) is left
     *  completely untouched, which is exactly what lets a live camera stream, a separate message
     *  notification, and any number of independent widget slots coexist. A no-op if [slot] was
     *  never shown in the first place. The window's removeView() itself is deferred until the
     *  brief exit animation finishes (see [animateExit]) — [views.rootView] is cleared to null
     *  immediately regardless, so a new [show] for this slot right away (a fast content swap)
     *  never mistakes the still-fading-out old window for anything it needs to wait on. */
    fun teardown(slot: String) {
        val views = viewsFor(slot)
        views.imageJob?.cancel()
        views.imageJob = null
        views.iconJob?.cancel()
        views.iconJob = null
        ImageFetcher.stopIfAnimated(views.iconView?.drawable)
        views.iconView = null
        ImageFetcher.stopIfAnimated(views.imageView?.drawable)
        views.imageView = null
        stopVideo(views)
        views.mjpegJob?.cancel()
        views.mjpegJob = null
        val web = views.webRtc
        views.webRtc = null
        web?.stopStream()          // close the peer connection now; the WebView itself goes after removeView
        views.poster = null
        views.posterDone = false
        val view = views.rootView
        views.rootView = null
        if (view != null) {
            animateExit(view, views.position) {
                runCatching { (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(view) }
                web?.release()
            }
        } else {
            web?.release()
        }
    }

    fun teardownAll() {
        slotViews.keys.toList().forEach { teardown(it) }
    }

    /** The window's starting transform for its entrance animation — offset outward from its own
     *  anchored corner/edge (so it slides "in" toward its resting position) and invisible; CENTER
     *  has no edge to slide from, so it scales in slightly instead. Must be applied before the
     *  view is ever added to the WindowManager, or the fully-shown state would flash for one frame
     *  first. */
    private fun applyEnterState(view: View, position: OverlayPosition, density: Float) {
        view.alpha = 0f
        val offset = SLIDE_DISTANCE_DP * density
        when (position) {
            OverlayPosition.TOP_START -> { view.translationX = -offset; view.translationY = -offset }
            OverlayPosition.TOP_END -> { view.translationX = offset; view.translationY = -offset }
            OverlayPosition.BOTTOM_START -> { view.translationX = -offset; view.translationY = offset }
            OverlayPosition.BOTTOM_END -> { view.translationX = offset; view.translationY = offset }
            OverlayPosition.CENTER -> { view.scaleX = ENTER_EXIT_SCALE; view.scaleY = ENTER_EXIT_SCALE }
        }
    }

    /** Settles the window into place: fades/slides/scales from whatever [applyEnterState] set up
     *  back to fully shown, at rest. A gentle ease-out — noticeable without feeling bouncy or
     *  gimmicky on something that might be a permanent, frequently-updating widget. */
    private fun animateEnter(view: View) {
        view.animate()
            .alpha(1f)
            .translationX(0f)
            .translationY(0f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(ENTER_DURATION_MS)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction(null)
            .start()
    }

    /** The mirror image of [applyEnterState]/[animateEnter] — fades/slides/scales back out toward
     *  the edge this window is anchored to, quicker than the entrance (an ease-in exit reads as
     *  "leaving" more than a matching ease-out would), then invokes [onEnd] (the actual
     *  removeView()) once the animation completes. */
    private fun animateExit(view: View, position: OverlayPosition, onEnd: () -> Unit) {
        val density = context.resources.displayMetrics.density
        val offset = SLIDE_DISTANCE_DP * density
        val animator = view.animate()
            .alpha(0f)
            .setDuration(EXIT_DURATION_MS)
            .setInterpolator(AccelerateInterpolator())
        when (position) {
            OverlayPosition.TOP_START -> animator.translationX(-offset).translationY(-offset)
            OverlayPosition.TOP_END -> animator.translationX(offset).translationY(-offset)
            OverlayPosition.BOTTOM_START -> animator.translationX(-offset).translationY(offset)
            OverlayPosition.BOTTOM_END -> animator.translationX(offset).translationY(offset)
            OverlayPosition.CENTER -> animator.scaleX(ENTER_EXIT_SCALE).scaleY(ENTER_EXIT_SCALE)
        }
        animator.withEndAction { onEnd() }.start()
    }

    private fun OverlayPosition.toGravity(): Int = when (this) {
        OverlayPosition.TOP_START -> Gravity.TOP or Gravity.START
        OverlayPosition.TOP_END -> Gravity.TOP or Gravity.END
        OverlayPosition.BOTTOM_START -> Gravity.BOTTOM or Gravity.START
        OverlayPosition.BOTTOM_END -> Gravity.BOTTOM or Gravity.END
        OverlayPosition.CENTER -> Gravity.CENTER
    }

    /** [percent] 0-100, user/HA-configurable — 0 is fully transparent, 100 is solid black. */
    private fun loadingColor(percent: Int): Int = blackWithAlpha(percent)

    /** [percent] 0-100, user/HA-configurable — 0 is fully transparent, 100 is solid black. */
    private fun textBackgroundColor(percent: Int): Int = blackWithAlpha(percent)

    private fun blackWithAlpha(percent: Int): Int {
        val alpha = (percent.coerceIn(0, 100) * 255 / 100)
        return Color.argb(alpha, 0, 0, 0)
    }

    private companion object {
        const val TAG = "OverlayWindowController"
        const val CORNER_RADIUS_DP = 12f
        const val SLIDE_DISTANCE_DP = 24f
        const val ENTER_EXIT_SCALE = 0.92f
        const val ENTER_DURATION_MS = 280L
        const val EXIT_DURATION_MS = 200L
        const val HW_RETRY_AFTER_MS = 6 * 60 * 60_000L
        const val PREF_HW_FAILED_AT = "hw_decoder_failed_at"
        const val SOFTWARE_START_BUFFER_MS = 500
        const val SOFTWARE_CATCH_UP_MS = 600
        const val SNAPSHOT_FETCHERS = 1 // measured: a second one added load, not pictures (HA/Frigate is the limit)
        const val WEBRTC_FALLBACK_MS = 20_000L // no WebRTC frame by then -> go2rtc MJPEG (a cold camera over the village link alone takes 7-14 s)
        // 0.4.1: 0 = every show tries WebRTC first again. Native WebRTC decodes in software on top
        // of live TV, so one failed show (go2rtc restarting, village link down) must not pin the
        // TV to slow MJPEG for hours — 0.4.0 used 6 h here and the big TV stayed on MJPEG.
        const val WEBRTC_RETRY_MS = 0L
        const val PREF_WEBRTC_FAILED_AT = "webrtc_native_failed_at"
        val DECODER_ERRORS = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
    }
}
