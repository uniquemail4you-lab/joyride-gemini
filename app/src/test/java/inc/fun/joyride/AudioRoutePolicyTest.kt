package inc.`fun`.joyride.skydive

import android.media.AudioDeviceInfo
import org.junit.Assert.*
import org.junit.Test

class AudioRoutePolicyTest {
    private val speaker = AudioRoutePolicy.Candidate(1, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "Speaker")
    private val earpiece = AudioRoutePolicy.Candidate(2, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, "Earpiece")
    private val btSco = AudioRoutePolicy.Candidate(3, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "boAt Rockerz")
    private val bleHeadset = AudioRoutePolicy.Candidate(4, AudioDeviceInfo.TYPE_BLE_HEADSET, "Pixel Buds Pro")
    private val hearingAid = AudioRoutePolicy.Candidate(5, AudioDeviceInfo.TYPE_HEARING_AID, "Hearing Aid")
    private val usbHeadset = AudioRoutePolicy.Candidate(6, AudioDeviceInfo.TYPE_USB_HEADSET, "USB-C Headset")
    private val wiredHeadset = AudioRoutePolicy.Candidate(7, AudioDeviceInfo.TYPE_WIRED_HEADSET, "Wired Headset")
    private val btA2dp = AudioRoutePolicy.Candidate(8, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "JBL Flip")
    private val bleSpeaker = AudioRoutePolicy.Candidate(9, AudioDeviceInfo.TYPE_BLE_SPEAKER, "LE Speaker")

    @Test fun prefersBleHeadsetOverScoWiredAndSpeaker() {
        val decision = AudioRoutePolicy.choose(
            commDevices = listOf(earpiece, speaker, wiredHeadset, btSco, bleHeadset),
            outputDevices = listOf(speaker, btA2dp, btSco, bleHeadset),
            autoSpeakerphone = true
        )
        assertEquals(AudioRoutePolicy.Mode.COMMUNICATION_EXTERNAL, decision.mode)
        assertEquals(bleHeadset.id, decision.commDeviceId)
        assertEquals(AudioDeviceInfo.TYPE_BLE_HEADSET, decision.outputType)
        assertTrue(decision.isBluetoothTarget)
        assertFalse(decision.usesMediaPlayback)
    }

    @Test fun selectsBluetoothScoEvenWhenAutoSpeakerphoneEnabled() {
        val decision = AudioRoutePolicy.choose(
            commDevices = listOf(earpiece, speaker, btSco),
            outputDevices = listOf(speaker, btA2dp, btSco),
            autoSpeakerphone = true
        )
        assertEquals(AudioRoutePolicy.Mode.COMMUNICATION_EXTERNAL, decision.mode)
        assertEquals(btSco.id, decision.commDeviceId)
        assertEquals(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, decision.outputType)
        assertTrue(decision.reason.contains("boAt Rockerz"))
    }

    @Test fun selectsBluetoothScoWhenAutoSpeakerphoneDisabled() {
        val decision = AudioRoutePolicy.choose(
            commDevices = listOf(earpiece, speaker, btSco),
            outputDevices = listOf(speaker, btSco),
            autoSpeakerphone = false
        )
        assertEquals(AudioRoutePolicy.Mode.COMMUNICATION_EXTERNAL, decision.mode)
        assertEquals(btSco.id, decision.commDeviceId)
    }

    @Test fun selectsHearingAidUsbAndWiredInPriorityOrder() {
        assertEquals(
            hearingAid.id,
            AudioRoutePolicy.choose(listOf(speaker, wiredHeadset, usbHeadset, hearingAid), emptyList(), true).commDeviceId
        )
        assertEquals(
            usbHeadset.id,
            AudioRoutePolicy.choose(listOf(speaker, wiredHeadset, usbHeadset), emptyList(), true).commDeviceId
        )
        assertEquals(
            wiredHeadset.id,
            AudioRoutePolicy.choose(listOf(speaker, wiredHeadset), emptyList(), true).commDeviceId
        )
    }

    @Test fun fallsBackToMediaModeForA2dpOnlyBluetoothSpeaker() {
        val decision = AudioRoutePolicy.choose(
            commDevices = listOf(earpiece, speaker),
            outputDevices = listOf(earpiece, speaker, btA2dp),
            autoSpeakerphone = true
        )
        assertEquals(AudioRoutePolicy.Mode.MEDIA_A2DP_OUTPUT, decision.mode)
        assertNull(decision.commDeviceId)
        assertEquals(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, decision.outputType)
        assertTrue(decision.usesMediaPlayback)
        assertTrue(decision.isBluetoothTarget)
    }

    @Test fun fallsBackToMediaModeForBleSpeaker() {
        val decision = AudioRoutePolicy.choose(
            commDevices = listOf(earpiece, speaker),
            outputDevices = listOf(speaker, bleSpeaker),
            autoSpeakerphone = false
        )
        assertEquals(AudioRoutePolicy.Mode.MEDIA_A2DP_OUTPUT, decision.mode)
        assertEquals(AudioDeviceInfo.TYPE_BLE_SPEAKER, decision.outputType)
        assertTrue(decision.usesMediaPlayback)
    }

    @Test fun fallsBackToSpeakerOrDefaultWhenNoExternalDevice() {
        val spk = AudioRoutePolicy.choose(listOf(earpiece, speaker), listOf(speaker), autoSpeakerphone = true)
        assertEquals(AudioRoutePolicy.Mode.COMMUNICATION_SPEAKER, spk.mode)
        assertEquals(speaker.id, spk.commDeviceId)
        assertFalse(spk.isBluetoothTarget)

        val def = AudioRoutePolicy.choose(listOf(earpiece, speaker), listOf(speaker), autoSpeakerphone = false)
        assertEquals(AudioRoutePolicy.Mode.COMMUNICATION_DEFAULT, def.mode)
        assertNull(def.commDeviceId)
    }
}
