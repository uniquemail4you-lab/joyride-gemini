package inc.`fun`.joyride.skydive

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Bidirectional PCM audio for Gemini Live API: 16kHz mono mic input, 24kHz mono speaker output. */
internal class GeminiAudio(
    private val onMicChunk: (ByteArray) -> Unit,
    private val onError: (String) -> Unit
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val recordingEnabled = AtomicBoolean(false)
    private val playbackQueue = LinkedBlockingQueue<ByteArray>(256)

    private var record: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var track: AudioTrack? = null
    private var recordThread: Thread? = null
    private var playThread: Thread? = null

    @Volatile private var started = false

    @SuppressLint("MissingPermission")
    fun start() {
        if (started || closed.get()) return
        started = true
        try {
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
                        playbackQueue.poll(150, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        break
                    } ?: continue
                    if (closed.get()) break
                    try {
                        val t = track ?: break
                        var offset = 0
                        while (offset < chunk.size && !closed.get()) {
                            val written = t.write(chunk, offset, chunk.size - offset, AudioTrack.WRITE_BLOCKING)
                            if (written <= 0) break
                            offset += written
                        }
                    } catch (_: Exception) {
                        break
                    }
                }
            }, "Joyride-AudioPlay").apply { start() }

            val chunkBytes = (GeminiProtocol.INPUT_AUDIO_RATE / 10) * 2 // 100ms @ 16kHz 16-bit mono = 3200 bytes
            val minIn = AudioRecord.getMinBufferSize(
                GeminiProtocol.INPUT_AUDIO_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(chunkBytes * 2)
            val audioRecord = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                GeminiProtocol.INPUT_AUDIO_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minIn * 2
            )
            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                audioRecord.release()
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
                        onMicChunk(copy)
                    } else if (read < 0) {
                        if (!closed.get()) onError("Microphone read failed")
                        break
                    }
                }
            }, "Joyride-AudioRec").apply { start() }
        } catch (e: Exception) {
            Log.w("Joyride", "Audio setup failed: ${e.javaClass.simpleName}")
            onError("Could not start audio")
        }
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

    /** Clears queued output audio immediately when the user barges in / interrupts Joy. */
    fun interruptPlayback() {
        playbackQueue.clear()
        val t = track ?: return
        runCatching {
            t.pause()
            t.flush()
            t.play()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        recordingEnabled.set(false)
        playbackQueue.clear()
        runCatching { record?.stop() }
        runCatching { recordThread?.interrupt() }
        runCatching { playThread?.interrupt() }
        runCatching { aec?.release() }
        runCatching { ns?.release() }
        runCatching { record?.release() }
        runCatching { track?.pause() }
        runCatching { track?.flush() }
        runCatching { track?.release() }
        record = null
        track = null
        aec = null
        ns = null
    }
}
