package com.pestpoint.radioauto.tvcam.overlay

import android.content.Context
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.TextureView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.PlatformSoftwareVideoDecoderFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SoftwareVideoEncoderFactory
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * go2rtc WebRTC (the same path as HA's webrtc-camera card) played with the native WebRTC library
 * instead of a WebView. The difference that matters on the main TV: H.264 is decoded by Android's
 * own SOFTWARE decoder (PlatformSoftwareVideoDecoderFactory -> c2.android.avc.decoder), because the
 * hardware decoder is held by live TV and WebView's WebRTC has no software H.264 ("NullVideoDecoder").
 *
 * [apiUrl] = go2rtc `http://<host>:1984/api/webrtc?src=<stream>`; raw SDP offer POSTed, answer back.
 * recvonly, no STUN (same LAN). Renders into a TextureView so the overlay's rounded/transparent box
 * still composites normally. Reconnects by itself if the connection fails.
 */
class NativeWebRtcView(
    context: Context,
    private val apiUrl: String,
    private val muted: Boolean,
    private val onFirstFrame: () -> Unit,
) : TextureView(context), TextureView.SurfaceTextureListener {

    private val main = Handler(Looper.getMainLooper())
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val renderer = EglRenderer("tvcam-webrtc")
    private var pc: PeerConnection? = null
    @Volatile private var ws: WebSocket? = null
    @Volatile private var attempt = 0
    @Volatile private var answered = false
    @Volatile private var stopped = false
    @Volatile private var firstFrame = false
    private var frames = 0

    private val sink = VideoSink { frame ->
        renderer.onFrame(frame)
        frames++
        if (!firstFrame) {
            firstFrame = true
            Log.d(TAG, "first frame ${frame.rotatedWidth}x${frame.rotatedHeight} ($apiUrl)")
            main.post { if (!stopped) onFirstFrame() }
        }
    }

    init {
        isOpaque = false
        surfaceTextureListener = this
        renderer.init(eglBase().eglBaseContext, EglBase.CONFIG_PLAIN, GlRectDrawer())
        renderer.setMirror(false)
        connect()
    }

    // --- rendering ------------------------------------------------------------------------------
    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
        renderer.createEglSurface(st)
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        val done = java.util.concurrent.CountDownLatch(1)
        renderer.releaseEglSurface { done.countDown() }
        runCatching { done.await(1, TimeUnit.SECONDS) }
        return true
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit

    // --- signalling -----------------------------------------------------------------------------
    private fun connect() {
        if (stopped) return
        val myAttempt = ++attempt
        answered = false
        // watchdog: a stalled attempt (go2rtc still starting, a lost socket, a callback that never
        // came) is abandoned and retried instead of waiting forever
        io.launch {
            delay(ANSWER_TIMEOUT_MS)
            if (!stopped && attempt == myAttempt && !answered) {
                Log.w(TAG, "no go2rtc answer within ${ANSWER_TIMEOUT_MS} ms, retrying")
                retry()
            }
        }
        io.launch {
            try {
                val conn = factory(context.applicationContext).createPeerConnection(
                    PeerConnection.RTCConfiguration(emptyList()).apply {
                        sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                        bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                    },
                    Observer(),
                ) ?: error("createPeerConnection returned null")
                pc = conn
                val recvOnly = RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
                conn.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, recvOnly)
                if (!muted) conn.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, recvOnly)

                val offer = sdp { conn.createOffer(it, MediaConstraints()) }
                sdpSet { conn.setLocalDescription(it, offer) }
                // complete offer (host candidates) — no trickle needed on a LAN
                val t0 = System.currentTimeMillis()
                // host candidates arrive within a few ms on a LAN; don't wait for slower interfaces
                while (conn.iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE &&
                    System.currentTimeMillis() - t0 < GATHER_MAX_MS && !stopped
                ) delay(20)
                val tGather = System.currentTimeMillis()
                // Like the webrtc-camera card: go2rtc's WebSocket API with trickle ICE. go2rtc
                // answers at once and sends its candidates afterwards — the plain HTTP POST makes it
                // first finish gathering its own (STUN) candidates, which measured ~5 s here.
                val wsUrl = apiUrl.replaceFirst("http", "ws").replace("/api/webrtc?", "/api/ws?")
                val offerSdp = conn.localDescription.description
                if (attempt != myAttempt || stopped) return@launch   // abandoned meanwhile
                ws?.cancel()
                ws = wsHttp.newWebSocket(Request.Builder().url(wsUrl).build(), object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send(JSONObject().put("type", "webrtc/offer").put("value", offerSdp).toString())
                    }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
                        val c = pc ?: return
                        when (msg.optString("type")) {
                            "webrtc/answer" -> {
                                answered = true
                                Log.d(TAG, "timing: gather ${tGather - t0} ms, go2rtc answer ${System.currentTimeMillis() - tGather} ms (ws)")
                                c.setRemoteDescription(LogSdp("setRemote"), SessionDescription(SessionDescription.Type.ANSWER, msg.getString("value")))
                            }
                            "webrtc/candidate" -> {
                                val cand = msg.optString("value")
                                if (cand.isNotBlank()) c.addIceCandidate(IceCandidate("0", 0, cand))
                            }
                            "error" -> {
                                Log.w(TAG, "go2rtc: ${msg.optString("value")}")
                                retry()
                            }
                        }
                    }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        if (!stopped && !firstFrame) { Log.w(TAG, "ws failed: $t"); retry() }
                    }
                })
            } catch (e: Exception) {
                // only the current attempt may retry (an abandoned one waking up late must not)
                if (attempt == myAttempt) {
                    Log.w(TAG, "connect failed: $e")
                    retry()
                }
            }
        }
    }

    private fun retry() {
        if (stopped) return
        attempt++            // any watchdog of the failed attempt becomes a no-op
        closePc()
        io.launch { delay(1000); connect() }
    }

    private fun closePc() {
        ws?.cancel()
        ws = null
        val old = pc
        pc = null
        runCatching { old?.dispose() }
    }

    private inner class Observer : PeerConnection.Observer {
        override fun onTrack(transceiver: RtpTransceiver) {
            val track = transceiver.receiver.track()
            if (track is VideoTrack) track.addSink(sink)
        }
        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
            Log.d(TAG, "pc $newState")
            if (newState == PeerConnection.PeerConnectionState.FAILED) retry()
        }
        override fun onSignalingChange(p0: PeerConnection.SignalingState?) = Unit
        override fun onIceConnectionChange(p0: PeerConnection.IceConnectionState?) = Unit
        override fun onIceConnectionReceivingChange(p0: Boolean) = Unit
        override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) = Unit
        override fun onIceCandidate(p0: IceCandidate?) = Unit
        override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) = Unit
        override fun onAddStream(p0: MediaStream?) = Unit
        override fun onRemoveStream(p0: MediaStream?) = Unit
        override fun onDataChannel(p0: DataChannel?) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(p0: RtpReceiver?, p1: Array<out MediaStream>?) = Unit
    }

    /** Close the connection now (go2rtc stops sending). */
    fun stopStream() {
        stopped = true
        io.launch { closePc() }
    }

    /** Free everything — after the view has been removed from the window. */
    fun release() {
        stopped = true
        io.launch {
            closePc()
            renderer.release()
            io.cancel()
        }
    }

    companion object {
        private const val TAG = "TvcamWebRtc"
        private const val GATHER_MAX_MS = 400L
        private const val ANSWER_TIMEOUT_MS = 6_000L

        /** Loads the native library and builds the factory ahead of time (~1.5 s on the TV), so
         *  the first show doesn't pay for it. Safe to call more than once. */
        fun prewarm(app: Context) {
            Thread { runCatching { factory(app.applicationContext) }.onFailure { Log.w(TAG, "prewarm: $it") } }.start()
        }
        private val http = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()
        // go2rtc sends nothing once the stream runs: no read timeout on the signalling socket
        private val wsHttp = http.newBuilder().readTimeout(0, TimeUnit.SECONDS).build()
        private var egl: EglBase? = null
        private var pcf: PeerConnectionFactory? = null

        @Synchronized
        private fun eglBase(): EglBase = egl ?: EglBase.create().also { egl = it }

        @Synchronized
        private fun factory(app: Context): PeerConnectionFactory = pcf ?: run {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app).createInitializationOptions())
            PeerConnectionFactory.builder()
                .setVideoDecoderFactory(PlatformSoftwareVideoDecoderFactory(eglBase().eglBaseContext))
                .setVideoEncoderFactory(SoftwareVideoEncoderFactory())
                .setAudioDeviceModule(JavaAudioDeviceModule.builder(app).createAudioDeviceModule())
                .createPeerConnectionFactory()
        }.also { pcf = it }

        private class LogSdp(private val what: String) : SdpObserver {
            override fun onCreateSuccess(s: SessionDescription?) = Unit
            override fun onCreateFailure(e: String?) = Unit
            override fun onSetSuccess() = Unit
            override fun onSetFailure(e: String?) { Log.w(TAG, "$what failed: $e") }
        }

        private suspend fun sdp(block: (SdpObserver) -> Unit): SessionDescription = suspendCoroutine { c ->
            block(object : SdpObserver {
                override fun onCreateSuccess(s: SessionDescription) = c.resume(s)
                override fun onCreateFailure(e: String?) = c.resumeWith(Result.failure(IllegalStateException("createOffer: $e")))
                override fun onSetSuccess() = Unit
                override fun onSetFailure(e: String?) = Unit
            })
        }

        private suspend fun sdpSet(block: (SdpObserver) -> Unit): Unit = suspendCoroutine { c ->
            block(object : SdpObserver {
                override fun onCreateSuccess(s: SessionDescription?) = Unit
                override fun onCreateFailure(e: String?) = Unit
                override fun onSetSuccess() = c.resume(Unit)
                override fun onSetFailure(e: String?) = c.resumeWith(Result.failure(IllegalStateException("setDescription: $e")))
            })
        }
    }
}
