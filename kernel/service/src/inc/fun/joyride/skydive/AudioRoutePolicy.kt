package inc.`fun`.joyride.skydive

import android.media.AudioDeviceInfo

/**
 * Pure, unit-testable Bluetooth & headset audio routing policy for Android 13–17.
 *
 * Android 12+ (and Android 17 AMSCO) no longer auto-routes MODE_IN_COMMUNICATION audio
 * to Bluetooth SCO / BLE Audio headsets unless setCommunicationDevice() is called explicitly.
 * A2DP-only devices (speakers or headphones without HFP/SCO) are excluded from
 * availableCommunicationDevices and require MODE_NORMAL + USAGE_MEDIA for playback.
 */
internal object AudioRoutePolicy {
    enum class Mode {
        COMMUNICATION_EXTERNAL,
        MEDIA_A2DP_OUTPUT,
        COMMUNICATION_SPEAKER,
        COMMUNICATION_DEFAULT
    }

    data class Candidate(
        val id: Int,
        val type: Int,
        val name: String
    )

    data class Decision(
        val mode: Mode,
        val commDeviceId: Int?,
        val outputType: Int?,
        val outputName: String?,
        val reason: String
    ) {
        val usesMediaPlayback: Boolean get() = mode == Mode.MEDIA_A2DP_OUTPUT
        val isBluetoothTarget: Boolean
            get() = outputType == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                outputType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                outputType == AudioDeviceInfo.TYPE_HEARING_AID ||
                outputType == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                outputType == AudioDeviceInfo.TYPE_BLE_SPEAKER
    }

    private val COMM_PRIORITY = intArrayOf(
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES
    )

    private val MEDIA_BT_PRIORITY = intArrayOf(
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLE_SPEAKER
    )

    fun choose(
        commDevices: List<Candidate>,
        outputDevices: List<Candidate>,
        autoSpeakerphone: Boolean
    ): Decision {
        for (targetType in COMM_PRIORITY) {
            val match = commDevices.firstOrNull { it.type == targetType }
            if (match != null) {
                return Decision(
                    mode = Mode.COMMUNICATION_EXTERNAL,
                    commDeviceId = match.id,
                    outputType = match.type,
                    outputName = match.name,
                    reason = "${deviceTypeLabel(match.type)} (${match.name.ifBlank { "External" }})"
                )
            }
        }

        // Fallback for Bluetooth speakers / headphones without HFP/SCO call audio profile.
        for (targetType in MEDIA_BT_PRIORITY) {
            val match = outputDevices.firstOrNull { it.type == targetType }
            if (match != null) {
                return Decision(
                    mode = Mode.MEDIA_A2DP_OUTPUT,
                    commDeviceId = null,
                    outputType = match.type,
                    outputName = match.name,
                    reason = "${deviceTypeLabel(match.type)} media mode (${match.name.ifBlank { "Bluetooth" }})"
                )
            }
        }

        if (autoSpeakerphone) {
            val speaker = commDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (speaker != null) {
                return Decision(
                    mode = Mode.COMMUNICATION_SPEAKER,
                    commDeviceId = speaker.id,
                    outputType = speaker.type,
                    outputName = speaker.name,
                    reason = "Built-in speaker"
                )
            }
        }

        return Decision(
            mode = Mode.COMMUNICATION_DEFAULT,
            commDeviceId = null,
            outputType = null,
            outputName = null,
            reason = "Default communication route"
        )
    }

    fun isBluetoothOutputType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_HEARING_AID ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLE_SPEAKER

    fun deviceTypeLabel(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE Headset"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth SCO"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "BLE Speaker"
        AudioDeviceInfo.TYPE_HEARING_AID -> "Hearing Aid"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Headset"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Headset"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired Headphones"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Speaker"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Earpiece"
        else -> "Device($type)"
    }
}
