package com.eopeter.fluttermapboxnavigation.car

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Three high beeps. Music is turned down for them, not paused, the same
 * way as for the spoken directions.
 */
internal class CarSpeedSound(context: Context) {
    private val audio = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val handler = Handler(Looper.getMainLooper())
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()
    private val focusChanged = AudioManager.OnAudioFocusChangeListener { }
    private var focus: AudioFocusRequest? = null
    private var track: AudioTrack? = null

    fun play() {
        if (track != null) return
        try {
            // On a call it is refused, and the beep with it.
            if (!takeFocus()) return
            val made = AudioTrack(
                attributes,
                AudioFormat.Builder()
                    .setSampleRate(RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
                notes.size * 2,
                AudioTrack.MODE_STATIC,
                AudioManager.AUDIO_SESSION_ID_GENERATE,
            )
            track = made
            made.write(notes, 0, notes.size)
            made.play()
            handler.postDelayed(::stop, notes.size * 1000L / RATE + TAIL_MS)
        } catch (e: Exception) {
            Log.w("CarSpeedSound", "no speed sound: $e")
            stop()
        }
    }

    fun stop() {
        handler.removeCallbacksAndMessages(null)
        track?.release()
        track = null
        leaveFocus()
    }

    @Suppress("DEPRECATION")
    private fun takeFocus(): Boolean {
        val gain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        val answer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val asked = AudioFocusRequest.Builder(gain)
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener(focusChanged)
                .build()
            focus = asked
            audio.requestAudioFocus(asked)
        } else {
            audio.requestAudioFocus(focusChanged, AudioManager.STREAM_MUSIC, gain)
        }
        return answer == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    @Suppress("DEPRECATION")
    private fun leaveFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focus?.let(audio::abandonAudioFocusRequest)
            focus = null
        } else {
            audio.abandonAudioFocus(focusChanged)
        }
    }

    companion object {
        private const val RATE = 22_050

        /** The car plays a little behind the phone. */
        private const val TAIL_MS = 300L

        /** Pitch and seconds. Silent at first, while the music goes down. */
        private val SCORE = listOf(
            0.0 to 0.4, 2200.0 to 0.16, 0.0 to 0.09, 2200.0 to 0.16, 0.0 to 0.09, 2200.0 to 0.3, 0.0 to 0.1,
        )

        val notes: ShortArray by lazy {
            SCORE.flatMap { (pitch, seconds) ->
                List((RATE * seconds).toInt()) { i ->
                    val at = i.toDouble() / RATE
                    // Eased in and out, or each note clicks.
                    val ease = max(0.0, min(1.0, min(at / 0.005, (seconds - at) / 0.02)))
                    (sin(2 * PI * pitch * at) * ease * 0.95 * Short.MAX_VALUE).toInt().toShort()
                }
            }.toShortArray()
        }
    }
}
