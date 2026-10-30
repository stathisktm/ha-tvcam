package com.pestpoint.radioauto.tvcam.overlay

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener

/**
 * Temporary measurement logging for the live camera player (logcat tag `TvcamLatency`): how long
 * connecting and the first frame take, which decoder was picked, the stream's format, which
 * tracks were set up, dropped frames, and — every 2 s — how much media sits buffered ahead of
 * what's on screen (for a live stream, that's delay added on top of the network/camera).
 */
@UnstableApi
class LatencyProbe(private val player: ExoPlayer, private val label: String) : AnalyticsListener {

    private val t0 = SystemClock.elapsedRealtime()
    private val handler = Handler(Looper.getMainLooper())
    private var dropped = 0
    // Repeated on every tick too: this TV's logd drops lines that come in bursts (connect/start).
    private var summary = mutableMapOf<String, String>()

    private fun since() = SystemClock.elapsedRealtime() - t0
    private fun log(msg: String) {
        Log.i(TAG, "[$label +${since()}ms] $msg")
    }

    private val periodic = object : Runnable {
        override fun run() {
            val ahead = player.bufferedPosition - player.currentPosition
            val liveOffset = player.currentLiveOffset.takeIf { it != C.TIME_UNSET }
            log("tick state=${stateName(player.playbackState)} playing=${player.isPlaying} pos=${player.currentPosition} " +
                "bufferedAhead=${ahead}ms totalBuffered=${player.totalBufferedDuration}ms liveOffset=${liveOffset ?: "-"} " +
                "speed=${player.playbackParameters.speed} dropped=$dropped | $summary")
            handler.postDelayed(this, 2_000)
        }
    }

    fun start() {
        player.addAnalyticsListener(this)
        log("created")
        handler.postDelayed(periodic, 2_000)
    }

    fun stop() {
        handler.removeCallbacks(periodic)
        log("released (dropped=$dropped)")
    }

    private var stalls = 0

    override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
        log("state ${stateName(state)}")
        if (state == Player.STATE_BUFFERING && summary.containsKey("READY")) summary["stalls"] = "${++stalls}"
        summary.putIfAbsent(stateName(state), "${since()}ms")
    }

    override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
        log("FIRST FRAME")
        summary.putIfAbsent("firstFrame", "${since()}ms")
    }

    override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
        log("video decoder $decoderName (init ${initializationDurationMs}ms)")
        summary["vdec"] = decoderName
    }

    override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
        log("audio decoder $decoderName")
        summary["adec"] = decoderName
    }

    override fun onVideoInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?) {
        log("video format ${format.sampleMimeType} ${format.width}x${format.height} fps=${format.frameRate} codecs=${format.codecs}")
        summary["video"] = "${format.width}x${format.height}"
    }

    override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
        dropped += droppedFrames
        log("dropped $droppedFrames frames in ${elapsedMs}ms (total $dropped)")
    }

    override fun onVideoFrameProcessingOffset(eventTime: AnalyticsListener.EventTime, totalProcessingOffsetUs: Long, frameCount: Int) {
        if (frameCount > 0) log("frames rendered avg ${totalProcessingOffsetUs / frameCount / 1000}ms early (n=$frameCount)")
    }

    override fun onTracksChanged(eventTime: AnalyticsListener.EventTime, tracks: Tracks) {
        summary["tracks"] = tracks.groups.joinToString("+") { g ->
            (0 until g.length).joinToString("/") { i -> "${typeName(g.type)}:${g.getTrackFormat(i).sampleMimeType?.substringAfter('/')}${if (g.isTrackSelected(i)) "*" else ""}" }
        }
        tracks.groups.forEach { g ->
            for (i in 0 until g.length) {
                val f = g.getTrackFormat(i)
                log("track ${typeName(g.type)} ${f.sampleMimeType} ${f.codecs ?: ""} supported=${g.isTrackSupported(i)} selected=${g.isTrackSelected(i)}")
            }
        }
    }

    override fun onIsLoadingChanged(eventTime: AnalyticsListener.EventTime, isLoading: Boolean) = Unit

    override fun onPlayerError(eventTime: AnalyticsListener.EventTime, error: PlaybackException) {
        log("ERROR ${error.errorCodeName}: ${error.message} / ${error.cause}")
        summary["error"] = error.errorCodeName
    }

    private fun stateName(s: Int) = when (s) {
        Player.STATE_IDLE -> "IDLE"
        Player.STATE_BUFFERING -> "BUFFERING"
        Player.STATE_READY -> "READY"
        Player.STATE_ENDED -> "ENDED"
        else -> "$s"
    }

    private fun typeName(t: Int) = when (t) {
        C.TRACK_TYPE_VIDEO -> "video"
        C.TRACK_TYPE_AUDIO -> "audio"
        C.TRACK_TYPE_TEXT -> "text"
        else -> "type$t"
    }

    private companion object {
        const val TAG = "TvcamLatency"
    }
}
