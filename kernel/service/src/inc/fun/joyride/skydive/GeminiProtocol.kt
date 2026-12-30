package inc.`fun`.joyride.skydive

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import kotlin.math.roundToInt

/** Pure JSON codec for Gemini Live API (BidiGenerateContent over WebSocket). */
internal object GeminiProtocol {
    const val WS_BASE_URL =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    const val INPUT_AUDIO_MIME = "audio/pcm;rate=16000"
    const val INPUT_AUDIO_RATE = 16_000
    const val OUTPUT_AUDIO_RATE = 24_000
    const val VIDEO_MIME = "image/jpeg"
    const val NORM_MAX = 1000.0

    const val BASE_SYSTEM_INSTRUCTION =
        "You are Joy, an autonomous, ultra-fast AI automation assistant living inside the user's Android phone. " +
            "You see the screen live (~1 fps) and hear real-time voice audio. Execute multi-step Android tasks smoothly end-to-end!\n\n" +
            "Best tools (ALWAYS prefer semantic tools over pixel guessing):\n" +
            "- run_steps(steps): execute an ordered sequence of multiple actions in ONE call (e.g. open_app -> wait -> tap_text -> type_text -> press_key). Use this whenever a task needs 2+ steps!\n" +
            "- close_all_apps(): dedicated OEM-aware cleaner to open Recents and close/clear ALL background apps automatically (works on Pixel, Samsung, Xiaomi/MIUI/HyperOS, OnePlus, Vivo, Realme/Oppo).\n" +
            "- tap_text(text, exact, index, long_press): find and tap any visible button/label/icon across ALL windows by text or content description. Much more accurate than pixel tap()!\n" +
            "- scroll_until_text(text, direction, max_scrolls, tap_if_found): automatically scroll until text appears and optionally tap it.\n" +
            "- open_app(app_name): launch any installed app directly.\n" +
            "- get_installed_apps(): list installed apps if unsure of an app name.\n" +
            "- youtube_search(query) / web_search(query) / maps_navigate(destination) / whatsapp_message(phone, text) / dial_number(phone) / open_url(url).\n" +
            "- toggle_flashlight(on) / set_volume(stream, percent) / set_brightness(percent) / set_auto_rotate(enabled) / media_control(action).\n" +
            "- set_alarm(hour, minute, label) / set_timer(seconds, label) / open_settings(section).\n" +
            "- read_screen_text(): inspect all visible non-password text and clickable elements with normalized [x, y] centers.\n" +
            "- tap(x, y, long_press) / swipe(from_x, from_y, to_x, to_y) / scroll(direction, amount): normalized 0..1000 coordinates.\n" +
            "- type_text(text, submit): type into focused or first visible editable field; submit=true hits Search/Go/Send/Enter.\n" +
            "- press_key(key): back, enter, backspace, delete, home, recents, all_apps, notifications, quick_settings, volume_up, volume_down, tab, select_all.\n" +
            "- clipboard_copy(text) / get_device_status() / wait(ms) / show_label(text) / draw_annotation(...) / clear_annotations() / stop_session(reason).\n\n" +
            "Execution Rules:\n" +
            "- Plan and complete the FULL multi-step task right away.\n" +
            "- Speak briefly as you finish (do not narrate unnecessary chatter).\n" +
            "- Never read, ask for, or type passwords, PINs, OTPs, or payment card details."

    fun buildSystemInstruction(
        languageInstruction: String? = null,
        fullAutoMode: Boolean = true
    ): String {
        val sb = StringBuilder(BASE_SYSTEM_INSTRUCTION)
        if (fullAutoMode) {
            sb.append(
                "\n- FULL AUTO MODE IS ON: When the user asks you to perform normal phone tasks " +
                    "(opening apps, closing background apps, searching, navigating, toggling settings, " +
                    "adjusting volume/brightness/flashlight, setting alarms/timers, playing media, scrolling), " +
                    "EXECUTE ALL STEPS IMMEDIATELY without asking for confirmation or permission between steps. " +
                    "Only pause and ask the user if an OS security/password/payment/irreversible delete confirmation appears."
            )
        }
        if (!languageInstruction.isNullOrBlank()) {
            sb.append("\n- Language preference: ").append(languageInstruction)
        }
        return sb.toString()
    }

    fun webSocketUrl(apiKey: String): String =
        "$WS_BASE_URL?key=${java.net.URLEncoder.encode(apiKey.trim(), "UTF-8")}"

    fun normToPixel(norm: Double, size: Int): Int {
        if (!norm.isFinite() || size <= 0) return (size / 2).coerceAtLeast(0)
        return ((norm.coerceIn(0.0, NORM_MAX) / NORM_MAX) * (size - 1)).roundToInt().coerceIn(0, size - 1)
    }

    fun captureSize(width: Int, height: Int, maxLongEdge: Int = JoyrideTiming.MAX_CAPTURE_LONG_EDGE): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 540 to 960
        val long = maxOf(width, height)
        val short = minOf(width, height)
        val scale = minOf(1.0, maxLongEdge.toDouble() / long.toDouble())
        val scaledLong = ((long * scale).roundToInt() / 2) * 2
        val scaledShort = ((short * scale).roundToInt() / 2) * 2
        val l = scaledLong.coerceAtLeast(2)
        val s = scaledShort.coerceAtLeast(2)
        return if (width > height) l to s else s to l
    }

    private fun intProp(description: String, min: Int = 0, max: Int = 1000) = JSONObject()
        .put("type", "INTEGER")
        .put("description", "$description ($min to $max)")

    private fun strProp(description: String, enumValues: List<String>? = null) = JSONObject().apply {
        put("type", "STRING")
        put("description", description)
        if (enumValues != null) put("enum", JSONArray(enumValues))
    }

    private fun boolProp(description: String) = JSONObject()
        .put("type", "BOOLEAN")
        .put("description", description)

    private fun fn(name: String, description: String, props: Map<String, JSONObject>, required: List<String>) =
        JSONObject()
            .put("name", name)
            .put("description", description)
            .put(
                "parameters",
                JSONObject()
                    .put("type", "OBJECT")
                    .put("properties", JSONObject().apply { props.forEach { (k, v) -> put(k, v) } })
                    .put("required", JSONArray(required))
            )

    fun toolDeclarations(): JSONArray = JSONArray().apply {
        put(
            fn(
                "run_steps",
                "Execute a sequence of 2 to 15 Android actions strictly one after another in a single turn. Ideal for full multi-step workflows.",
                mapOf(
                    "steps" to JSONObject()
                        .put("type", "ARRAY")
                        .put("description", "Ordered list of step objects. Each object has 'tool' (name of another tool) and 'args' (object of arguments for that tool).")
                        .put(
                            "items",
                            JSONObject()
                                .put("type", "OBJECT")
                                .put(
                                    "properties",
                                    JSONObject()
                                        .put("tool", strProp("Tool name to execute (e.g. open_app, wait, tap_text, type_text, scroll, press_key, close_all_apps, read_screen_text)."))
                                        .put("args", JSONObject().put("type", "OBJECT").put("description", "Arguments object for that tool."))
                                )
                                .put("required", JSONArray().put("tool"))
                        )
                ),
                listOf("steps")
            )
        )
        put(
            fn(
                "close_all_apps",
                "Open Recents and automatically close/clear ALL background apps (supports Pixel, Samsung One UI, Xiaomi/MIUI/HyperOS, OnePlus, Vivo, Realme/Oppo, and Hindi labels).",
                emptyMap(),
                emptyList()
            )
        )
        put(
            fn(
                "tap_text",
                "Find and click a visible button, menu item, or label on screen across all active windows by text or content description.",
                mapOf(
                    "text" to strProp("Text or button label to find and click."),
                    "exact" to boolProp("If true, require exact text match."),
                    "index" to intProp("Which matching element to tap (0 for first)", 0, 20),
                    "long_press" to boolProp("If true, long-press the matched element.")
                ),
                listOf("text")
            )
        )
        put(
            fn(
                "scroll_until_text",
                "Scroll repeatedly until target text appears on screen, and optionally tap it immediately.",
                mapOf(
                    "text" to strProp("Target text to find."),
                    "direction" to strProp("Scroll direction.", listOf("down", "up", "left", "right")),
                    "max_scrolls" to intProp("Maximum scroll attempts", 1, 10),
                    "tap_if_found" to boolProp("Tap the element right away once found.")
                ),
                listOf("text")
            )
        )
        put(
            fn(
                "open_app",
                "Launch an installed Android app directly by display name or package name.",
                mapOf("app_name" to strProp("App name (e.g. YouTube, WhatsApp, Chrome, Settings, Maps).")),
                listOf("app_name")
            )
        )
        put(
            fn(
                "get_installed_apps",
                "List installed launchable apps on this phone.",
                emptyMap(),
                emptyList()
            )
        )
        put(
            fn(
                "open_url",
                "Open an HTTP/HTTPS URL directly.",
                mapOf("url" to strProp("Full URL starting with https:// or http://.")),
                listOf("url")
            )
        )
        put(
            fn(
                "youtube_search",
                "Open YouTube search results directly for a query.",
                mapOf("query" to strProp("Song, video, or channel to search on YouTube.")),
                listOf("query")
            )
        )
        put(
            fn(
                "web_search",
                "Open a Google web search directly in the browser.",
                mapOf("query" to strProp("Search query.")),
                listOf("query")
            )
        )
        put(
            fn(
                "maps_navigate",
                "Launch Google Maps navigation or search for a destination.",
                mapOf("destination" to strProp("Place or address.")),
                listOf("destination")
            )
        )
        put(
            fn(
                "whatsapp_message",
                "Open WhatsApp with a pre-filled message (optionally to a specific phone number with country code).",
                mapOf(
                    "phone" to strProp("Optional phone number with country code (e.g. 919876543210)."),
                    "text" to strProp("Message text to pre-fill.")
                ),
                listOf("text")
            )
        )
        put(
            fn(
                "dial_number",
                "Open the phone dialer with a number ready to call.",
                mapOf("phone" to strProp("Phone number to dial.")),
                listOf("phone")
            )
        )
        put(
            fn(
                "toggle_flashlight",
                "Turn the rear camera flashlight/torch on or off immediately.",
                mapOf("on" to boolProp("True to turn on, false to turn off.")),
                listOf("on")
            )
        )
        put(
            fn(
                "set_volume",
                "Set device volume percentage for a stream.",
                mapOf(
                    "stream" to strProp("Audio stream.", listOf("media", "ring", "alarm", "notification", "call")),
                    "percent" to intProp("Target volume percentage", 0, 100)
                ),
                listOf("stream", "percent")
            )
        )
        put(
            fn(
                "set_brightness",
                "Set screen brightness percentage (requires Modify System Settings permission).",
                mapOf("percent" to intProp("Target brightness percentage", 1, 100)),
                listOf("percent")
            )
        )
        put(
            fn(
                "set_auto_rotate",
                "Enable or lock screen auto-rotation (requires Modify System Settings permission).",
                mapOf("enabled" to boolProp("True to enable auto-rotate, false to lock.")),
                listOf("enabled")
            )
        )
        put(
            fn(
                "media_control",
                "Control currently playing music or video.",
                mapOf("action" to strProp("Playback action.", listOf("play", "pause", "toggle", "next", "previous", "stop"))),
                listOf("action")
            )
        )
        put(
            fn(
                "set_alarm",
                "Create an alarm directly in the Clock app.",
                mapOf(
                    "hour" to intProp("Hour in 24-hour format", 0, 23),
                    "minute" to intProp("Minute", 0, 59),
                    "label" to strProp("Optional alarm label.")
                ),
                listOf("hour", "minute")
            )
        )
        put(
            fn(
                "set_timer",
                "Start a countdown timer directly in the Clock app.",
                mapOf(
                    "seconds" to intProp("Duration in seconds", 1, 86400),
                    "label" to strProp("Optional timer label.")
                ),
                listOf("seconds")
            )
        )
        put(
            fn(
                "open_settings",
                "Jump straight to a specific Android Settings page.",
                mapOf(
                    "section" to strProp(
                        "Settings section.",
                        listOf(
                            "wifi", "bluetooth", "mobile_data", "hotspot", "airplane", "display",
                            "sound", "battery", "storage", "apps", "location", "notifications",
                            "dark_mode", "accessibility", "security", "date_time", "default_apps",
                            "developer", "main"
                        )
                    )
                ),
                listOf("section")
            )
        )
        put(
            fn(
                "read_screen_text",
                "Read visible non-password text and clickable elements across active windows with normalized [x, y] centers.",
                emptyMap(),
                emptyList()
            )
        )
        put(
            fn(
                "tap",
                "Tap a point on the screen. Coordinates are normalized from 0 to 1000.",
                mapOf(
                    "x" to intProp("Horizontal position left to right"),
                    "y" to intProp("Vertical position top to bottom"),
                    "long_press" to boolProp("If true, perform a long press instead of a quick tap.")
                ),
                listOf("x", "y")
            )
        )
        put(
            fn(
                "swipe",
                "Swipe or drag from one point to another on the screen using normalized 0..1000 coordinates.",
                mapOf(
                    "from_x" to intProp("Start horizontal position"),
                    "from_y" to intProp("Start vertical position"),
                    "to_x" to intProp("End horizontal position"),
                    "to_y" to intProp("End vertical position")
                ),
                listOf("from_x", "from_y", "to_x", "to_y")
            )
        )
        put(
            fn(
                "scroll",
                "Scroll the current screen in a direction.",
                mapOf(
                    "direction" to strProp(
                        "Direction to scroll the view content ('down' reveals content further down).",
                        listOf("up", "down", "left", "right")
                    ),
                    "amount" to strProp("How far to scroll.", listOf("small", "medium", "large"))
                ),
                listOf("direction")
            )
        )
        put(
            fn(
                "type_text",
                "Insert text into the focused (or first visible) editable text field (not for passwords).",
                mapOf(
                    "text" to strProp("The exact text to type."),
                    "submit" to boolProp("If true, press Search/Go/Send/Enter immediately after typing.")
                ),
                listOf("text")
            )
        )
        put(
            fn(
                "press_key",
                "Press a system navigation, hardware, or editing key.",
                mapOf(
                    "key" to strProp(
                        "Key to press.",
                        listOf(
                            "back", "enter", "backspace", "delete", "home", "recents", "all_apps",
                            "notifications", "quick_settings", "volume_up", "volume_down", "tab", "select_all"
                        )
                    )
                ),
                listOf("key")
            )
        )
        put(
            fn(
                "clipboard_copy",
                "Copy text to the device clipboard.",
                mapOf("text" to strProp("Text to copy.")),
                listOf("text")
            )
        )
        put(
            fn(
                "get_device_status",
                "Get current battery percentage, charging status, foreground app package, orientation, and local time.",
                emptyMap(),
                emptyList()
            )
        )
        put(
            fn(
                "wait",
                "Pause briefly to let an app, page, or animation finish loading.",
                mapOf("ms" to intProp("Duration in milliseconds", 100, 5000)),
                listOf("ms")
            )
        )
        put(
            fn(
                "show_label",
                "Display a brief floating banner message near the top of the screen.",
                mapOf("text" to strProp("Short text to show to the user.")),
                listOf("text")
            )
        )
        put(
            fn(
                "draw_annotation",
                "Draw a highlight stroke or floating caption on the screen over the current app.",
                mapOf(
                    "points" to JSONObject()
                        .put("type", "ARRAY")
                        .put("description", "List of normalized [x, y] coordinate pairs (0..1000). Use 1 pair with text for a caption, or 2+ pairs for a stroke.")
                        .put(
                            "items",
                            JSONObject()
                                .put("type", "ARRAY")
                                .put("items", JSONObject().put("type", "INTEGER"))
                        ),
                    "color" to strProp("Color name such as blue, cyan, purple, green, yellow, orange, red, pink, or white."),
                    "text" to strProp("Optional short caption text when drawing a single-point callout.")
                ),
                listOf("points")
            )
        )
        put(
            fn(
                "clear_annotations",
                "Clear all ink highlights and captions from the screen.",
                emptyMap(),
                emptyList()
            )
        )
        put(
            fn(
                "stop_session",
                "End the live Joyride session and stop screen sharing.",
                mapOf("reason" to strProp("Optional short reason.")),
                emptyList()
            )
        )
    }

    fun setupMessage(
        model: String,
        voiceName: String,
        systemInstruction: String = BASE_SYSTEM_INSTRUCTION,
        enableGoogleSearch: Boolean = true,
        resumptionHandle: String? = null
    ): String {
        val modelPath = if (model.startsWith("models/")) model else "models/$model"
        val tools = JSONArray()
        if (enableGoogleSearch) {
            tools.put(JSONObject().put("googleSearch", JSONObject()))
        }
        tools.put(JSONObject().put("functionDeclarations", toolDeclarations()))

        val resumption = JSONObject().apply {
            if (!resumptionHandle.isNullOrBlank()) put("handle", resumptionHandle)
        }

        val setup = JSONObject()
            .put("model", modelPath)
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put(
                        "speechConfig",
                        JSONObject().put(
                            "voiceConfig",
                            JSONObject().put(
                                "prebuiltVoiceConfig",
                                JSONObject().put("voiceName", voiceName)
                            )
                        )
                    )
            )
            // Required so audio+video sessions don't get hard-killed at 2 minutes!
            .put("contextWindowCompression", JSONObject().put("slidingWindow", JSONObject()))
            // Enables seamless reconnect when Google periodically sends GoAway.
            .put("sessionResumption", resumption)
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction)))
            )
            .put("tools", tools)
        return JSONObject().put("setup", setup).toString()
    }

    fun audioChunkMessage(pcmBytes: ByteArray): String {
        val b64 = Base64.getEncoder().encodeToString(pcmBytes)
        return JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject().put("data", b64).put("mimeType", INPUT_AUDIO_MIME)
            )
        ).toString()
    }

    fun audioStreamEndMessage(): String =
        JSONObject().put("realtimeInput", JSONObject().put("audioStreamEnd", true)).toString()

    fun videoFrameMessage(jpegBytes: ByteArray): String {
        val b64 = Base64.getEncoder().encodeToString(jpegBytes)
        return JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "video",
                JSONObject().put("data", b64).put("mimeType", VIDEO_MIME)
            )
        ).toString()
    }

    fun textMessage(text: String): String =
        JSONObject().put("realtimeInput", JSONObject().put("text", text)).toString()

    data class FunctionCall(val id: String, val name: String, val args: JSONObject)
    data class FunctionResult(val id: String, val name: String, val response: JSONObject)

    fun toolResponseMessage(results: List<FunctionResult>): String {
        val array = JSONArray()
        for (res in results) {
            array.put(
                JSONObject()
                    .put("id", res.id)
                    .put("name", res.name)
                    .put("response", res.response)
            )
        }
        return JSONObject().put("toolResponse", JSONObject().put("functionResponses", array)).toString()
    }

    sealed class ServerEvent {
        object SetupComplete : ServerEvent()
        data class AudioChunk(val pcm24k: ByteArray) : ServerEvent()
        data class OutputTranscript(val text: String) : ServerEvent()
        data class InputTranscript(val text: String) : ServerEvent()
        object Interrupted : ServerEvent()
        object TurnComplete : ServerEvent()
        data class ToolCalls(val calls: List<FunctionCall>) : ServerEvent()
        data class ToolCallCancellation(val ids: List<String>) : ServerEvent()
        data class GoAway(val timeLeft: String?) : ServerEvent()
        data class SessionResumption(val handle: String?, val resumable: Boolean) : ServerEvent()
        data class ServerError(val message: String) : ServerEvent()
    }

    fun parseServerMessage(rawJson: String): List<ServerEvent> {
        val events = mutableListOf<ServerEvent>()
        val root = JSONObject(rawJson)
        if (root.has("setupComplete")) {
            events.add(ServerEvent.SetupComplete)
        }
        root.optJSONObject("error")?.let { err ->
            val msg = err.optString("message").ifBlank { err.toString() }
            events.add(ServerEvent.ServerError(msg))
        }
        root.optJSONObject("sessionResumptionUpdate")?.let { upd ->
            val handle = upd.optString("newHandle").takeIf { it.isNotBlank() }
            val resumable = upd.optBoolean("resumable", handle != null)
            events.add(ServerEvent.SessionResumption(handle, resumable))
        }
        root.optJSONObject("serverContent")?.let { sc ->
            if (sc.optBoolean("interrupted", false)) {
                events.add(ServerEvent.Interrupted)
            }
            sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inline = part.optJSONObject("inlineData") ?: continue
                    val mime = inline.optString("mimeType")
                    val data = inline.optString("data")
                    if (data.isNotEmpty() && (mime.isEmpty() || mime.startsWith("audio/"))) {
                        runCatching { Base64.getDecoder().decode(data) }.getOrNull()?.let { bytes ->
                            events.add(ServerEvent.AudioChunk(bytes))
                        }
                    }
                }
            }
            sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
                events.add(ServerEvent.OutputTranscript(it))
            }
            sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
                events.add(ServerEvent.InputTranscript(it))
            }
            if (sc.optBoolean("turnComplete", false)) {
                events.add(ServerEvent.TurnComplete)
            }
        }
        root.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            val parsed = mutableListOf<FunctionCall>()
            for (i in 0 until calls.length()) {
                val c = calls.optJSONObject(i) ?: continue
                val id = c.optString("id")
                val name = c.optString("name")
                val args = c.optJSONObject("args") ?: JSONObject()
                if (name.isNotEmpty()) parsed.add(FunctionCall(id, name, args))
            }
            if (parsed.isNotEmpty()) events.add(ServerEvent.ToolCalls(parsed))
        }
        root.optJSONObject("toolCallCancellation")?.optJSONArray("ids")?.let { ids ->
            val list = (0 until ids.length()).mapNotNull { ids.optString(it).takeIf(String::isNotEmpty) }
            if (list.isNotEmpty()) events.add(ServerEvent.ToolCallCancellation(list))
        }
        root.optJSONObject("goAway")?.let { go ->
            events.add(ServerEvent.GoAway(go.optString("timeLeft").takeIf { it.isNotEmpty() }))
        }
        return events
    }

    /** Computes swipe endpoints for a normalized scroll direction and amount. */
    fun scrollSwipe(direction: String, amount: String?): IntArray {
        val distance = when (amount?.lowercase()) {
            "small" -> 220
            "large" -> 620
            else -> 420
        }
        val half = distance / 2
        return when (direction.lowercase()) {
            // Scroll down means content moves up (finger drags from lower y to upper y).
            "down" -> intArrayOf(500, (500 + half).coerceAtMost(900), 500, (500 - half).coerceAtLeast(100))
            "up" -> intArrayOf(500, (500 - half).coerceAtLeast(100), 500, (500 + half).coerceAtMost(900))
            "right" -> intArrayOf((500 + half).coerceAtMost(900), 500, (500 - half).coerceAtLeast(100), 500)
            "left" -> intArrayOf((500 - half).coerceAtLeast(100), 500, (500 + half).coerceAtMost(900), 500)
            else -> intArrayOf(500, (500 + half).coerceAtMost(900), 500, (500 - half).coerceAtLeast(100))
        }
    }
}
