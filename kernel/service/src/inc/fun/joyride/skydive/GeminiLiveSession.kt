package inc.`fun`.joyride.skydive

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Rect
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import inc.`fun`.joyride.GeminiAuth
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Connects Android screen capture, PCM audio, and Accessibility tools to Gemini Live API with auto-reconnect. */
internal class GeminiLiveSession(
    private val owner: SkydiveForeground,
    private val projectionData: Intent,
    private val initialSize: Pair<Int, Int>,
    private val onTranscript: (String) -> Unit,
    private val onSpectrum: (DoubleArray, Boolean) -> Unit,
    private val onStatus: (String) -> Unit
) : AutoCloseable {
    companion object {
        private const val MAX_WS_QUEUE_BYTES = 1_500_000L // Prevent OkHttp 16MB queue blowout on slow networks.
        private const val MAX_RECONNECT_ATTEMPTS = 4
        private const val MAX_SCREEN_NODES = 75
    }

    private val main = Handler(Looper.getMainLooper())
    private val auth = GeminiAuth(owner)
    private val closed = AtomicBoolean(false)
    private val live = AtomicBoolean(false)
    private val mediaStarted = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val reconnecting = AtomicBoolean(false)
    private val socketRef = AtomicReference<WebSocket?>(null)
    private val cancelledIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val frameW = AtomicInteger(initialSize.first)
    private val frameH = AtomicInteger(initialSize.second)
    private val reconnectAttempt = AtomicInteger(0)

    @Volatile private var resumptionHandle: String? = null
    @Volatile private var apiKeyCached: String = ""
    @Volatile private var modelCached: String = GeminiAuth.DEFAULT_MODEL
    @Volatile private var voiceCached: String = GeminiAuth.DEFAULT_VOICE
    @Volatile private var searchCached: Boolean = true
    @Volatile private var instructionCached: String = GeminiProtocol.BASE_SYSTEM_INSTRUCTION
    @Volatile private var transcriptBuffer = StringBuilder()

    private var audio: GeminiAudio? = null
    private var capture: GeminiScreenCapture? = null

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    fun start() {
        SessionLog.reset()
        apiKeyCached = try {
            auth.apiKey()
        } catch (e: Exception) {
            val msg = e.message ?: "Invalid Gemini API key"
            SessionLog.error("Auth", msg)
            finish(msg, denied = true)
            return
        }
        modelCached = auth.model
        voiceCached = auth.voice
        searchCached = auth.googleSearchEnabled
        instructionCached = GeminiProtocol.buildSystemInstruction(auth.language.instruction)
        SessionLog.add("Session", "Starting model=$modelCached voice=$voiceCached search=$searchCached lang=${auth.language.name}")
        connectSocket(isReconnect = false)
    }

    private fun connectSocket(isReconnect: Boolean) {
        if (closed.get()) return
        val label = if (isReconnect) "Reconnecting…" else "Connecting…"
        main.post { if (!closed.get()) onStatus(label) }
        val request = Request.Builder()
            .url(GeminiProtocol.webSocketUrl(apiKeyCached))
            .header("User-Agent", "Joyride-Gemini-Android/2")
            .build()
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (closed.get()) {
                    webSocket.close(1000, "Closed")
                    return
                }
                SessionLog.add("WS", if (isReconnect) "Reconnected (handle=${resumptionHandle != null})" else "Connected HTTP ${response.code}")
                val setup = GeminiProtocol.setupMessage(
                    model = modelCached,
                    voiceName = voiceCached,
                    systemInstruction = instructionCached,
                    enableGoogleSearch = searchCached,
                    resumptionHandle = if (isReconnect) resumptionHandle else null
                )
                if (!webSocket.send(setup)) {
                    scheduleReconnectOrFail("Failed to configure Gemini session", denied = false)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket === socketRef.get()) handleServerText(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                if (webSocket === socketRef.get()) handleServerText(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (closed.get() || webSocket !== socketRef.get()) return
                val detail = reason.ifBlank { "code $code" }
                SessionLog.add("WS", "Closed code=$code reason=$detail")
                when (code) {
                    1000 -> finish(null)
                    1007 -> {
                        val msg = "Gemini rejected setup (1007): $detail"
                        SessionLog.error("WS", msg)
                        finish(msg, denied = false)
                    }
                    1008 -> {
                        val isAuth = reason.contains("API key", ignoreCase = true) ||
                            reason.contains("permission", ignoreCase = true) ||
                            reason.contains("not found", ignoreCase = true) ||
                            reason.contains("unregistered", ignoreCase = true)
                        if (isAuth) {
                            val msg = "Gemini rejected key/model: $detail"
                            SessionLog.error("WS", msg)
                            finish(msg, denied = true)
                        } else {
                            // e.g. inactivity / server reset -> try auto-reconnect cleanly.
                            scheduleReconnectOrFail("Gemini closed session: $detail", denied = false)
                        }
                    }
                    1001, 1006, 1011, 1012, 1013 ->
                        scheduleReconnectOrFail("Gemini connection interrupted ($detail)", denied = false)
                    else -> finish("Connection closed ($detail)")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (closed.get() || webSocket !== socketRef.get()) return
                val status = response?.code
                val msg = t.message ?: t.javaClass.simpleName
                Log.w("Joyride", "Gemini WS failure status=$status type=${t.javaClass.simpleName}")
                SessionLog.error("WS", "Failure HTTP=$status $msg")
                when (status) {
                    400, 401, 403 -> finish("Invalid Gemini API key (HTTP $status): $msg", denied = true)
                    429 -> finish("Gemini rate limit reached (HTTP 429). Try again shortly.")
                    else -> {
                        if (live.get()) scheduleReconnectOrFail("Couldn't reach Gemini Live ($msg)", denied = false)
                        else finish("Couldn't connect to Gemini Live ($msg)")
                    }
                }
            }
        })
        socketRef.set(ws)
    }

    private fun scheduleReconnectOrFail(reason: String, denied: Boolean) {
        if (closed.get()) return
        if (denied || !mediaStarted.get()) {
            finish(reason, denied = denied)
            return
        }
        val attempt = reconnectAttempt.incrementAndGet()
        if (attempt > MAX_RECONNECT_ATTEMPTS) {
            SessionLog.error("WS", "Max reconnect attempts reached")
            finish(reason, denied = false)
            return
        }
        if (!reconnecting.compareAndSet(false, true)) return
        live.set(false)
        SessionLog.reconnects = attempt
        val delayMs = (1000L * attempt).coerceAtMost(4000L)
        SessionLog.add("WS", "Scheduling reconnect #$attempt in ${delayMs}ms")
        main.post { if (!closed.get()) onStatus("Reconnecting ($attempt)…") }
        runCatching { socketRef.getAndSet(null)?.close(1000, "Reconnecting") }
        main.postDelayed({
            reconnecting.set(false)
            if (!closed.get()) connectSocket(isReconnect = true)
        }, delayMs)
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
                is GeminiProtocol.ServerEvent.Interrupted -> {
                    audio?.interruptPlayback()
                    transcriptBuffer.setLength(0)
                }
                is GeminiProtocol.ServerEvent.OutputTranscript -> {
                    transcriptBuffer.append(event.text)
                    val current = transcriptBuffer.toString().trim()
                    if (current.length > 140) {
                        transcriptBuffer.delete(0, transcriptBuffer.length - 100)
                    }
                    main.post { if (!closed.get()) onTranscript(current.takeLast(80)) }
                }
                is GeminiProtocol.ServerEvent.TurnComplete -> {
                    transcriptBuffer.setLength(0)
                    main.post { if (!closed.get()) onStatus(if (paused.get()) "Paused" else "Listening") }
                }
                is GeminiProtocol.ServerEvent.ToolCalls -> executeToolCalls(event.calls)
                is GeminiProtocol.ServerEvent.ToolCallCancellation -> cancelledIds.addAll(event.ids)
                is GeminiProtocol.ServerEvent.SessionResumption -> {
                    if (event.resumable && event.handle != null) {
                        resumptionHandle = event.handle
                    }
                }
                is GeminiProtocol.ServerEvent.GoAway -> {
                    SessionLog.add("WS", "GoAway received timeLeft=${event.timeLeft} — resuming")
                    scheduleReconnectOrFail("Gemini session refreshing", denied = false)
                }
                is GeminiProtocol.ServerEvent.ServerError -> {
                    SessionLog.error("Gemini", event.message)
                    main.post { if (!closed.get()) onStatus(event.message.take(48)) }
                }
                is GeminiProtocol.ServerEvent.InputTranscript -> Unit
            }
        }
    }

    private fun onSetupComplete() {
        if (closed.get()) return
        reconnectAttempt.set(0)
        reconnecting.set(false)
        live.set(true)
        SessionLog.add("WS", "setupComplete received")

        if (mediaStarted.compareAndSet(false, true)) {
            val quality = auth.visionQuality
            val audioPipe = GeminiAudio(
                context = owner,
                autoSpeakerphone = auth.autoSpeakerphone,
                onMicChunk = { pcm ->
                    if (!closed.get() && live.get() && owner.muted == false) {
                        sendJson(GeminiProtocol.audioChunkMessage(pcm), droppable = true)
                    }
                },
                onSpectrum = { levels, speaking ->
                    if (!closed.get()) onSpectrum(levels, speaking)
                },
                onError = { reason -> finish(reason) }
            )
            audio = audioPipe
            audioPipe.start()

            val screenPipe = GeminiScreenCapture(
                context = owner,
                projectionData = projectionData,
                initialSize = initialSize,
                frameIntervalMs = quality.intervalMs,
                jpegQuality = quality.jpegQuality,
                onFrame = { jpeg, w, h, stampMs ->
                    // BUG FIX: Always stream JPEG frames on the background thread even if
                    // owner.generation is momentarily -1 (e.g. during app switches or Home launch).
                    if (closed.get() || !live.get() || paused.get()) return@GeminiScreenCapture
                    if (!owner.acceptCaptureFrame(stampMs, w, h)) return@GeminiScreenCapture
                    frameW.set(w)
                    frameH.set(h)
                    if (sendJson(GeminiProtocol.videoFrameMessage(jpeg), droppable = true)) {
                        SessionLog.framesSent++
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
                    "Session connected. Say a quick friendly hello as Joy in one short sentence and ask how you can help."
                )
            )
            main.post { if (!closed.get() && live.get()) owner.connected(voice = true) }
        } else {
            // Reconnected mid-session: refresh screen right away.
            capture?.requestFreshFrame(300L)
            main.post { if (!closed.get()) onStatus(if (paused.get()) "Paused" else "Listening") }
        }
    }

    private fun executeToolCalls(calls: List<GeminiProtocol.FunctionCall>) {
        main.post {
            if (closed.get()) return@post
            val responses = mutableListOf<GeminiProtocol.FunctionResult>()
            var remaining = calls.size
            fun reply(id: String, name: String, ok: Boolean, detail: String? = null, extra: JSONObject? = null) {
                val payload = extra ?: JSONObject()
                payload.put("status", if (ok) "ok" else "failed")
                payload.put("retryable", !ok)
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
                SessionLog.toolCalls++
                SessionLog.add("Tool", "${call.name}(${call.args.toString().take(120)})")
                if (cancelledIds.remove(call.id)) {
                    reply(call.id, call.name, false, "Cancelled")
                    continue
                }
                if (call.name == "stop_session") {
                    reply(call.id, call.name, true, "Stopping session")
                    finish(null)
                    return@post
                }
                dispatchTool(call) { ok, detail, extra ->
                    reply(call.id, call.name, ok, detail, extra)
                }
            }
        }
    }

    private fun dispatchTool(
        call: GeminiProtocol.FunctionCall,
        done: (Boolean, String?, JSONObject?) -> Unit
    ) {
        val w = frameW.get().coerceAtLeast(1)
        val h = frameH.get().coerceAtLeast(1)
        val args = call.args
        val gen = owner.generation
        when (call.name) {
            "open_app" -> {
                val query = args.optString("app_name").trim()
                val result = launchAppByName(query)
                done(result.first, result.second, null)
            }
            "open_url" -> {
                val url = args.optString("url").trim()
                val result = openUrl(url)
                done(result.first, result.second, null)
            }
            "read_screen_text" -> {
                val snapshot = readVisibleScreenElements()
                done(true, null, snapshot)
            }
            "get_device_status" -> {
                done(true, null, buildDeviceStatus())
            }
            "clipboard_copy" -> {
                val text = args.optString("text")
                if (text.isEmpty()) {
                    done(false, "Text cannot be empty", null)
                } else {
                    val cm = owner.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("Joyride", text))
                    done(cm != null, if (cm != null) "Copied to clipboard" else "Clipboard unavailable", null)
                }
            }
            "wait" -> {
                val ms = args.optLong("ms", 800L).coerceIn(100L, 5000L)
                main.postDelayed({
                    if (!closed.get()) done(true, "Waited ${ms}ms", null)
                }, ms)
            }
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
                    done(ok, if (ok) null else "Tap blocked or failed on current window. Try read_screen_text().", null)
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
                    done(ok, if (ok) null else "Swipe could not be dispatched", null)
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
                    done(ok, if (ok) null else "Scroll could not be dispatched", null)
                }
            }
            "type_text" -> {
                val text = args.optString("text")
                if (text.isEmpty()) {
                    done(false, "Text cannot be empty", null)
                    return
                }
                val submit = args.optBoolean("submit", false)
                val params = JSONObject()
                    .put("input_window", gen)
                    .put("text", text)
                    .put("submit", submit)
                owner.dispatch("type_text", params) { ok ->
                    done(ok, if (ok) null else "No editable non-password field is focused. Tap the input field first.", null)
                }
            }
            "press_key" -> {
                val key = args.optString("key").lowercase()
                if (key.isEmpty()) {
                    done(false, "Key name required", null)
                    return
                }
                if (key == "volume_up" || key == "volume_down") {
                    val am = owner.getSystemService(AudioManager::class.java)
                    val dir = if (key == "volume_up") AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                    am?.adjustVolume(dir, AudioManager.FLAG_SHOW_UI)
                    done(am != null, null, null)
                    return
                }
                val params = JSONObject().put("input_window", gen).put("key", key)
                owner.dispatch("press_key", params) { ok ->
                    done(ok, if (ok) null else "Key action was not accepted", null)
                }
            }
            "show_label" -> {
                val text = args.optString("text").trim()
                if (text.isEmpty()) {
                    done(false, "Label text required", null)
                    return
                }
                val params = JSONObject().put("input_window", gen).put("text", text)
                owner.dispatch("skydive_label", params) { ok ->
                    done(ok, null, null)
                }
            }
            "draw_annotation" -> {
                val pts = args.optJSONArray("points")
                if (pts == null || pts.length() == 0) {
                    done(false, "At least one [x, y] point is required", null)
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
                    done(false, "Invalid coordinate pairs", null)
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
                    done(ok, if (ok) null else "Could not draw annotation", null)
                }
            }
            "clear_annotations" -> {
                val params = JSONObject().put("input_window", gen).put("clear", true)
                owner.dispatch("skydive_ink", params) { ok ->
                    done(ok, null, null)
                }
            }
            else -> done(false, "Unknown tool: ${call.name}", null)
        }
    }

    private fun launchAppByName(query: String): Pair<Boolean, String> {
        if (query.isBlank()) return false to "App name cannot be empty"
        val pm = owner.packageManager
        val q = query.lowercase(Locale.ROOT)
        // Exact package match first.
        pm.getLaunchIntentForPackage(query)?.let { intent ->
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return runCatching { owner.startActivity(intent); true to "Opened $query" }
                .getOrElse { false to "Could not open $query" }
        }
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, PackageManager.MATCH_ALL)
        val scored = apps.mapNotNull { info ->
            val label = info.loadLabel(pm).toString()
            val pkg = info.activityInfo.packageName
            val lLow = label.lowercase(Locale.ROOT)
            val score = when {
                lLow == q || pkg.lowercase(Locale.ROOT) == q -> 3
                lLow.startsWith(q) -> 2
                lLow.contains(q) || pkg.lowercase(Locale.ROOT).contains(q) -> 1
                else -> 0
            }
            if (score > 0) Triple(score, label, pkg) else null
        }.sortedByDescending { it.first }
        val match = scored.firstOrNull() ?: return false to "No installed app matched '$query'"
        val intent = pm.getLaunchIntentForPackage(match.third) ?: return false to "Cannot launch ${match.second}"
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            owner.startActivity(intent)
            true to "Launched ${match.second}"
        }.getOrElse { false to "Failed to launch ${match.second}" }
    }

    private fun openUrl(url: String): Pair<Boolean, String> {
        if (url.isBlank() || (!url.startsWith("http://") && !url.startsWith("https://"))) {
            return false to "URL must start with https:// or http://"
        }
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            owner.startActivity(intent)
            true to "Opened $url"
        }.getOrElse { false to "Could not open URL" }
    }

    private fun readVisibleScreenElements(): JSONObject {
        val ax = SkydiveWindows.instance ?: return JSONObject().put("elements", JSONArray())
        val bounds = owner.screenBounds()
        val sw = bounds.width().coerceAtLeast(1)
        val sh = bounds.height().coerceAtLeast(1)
        val root = ax.windows.firstOrNull { it.isFocused }?.root
            ?: return JSONObject().put("elements", JSONArray()).put("note", "No active window tree")
        val elements = JSONArray()
        val rect = Rect()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty() && elements.length() < MAX_SCREEN_NODES) {
            val node = queue.removeFirst()
            if (!node.isVisibleToUser) continue
            // Never leak password text.
            val isSecret = node.isPassword || SkydiveEditor.sensitive(node.inputType)
            val text = if (isSecret) "[password field]" else (node.text?.toString()?.trim().orEmpty())
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val label = text.ifEmpty { desc }
            if (label.isNotEmpty() && (node.isClickable || node.isEditable || node.isScrollable || label.length <= 80)) {
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0 && rect.centerX() in 0..sw && rect.centerY() in 0..sh) {
                    val nx = (rect.centerX() * 1000.0 / sw).toInt().coerceIn(0, 1000)
                    val ny = (rect.centerY() * 1000.0 / sh).toInt().coerceIn(0, 1000)
                    elements.put(
                        JSONObject()
                            .put("text", label.take(80))
                            .put("x", nx)
                            .put("y", ny)
                            .put("clickable", node.isClickable)
                            .put("editable", node.isEditable)
                    )
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::addLast)
            }
        }
        return JSONObject()
            .put("app", root.packageName?.toString().orEmpty())
            .put("elements", elements)
    }

    private fun buildDeviceStatus(): JSONObject {
        val batteryIntent = owner.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val bounds = owner.screenBounds()
        val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        return JSONObject()
            .put("battery_percent", pct)
            .put("charging", charging)
            .put("foreground_app", SkydiveWindows.instance?.windows?.firstOrNull { it.isFocused }?.root?.packageName?.toString().orEmpty())
            .put("orientation", if (bounds.width() > bounds.height()) "landscape" else "portrait")
            .put("time", timeStr)
    }

    private fun sendJson(json: String, droppable: Boolean = false): Boolean {
        if (closed.get()) return false
        val ws = socketRef.get() ?: return false
        if (droppable && ws.queueSize() > MAX_WS_QUEUE_BYTES) return false
        return runCatching { ws.send(json) }.getOrDefault(false)
    }

    fun setRecording(enabled: Boolean, applied: () -> Unit) {
        if (closed.get()) return
        audio?.setRecording(enabled)
        if (!enabled && live.get()) {
            sendJson(GeminiProtocol.audioStreamEndMessage(), droppable = true)
        }
        main.post { if (!closed.get()) applied() }
    }

    fun setScreenPaused(value: Boolean) {
        paused.set(value)
        capture?.setPaused(value)
        main.post { if (!closed.get()) onStatus(if (value) "Paused" else "Listening") }
    }

    fun resize(next: Pair<Int, Int>) {
        if (closed.get()) return
        frameW.set(next.first)
        frameH.set(next.second)
        capture?.resize(next)
    }

    fun onWindowChanged() {
        // Refresh screen quickly when the active window changes without cutting off Joy's speech.
        capture?.requestFreshFrame(500L)
    }

    fun onUserTouch() {
        // Refresh screen after the user interacts physically with the screen.
        capture?.requestFreshFrame(600L)
    }

    fun interrupt() = onWindowChanged()

    private fun finish(reason: String?, denied: Boolean = false) {
        main.post {
            if (!closed.get()) owner.end(reason, accessDenied = denied)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        live.set(false)
        main.removeCallbacksAndMessages(null)
        capture?.close()
        capture = null
        audio?.close()
        audio = null
        runCatching { socketRef.getAndSet(null)?.close(1000, "Session ended") }
        runCatching { client.dispatcher.executorService.shutdown() }
    }
}
