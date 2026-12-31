package inc.`fun`.joyride.skydive

import android.media.AudioAttributes
import android.media.AudioManager
import org.junit.Assert.*
import org.junit.Test

class AudioYieldPolicyTest {
    @Test fun yieldsOnPhoneCallModes() {
        assertEquals(AudioYieldPolicy.Reason.PHONE_CALL, AudioYieldPolicy.reasonFromAudioMode(AudioManager.MODE_IN_CALL))
        assertEquals(AudioYieldPolicy.Reason.PHONE_CALL, AudioYieldPolicy.reasonFromAudioMode(AudioManager.MODE_RINGTONE))
        assertEquals(AudioYieldPolicy.Reason.PHONE_CALL, AudioYieldPolicy.reasonFromAudioMode(AudioManager.MODE_CALL_SCREENING))
        assertEquals(AudioYieldPolicy.Reason.NONE, AudioYieldPolicy.reasonFromAudioMode(AudioManager.MODE_NORMAL))
        assertEquals(AudioYieldPolicy.Reason.NONE, AudioYieldPolicy.reasonFromAudioMode(AudioManager.MODE_IN_COMMUNICATION))
    }

    @Test fun yieldsOnExternalMediaAndGamesButIgnoresOwnSingleMediaStream() {
        assertTrue(AudioYieldPolicy.hasExternalMedia(listOf(AudioAttributes.USAGE_MEDIA), selfPlayingOnMediaStream = false))
        assertTrue(AudioYieldPolicy.hasExternalMedia(listOf(AudioAttributes.USAGE_GAME), selfPlayingOnMediaStream = false))
        assertFalse(AudioYieldPolicy.hasExternalMedia(listOf(AudioAttributes.USAGE_MEDIA), selfPlayingOnMediaStream = true))
        assertTrue(AudioYieldPolicy.hasExternalMedia(listOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_MEDIA), selfPlayingOnMediaStream = true))
        assertFalse(AudioYieldPolicy.hasExternalMedia(listOf(AudioAttributes.USAGE_VOICE_COMMUNICATION), selfPlayingOnMediaStream = false))
    }

    @Test fun resolvePrioritizesCallThenMediaThenFocusLossAndRespectsToggle() {
        assertEquals(
            AudioYieldPolicy.Reason.PHONE_CALL,
            AudioYieldPolicy.resolve(true, AudioManager.MODE_IN_CALL, listOf(AudioAttributes.USAGE_MEDIA), false, true)
        )
        assertEquals(
            AudioYieldPolicy.Reason.EXTERNAL_MEDIA,
            AudioYieldPolicy.resolve(true, AudioManager.MODE_IN_COMMUNICATION, listOf(AudioAttributes.USAGE_MEDIA), false, true)
        )
        assertEquals(
            AudioYieldPolicy.Reason.FOCUS_LOST,
            AudioYieldPolicy.resolve(true, AudioManager.MODE_IN_COMMUNICATION, emptyList(), false, true)
        )
        assertEquals(
            AudioYieldPolicy.Reason.NONE,
            AudioYieldPolicy.resolve(false, AudioManager.MODE_IN_CALL, listOf(AudioAttributes.USAGE_MEDIA), false, true)
        )
    }
}
