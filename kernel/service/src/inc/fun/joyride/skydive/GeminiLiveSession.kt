package inc.`fun`.joyride.skydive

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import inc.`fun`.joyride.GeminiAuth
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Connects Android screen capture, microphone audio, and Accessibility actions to Gemini Live API. */
internal class GeminiLiveSession(
    private val owner: SkydiveForeground,
    private val projectionData: Intent,
    private val initialSize: Pair<Int, Int>
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val auth = GeminiAuth(owner)
    private val closed = AtomicBoolean(false)
    private val live = AtomicBoolean(false)
    private val socketRef = AtomicReference<WebSocket?>(null)
    private val cancelledIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val frameW = AtomicInteger(initialSize.first)
    private val frameH = AtomicInteger(initialSize.second)

    private var audio: GeminiAudio? = null
    private var capture: GeminiScreenCapture? = null

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // WebSocket stays open indefinitely while active.
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    fun start() {
        val apiKey = try {
            auth.apiKey()
        } catch (_: Exception) {
            finish("Invalid Gemini API key", denied = true)
            return
        }
        val model = auth.model
        val voice = auth.voice
        Log.i("Joyride", "Connecting to Gemini Live model=$model voice=$voice")
        val request = Request.Builder()
            .url(GeminiProtocol.webSocketUrl(apiKey))
            .header("User-Agent", "Joyride-Gemini-Android/1")
            .build()
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (closed.get()) {
                    webSocket.close(1000, "Closed")
                    return
                }
                val setup = GeminiProtocol.setupMessage(model, voice)
                if (!webSocket.send(setup)) {
                    finish("Failed to configure Gemini session")
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerText(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                handleServerText(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (closed.get()) return
                when (code) {
                    1000 -> finish(null)
                    1008 -> finish(
                        if (reason.contains("API key", ignoreCase = true) ||
                            reason.contains("permission", ignoreCase = true) ||
                            reason.contains("not found", ignoreCase = true)
                        ) "Gemini API key or model rejected"
                        else "Gemini session closed (policy/idle)",
                        denied = reason.contains("API key", ignoreCase = true)
                    )
                    1011 -> finish("Gemini service error. Try again.")
                    else -> finish("Connection closed ($code)")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (closed.get()) return
                val status = response?.code
                Log.w("Joyride", "Gemini WS failure status=$status type=${t.javaClass.simpleName}")
                when (status) {
                    400, 401, 403 -> finish("Invalid Gemini API key (HTTP $status)", denied = true)
                    429 -> finish("Gemini rate limit reached")
                    else -> finish("Couldn't connect to Gemini Live")
                }
            }
        })
        socketRef.set(ws)
    }

    private fun handleServerText(raw: String) {
        if (closed.get()) return
        val events = try {
            GeminiProtocol.parseServerMessage(raw)
        } catch (e: Exception) {
            Log.w("Joyride", "Failed to parse Gemini message: ${e.javaClass.simpleName}")
            return
        }
        for (event in events) {
            when (event) {
                is GeminiProtocol.ServerEvent.SetupComplete -> onSetupComplete()
                is GeminiProtocol.ServerEvent.AudioChunk -> audio?.playChunk(event.pcm24k)
                is GeminiProtocol.ServerEvent.Interrupted -> audio?.interruptPlayback()
                is GeminiProtocol.ServerEvent.ToolCalls -> executeToolCalls(event.calls)
                is GeminiProtocol.ServerEvent.ToolCallCancellation -> cancelledIds.addAll(event.ids)
                is GeminiProtocol.ServerEvent.GoAway -> Log.i("Joyride", "Gemini GoAway timeLeft=${event.timeLeft}")
                is GeminiProtocol.ServerEvent.OutputTranscript -> Unit
                is GeminiProtocol.ServerEvent.InputTranscript -> Unit
                is GeminiProtocol.ServerEvent.TurnComplete -> Unit
            }
        }
    }

    private fun onSetupComplete() {
        if (closed.get() || !live.compareAndSet(false, true)) return
        val audioPipe = GeminiAudio(
            onMicChunk = { pcm ->
                if (!closed.get() && live.get() && owner.muted == false) {
                    sendJson(GeminiProtocol.audioChunkMessage(pcm))
                }
            },
            onError = { reason -> finish(reason) }
        )
        audio = audioPipe
        audioPipe.start()

        val screenPipe = GeminiScreenCapture(
            context = owner,
            projectionData = projectionData,
            initialSize = initialSize,
            onFrame = { jpeg, w, h, stampMs ->
                if (closed.get() || !live.get()) return@GeminiScreenCapture
                frameW.set(w)
                frameH.set(h)
                main.post {
                    if (!closed.get() && live.get() && owner.frame(owner.generation, stampMs, w, h)) {
                        sendJson(GeminiProtocol.videoFrameMessage(jpeg))
                    }
                }
            },
            onStop = { finish(null) },
            onResized = { main.post { if (!closed.get()) owner.observe() } },
            onError = { reason -> finish(reason) }
        )
        capture = screenPipe
        screenPipe.start()

        // Greet promptly and avoid the 120s post-setup inactivity timeout.
        sendJson(
            GeminiProtocol.textMessage(
                "Session connected. Say a quick hello as Joy in one short sentence and ask how you can help."
            )
        )
        main.post { if (!closed.get() && live.get()) owner.connected(voice = true) }
    }

    private fun executeToolCalls(calls: List<GeminiProtocol.FunctionCall>) {
        main.post {
            if (closed.get()) return@post
            val responses = mutableListOf<GeminiProtocol.FunctionResult>()
            var remaining = calls.size
            fun reply(id: String, name: String, ok: Boolean, detail: String? = null) {
                val payload = JSONObject().put("status", if (ok) "ok" else "failed")
                if (detail != null) payload.put("message", detail)
                synchronized(responses) {
                    responses.add(GeminiProtocol.FunctionResult(id, name, payload))
                    remaining--
                    if (remaining == 0 && !closed.get()) {
                        sendJson(GeminiProtocol.toolResponseMessage(responses.toList()))
                        capture?.requestFreshFrame()
                    }
                }
            }

            for (call in calls) {
                if (cancelledIds.remove(call.id)) {
                    reply(call.id, call.name, false, "Cancelled")
                    continue
                }
                if (call.name == "stop_session") {
                    reply(call.id, call.name, true, "Stopping session")
                    finish(null)
                    return@post
                }
                dispatchTool(call) { ok, detail ->
                    reply(call.id, call.name, ok, detail)
                }
            }
        }
    }

    private fun dispatchTool(call: GeminiProtocol.FunctionCall, done: (Boolean, String?) -> Unit) {
        val w = frameW.get().coerceAtLeast(1)
        val h = frameH.get().coerceAtLeast(1)
        val args = call.args
        val gen = owner.generation
        when (call.name) {
            "tap" -> {
                val x = GeminiProtocol.normToPixel(args.optDouble("x", 500.0), w)
                val y = GeminiProtocol.normToPixel(args.optDouble("y", 500.0), h)
                val longPress = args.optBoolean("long_press", false)
                val params = JSONObject()
                    .put("input_window", gen)
                    .put("x", x)
                    .put("y", y)
                    .put("mouse_button", if (longPress) "right" else "left")
                owner.dispatch("click", params) { ok ->
                    done(ok, if (ok) null else "Tap could not be dispatched on the current window")
                }
            }
            "swipe" -> {
                val fx = GeminiProtocol.normToPixel(args.optDouble("from_x", 500.0), w)
                val fy = GeminiProtocol.normToPixel(args.optDouble("from_y", 700.0), h)
                val tx = GeminiProtocol.normToPixel(args.optDouble("to_x", 500.0), w)
                val ty = GeminiProtocol.normToPixel(args.optDouble("to_y", 300.0), h)
                val params = JSONObject()
                    .put("input_window", gen)
                    .put("from_x", fx)
                    .put("from_y", fy)
                    .put("to_x", tx)
                    .put("to_y", ty)
                owner.dispatch("drag", params) { ok ->
                    done(ok, if (ok) null else "Swipe could not be dispatched")
                }
            }
            "scroll" -> {
                val direction = args.optString("direction", "down")
                val amount = args.optString("amount", "medium")
                val coords = GeminiProtocol.scrollSwipe(direction, amount)
                val params = JSONObject()
                    .put("input_window", gen)
                    .put("from_x", GeminiProtocol.normToPixel(coords[0].toDouble(), w))
                    .put("from_y", GeminiProtocol.normToPixel(coords[1].toDouble(), h))
                    .put("to_x", GeminiProtocol.normToPixel(coords[2].toDouble(), w))
                    .put("to_y", GeminiProtocol.normToPixel(coords[3].toDouble(), h))
                owner.dispatch("drag", params) { ok ->
                    done(ok, if (ok) null else "Scroll could not be dispatched")
                }
            }
            "type_text" -> {
                val text = args.optString("text")
                if (text.isEmpty()) {
                    done(false, "Text cannot be empty")
                    return
                }
                val params = JSONObject().put("input_window", gen).put("text", text)
                owner.dispatch("type_text", params) { ok ->
                    done(ok, if (ok) null else "No editable non-password field is focused")
                }
            }
            "press_key" -> {
                val key = args.optString("key")
                if (key.isEmpty()) {
                    done(false, "Key name required")
                    return
                }
                val params = JSONObject().put("input_window", gen).put("key", key)
                owner.dispatch("press_key", params) { ok ->
                    done(ok, if (ok) null else "Key action was not accepted")
                }
            }
            "show_label" -> {
                val text = args.optString("text").trim()
                if (text.isEmpty()) {
                    done(false, "Label text required")
                    return
                }
                val params = JSONObject().put("input_window", gen).put("text", text)
                owner.dispatch("skydive_label", params) { ok ->
                    done(ok, null)
                }
            }
            "draw_annotation" -> {
                val pts = args.optJSONArray("points")
                if (pts == null || pts.length() == 0) {
                    done(false, "At least one [x, y] point is required")
                    return
                }
                val xy = JSONArray()
                for (i in 0 until pts.length()) {
                    val pair = pts.optJSONArray(i) ?: continue
                    if (pair.length() < 2) continue
                    xy.put(GeminiProtocol.normToPixel(pair.optDouble(0, 500.0), w))
                    xy.put(GeminiProtocol.normToPixel(pair.optDouble(1, 500.0), h))
                }
                if (xy.length() < 2) {
                    done(false, "Invalid coordinate pairs")
                    return
                }
                val text = args.optString("text").trim()
                val color = args.optString("color", if (text.isEmpty()) "blue" else "white")
                val params = JSONObject()
                    .put("input_window", gen)
                    .put("xy", xy)
                    .put("size", if (text.isEmpty()) 6.0 else 22.0)
                    .put("color", color)
                if (text.isNotEmpty()) params.put("text", text)
                owner.dispatch("skydive_ink", params) { ok ->
                    done(ok, if (ok) null else "Could not draw annotation")
                }
            }
            "clear_annotations" -> {
                val params = JSONObject().put("input_window", gen).put("clear", true)
                owner.dispatch("skydive_ink", params) { ok ->
                    done(ok, null)
                }
            }
            else -> done(false, "Unknown tool: ${call.name}")
        }
    }

    private fun sendJson(json: String): Boolean {
        if (closed.get()) return false
        return runCatching { socketRef.get()?.send(json) == true }.getOrDefault(false)
    }

    fun setRecording(enabled: Boolean, applied: () -> Unit) {
        if (closed.get()) return
        audio?.setRecording(enabled)
        main.post { if (!closed.get()) applied() }
    }

    fun resize(next: Pair<Int, Int>) {
        if (closed.get()) return
        frameW.set(next.first)
        frameH.set(next.second)
        capture?.resize(next)
    }

    fun interrupt() {
        // User touched screen: stop queued output audio immediately and refresh view shortly.
        audio?.interruptPlayback()
        capture?.requestFreshFrame(600L)
    }

    private fun finish(reason: String?, denied: Boolean = false) {
        main.post {
            if (!closed.get()) owner.end(reason, accessDenied = denied)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        live.set(false)
        capture?.close()
        capture = null
        audio?.close()
        audio = null
        runCatching { socketRef.getAndSet(null)?.close(1000, "Session ended") }
        runCatching { client.dispatcher.executorService.shutdown() }
    }
}
