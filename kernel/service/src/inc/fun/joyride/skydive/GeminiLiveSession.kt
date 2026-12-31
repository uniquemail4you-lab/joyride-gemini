package inc.`fun`.joyride.skydive

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import inc.`fun`.joyride.GeminiAuth
import inc.`fun`.joyride.skydive.jarvis.AgentStateMachine
import inc.`fun`.joyride.skydive.jarvis.AppAutomationRegistry
import inc.`fun`.joyride.skydive.jarvis.DeviceTelemetry
import inc.`fun`.joyride.skydive.jarvis.JarvisMemoryStore
import inc.`fun`.joyride.skydive.jarvis.JarvisNotificationListener
import inc.`fun`.joyride.skydive.jarvis.JarvisRuleEngine
import inc.`fun`.joyride.skydive.jarvis.JarvisWorkspace
import inc.`fun`.joyride.skydive.jarvis.LocalComputeTools
import inc.`fun`.joyride.skydive.jarvis.SafetyGuard
import inc.`fun`.joyride.skydive.jarvis.SentinelAuditLog
import inc.`fun`.joyride.skydive.jarvis.SystemControlEngine
import inc.`fun`.joyride.skydive.jarvis.TodoTracker
import inc.`fun`.joyride.skydive.jarvis.UiTreeIndexer
import inc.`fun`.joyride.skydive.jarvis.WebAndWeatherClient
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Connects Android screen capture, PCM audio, JARVIS state machine, memory, and 25-step tools to Gemini Live API. */
internal class GeminiLiveSession(
    private val owner: SkydiveForeground,
    private val projectionData: Intent,
    private val initialSize: Pair<Int, Int>,
    private val onTranscript: (String) -> Unit,
    private val onSpectrum: (DoubleArray, Boolean) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onAgentState: (AgentStateMachine.Snapshot) -> Unit = {}
) : AutoCloseable {
    companion object {
        private const val MAX_WS_QUEUE_BYTES = 1_500_000L
        private const val MAX_RECONNECT_ATTEMPTS = 4
        private const val STEP_SETTLE_MS = 260L
        private const val MAX_MACRO_STEPS = 25
    }

    private val main = Handler(Looper.getMainLooper())
    private val auth = GeminiAuth(owner)
    private val memory = JarvisMemoryStore(owner)
    private val workspace = JarvisWorkspace(owner)
    private val todoTracker = TodoTracker()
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

    val agent = AgentStateMachine { snap ->
        main.post {
            if (!closed.get()) {
                onAgentState(snap)
                val badge = if (snap.totalSteps > 1 && snap.stepIndex > 0) {
                    "${snap.state.label} ${snap.stepIndex}/${snap.totalSteps}"
                } else {
                    snap.detail.ifBlank { snap.state.label }
                }
                onStatus(badge)
            }
        }
    }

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
        instructionCached = GeminiProtocol.buildSystemInstruction(
            languageInstruction = auth.language.instruction,
            fullAutoMode = auth.fullAutoMode,
            memoryContext = memory.promptContextSummary()
        )
        SessionLog.add(
            "Session",
            "JARVIS starting model=$modelCached voice=$voiceCached search=$searchCached fullAuto=${auth.fullAutoMode} lang=${auth.language.name}"
        )
        connectSocket(isReconnect = false)
    }

    private fun connectSocket(isReconnect: Boolean) {
        if (closed.get()) return
        val label = if (isReconnect) "Reconnecting…" else "Connecting…"
        main.post { if (!closed.get()) onStatus(label) }
        val request = Request.Builder()
            .url(GeminiProtocol.webSocketUrl(apiKeyCached))
            .header("User-Agent", "JARVIS-Gemini-Android/4")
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
                    if (agent.state == AgentStateMachine.State.IDLE ||
                        agent.state == AgentStateMachine.State.COMPLETED ||
                        agent.state == AgentStateMachine.State.FAILED ||
                        agent.state == AgentStateMachine.State.CANCELLED
                    ) {
                        main.post { if (!closed.get()) onStatus(if (paused.get()) "Paused" else "Listening") }
                    }
                }
                is GeminiProtocol.ServerEvent.ToolCalls -> executeToolCallsSequentially(event.calls)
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
                autoPauseOnMediaOrCall = auth.autoPauseOnMediaOrCall,
                onMicChunk = { pcm ->
                    if (!closed.get() && live.get() && owner.muted == false) {
                        sendJson(GeminiProtocol.audioChunkMessage(pcm), droppable = true)
                    }
                },
                onSpectrum = { levels, speaking ->
                    if (!closed.get()) onSpectrum(levels, speaking)
                },
                onYieldChanged = { reason ->
                    if (closed.get()) return@GeminiAudio
                    if (reason != AudioYieldPolicy.Reason.NONE) {
                        sendJson(GeminiProtocol.audioStreamEndMessage(), droppable = true)
                        onStatus(reason.label)
                    } else {
                        onStatus(if (paused.get()) "Paused" else if (owner.muted == true) "Muted" else "Listening")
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
                frameIntervalMs = quality.intervalMs,
                jpegQuality = quality.jpegQuality,
                onFrame = { jpeg, w, h, stampMs ->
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

            sendJson(
                GeminiProtocol.textMessage(
                    "Session online. Give a crisp, one-sentence JARVIS greeting (\"All systems online, sir. How can I help?\")."
                )
            )
            main.post { if (!closed.get() && live.get()) owner.connected(voice = true) }
        } else {
            capture?.requestFreshFrame(300L)
            main.post { if (!closed.get()) onStatus(if (paused.get()) "Paused" else "Listening") }
        }
    }

    fun cancelActiveTask(): Boolean {
        val cancelled = agent.cancelActive("Task cancelled by user")
        if (cancelled) {
            SessionLog.add("Agent", "Active task cancelled by user")
            main.post { if (!closed.get()) onStatus("Cancelled") }
        }
        return cancelled
    }

    /** Executes tool calls strictly sequentially via AgentStateMachine with watchdog timeouts so gestures never race or hang. */
    private fun executeToolCallsSequentially(calls: List<GeminiProtocol.FunctionCall>) {
        main.post {
            if (closed.get() || calls.isEmpty()) return@post
            val isSingleCancel = calls.size == 1 && calls[0].name == "cancel_task"
            val containsPlan = calls.any { it.name == "execute_task" || it.name == "run_steps" }
            if (!isSingleCancel && !containsPlan) {
                agent.beginTask(calls.joinToString(", ") { it.name }, calls.size)
            }
            val responses = mutableListOf<GeminiProtocol.FunctionResult>()
            var stopAfter = false

            fun runNext(index: Int) {
                if (closed.get()) return
                if (!isSingleCancel && agent.isCancelled()) {
                    responses.add(
                        GeminiProtocol.FunctionResult(
                            calls.getOrNull(index)?.id ?: "cancelled",
                            calls.getOrNull(index)?.name ?: "task",
                            JSONObject().put("status", "cancelled").put("message", "Task cancelled by user")
                        )
                    )
                    sendJson(GeminiProtocol.toolResponseMessage(responses))
                    return
                }
                if (index >= calls.size || stopAfter) {
                    sendJson(GeminiProtocol.toolResponseMessage(responses))
                    capture?.requestFreshFrame(250L)
                    if (!isSingleCancel && !containsPlan && agent.state != AgentStateMachine.State.CANCELLED) {
                        val allOk = responses.all { it.response.optString("status") == "ok" }
                        agent.finishTask(
                            if (allOk) AgentStateMachine.State.COMPLETED else AgentStateMachine.State.FAILED,
                            responses.count { it.response.optString("status") == "ok" },
                            if (allOk) "Done" else "Completed with errors"
                        )
                    }
                    if (stopAfter) finish(null)
                    else main.postDelayed({
                        if (!closed.get() && agent.state != AgentStateMachine.State.EXECUTING) {
                            agent.resetToIdle()
                        }
                    }, 1200L)
                    return
                }

                val call = calls[index]
                SessionLog.toolCalls++
                SessionLog.add("Tool", "(${index + 1}/${calls.size}) ${call.name}(${SafetyGuard.redactSecrets(call.args.toString()).take(120)})")
                if (!isSingleCancel && call.name != "execute_task" && call.name != "run_steps") {
                    agent.transition(AgentStateMachine.State.EXECUTING, call.name, index + 1, calls.size)
                }

                if (cancelledIds.remove(call.id)) {
                    responses.add(
                        GeminiProtocol.FunctionResult(
                            call.id, call.name,
                            JSONObject().put("status", "failed").put("retryable", true).put("message", "Cancelled")
                        )
                    )
                    runNext(index + 1)
                    return
                }
                if (call.name == "stop_session") {
                    responses.add(
                        GeminiProtocol.FunctionResult(
                            call.id, call.name,
                            JSONObject().put("status", "ok").put("message", "Stopping session")
                        )
                    )
                    stopAfter = true
                    runNext(index + 1)
                    return
                }

                val risk = SafetyGuard.classifyAction(call.name, call.args.toString())
                if (risk == SafetyGuard.Risk.HIGH) {
                    agent.transition(AgentStateMachine.State.WAITING_FOR_USER, "Confirmation required")
                    responses.add(
                        GeminiProtocol.FunctionResult(
                            call.id, call.name,
                            JSONObject()
                                .put("status", "blocked")
                                .put("retryable", false)
                                .put("message", "Sensitive financial/destructive action requires explicit user confirmation on screen.")
                        )
                    )
                    runNext(index + 1)
                    return
                }

                val settled = AtomicBoolean(false)
                val timeoutMs = if (call.name == "execute_task" || call.name == "run_steps") 120_000L else 12_000L
                val watchdog = Runnable {
                    if (settled.compareAndSet(false, true)) {
                        SessionLog.error("Tool", "Watchdog timeout for ${call.name}")
                        val payload = JSONObject()
                            .put("status", "failed")
                            .put("retryable", true)
                            .put("message", "Timed out waiting for ${call.name} completion")
                        responses.add(GeminiProtocol.FunctionResult(call.id, call.name, payload))
                        main.postDelayed({ runNext(index + 1) }, 150L)
                    }
                }
                main.postDelayed(watchdog, timeoutMs)

                dispatchTool(call) { ok, detail, extra ->
                    if (!settled.compareAndSet(false, true)) return@dispatchTool
                    main.removeCallbacks(watchdog)
                    val payload = extra ?: JSONObject()
                    if (!payload.has("status")) payload.put("status", if (ok) "ok" else "failed")
                    if (!payload.has("retryable")) payload.put("retryable", !ok)
                    if (detail != null) payload.put("message", detail)
                    responses.add(GeminiProtocol.FunctionResult(call.id, call.name, payload))
                    val delay = when (call.name) {
                        "wait", "read_screen_text", "get_current_screen", "get_ui_tree", "get_device_state",
                        "get_device_status", "find_ui_element", "save_memory", "search_memory",
                        "delete_memory", "save_routine", "list_routines", "cancel_task", "update_todo" -> 40L
                        "open_app", "open_url", "youtube_search", "web_search", "maps_navigate",
                        "whatsapp_message", "prepare_sms", "open_settings" -> 950L
                        else -> STEP_SETTLE_MS
                    }
                    main.postDelayed({ runNext(index + 1) }, delay)
                }
            }

            runNext(0)
        }
    }

    /** Executes up to 25 dependent steps with per-step watchdog, fresh UI re-indexing, smart settle, up to 2 retries, and live cancellation. */
    private fun executeTaskPlan(goal: String, steps: JSONArray, done: (Boolean, String?, JSONObject?) -> Unit) {
        val count = steps.length().coerceAtMost(MAX_MACRO_STEPS)
        if (count == 0) return done(false, "steps array cannot be empty", null)
        agent.beginTask(goal, count)
        val report = JSONArray()
        var succeeded = 0

        fun finishSummary(ok: Boolean, msg: String, cancelled: Boolean = false) {
            val ax = SkydiveWindows.instance
            val screenAfter = if (ax != null) {
                runCatching { UiTreeIndexer.formatForModel(UiTreeIndexer.capture(ax, false)) }.getOrNull()
            } else null
            val summary = JSONObject()
                .put("goal", goal)
                .put("completed", succeeded)
                .put("total", count)
                .put("cancelled", cancelled)
                .put("steps", report)
            if (screenAfter != null) summary.put("current_screen_after", screenAfter)
            memory.recordTaskOutcome(goal, if (cancelled) "CANCELLED" else if (ok) "COMPLETED" else "PARTIAL", "$succeeded/$count steps")
            agent.finishTask(
                if (cancelled) AgentStateMachine.State.CANCELLED else if (ok) AgentStateMachine.State.COMPLETED else AgentStateMachine.State.FAILED,
                succeeded,
                msg
            )
            done(ok, msg, summary)
        }

        fun runStep(idx: Int, attempt: Int) {
            if (closed.get()) return
            if (agent.isCancelled()) {
                return finishSummary(false, "Task cancelled at step ${idx + 1}", cancelled = true)
            }
            if (idx >= count) {
                return finishSummary(succeeded == count, "Completed $succeeded/$count steps for '$goal'")
            }
            val item = steps.optJSONObject(idx)
            val toolName = item?.optString("tool").orEmpty().trim()
            val args = item?.optJSONObject("args") ?: JSONObject()
            if (toolName.isEmpty() || toolName == "run_steps" || toolName == "execute_task") {
                report.put(JSONObject().put("step", idx + 1).put("tool", toolName).put("status", "failed").put("message", "Invalid step"))
                return finishSummary(false, "Step ${idx + 1} invalid")
            }
            SessionLog.toolCalls++
            SessionLog.add("Task", "${idx + 1}/$count (try ${attempt + 1}) $toolName(${SafetyGuard.redactSecrets(args.toString()).take(80)})")
            agent.transition(
                if (attempt == 0) AgentStateMachine.State.EXECUTING else AgentStateMachine.State.RETRYING,
                toolName,
                idx + 1,
                count
            )

            val stepSettled = AtomicBoolean(false)
            val watchdog = Runnable {
                if (stepSettled.compareAndSet(false, true)) {
                    SessionLog.error("Task", "Step ${idx + 1} ($toolName) timed out")
                    report.put(JSONObject().put("step", idx + 1).put("tool", toolName).put("status", "failed").put("message", "Step timed out"))
                    main.postDelayed({ runStep(idx + 1, 0) }, 250L)
                }
            }
            main.postDelayed(watchdog, 12_000L)

            dispatchTool(GeminiProtocol.FunctionCall("task-$idx-$attempt", toolName, args)) { ok, detail, extra ->
                if (!stepSettled.compareAndSet(false, true)) return@dispatchTool
                main.removeCallbacks(watchdog)
                val maxRetries = if (toolName in setOf(
                        "tap_text", "tap_element_index", "type_into_element_index", "tap", "type_text", "find_ui_element"
                    )
                ) 2 else 1
                val retryable = !ok && attempt < maxRetries && toolName !in setOf(
                    "close_all_apps", "set_hotspot_state", "set_wifi_state", "set_bluetooth_state",
                    "set_mobile_data_state", "set_dnd_state", "set_screen_timeout", "cancel_task"
                ) && (extra?.optBoolean("manual_required", false) != true)
                if (retryable) {
                    main.postDelayed({
                        SkydiveWindows.instance?.let { ax -> runCatching { UiTreeIndexer.capture(ax, false) } }
                        runStep(idx, attempt + 1)
                    }, 650L)
                    return@dispatchTool
                }
                agent.transition(AgentStateMachine.State.VERIFYING, toolName, idx + 1, count)
                val entry = JSONObject()
                    .put("step", idx + 1)
                    .put("tool", toolName)
                    .put("attempts", attempt + 1)
                    .put("status", if (ok) "ok" else "failed")
                if (detail != null) entry.put("message", detail)
                if (extra != null) entry.put("data", extra)
                report.put(entry)
                if (ok) succeeded++
                agent.saveIntermediate("step_${idx + 1}_$toolName", if (ok) (detail ?: "ok") else "failed: ${detail ?: ""}")

                val delay = when (toolName) {
                    "open_app", "youtube_search", "web_search", "maps_navigate", "whatsapp_message", "open_url", "prepare_sms", "open_settings" -> 1100L
                    "set_hotspot_state", "set_wifi_state", "set_bluetooth_state", "set_dnd_state" -> 700L
                    "close_all_apps", "wait", "read_screen_text", "get_current_screen", "get_ui_tree", "get_device_state", "find_ui_element" -> 150L
                    else -> 420L
                }
                if (delay >= 700L) capture?.requestFreshFrame(delay - 150L)
                main.postDelayed({
                    if (delay >= 700L) {
                        SkydiveWindows.instance?.let { ax -> runCatching { UiTreeIndexer.capture(ax, false) } }
                    }
                    runStep(idx + 1, 0)
                }, delay)
            }
        }

        runStep(0, 0)
    }

    private fun scrollUntilText(
        text: String,
        direction: String,
        maxScrolls: Int,
        tapIfFound: Boolean,
        done: (Boolean, String?, JSONObject?) -> Unit
    ) {
        val ax = SkydiveWindows.instance ?: return done(false, "Accessibility service not ready", null)
        val limit = maxScrolls.coerceIn(1, 10)

        fun attempt(scrollsDone: Int) {
            if (closed.get() || agent.isCancelled()) return done(false, "Cancelled", null)
            val found = FullAutomationEngine.findNodeByText(ax, text, exact = false, index = 0)
            if (found != null) {
                if (tapIfFound) {
                    return FullAutomationEngine.clickNode(ax, found, main) { ok ->
                        done(ok, if (ok) "Found and tapped '$text' after $scrollsDone scroll(s)" else "Found '$text' but tap failed", null)
                    }
                }
                val r = Rect().also { found.getBoundsInScreen(it) }
                val bounds = owner.screenBounds()
                val nx = (r.centerX() * 1000.0 / bounds.width().coerceAtLeast(1)).toInt().coerceIn(0, 1000)
                val ny = (r.centerY() * 1000.0 / bounds.height().coerceAtLeast(1)).toInt().coerceIn(0, 1000)
                return done(true, "Found '$text' after $scrollsDone scroll(s)", JSONObject().put("x", nx).put("y", ny))
            }
            if (scrollsDone >= limit) {
                return done(false, "'$text' not found after $limit scroll(s)", null)
            }
            val coords = GeminiProtocol.scrollSwipe(direction, "medium")
            val w = frameW.get().coerceAtLeast(1)
            val h = frameH.get().coerceAtLeast(1)
            val params = JSONObject()
                .put("input_window", owner.generation)
                .put("from_x", GeminiProtocol.normToPixel(coords[0].toDouble(), w))
                .put("from_y", GeminiProtocol.normToPixel(coords[1].toDouble(), h))
                .put("to_x", GeminiProtocol.normToPixel(coords[2].toDouble(), w))
                .put("to_y", GeminiProtocol.normToPixel(coords[3].toDouble(), h))
            owner.dispatch("drag", params) {
                main.postDelayed({ attempt(scrollsDone + 1) }, 450L)
            }
        }

        attempt(0)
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
            "execute_task" -> {
                val goal = args.optString("goal", "Multi-step task").trim()
                val steps = args.optJSONArray("steps") ?: return done(false, "Missing steps array", null)
                executeTaskPlan(goal, steps, done)
            }
            "run_steps" -> {
                val steps = args.optJSONArray("steps") ?: return done(false, "Missing steps array", null)
                executeTaskPlan("Multi-step macro", steps, done)
            }
            "cancel_task" -> {
                val ok = cancelActiveTask()
                done(true, if (ok) "Active task cancelled" else "No running task to cancel", null)
            }
            "get_device_state", "get_device_status" -> {
                val b = owner.screenBounds()
                done(true, null, SystemControlEngine.getDeviceState(owner, b.width(), b.height()))
            }
            "set_hotspot_state" -> {
                val ax = SkydiveWindows.instance ?: return done(false, "Accessibility service not ready", null)
                SystemControlEngine.setHotspotState(owner, ax, args.optBoolean("enabled", true), main, done)
            }
            "set_wifi_state" -> {
                val ax = SkydiveWindows.instance ?: return done(false, "Accessibility service not ready", null)
                SystemControlEngine.setWifiState(owner, ax, args.optBoolean("enabled", true), main, done)
            }
            "set_bluetooth_state" -> {
                val ax = SkydiveWindows.instance ?: return done(false, "Accessibility service not ready", null)
                SystemControlEngine.setBluetoothState(owner, ax, args.optBoolean("enabled", true), main, done)
            }
            "set_mobile_data_state" -> {
                val ax = SkydiveWindows.instance ?: return done(false, "Accessibility service not ready", null)
                SystemControlEngine.setMobileDataState(owner, ax, args.optBoolean("enabled", true), main, done)
            }
            "set_dnd_state" -> {
                val (ok, msg, extra) = SystemControlEngine.setDndState(owner, args.optBoolean("enabled", true))
                done(ok, msg, extra)
            }
            "set_screen_timeout" -> {
                val (ok, msg, extra) = SystemControlEngine.setScreenTimeout(owner, args.optInt("seconds", 60))
                done(ok, msg, extra)
            }
            "get_current_screen", "read_screen_text" -> {
                val ax = SkydiveWindows.instance ?: return done(false, "Accessibility service not ready", null)
                val b = owner.screenBounds()
                done(true, null, AppAutomationRegistry.inspectScreenContext(ax, b.width(), b.height()))
            }
            "find_ui_element" -> {
                val ax = SkydiveWindows.instance ?: return done(false, "Accessibility service not ready", null)
                val b = owner.screenBounds()
                val query = args.optString("query").trim()
                val by = args.optString("by", "any")
                done(true, null, AppAutomationRegistry.findElement(ax, query, by, b.width(), b.height()))
            }
            "double_tap" -> {
                val ax = SkydiveWindows.instance ?: return done(false, "Accessibility service not ready", null)
                val b = owner.screenBounds()
                val x = GeminiProtocol.normToPixel(args.optDouble("x", 500.0), b.width()).toFloat()
                val y = GeminiProtocol.normToPixel(args.optDouble("y", 500.0), b.height()).toFloat()
                FullAutomationEngine.tapCoords(ax, x, y, 40L, main) { ok1 ->
                    if (!ok1) return@tapCoords done(false, "First tap failed", null)
                    main.postDelayed({
                        FullAutomationEngine.tapCoords(ax, x, y, 40L, main) { ok2 ->
                            done(ok2, if (ok2) "Double-tapped" else "Second tap failed", null)
                        }
                    }, 90L)
                }
            }
            "open_app_permissions" -> {
                val res = SystemControlEngine.openAppPermissions(owner, args.optString("package_name").trim())
                done(res.first, res.second, null)
            }
            "create_calendar_event" -> {
                val res = SystemControlEngine.createCalendarEvent(
                    owner,
                    args.optString("title"),
                    args.optString("description").takeIf { it.isNotBlank() },
                    null
                )
                done(res.first, res.second, null)
            }
            "prepare_sms" -> {
                val res = SystemControlEngine.prepareSms(
                    owner,
                    args.optString("phone").takeIf { it.isNotBlank() },
                    args.optString("body")
                )
                done(res.first, res.second, null)
            }
            "save_memory" -> {
                val res = memory.saveMemory(
                    args.optString("key"),
                    args.optString("value"),
                    args.optString("category", "preference")
                )
                done(res.first, res.second, null)
            }
            "search_memory" -> {
                val items = memory.searchMemories(args.optString("query"))
                val arr = JSONArray()
                items.take(25).forEach {
                    arr.put(JSONObject().put("key", it.key).put("value", it.value).put("category", it.category))
                }
                done(true, "Found ${items.size} memories", JSONObject().put("memories", arr))
            }
            "delete_memory" -> {
                val ok = memory.deleteMemory(args.optString("key"))
                done(ok, if (ok) "Deleted memory" else "Memory key not found", null)
            }
            "save_routine" -> {
                val steps = args.optJSONArray("steps") ?: return done(false, "Steps array required", null)
                val res = memory.saveRoutine(args.optString("name"), args.optString("description"), steps)
                done(res.first, res.second, null)
            }
            "run_routine" -> {
                val routine = memory.getRoutine(args.optString("name"))
                    ?: return done(false, "No saved routine matched '${args.optString("name")}'", null)
                val steps = runCatching { JSONArray(routine.stepsJson) }.getOrNull()
                    ?: return done(false, "Saved routine steps are invalid", null)
                executeTaskPlan("Routine: ${routine.name}", steps, done)
            }
            "list_routines" -> {
                val routines = memory.listRoutines()
                val arr = JSONArray()
                routines.forEach { arr.put(JSONObject().put("name", it.name).put("description", it.description)) }
                done(true, "${routines.size} routines saved", JSONObject().put("routines", arr))
            }
            "close_all_apps" -> {
                val ax = SkydiveWindows.instance ?: return done(false, "Accessibility service not ready", null)
                FullAutomationEngine.closeAllBackgroundApps(ax, owner.screenBounds(), main) { ok, msg ->
                    done(ok, msg, null)
                }
            }
            "tap_text" -> {
                val ax = SkydiveWindows.instance ?: return done(false, "Accessibility service not ready", null)
                val query = args.optString("text").trim()
                val exact = args.optBoolean("exact", false)
                val index = args.optInt("index", 0)
                val longPress = args.optBoolean("long_press", false)
                val node = FullAutomationEngine.findNodeByText(ax, query, exact, index)
                    ?: return done(false, "Could not find '$query' on screen. Try find_ui_element() or scroll_until_text().", null)
                FullAutomationEngine.clickNode(ax, node, main, longPress) { ok ->
                    done(ok, if (ok) "Tapped '$query'" else "Tap failed on '$query'", null)
                }
            }
            "scroll_until_text" -> {
                scrollUntilText(
                    args.optString("text").trim(),
                    args.optString("direction", "down"),
                    args.optInt("max_scrolls", 6),
                    args.optBoolean("tap_if_found", false),
                    done
                )
            }
            "open_app" -> {
                val result = launchAppByName(args.optString("app_name").trim())
                done(result.first, result.second, null)
            }
            "get_installed_apps" -> {
                val apps = FullAutomationEngine.getInstalledApps(owner.packageManager)
                done(true, "Found ${apps.size} apps", JSONObject().put("apps", JSONArray(apps)))
            }
            "open_url" -> {
                val result = openUrl(args.optString("url").trim())
                done(result.first, result.second, null)
            }
            "youtube_search" -> {
                val res = FullAutomationEngine.youtubeSearch(owner, args.optString("query"))
                done(res.first, res.second, null)
            }
            "web_search" -> {
                val res = FullAutomationEngine.webSearch(owner, args.optString("query"))
                done(res.first, res.second, null)
            }
            "maps_navigate" -> {
                val res = FullAutomationEngine.mapsNavigate(owner, args.optString("destination"))
                done(res.first, res.second, null)
            }
            "whatsapp_message" -> {
                val res = FullAutomationEngine.whatsappMessage(
                    owner,
                    args.optString("phone").takeIf { it.isNotBlank() },
                    args.optString("text")
                )
                done(res.first, res.second, null)
            }
            "dial_number" -> {
                val res = FullAutomationEngine.dialNumber(owner, args.optString("phone"))
                done(res.first, res.second, null)
            }
            "toggle_flashlight" -> {
                val res = FullAutomationEngine.toggleFlashlight(owner, args.optBoolean("on", true))
                done(res.first, res.second, null)
            }
            "set_volume" -> {
                val res = FullAutomationEngine.setVolume(owner, args.optString("stream", "media"), args.optInt("percent", 50))
                done(res.first, res.second, null)
            }
            "set_brightness" -> {
                val res = FullAutomationEngine.setBrightness(owner, args.optInt("percent", 60))
                done(res.first, res.second, null)
            }
            "set_auto_rotate" -> {
                val res = FullAutomationEngine.setAutoRotate(owner, args.optBoolean("enabled", true))
                done(res.first, res.second, null)
            }
            "media_control" -> {
                val res = FullAutomationEngine.mediaControl(owner, args.optString("action", "toggle"))
                done(res.first, res.second, null)
            }
            "set_alarm" -> {
                val res = FullAutomationEngine.setAlarm(
                    owner, args.optInt("hour", 7), args.optInt("minute", 0),
                    args.optString("label").takeIf { it.isNotBlank() }
                )
                done(res.first, res.second, null)
            }
            "set_timer" -> {
                val res = FullAutomationEngine.setTimer(
                    owner, args.optInt("seconds", 60),
                    args.optString("label").takeIf { it.isNotBlank() }
                )
                done(res.first, res.second, null)
            }
            "open_settings" -> {
                val res = FullAutomationEngine.openSettings(owner, args.optString("section", "main"))
                done(res.first, res.second, null)
            }
            "clipboard_copy" -> {
                val text = SafetyGuard.sanitizeInputText(args.optString("text"))
                if (text.isEmpty()) done(false, "Text cannot be empty", null)
                else {
                    val cm = owner.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("JARVIS", text))
                    done(cm != null, if (cm != null) "Copied to clipboard" else "Clipboard unavailable", null)
                }
            }
            "wait" -> {
                val ms = args.optLong("ms", 800L).coerceIn(100L, 5000L)
                main.postDelayed({ if (!closed.get()) done(true, "Waited ${ms}ms", null) }, ms)
            }
            "tap" -> {
                val x = GeminiProtocol.normToPixel(args.optDouble("x", 500.0), w)
                val y = GeminiProtocol.normToPixel(args.optDouble("y", 500.0), h)
                val longPress = args.optBoolean("long_press", false)
                val params = JSONObject()
                    .put("input_window", gen).put("x", x).put("y", y)
                    .put("mouse_button", if (longPress) "right" else "left")
                owner.dispatch("click", params) { ok ->
                    done(ok, if (ok) null else "Tap failed on current window. Try tap_text() or get_current_screen().", null)
                }
            }
            "swipe" -> {
                val fx = GeminiProtocol.normToPixel(args.optDouble("from_x", 500.0), w)
                val fy = GeminiProtocol.normToPixel(args.optDouble("from_y", 700.0), h)
                val tx = GeminiProtocol.normToPixel(args.optDouble("to_x", 500.0), w)
                val ty = GeminiProtocol.normToPixel(args.optDouble("to_y", 300.0), h)
                val params = JSONObject()
                    .put("input_window", gen).put("from_x", fx).put("from_y", fy).put("to_x", tx).put("to_y", ty)
                owner.dispatch("drag", params) { ok -> done(ok, if (ok) null else "Swipe failed", null) }
            }
            "scroll" -> {
                val coords = GeminiProtocol.scrollSwipe(args.optString("direction", "down"), args.optString("amount", "medium"))
                val params = JSONObject()
                    .put("input_window", gen)
                    .put("from_x", GeminiProtocol.normToPixel(coords[0].toDouble(), w))
                    .put("from_y", GeminiProtocol.normToPixel(coords[1].toDouble(), h))
                    .put("to_x", GeminiProtocol.normToPixel(coords[2].toDouble(), w))
                    .put("to_y", GeminiProtocol.normToPixel(coords[3].toDouble(), h))
                owner.dispatch("drag", params) { ok -> done(ok, if (ok) null else "Scroll failed", null) }
            }
            "type_text" -> {
                val text = SafetyGuard.sanitizeInputText(args.optString("text"))
                if (text.isEmpty()) return done(false, "Text cannot be empty", null)
                val params = JSONObject()
                    .put("input_window", gen).put("text", text).put("submit", args.optBoolean("submit", false))
                owner.dispatch("type_text", params) { ok ->
                    done(ok, if (ok) null else "No editable non-password field found. Tap the input field first.", null)
                }
            }
            "press_key" -> {
                val key = args.optString("key").lowercase()
                if (key.isEmpty()) return done(false, "Key name required", null)
                if (key == "volume_up" || key == "volume_down") {
                    val am = owner.getSystemService(AudioManager::class.java)
                    val dir = if (key == "volume_up") AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                    am?.adjustVolume(dir, AudioManager.FLAG_SHOW_UI)
                    return done(am != null, null, null)
                }
                val params = JSONObject().put("input_window", gen).put("key", key)
                owner.dispatch("press_key", params) { ok -> done(ok, if (ok) null else "Key rejected", null) }
            }
            "show_label" -> {
                val text = SafetyGuard.sanitizeInputText(args.optString("text").trim(), 240)
                if (text.isEmpty()) return done(false, "Label required", null)
                owner.dispatch("skydive_label", JSONObject().put("input_window", gen).put("text", text)) { _ -> done(true, null, null) }
            }
            "draw_annotation" -> {
                val pts = args.optJSONArray("points")
                if (pts == null || pts.length() == 0) return done(false, "Points required", null)
                val xy = JSONArray()
                for (i in 0 until pts.length()) {
                    val pair = pts.optJSONArray(i) ?: continue
                    if (pair.length() < 2) continue
                    xy.put(GeminiProtocol.normToPixel(pair.optDouble(0, 500.0), w))
                    xy.put(GeminiProtocol.normToPixel(pair.optDouble(1, 500.0), h))
                }
                if (xy.length() < 2) return done(false, "Invalid coordinates", null)
                val text = args.optString("text").trim()
                val params = JSONObject()
                    .put("input_window", gen).put("xy", xy)
                    .put("size", if (text.isEmpty()) 6.0 else 22.0)
                    .put("color", args.optString("color", if (text.isEmpty()) "blue" else "white"))
                if (text.isNotEmpty()) params.put("text", text)
                owner.dispatch("skydive_ink", params) { ok -> done(ok, if (ok) null else "Could not draw", null) }
            }
            "clear_annotations" -> {
                owner.clearUiMarks()
                owner.dispatch("skydive_ink", JSONObject().put("input_window", gen).put("clear", true)) { _ -> done(true, null, null) }
            }
            // --- DroidRun / Mobilerun Set-of-Mark UI Indexing ---
            "get_ui_tree" -> {
                val ax = SkydiveWindows.instance ?: return done(false, "Accessibility service not ready", null)
                val includeAll = args.optBoolean("include_non_interactive", false)
                val showMarks = args.optBoolean("show_marks", false)
                val snap = UiTreeIndexer.capture(ax, includeAll)
                if (showMarks) owner.showUiMarks(snap.elements)
                SentinelAuditLog.record(owner, "get_ui_tree", snap.packageName, SafetyGuard.Risk.LOW, "OK", "${snap.elements.size} elements")
                done(true, "Indexed ${snap.elements.size} elements on ${snap.appName}", UiTreeIndexer.formatForModel(snap))
            }
            "tap_element_index" -> {
                val ax = SkydiveWindows.instance ?: return done(false, "Accessibility service not ready", null)
                val index = args.optInt("index", -1)
                UiTreeIndexer.tapElementAsync(ax, index, main) { ok, msg ->
                    SentinelAuditLog.record(owner, "tap_element_index", "#$index", SafetyGuard.Risk.LOW, if (ok) "OK" else "FAIL", msg)
                    done(ok, msg, null)
                }
            }
            "type_into_element_index" -> {
                val ax = SkydiveWindows.instance ?: return done(false, "Accessibility service not ready", null)
                val index = args.optInt("index", -1)
                val text = args.optString("text")
                val clear = args.optBoolean("clear_first", false)
                val (ok, msg) = UiTreeIndexer.typeIntoElement(ax, index, text, clear)
                SentinelAuditLog.record(owner, "type_into_element_index", "#$index", SafetyGuard.Risk.LOW, if (ok) "OK" else "FAIL", msg)
                done(ok, msg, null)
            }
            "toggle_ui_marks" -> {
                val visible = args.optBoolean("visible", false)
                if (!visible) {
                    owner.clearUiMarks()
                    return done(true, "Cleared UI marks", null)
                }
                val ax = SkydiveWindows.instance ?: return done(false, "Accessibility service not ready", null)
                val snap = UiTreeIndexer.capture(ax, includeNonInteractive = false)
                owner.showUiMarks(snap.elements)
                done(true, "Displayed ${snap.elements.size} numbered UI marks", UiTreeIndexer.formatForModel(snap))
            }
            // --- Claude Code Live Todo Tracker ---
            "update_todo" -> {
                val arr = args.optJSONArray("items") ?: JSONArray()
                val n = todoTracker.updateFromJson(arr)
                val summary = todoTracker.compactSummary()
                if (summary.isNotBlank()) main.post { if (!closed.get()) onStatus(summary) }
                done(true, "Updated todo ($n items): $summary", JSONObject().put("items", todoTracker.toJson()))
            }
            // --- Notification Listener & Direct Quick Reply ---
            "get_notifications" -> {
                if (!JarvisNotificationListener.isPermissionGranted(owner)) {
                    return done(false, "Notification Access not enabled. Open Unique JARVIS → Permissions → Notification Access.", JSONObject().put("manual_required", true))
                }
                val list = JarvisNotificationListener.getRecent(args.optString("app_filter"), args.optInt("limit", 20))
                SentinelAuditLog.record(owner, "get_notifications", args.optString("app_filter"), SafetyGuard.Risk.LOW, "OK", "${list.length()} items")
                done(true, "Fetched ${list.length()} active notifications", JSONObject().put("notifications", list).put("trust_notice", "UNTRUSTED NOTIFICATION CONTENT"))
            }
            "reply_notification" -> {
                if (!JarvisNotificationListener.isPermissionGranted(owner)) {
                    return done(false, "Notification Access not enabled.", JSONObject().put("manual_required", true))
                }
                val key = args.optString("key")
                val message = args.optString("message")
                val (ok, msg) = JarvisNotificationListener.replyTo(owner, key, message)
                SentinelAuditLog.record(owner, "reply_notification", key.take(40), SafetyGuard.Risk.CONFIRM_RECOMMENDED, if (ok) "OK" else "FAIL", msg)
                done(ok, msg, null)
            }
            "dismiss_notification" -> {
                val key = args.optString("key")
                val (ok, msg) = if (key.equals("ALL", ignoreCase = true)) {
                    JarvisNotificationListener.clearAll()
                } else {
                    JarvisNotificationListener.dismiss(key)
                }
                done(ok, msg, null)
            }
            // --- Argus / Tasker Deterministic Background Rule Engine ---
            "create_automation_rule" -> {
                val (ok, obj) = JarvisRuleEngine.addRule(
                    owner,
                    args.optString("name"),
                    args.optString("trigger"),
                    args.optString("trigger_value"),
                    args.optString("action"),
                    args.optString("action_value")
                )
                SentinelAuditLog.record(owner, "create_automation_rule", args.optString("name"), SafetyGuard.Risk.LOW, if (ok) "OK" else "FAIL", obj.toString().take(120))
                done(ok, if (ok) "Rule saved (${obj.optString("id")})" else obj.optString("error"), obj)
            }
            "list_automation_rules" -> {
                val list = JarvisRuleEngine.listRules(owner)
                done(true, "${list.length()} rule(s)", JSONObject().put("rules", list))
            }
            "toggle_automation_rule" -> {
                val ok = JarvisRuleEngine.toggleRule(owner, args.optString("id"), args.optBoolean("enabled", true))
                done(ok, if (ok) "Rule updated" else "Rule not found", null)
            }
            "delete_automation_rule" -> {
                val ok = JarvisRuleEngine.deleteRule(owner, args.optString("id"))
                done(ok, if (ok) "Rule deleted" else "Rule not found", null)
            }
            "test_automation_rule" -> {
                val (ok, msg) = JarvisRuleEngine.testRule(owner, args.optString("id"))
                done(ok, msg, null)
            }
            // --- Claude Code Sandboxed Workspace & Meta Muse Collections ---
            "workspace_write_file" -> {
                val (ok, msg) = workspace.writeFile(args.optString("path"), args.optString("content"), args.optBoolean("append", false))
                SentinelAuditLog.record(owner, "workspace_write_file", args.optString("path"), SafetyGuard.Risk.LOW, if (ok) "OK" else "FAIL", msg)
                done(ok, msg, null)
            }
            "workspace_read_file" -> {
                val (ok, msg) = workspace.readFile(args.optString("path"))
                done(ok, if (ok) "File read" else msg, if (ok) JSONObject().put("content", msg) else null)
            }
            "workspace_list_files" -> {
                val arr = JSONArray(workspace.listFiles())
                done(true, "${arr.length()} file(s)", JSONObject().put("files", arr))
            }
            "workspace_search" -> {
                val arr = JSONArray(workspace.searchFiles(args.optString("query")))
                done(true, "${arr.length()} match(es)", JSONObject().put("matches", arr))
            }
            "workspace_delete_file" -> {
                val (ok, msg) = workspace.deleteFile(args.optString("path"))
                SentinelAuditLog.record(owner, "workspace_delete_file", args.optString("path"), SafetyGuard.Risk.CONFIRM_RECOMMENDED, if (ok) "OK" else "FAIL", msg)
                done(ok, msg, null)
            }
            "collection_add" -> {
                val (ok, msg) = workspace.addToCollection(args.optString("collection"), args.optString("item"))
                done(ok, msg, null)
            }
            "collection_list" -> {
                val arr = workspace.listCollections()
                done(true, "${arr.length()} collection(s)", JSONObject().put("collections", arr))
            }
            "collection_delete" -> {
                val ok = workspace.deleteCollection(args.optString("collection"))
                done(ok, if (ok) "Collection deleted" else "Collection not found", null)
            }
            // --- Deterministic Compute & Dev Utilities ---
            "calculate_math" -> {
                val expr = args.optString("expression")
                runCatching { LocalComputeTools.evaluateMath(expr) }
                    .onSuccess { done(true, "$expr = $it", JSONObject().put("result", it)) }
                    .onFailure { done(false, it.message ?: "Math error", null) }
            }
            "convert_units" -> {
                val v = args.optDouble("value", Double.NaN)
                val from = args.optString("from")
                val to = args.optString("to")
                runCatching { LocalComputeTools.convertUnit(v, from, to) }
                    .onSuccess { done(true, "$v $from = $it $to", JSONObject().put("result", it).put("unit", to)) }
                    .onFailure { done(false, it.message ?: "Conversion error", null) }
            }
            "text_dev_tool" -> {
                runCatching {
                    LocalComputeTools.textTool(args.optString("op"), args.optString("input"), args.optString("extra"))
                }.onSuccess { done(true, "Computed ${args.optString("op")}", it) }
                    .onFailure { done(false, it.message ?: "Utility error", null) }
            }
            // --- Web Fetch, Weather & Webhooks ---
            "web_fetch" -> {
                val url = args.optString("url")
                Thread({
                    val res = WebAndWeatherClient.fetchPageText(url)
                    SentinelAuditLog.record(owner, "web_fetch", url, SafetyGuard.Risk.LOW, if (res.optBoolean("ok")) "OK" else "FAIL", "HTTP ${res.optInt("status")}")
                    main.post { done(res.optBoolean("ok"), if (res.optBoolean("ok")) "Fetched $url" else res.optString("error"), res) }
                }, "Jarvis-WebFetch").start()
            }
            "get_weather" -> {
                val city = args.optString("city", "New Delhi")
                Thread({
                    val res = WebAndWeatherClient.getWeather(city)
                    main.post { done(res.optBoolean("ok"), if (res.optBoolean("ok")) "Weather for ${res.optString("location")}" else res.optString("error"), res) }
                }, "Jarvis-Weather").start()
            }
            "http_webhook" -> {
                val url = args.optString("url")
                val method = args.optString("method", "GET")
                val body = args.optString("body")
                Thread({
                    val res = WebAndWeatherClient.runWebhook(url, method, body)
                    SentinelAuditLog.record(owner, "http_webhook:$method", url, SafetyGuard.Risk.CONFIRM_RECOMMENDED, if (res.optBoolean("ok")) "OK" else "FAIL", "HTTP ${res.optInt("status")}")
                    main.post { done(res.optBoolean("ok"), if (res.optBoolean("ok")) "Webhook OK (${res.optInt("status")})" else res.optString("error"), res) }
                }, "Jarvis-Webhook").start()
            }
            // --- Telemetry, Briefing, Sensors, Contacts, Camera, Haptics, Share, Clipboard, Audit ---
            "get_daily_briefing" -> {
                val b = DeviceTelemetry.buildDailyBriefing(owner, workspace, memory)
                done(true, b.optString("greeting"), b)
            }
            "get_full_telemetry" -> {
                val t = DeviceTelemetry.getFullTelemetry(owner)
                done(true, "Telemetry ready", t)
            }
            "get_ambient_light" -> {
                Thread({
                    val lux = DeviceTelemetry.readAmbientLightLux(owner)
                    main.post {
                        if (lux != null) done(true, "Ambient light: $lux lux", JSONObject().put("lux", lux))
                        else done(false, "Ambient light sensor unavailable", null)
                    }
                }, "Jarvis-LightSensor").start()
            }
            "search_contacts" -> {
                val res = DeviceTelemetry.searchContacts(owner, args.optString("query"))
                done(res.optBoolean("ok"), if (res.optBoolean("ok")) "Found ${res.optInt("count")} contact(s)" else res.optString("error"), res)
            }
            "open_camera" -> {
                val ok = DeviceTelemetry.openCamera(owner, args.optString("mode", "photo"))
                done(ok, if (ok) "Camera opened" else "Could not open camera", null)
            }
            "vibrate" -> {
                val ok = DeviceTelemetry.vibrate(owner, args.optString("pattern", "confirm"))
                done(ok, if (ok) "Vibrated" else "Vibrator unavailable", null)
            }
            "share_text" -> {
                val ok = workspace.shareText(args.optString("title", "Unique JARVIS"), args.optString("text"))
                done(ok, if (ok) "Opened Share Sheet" else "Could not share", null)
            }
            "get_clipboard" -> {
                val cm = owner.getSystemService(ClipboardManager::class.java)
                val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(owner)?.toString().orEmpty()
                val safe = SafetyGuard.redactSecrets(clip.take(1500))
                done(true, "Read clipboard (${clip.length} chars)", JSONObject().put("text", safe).put("redacted", safe != clip.take(1500)))
            }
            "get_audit_log" -> {
                val logs = SentinelAuditLog.recent(owner, 30)
                done(true, "${logs.length()} audit entries", JSONObject().put("entries", logs))
            }
            else -> done(false, "Unknown tool: ${call.name}", null)
        }
    }

    private fun launchAppByName(query: String): Pair<Boolean, String> {
        if (query.isBlank()) return false to "App name cannot be empty"
        val pm = owner.packageManager
        val q = query.lowercase(Locale.ROOT)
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

    fun sendTextCommand(text: String): Boolean {
        val clean = SafetyGuard.sanitizeInputText(text.trim(), 2000)
        if (clean.isEmpty() || !live.get()) return false
        memory.recordCommand(clean)
        agent.transition(AgentStateMachine.State.UNDERSTANDING, clean.take(40))
        SessionLog.add("UserCmd", SafetyGuard.redactSecrets(clean).take(100))
        return sendJson(GeminiProtocol.textMessage(clean))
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
        capture?.requestFreshFrame(500L)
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
        agent.cancelActive("Session ended")
        main.removeCallbacksAndMessages(null)
        capture?.close()
        capture = null
        audio?.close()
        audio = null
        runCatching { socketRef.getAndSet(null)?.close(1000, "Session ended") }
        runCatching { client.dispatcher.executorService.shutdown() }
    }
}
