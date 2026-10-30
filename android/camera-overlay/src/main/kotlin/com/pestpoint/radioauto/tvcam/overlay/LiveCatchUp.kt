package com.pestpoint.radioauto.tvcam.overlay

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer

/**
 * Keeps a live stream at the live edge: what's buffered ahead of the screen is pure delay (a live
 * RTSP stream arrives at exactly real time, so played at 1x it never shrinks). Above the target +
 * a margin the player runs faster until it's back at the target. Only for streams whose audio is
 * off/muted — sped-up sound would be heard.
 *
 * Some decoders hold a few frames inside them no matter what (measured: the TVs' software H.264
 * decoder ~0.4 s); pushing below that only starves the player into stalls. So a stall while
 * speeding up raises the target to just above where it happened — the floor is learned.
 */
@UnstableApi
class LiveCatchUp(private val player: ExoPlayer, targetMs: Int) : Player.Listener {

    private val handler = Handler(Looper.getMainLooper())
    private var target = targetMs.toLong()
    private var fast = false
    private var lastAhead = 0L

    private val check = object : Runnable {
        override fun run() {
            if (player.playbackState == Player.STATE_READY && player.isPlaying) {
                val ahead = player.bufferedPosition - player.currentPosition
                lastAhead = ahead
                fast = when {
                    ahead > target + START_MARGIN_MS -> true
                    ahead <= target -> false
                    else -> fast // in between: keep doing what we're doing
                }
                val speed = if (fast) speedFor(ahead - target) else 1f
                if (player.playbackParameters.speed != speed) player.playbackParameters = PlaybackParameters(speed)
            }
            handler.postDelayed(this, PERIOD_MS)
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_BUFFERING && fast) {
            // Ran dry while catching up: this is as close to live as this decoder gets.
            target = maxOf(target, lastAhead + FLOOR_MARGIN_MS)
            fast = false
            player.playbackParameters = PlaybackParameters(1f)
            Log.i(TAG, "stalled while catching up: target now ${target}ms")
        }
    }

    /** Faster the further behind: 1.25x a little behind, up to 2x for seconds of backlog. */
    private fun speedFor(behindMs: Long): Float = when {
        behindMs > 1_500 -> 2f
        behindMs > 600 -> 1.5f
        else -> 1.25f
    }

    fun start() {
        player.addListener(this)
        handler.postDelayed(check, PERIOD_MS)
    }

    fun stop() {
        handler.removeCallbacks(check)
        player.removeListener(this)
    }

    private companion object {
        const val TAG = "TvcamLatency"
        const val PERIOD_MS = 250L
        const val START_MARGIN_MS = 150
        const val FLOOR_MARGIN_MS = 80
    }
}
