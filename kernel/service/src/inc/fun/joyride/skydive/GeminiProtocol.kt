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

    const val SYSTEM_INSTRUCTION =
        "You are Joy, a fast, friendly AI assistant running live on the user's Android phone. " +
            "You receive live screenshots of the phone screen (at roughly 1 frame per second) and real-time microphone audio. " +
            "You can control the phone directly using your tool functions:\n" +
            "- tap(x, y, long_press): tap or long-press at normalized coordinates x in [0,1000] (left to right), y in [0,1000] (top to bottom).\n" +
            "- swipe(from_x, from_y, to_x, to_y): swipe smoothly between two normalized points.\n" +
            "- scroll(direction, amount): scroll 'up', 'down', 'left', or 'right' ('small', 'medium', or 'large').\n" +
            "- type_text(text): type text into the currently focused editable field.\n" +
            "- press_key(key): press 'back', 'enter', 'backspace', 'delete', 'home', 'recents', 'all_apps', 'tab', or 'select_all'.\n" +
            "- show_label(text): show a short floating banner on screen to point something out.\n" +
            "- draw_annotation(points, color, text): draw an ink highlight stroke or caption pill on screen using normalized [x,y] points.\n" +
            "- clear_annotations(): clear any drawn ink annotations.\n" +
            "- stop_session(reason): end the live session when the user asks you to stop or says goodbye.\n\n" +
            "Be concise, natural, and responsive in voice. Confirm actions briefly as you perform them. " +
            "Wait to inspect the updated screenshot after each tap, swipe, or scroll before taking the next step. " +
            "Never ask for or enter passwords, PINs, or payment details. If a screen blocks control, politely ask the user to handle that step."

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
                "tap",
                "Tap a point on the screen. Coordinates are normalized from 0 to 1000.",
                mapOf(
                    "x" to intProp("Horizontal position left to right"),
                    "y" to intProp("Vertical position top to bottom"),
                    "long_press" to boolProp("If true, perform a long press (right-click) instead of a quick tap.")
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
                        "Direction to scroll the view content (e.g. 'down' reveals content further down).",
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
                "Insert text into the currently focused editable text field (not for passwords).",
                mapOf("text" to strProp("The exact text to type.")),
                listOf("text")
            )
        )
        put(
            fn(
                "press_key",
                "Press a navigation or editing key.",
                mapOf(
                    "key" to strProp(
                        "Key to press.",
                        listOf("back", "enter", "backspace", "delete", "home", "recents", "all_apps", "tab", "select_all")
                    )
                ),
                listOf("key")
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

    fun setupMessage(model: String, voiceName: String, systemInstruction: String = SYSTEM_INSTRUCTION): String {
        val modelPath = if (model.startsWith("models/")) model else "models/$model"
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
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction)))
            )
            .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", toolDeclarations())))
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
    }

    fun parseServerMessage(rawJson: String): List<ServerEvent> {
        val events = mutableListOf<ServerEvent>()
        val root = JSONObject(rawJson)
        if (root.has("setupComplete")) {
            events.add(ServerEvent.SetupComplete)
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
