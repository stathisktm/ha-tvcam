package com.pestpoint.radioauto.tvcam.overlay

import android.content.Intent

/**
 * Settings for the live-video player. Each can be set per SHOW from Home Assistant; left unset,
 * it takes the default for the kind of stream — see [resolve]. Measured on the TCL TVs (live
 * RTSP from go2rtc, 768x432 @ 22 fps): with ExoPlayer's stock settings the player alone added
 * ~2.6 s of delay; with these defaults ~0.15 s (hardware decoder) / ~0.45 s (software decoder,
 * needed while the TV's own broadcast holds the hardware one).
 */
data class PlaybackTuning(
    /** Media buffered before starting (and after a stall). ExoPlayer's own default is 2500 ms —
     *  for a live stream that arrives in real time that's delay that never goes away. */
    val startBufferMs: Int? = null,
    val decoder: Decoder? = null,
    val audio: Audio? = null,
    /** RTSP only: TCP-interleaved RTP (go2rtc refuses UDP with 461) or ExoPlayer's UDP-first try. */
    val rtspTcp: Boolean = true,
    /** Live catch-up target: more than this buffered ahead of the screen and the video runs a
     *  little faster until back at it (the backlog piles up while connecting/decoding the first
     *  frame and, played at 1x, never shrinks). 0 = off. Only applied when the audio is off/muted. */
    val catchUpMs: Int? = null,
    /** Ask the video decoder for low-latency mode (frames out as soon as decoded). */
    val lowLatencyDecoder: Boolean? = null,
) {
    enum class Decoder {
        /** Hardware (low-latency) first; if it fails — on these TVs it does while the TV's own
         *  broadcast is using it — the software one, remembered for a while. */
        AUTO,
        /** Software decoders only — the pre-0.3 behavior. */
        SOFTWARE,
        /** Hardware first, software only if a hardware decoder can't even be created. */
        HARDWARE,
    }

    enum class Audio {
        /** The stream's audio is played (silenced by volume when muted). */
        ON,
        /** No audio track at all: nothing to wait for or sync the picture to. */
        OFF,
    }

    /** Concrete values for a stream: [isRtsp] picks the live-RTSP defaults; [legacy] restores
     *  the pre-0.3 behavior for everything not set explicitly. */
    fun resolve(isRtsp: Boolean, muted: Boolean, legacy: Boolean): Resolved {
        val low = isRtsp && !legacy
        return Resolved(
            startBufferMs = startBufferMs ?: if (low) LIVE_START_BUFFER_MS else null,
            decoder = decoder ?: if (legacy) Decoder.SOFTWARE else Decoder.AUTO,
            audioOn = (audio ?: if (muted && !legacy) Audio.OFF else Audio.ON) == Audio.ON,
            rtspTcp = rtspTcp,
            catchUpMs = (catchUpMs ?: if (low) LIVE_CATCH_UP_MS else 0).takeIf { it > 0 },
            lowLatencyDecoder = lowLatencyDecoder ?: !legacy,
        )
    }

    data class Resolved(
        val startBufferMs: Int?,
        val decoder: Decoder,
        val audioOn: Boolean,
        val rtspTcp: Boolean,
        val catchUpMs: Int?,
        val lowLatencyDecoder: Boolean,
    )

    companion object {
        const val EXTRA_START_BUFFER_MS = "start_buffer_ms"
        const val EXTRA_DECODER = "decoder"
        const val EXTRA_AUDIO = "audio"
        const val EXTRA_RTSP_TRANSPORT = "rtsp_transport"
        const val EXTRA_CATCH_UP_MS = "catch_up_ms"
        const val EXTRA_LOW_LATENCY_DECODER = "low_latency_decoder"
        /** `low_latency: false` — the pre-0.3 player settings for everything not set explicitly. */
        const val EXTRA_LOW_LATENCY = "low_latency"

        const val LIVE_START_BUFFER_MS = 100
        const val LIVE_CATCH_UP_MS = 150

        private fun Intent.int(key: String): Int? =
            getIntExtra(key, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE } ?: getStringExtra(key)?.toIntOrNull()

        private fun Intent.bool(key: String): Boolean? = when {
            !hasExtra(key) -> null
            getStringExtra(key) != null -> getStringExtra(key)!!.lowercase() in setOf("true", "1", "on", "yes")
            else -> getBooleanExtra(key, false)
        }

        fun fromIntent(intent: Intent) = PlaybackTuning(
            startBufferMs = intent.int(EXTRA_START_BUFFER_MS)?.takeIf { it >= 0 },
            decoder = when (intent.getStringExtra(EXTRA_DECODER)?.lowercase()) {
                "hardware", "hw" -> Decoder.HARDWARE
                "software", "sw" -> Decoder.SOFTWARE
                "auto" -> Decoder.AUTO
                else -> null
            },
            audio = when (intent.getStringExtra(EXTRA_AUDIO)?.lowercase()) {
                "off" -> Audio.OFF
                "on" -> Audio.ON
                else -> null
            },
            rtspTcp = intent.getStringExtra(EXTRA_RTSP_TRANSPORT)?.lowercase() != "auto",
            catchUpMs = intent.int(EXTRA_CATCH_UP_MS)?.takeIf { it >= 0 },
            lowLatencyDecoder = intent.bool(EXTRA_LOW_LATENCY_DECODER),
        )

        fun legacyFromIntent(intent: Intent): Boolean = intent.bool(EXTRA_LOW_LATENCY) == false
    }
}
