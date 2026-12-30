package inc.`fun`.joyride.skydive

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/** Captures the Android screen as throttled JPEG frames for Gemini Live API. */
internal class GeminiScreenCapture(
    private val context: Context,
    private val projectionData: Intent,
    private val initialSize: Pair<Int, Int>,
    private val frameIntervalMs: Long = JoyrideTiming.SCREEN_FRAME_INTERVAL_MS,
    private val jpegQuality: Int = 75,
    private val onFrame: (jpeg: ByteArray, width: Int, height: Int, stampMs: Long) -> Unit,
    private val onStop: () -> Unit,
    private val onResized: () -> Unit,
    private val onError: (String) -> Unit
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("Joyride-Screen").apply { start() }
    private val handler = Handler(thread.looper)
    private val closed = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var currentSize = initialSize
    private var lastFrameAtMs = 0L
    private var lastSentJpeg: ByteArray? = null

    private val freshTask = Runnable { captureLatest(force = true) }

    private val keepalive = object : Runnable {
        override fun run() {
            if (closed.get()) return
            if (!paused.get()) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastFrameAtMs >= frameIntervalMs * 2) {
                    captureLatest(force = true)
                }
            }
            handler.postDelayed(this, frameIntervalMs)
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (!closed.get()) main.post(onStop)
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (!closed.get()) main.post(onResized)
        }
    }

    fun start() {
        handler.post {
            if (closed.get()) return@post
            try {
                val manager = context.getSystemService(MediaProjectionManager::class.java)
                    ?: error("MediaProjectionManager unavailable")
                val mp = manager.getMediaProjection(android.app.Activity.RESULT_OK, projectionData)
                    ?: error("MediaProjection unavailable")
                projection = mp
                mp.registerCallback(projectionCallback, handler)
                val (w, h) = currentSize
                val dpi = context.resources.displayMetrics.densityDpi
                val imageReader = createReader(w, h)
                reader = imageReader
                virtualDisplay = mp.createVirtualDisplay(
                    "Joyride-Gemini",
                    w,
                    h,
                    dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    imageReader.surface,
                    null,
                    handler
                )
                SessionLog.add("Screen", "Capture started ${w}x$h q=$jpegQuality interval=${frameIntervalMs}ms")
                handler.postDelayed(keepalive, frameIntervalMs)
                // Send an early frame shortly after start so Joy sees the home screen right away.
                requestFreshFrame(650L)
            } catch (e: Exception) {
                Log.w("Joyride", "Screen capture start failed: ${e.javaClass.simpleName}")
                SessionLog.error("Screen", "Start failed: ${e.message ?: e.javaClass.simpleName}")
                main.post { if (!closed.get()) onError("Screen capture failed: ${e.message ?: e.javaClass.simpleName}") }
            }
        }
    }

    fun setPaused(value: Boolean) {
        paused.set(value)
        if (!value) requestFreshFrame(120L)
    }

    fun resize(next: Pair<Int, Int>) {
        if (closed.get()) return
        handler.post {
            if (closed.get() || next == currentSize) return@post
            try {
                currentSize = next
                val old = reader
                val fresh = createReader(next.first, next.second)
                reader = fresh
                val dpi = context.resources.displayMetrics.densityDpi
                virtualDisplay?.resize(next.first, next.second, dpi)
                virtualDisplay?.surface = fresh.surface
                old?.close()
                lastFrameAtMs = 0L
                lastSentJpeg = null
                requestFreshFrame(250L)
            } catch (e: Exception) {
                Log.w("Joyride", "Screen resize failed: ${e.javaClass.simpleName}")
                SessionLog.error("Screen", "Resize failed: ${e.message ?: e.javaClass.simpleName}")
                main.post { if (!closed.get()) onError("Screen resize failed") }
            }
        }
    }

    /** Schedules an extra frame shortly after a device action so Gemini sees the result quickly. */
    fun requestFreshFrame(delayMs: Long = JoyrideTiming.POST_ACTION_FRAME_DELAY_MS) {
        if (closed.get() || paused.get()) return
        handler.removeCallbacks(freshTask)
        handler.postDelayed(freshTask, delayMs)
    }

    private fun createReader(w: Int, h: Int): ImageReader =
        ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2).apply {
            setOnImageAvailableListener({ r ->
                if (closed.get()) return@setOnImageAvailableListener
                if (paused.get()) {
                    runCatching { r.acquireLatestImage()?.close() }
                    return@setOnImageAvailableListener
                }
                val now = SystemClock.elapsedRealtime()
                if (now - lastFrameAtMs < frameIntervalMs) {
                    runCatching { r.acquireLatestImage()?.close() }
                    return@setOnImageAvailableListener
                }
                captureFromReader(r, now)
            }, handler)
        }

    private fun captureLatest(force: Boolean) {
        if (closed.get() || paused.get()) return
        val r = reader ?: return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastFrameAtMs < frameIntervalMs) return
        if (!captureFromReader(r, now) && force) {
            val cached = lastSentJpeg
            if (cached != null) {
                lastFrameAtMs = now
                onFrame(cached, currentSize.first, currentSize.second, now)
            }
        }
    }

    private fun captureFromReader(r: ImageReader, now: Long): Boolean {
        val image = try {
            r.acquireLatestImage()
        } catch (_: IllegalStateException) {
            return false
        } ?: return false
        return try {
            val jpeg = encodeJpeg(image)
            lastFrameAtMs = now
            lastSentJpeg = jpeg
            onFrame(jpeg, image.width, image.height, now)
            true
        } catch (e: Exception) {
            Log.w("Joyride", "JPEG encode failed: ${e.javaClass.simpleName}")
            false
        } finally {
            image.close()
        }
    }

    private fun encodeJpeg(image: Image): ByteArray {
        val plane = image.planes[0]
        val buffer = plane.buffer
        buffer.rewind()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val paddedWidth = image.width + (if (pixelStride > 0) rowPadding / pixelStride else 0)
        val raw = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        raw.copyPixelsFromBuffer(buffer)
        val bitmap = if (paddedWidth != image.width) {
            Bitmap.createBitmap(raw, 0, 0, image.width, image.height).also { raw.recycle() }
        } else {
            raw
        }
        return try {
            ByteArrayOutputStream(32 * 1024).also { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
            }.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        handler.post {
            handler.removeCallbacksAndMessages(null)
            runCatching { virtualDisplay?.release() }
            runCatching { reader?.close() }
            runCatching {
                projection?.unregisterCallback(projectionCallback)
                projection?.stop()
            }
            virtualDisplay = null
            reader = null
            projection = null
            lastSentJpeg = null
            thread.quitSafely()
        }
    }
}
