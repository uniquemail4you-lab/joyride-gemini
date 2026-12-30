package inc.`fun`.joyride.skydive

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Bidirectional PCM audio for Gemini Live API: 16kHz mono mic input, 24kHz mono output. */
internal class GeminiAudio(
    private val context: Context,
    private val autoSpeakerphone: Boolean,
    private val onMicChunk: (ByteArray) -> Unit,
    private val onSpectrum: (DoubleArray, Boolean) -> Unit,
    private val onError: (String) -> Unit
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val recordingEnabled = AtomicBoolean(false)
    private val swappingRecord = AtomicBoolean(false)
    private val playbackQueue = LinkedBlockingQueue<ByteArray>(256)
    private val interruptEpoch = AtomicInteger(0)
    private val trackLock = Any()
    private val recordLock = Any()
    private val routeLock = Any()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { cmd -> mainHandler.post(cmd) }
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var previousMode: Int = AudioManager.MODE_NORMAL
    private var focusRequest: AudioFocusRequest? = null
    private var focusUsesMedia: Boolean? = null
    private var currentDecision: AudioRoutePolicy.Decision? = null
    private var activeCommDeviceId: Int? = null
    private var requestedCommDeviceId: Int? = null
    private var callbacksRegistered = false
    private var retryCount = 0

    private var record: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var track: AudioTrack? = null
    private var recordThread: Thread? = null
    private var playThread: Thread? = null
    private var trackBufferSize = 0
    private var recordBufferSize = 0

    private val micMeter = VoiceSpectrum(GeminiProtocol.INPUT_AUDIO_RATE)
    private val outMeter = VoiceSpectrum(GeminiProtocol.OUTPUT_AUDIO_RATE)

    @Volatile private var started = false
    @Volatile private var lastOutEmitMs = 0L
    @Volatile private var lastMicEmitMs = 0L

    private val refreshRunnable = Runnable {
        if (!closed.get() && started) {
            Thread({ refreshAudioRouting("device-change", allowModeRebuild = true) }, "Joyride-AudioRoute").start()
        }
    }

    private val verifyRunnable = Runnable {
        if (!closed.get() && started) {
            Thread({ verifyActiveBluetoothRoute() }, "Joyride-AudioVerify").start()
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (closed.get() || !started) return
            val btOrHeadset = addedDevices.any {
                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                    it.type == AudioDeviceInfo.TYPE_HEARING_AID ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
            }
            if (btOrHeadset) {
                retryCount = 0
                scheduleRouteRefresh(200L)
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (closed.get() || !started) return
            retryCount = 0
            scheduleRouteRefresh(200L)
        }
    }

    private val commDeviceListener = AudioManager.OnCommunicationDeviceChangedListener { device ->
        if (closed.get()) return@OnCommunicationDeviceChangedListener
        val label = if (device == null) {
            "none"
        } else {
            "${AudioRoutePolicy.deviceTypeLabel(device.type)} (${device.productName})"
        }
        activeCommDeviceId = device?.id
        SessionLog.add("Audio", "Active comm device → $label")
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (started || closed.get()) return
        started = true
        try {
            val am = audioManager
            if (am != null) {
                previousMode = am.mode
                registerRoutingCallbacks(am)
            }

            val minOut = AudioTrack.getMinBufferSize(
                GeminiProtocol.OUTPUT_AUDIO_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(GeminiProtocol.OUTPUT_AUDIO_RATE / 5) // >= ~100ms
            trackBufferSize = minOut * 2

            val chunkBytes = (GeminiProtocol.INPUT_AUDIO_RATE / 10) * 2 // 100ms @ 16kHz 16-bit mono = 3200 bytes
            val minIn = AudioRecord.getMinBufferSize(
                GeminiProtocol.INPUT_AUDIO_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(chunkBytes * 2)
            recordBufferSize = minIn * 2

            val decision = synchronized(routeLock) { applyRoutingLocked("start") }
            val useMediaMode = decision?.usesMediaPlayback == true

            val audioTrack = createAudioTrack(useMediaMode)
            audioTrack.play()
            synchronized(trackLock) { track = audioTrack }

            playThread = Thread({
                while (!closed.get()) {
                    val chunk = try {
                        playbackQueue.poll(120, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        break
                    } ?: continue
                    if (closed.get()) break
                    val epoch = interruptEpoch.get()
                    val now = System.currentTimeMillis()
                    if (now - lastOutEmitMs >= 50L) {
                        lastOutEmitMs = now
                        val levels = runCatching { outMeter.add(chunk) }.getOrNull()
                        if (levels != null) onSpectrum(levels, true)
                    }
                    try {
                        var offset = 0
                        while (offset < chunk.size && !closed.get() && epoch == interruptEpoch.get()) {
                            val written = synchronized(trackLock) {
                                val t = track ?: return@synchronized -1
                                if (epoch != interruptEpoch.get() || closed.get()) return@synchronized -1
                                t.write(chunk, offset, chunk.size - offset, AudioTrack.WRITE_BLOCKING)
                            }
                            if (written <= 0) break
                            offset += written
                        }
                    } catch (_: Exception) {
                        if (closed.get()) break
                    }
                }
            }, "Joyride-AudioPlay").apply { start() }

            if (!openAudioRecord(useMediaMode)) {
                onError("Could not initialize microphone")
                return
            }

            // Re-verify BT SCO / BLE routing once streams are actively running (Android 13–17 AMSCO).
            if (decision?.isBluetoothTarget == true && !useMediaMode) {
                mainHandler.removeCallbacks(verifyRunnable)
                mainHandler.postDelayed(verifyRunnable, 700L)
            }

            SessionLog.add(
                "Audio",
                "Started 16k→24k PCM (route=${decision?.reason ?: "default"}, mediaMode=$useMediaMode, AEC=${aec != null}, NS=${ns != null})"
            )

            recordThread = Thread({
                val buffer = ByteArray(chunkBytes)
                while (!closed.get()) {
                    val rec = synchronized(recordLock) { record }
                    if (rec == null) {
                        if (swappingRecord.get()) {
                            try { Thread.sleep(25L) } catch (_: InterruptedException) { break }
                            continue
                        }
                        break
                    }
                    val read = try {
                        rec.read(buffer, 0, buffer.size)
                    } catch (_: Exception) {
                        if (swappingRecord.get() && !closed.get()) {
                            try { Thread.sleep(25L) } catch (_: InterruptedException) { break }
                            continue
                        }
                        break
                    }
                    if (read > 0 && recordingEnabled.get() && !closed.get()) {
                        val copy = if (read == buffer.size) buffer.clone() else buffer.copyOf(read)
                        val now = System.currentTimeMillis()
                        if (now - lastMicEmitMs >= 70L) {
                            lastMicEmitMs = now
                            val levels = runCatching { micMeter.add(copy) }.getOrNull()
                            if (levels != null) onSpectrum(levels, false)
                        }
                        onMicChunk(copy)
                    } else if (read < 0) {
                        if (swappingRecord.get() && !closed.get()) {
                            try { Thread.sleep(25L) } catch (_: InterruptedException) { break }
                            continue
                        }
                        if (!closed.get()) onError("Microphone read failed ($read)")
                        break
                    }
                }
            }, "Joyride-AudioRec").apply { start() }
        } catch (e: Exception) {
            Log.w("Joyride", "Audio setup failed: ${e.javaClass.simpleName}")
            SessionLog.error("Audio", "Setup failed: ${e.message ?: e.javaClass.simpleName}")
            onError("Could not start audio: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun registerRoutingCallbacks(am: AudioManager) {
        if (callbacksRegistered) return
        runCatching { am.registerAudioDeviceCallback(deviceCallback, mainHandler) }
        runCatching { am.addOnCommunicationDeviceChangedListener(mainExecutor, commDeviceListener) }
        callbacksRegistered = true
    }

    private fun unregisterRoutingCallbacks(am: AudioManager) {
        if (!callbacksRegistered) return
        callbacksRegistered = false
        runCatching { am.unregisterAudioDeviceCallback(deviceCallback) }
        runCatching { am.removeOnCommunicationDeviceChangedListener(commDeviceListener) }
    }

    private fun scheduleRouteRefresh(delayMs: Long) {
        mainHandler.removeCallbacks(refreshRunnable)
        mainHandler.postDelayed(refreshRunnable, delayMs)
    }

    private fun createAudioTrack(useMediaMode: Boolean): AudioTrack {
        val usage = if (useMediaMode) {
            AudioAttributes.USAGE_MEDIA
        } else {
            AudioAttributes.USAGE_VOICE_COMMUNICATION
        }
        val attrs = AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val outFormat = AudioFormat.Builder()
            .setSampleRate(GeminiProtocol.OUTPUT_AUDIO_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        return AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(outFormat)
            .setBufferSizeInBytes(trackBufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    @SuppressLint("MissingPermission")
    private fun openAudioRecord(useMediaMode: Boolean): Boolean {
        val audioRecord = createAudioRecord(recordBufferSize, useMediaMode) ?: return false
        val sessionId = audioRecord.audioSessionId
        val newAec = if (AcousticEchoCanceler.isAvailable()) {
            runCatching { AcousticEchoCanceler.create(sessionId)?.apply { enabled = true } }.getOrNull()
        } else {
            null
        }
        val newNs = if (NoiseSuppressor.isAvailable()) {
            runCatching { NoiseSuppressor.create(sessionId)?.apply { enabled = true } }.getOrNull()
        } else {
            null
        }
        audioRecord.startRecording()
        synchronized(recordLock) {
            record = audioRecord
            aec = newAec
            ns = newNs
        }
        return true
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(bufferSize: Int, useMediaMode: Boolean): AudioRecord? {
        val sources = if (useMediaMode) {
            listOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC
            )
        } else {
            listOf(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.MIC
            )
        }
        for (source in sources) {
            val rec = runCatching {
                AudioRecord(
                    source,
                    GeminiProtocol.INPUT_AUDIO_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
            }.getOrNull() ?: continue
            if (rec.state == AudioRecord.STATE_INITIALIZED) return rec
            rec.release()
        }
        return null
    }

    private fun refreshAudioRouting(reason: String, allowModeRebuild: Boolean) {
        if (closed.get() || !started) return
        val prevMode = currentDecision?.mode
        val decision = synchronized(routeLock) { applyRoutingLocked(reason) } ?: return
        val prevMedia = prevMode == AudioRoutePolicy.Mode.MEDIA_A2DP_OUTPUT
        val nextMedia = decision.usesMediaPlayback
        if (allowModeRebuild && prevMode != null && prevMedia != nextMedia) {
            rebuildAudioStreams(nextMedia, decision.reason)
        }
    }

    private fun rebuildAudioStreams(useMediaMode: Boolean, routeReason: String) {
        if (closed.get()) return
        SessionLog.add("Audio", "Rebuilding streams for $routeReason (mediaMode=$useMediaMode)")
        synchronized(trackLock) {
            val oldTrack = track
            val newTrack = runCatching { createAudioTrack(useMediaMode).apply { play() } }.getOrNull()
            if (newTrack != null) {
                track = newTrack
                runCatching { oldTrack?.pause() }
                runCatching { oldTrack?.flush() }
                runCatching { oldTrack?.release() }
            }
        }
        swappingRecord.set(true)
        try {
            val oldRec: AudioRecord?
            val oldAec: AcousticEchoCanceler?
            val oldNs: NoiseSuppressor?
            synchronized(recordLock) {
                oldRec = record
                oldAec = aec
                oldNs = ns
                record = null
                aec = null
                ns = null
            }
            runCatching { oldRec?.stop() }
            try { Thread.sleep(50L) } catch (_: InterruptedException) {}
            runCatching { oldAec?.release() }
            runCatching { oldNs?.release() }
            runCatching { oldRec?.release() }
            if (!closed.get() && !openAudioRecord(useMediaMode)) {
                SessionLog.error("Audio", "Failed to reopen microphone for $routeReason")
            }
        } finally {
            swappingRecord.set(false)
        }
    }

    private fun applyRoutingLocked(reason: String): AudioRoutePolicy.Decision? {
        val am = audioManager ?: return null
        val commDevices = am.availableCommunicationDevices
        val outputDevices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val decision = AudioRoutePolicy.choose(
            commDevices = commDevices.map {
                AudioRoutePolicy.Candidate(it.id, it.type, it.productName?.toString().orEmpty())
            },
            outputDevices = outputDevices.map {
                AudioRoutePolicy.Candidate(it.id, it.type, it.productName?.toString().orEmpty())
            },
            autoSpeakerphone = autoSpeakerphone
        )
        currentDecision = decision
        ensureAudioFocus(am, decision.usesMediaPlayback)

        if (decision.usesMediaPlayback) {
            requestedCommDeviceId = null
            runCatching { am.clearCommunicationDevice() }
            runCatching { am.mode = AudioManager.MODE_NORMAL }
            SessionLog.add("Audio", "Route [$reason]: ${decision.reason}")
            return decision
        }

        // Communication mode: MODE_IN_COMMUNICATION must be active before/while selecting BT SCO/BLE headset.
        runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
        val targetId = decision.commDeviceId
        if (targetId != null) {
            // Re-read availableCommunicationDevices after entering MODE_IN_COMMUNICATION in case BT appeared.
            val target = am.availableCommunicationDevices.firstOrNull { it.id == targetId }
                ?: am.availableCommunicationDevices.firstOrNull { it.type == decision.outputType }
            if (target != null) {
                requestedCommDeviceId = target.id
                val ok = runCatching { am.setCommunicationDevice(target) }.getOrDefault(false)
                if (ok) {
                    SessionLog.add("Audio", "Route [$reason]: setCommunicationDevice → ${decision.reason}")
                } else {
                    SessionLog.add("Audio", "Route [$reason]: setCommunicationDevice failed for ${decision.reason}; clearing & retrying")
                    runCatching { am.clearCommunicationDevice() }
                    if (retryCount < 3) {
                        retryCount++
                        scheduleRouteRefresh(450L)
                    }
                }
            }
        } else {
            requestedCommDeviceId = null
            runCatching { am.clearCommunicationDevice() }
            SessionLog.add("Audio", "Route [$reason]: ${decision.reason}")
        }
        return decision
    }

    private fun verifyActiveBluetoothRoute() {
        if (closed.get() || !started) return
        val am = audioManager ?: return
        val decision = currentDecision ?: return
        if (decision.usesMediaPlayback || !decision.isBluetoothTarget) return
        val reqId = requestedCommDeviceId ?: return
        val currentId = am.communicationDevice?.id
        if (currentId == reqId) {
            SessionLog.add("Audio", "Verified Bluetooth route active: ${decision.reason}")
            return
        }
        if (retryCount < 3) {
            retryCount++
            SessionLog.add("Audio", "BT route pending (active=$currentId, want=$reqId); retry $retryCount")
            synchronized(routeLock) {
                runCatching { am.clearCommunicationDevice() }
                applyRoutingLocked("bt-verify-retry-$retryCount")
            }
            mainHandler.removeCallbacks(verifyRunnable)
            mainHandler.postDelayed(verifyRunnable, 900L)
        }
    }

    private fun ensureAudioFocus(am: AudioManager, useMediaMode: Boolean) {
        if (focusRequest != null && focusUsesMedia == useMediaMode) return
        focusRequest?.let { runCatching { am.abandonAudioFocusRequest(it) } }
        val focusAttrs = AudioAttributes.Builder()
            .setUsage(if (useMediaMode) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(focusAttrs)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener {}
            .build()
        focusRequest = req
        focusUsesMedia = useMediaMode
        runCatching { am.requestAudioFocus(req) }
    }

    private fun restoreAudioRouting() {
        val am = audioManager ?: return
        mainHandler.removeCallbacks(refreshRunnable)
        mainHandler.removeCallbacks(verifyRunnable)
        unregisterRoutingCallbacks(am)
        runCatching { am.clearCommunicationDevice() }
        requestedCommDeviceId = null
        activeCommDeviceId = null
        runCatching { am.mode = previousMode }
        focusRequest?.let { runCatching { am.abandonAudioFocusRequest(it) } }
        focusRequest = null
        focusUsesMedia = null
    }

    fun setRecording(enabled: Boolean) {
        recordingEnabled.set(enabled)
    }

    fun playChunk(pcm24k: ByteArray) {
        if (closed.get() || pcm24k.isEmpty()) return
        if (!playbackQueue.offer(pcm24k)) {
            playbackQueue.poll()
            playbackQueue.offer(pcm24k)
        }
    }

    /** Clears queued output audio safely when the user barges in / interrupts Joy. */
    fun interruptPlayback() {
        interruptEpoch.incrementAndGet()
        playbackQueue.clear()
        synchronized(trackLock) {
            val t = track ?: return
            runCatching {
                t.pause()
                t.flush()
                t.play()
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        recordingEnabled.set(false)
        swappingRecord.set(false)
        interruptEpoch.incrementAndGet()
        playbackQueue.clear()
        mainHandler.removeCallbacks(refreshRunnable)
        mainHandler.removeCallbacks(verifyRunnable)
        val oldRec: AudioRecord?
        val oldAec: AcousticEchoCanceler?
        val oldNs: NoiseSuppressor?
        synchronized(recordLock) {
            oldRec = record
            oldAec = aec
            oldNs = ns
            record = null
            aec = null
            ns = null
        }
        runCatching { oldRec?.stop() }
        runCatching { recordThread?.interrupt() }
        runCatching { playThread?.interrupt() }
        synchronized(trackLock) {
            runCatching { track?.pause() }
            runCatching { track?.flush() }
            runCatching { track?.release() }
            track = null
        }
        runCatching { oldAec?.release() }
        runCatching { oldNs?.release() }
        runCatching { oldRec?.release() }
        restoreAudioRouting()
    }
}
