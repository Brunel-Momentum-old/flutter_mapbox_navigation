package com.eopeter.fluttermapboxnavigation.car

import com.mapbox.api.directions.v5.models.VoiceInstructions
import com.mapbox.navigation.ui.voice.api.MapboxAudioGuidance

/**
 * Whether the directions are being spoken, or have only just stopped. The
 * SDK says when it has a sentence and when it has finished it.
 */
internal class CarVoice {
    private var sentence: VoiceInstructions? = null
    private var begunAtMs = 0L
    private var talkedAtMs = Long.MIN_VALUE / 2

    fun isTalking(nowMs: Long): Boolean {
        val voice = MapboxAudioGuidance.getRegisteredInstance().stateFlow().value
        if (voice.voiceInstructions != sentence) {
            sentence = voice.voiceInstructions
            begunAtMs = nowMs
        }
        val speaking = voice.isPlayable && !voice.isMuted && sentence != null && voice.speechAnnouncement == null &&
            nowMs - begunAtMs < LONGEST_MS
        if (speaking) talkedAtMs = nowMs
        return nowMs - talkedAtMs < TAIL_MS
    }

    private companion object {
        /** One that never finished must not keep the beep quiet for good. */
        const val LONGEST_MS = 15_000L

        /** The voice lets go of the music a second after it stops. */
        const val TAIL_MS = 1500L
    }
}
