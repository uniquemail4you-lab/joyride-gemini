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

    @Test fun resumesCleanlyAfterCallOrStalePausedMediaConfig() {
        // Call active → stays yielded
        assertEquals(
            AudioYieldPolicy.Reason.PHONE_CALL,
            AudioYieldPolicy.resolve(true, AudioManager.MODE_IN_CALL, emptyList(), false, currentlyYielded = true, musicActive = false)
        )
        // Call ended & no music active → MUST resume immediately
        assertEquals(
            AudioYieldPolicy.Reason.NONE,
            AudioYieldPolicy.resolve(true, AudioManager.MODE_NORMAL, emptyList(), false, currentlyYielded = true, musicActive = false)
        )
        // Song paused (musicActive = false) even though app left a stale USAGE_MEDIA config → MUST resume
        assertEquals(
            AudioYieldPolicy.Reason.NONE,
            AudioYieldPolicy.resolve(
                autoPauseEnabled = true,
                audioMode = AudioManager.MODE_NORMAL,
                activeUsages = listOf(AudioAttributes.USAGE_MEDIA),
                selfPlayingOnMediaStream = false,
                currentlyYielded = true,
                musicActive = false,
                transientFocusHoldActive = false
            )
        )
        // Song actively playing → stay yielded
        assertEquals(
            AudioYieldPolicy.Reason.EXTERNAL_MEDIA,
            AudioYieldPolicy.resolve(true, AudioManager.MODE_NORMAL, listOf(AudioAttributes.USAGE_MEDIA), false, currentlyYielded = true, musicActive = true)
        )
        // Brief transient focus hold active → stay yielded; once expired → resume
        assertEquals(
            AudioYieldPolicy.Reason.FOCUS_LOST,
            AudioYieldPolicy.resolve(true, AudioManager.MODE_NORMAL, emptyList(), false, currentlyYielded = true, musicActive = false, transientFocusHoldActive = true)
        )
        assertEquals(
            AudioYieldPolicy.Reason.NONE,
            AudioYieldPolicy.resolve(true, AudioManager.MODE_NORMAL, emptyList(), false, currentlyYielded = true, musicActive = false, transientFocusHoldActive = false)
        )
    }

    @Test fun respectsDisabledAutoPauseToggle() {
        assertEquals(
            AudioYieldPolicy.Reason.NONE,
            AudioYieldPolicy.resolve(false, AudioManager.MODE_IN_CALL, listOf(AudioAttributes.USAGE_MEDIA), false, currentlyYielded = true, musicActive = true, transientFocusHoldActive = true)
        )
    }
}
