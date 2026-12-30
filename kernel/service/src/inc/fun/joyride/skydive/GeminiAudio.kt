package inc.`fun`.joyride.skydive

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Bidirectional PCM audio for Gemini Live API: 16kHz mono mic input, 24kHz mono speaker output. */
internal class GeminiAudio(
    private val context: Context,
    private val autoSpeakerphone: Boolean,
    private val onMicChunk: (ByteArray) -> Unit,
    private val onSpectrum: (DoubleArray, Boolean) -> Unit,
    private val onError: (String) -> Unit
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val recordingEnabled = AtomicBoolean(false)
    private val playbackQueue = LinkedBlockingQueue<ByteArray>(256)
    private val interruptEpoch = AtomicInteger(0)
    private val trackLock = Any()

    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var previousMode: Int = AudioManager.MODE_NORMAL
    private var previousSpeakerOn: Boolean = false
    private var focusRequest: AudioFocusRequest? = null
    private var routedDevice: AudioDeviceInfo? = null

    private var record: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var track: AudioTrack? = null
    private var recordThread: Thread? = null
    private var playThread: Thread? = null

    private val micMeter = VoiceSpectrum(GeminiProtocol.INPUT_AUDIO_RATE)
    private val outMeter = VoiceSpectrum(GeminiProtocol.OUTPUT_AUDIO_RATE)

    @Volatile private var started = false
    @Volatile private var lastOutEmitMs = 0L
    @Volatile private var lastMicEmitMs = 0L

    @SuppressLint("MissingPermission")
    fun start() {
        if (started || closed.get()) return
        started = true
        try {
            configureAudioRouting()

            val minOut = AudioTrack.getMinBufferSize(
                GeminiProtocol.OUTPUT_AUDIO_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(GeminiProtocol.OUTPUT_AUDIO_RATE / 5) // >= ~100ms
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val outFormat = AudioFormat.Builder()
                .setSampleRate(GeminiProtocol.OUTPUT_AUDIO_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val audioTrack = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(outFormat)
                .setBufferSizeInBytes(minOut * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            audioTrack.play()
            track = audioTrack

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

            val chunkBytes = (GeminiProtocol.INPUT_AUDIO_RATE / 10) * 2 // 100ms @ 16kHz 16-bit mono = 3200 bytes
            val minIn = AudioRecord.getMinBufferSize(
                GeminiProtocol.INPUT_AUDIO_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(chunkBytes * 2)
            val audioRecord = createAudioRecord(minIn * 2)
            if (audioRecord == null) {
                onError("Could not initialize microphone")
                return
            }
            record = audioRecord
            val sessionId = audioRecord.audioSessionId
            if (AcousticEchoCanceler.isAvailable()) {
                aec = runCatching { AcousticEchoCanceler.create(sessionId)?.apply { enabled = true } }.getOrNull()
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = runCatching { NoiseSuppressor.create(sessionId)?.apply { enabled = true } }.getOrNull()
            }
            audioRecord.startRecording()
            SessionLog.add("Audio", "Started 16k→24k PCM (AEC=${aec != null}, NS=${ns != null}, speaker=$autoSpeakerphone)")

            recordThread = Thread({
                val buffer = ByteArray(chunkBytes)
                while (!closed.get()) {
                    val rec = record ?: break
                    val read = try {
                        rec.read(buffer, 0, buffer.size)
                    } catch (_: Exception) {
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

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(bufferSize: Int): AudioRecord? {
        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC
        )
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

    private fun configureAudioRouting() {
        val am = audioManager ?: return
        previousMode = am.mode
        @Suppress("DEPRECATION")
        previousSpeakerOn = am.isSpeakerphoneOn
        val focusAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(focusAttrs)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener {}
            .build()
        focusRequest = req
        runCatching { am.requestAudioFocus(req) }
        runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }

        if (autoSpeakerphone && !hasExternalHeadset(am)) {
            if (Build.VERSION.SDK_INT >= 31) {
                val speaker = am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                }
                if (speaker != null && runCatching { am.setCommunicationDevice(speaker) }.getOrDefault(false)) {
                    routedDevice = speaker
                }
            } else {
                @Suppress("DEPRECATION")
                runCatching { am.isSpeakerphoneOn = true }
            }
        }
    }

    private fun hasExternalHeadset(am: AudioManager): Boolean {
        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.any {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                (Build.VERSION.SDK_INT >= 31 && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
        }
    }

    private fun restoreAudioRouting() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= 31 && routedDevice != null) {
            runCatching { am.clearCommunicationDevice() }
            routedDevice = null
        } else {
            @Suppress("DEPRECATION")
            runCatching { am.isSpeakerphoneOn = previousSpeakerOn }
        }
        runCatching { am.mode = previousMode }
        focusRequest?.let { runCatching { am.abandonAudioFocusRequest(it) } }
        focusRequest = null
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
        interruptEpoch.incrementAndGet()
        playbackQueue.clear()
        runCatching { record?.stop() }
        runCatching { recordThread?.interrupt() }
        runCatching { playThread?.interrupt() }
        synchronized(trackLock) {
            runCatching { track?.pause() }
            runCatching { track?.flush() }
            runCatching { track?.release() }
            track = null
        }
        runCatching { aec?.release() }
        runCatching { ns?.release() }
        runCatching { record?.release() }
        record = null
        aec = null
        ns = null
        restoreAudioRouting()
    }
}
