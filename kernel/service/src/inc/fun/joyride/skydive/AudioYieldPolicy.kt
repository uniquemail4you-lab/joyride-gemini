package inc.`fun`.joyride.skydive

import android.media.AudioAttributes
import android.media.AudioManager

/**
 * Pure, unit-testable policy that automatically yields the microphone & communication audio mode
 * whenever a phone/VoIP call or external media/song/video starts playing.
 *
 * Keeps Bluetooth headphones in high-quality stereo A2DP during music and prevents mic clashes on calls.
 */
internal object AudioYieldPolicy {
    enum class Reason(val label: String) {
        NONE(""),
        PHONE_CALL("Mic off · Call"),
        EXTERNAL_MEDIA("Mic off · Media"),
        FOCUS_LOST("Mic off · Audio busy")
    }

    private val MEDIA_USAGES = setOf(
        AudioAttributes.USAGE_MEDIA,
        AudioAttributes.USAGE_GAME
    )

    fun reasonFromAudioMode(mode: Int): Reason = when (mode) {
        AudioManager.MODE_IN_CALL,
        AudioManager.MODE_RINGTONE,
        AudioManager.MODE_CALL_SCREENING -> Reason.PHONE_CALL
        else -> Reason.NONE
    }

    fun hasExternalMedia(
        activeUsages: List<Int>,
        selfPlayingOnMediaStream: Boolean
    ): Boolean {
        val mediaCount = activeUsages.count { it in MEDIA_USAGES }
        return if (selfPlayingOnMediaStream) mediaCount >= 2 else mediaCount >= 1
    }

    fun resolve(
        autoPauseEnabled: Boolean,
        audioMode: Int,
        activeUsages: List<Int>,
        selfPlayingOnMediaStream: Boolean,
        focusLost: Boolean
    ): Reason {
        if (!autoPauseEnabled) return Reason.NONE
        val callReason = reasonFromAudioMode(audioMode)
        if (callReason != Reason.NONE) return callReason
        if (hasExternalMedia(activeUsages, selfPlayingOnMediaStream)) return Reason.EXTERNAL_MEDIA
        if (focusLost) return Reason.FOCUS_LOST
        return Reason.NONE
    }
}
