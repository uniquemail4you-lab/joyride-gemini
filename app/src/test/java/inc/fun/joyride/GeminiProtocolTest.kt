package inc.`fun`.joyride

import inc.`fun`.joyride.skydive.FullAutomationEngine
import inc.`fun`.joyride.skydive.GeminiProtocol
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class GeminiProtocolTest {
    @Test fun setupMessageIncludesCompressionResumptionSearchFullAutoAndAllTools() {
        val raw = GeminiProtocol.setupMessage(
            model = "gemini-live-1",
            voiceName = "Aoede",
            systemInstruction = GeminiProtocol.buildSystemInstruction("Speak Hinglish.", fullAutoMode = true),
            enableGoogleSearch = true,
            resumptionHandle = "resume-123"
        )
        val root = JSONObject(raw)
        val setup = root.getJSONObject("setup")
        assertEquals("models/gemini-live-1", setup.getString("model"))
        assertTrue(setup.getJSONObject("contextWindowCompression").has("slidingWindow"))
        assertEquals("resume-123", setup.getJSONObject("sessionResumption").getString("handle"))

        val gen = setup.getJSONObject("generationConfig")
        assertEquals("AUDIO", gen.getJSONArray("responseModalities").getString(0))
        assertEquals(
            "Aoede",
            gen.getJSONObject("speechConfig").getJSONObject("voiceConfig")
                .getJSONObject("prebuiltVoiceConfig").getString("voiceName")
        )
        val tools = setup.getJSONArray("tools")
        assertTrue(tools.getJSONObject(0).has("googleSearch"))
        val decls = tools.getJSONObject(1).getJSONArray("functionDeclarations")
        val names = (0 until decls.length()).map { decls.getJSONObject(it).getString("name") }.toSet()
        assertTrue(
            names.containsAll(
                setOf(
                    "run_steps", "close_all_apps", "tap_text", "scroll_until_text",
                    "open_app", "get_installed_apps", "open_url", "youtube_search",
                    "web_search", "maps_navigate", "whatsapp_message", "dial_number",
                    "toggle_flashlight", "set_volume", "set_brightness", "set_auto_rotate",
                    "media_control", "set_alarm", "set_timer", "open_settings",
                    "read_screen_text", "get_device_status", "clipboard_copy", "wait",
                    "tap", "swipe", "scroll", "type_text", "press_key",
                    "show_label", "draw_annotation", "clear_annotations", "stop_session"
                )
            )
        )
        val sysText = setup.getJSONObject("systemInstruction").getJSONArray("parts")
            .getJSONObject(0).getString("text")
        assertTrue(sysText.contains("FULL AUTO MODE IS ON"))
        assertTrue(sysText.contains("Speak Hinglish."))
    }

    @Test fun setupMessageOmitsGoogleSearchWhenDisabled() {
        val setup = JSONObject(
            GeminiProtocol.setupMessage("gemini-4-live", "Puck", enableGoogleSearch = false)
        ).getJSONObject("setup")
        val tools = setup.getJSONArray("tools")
        assertEquals(1, tools.length())
        assertTrue(tools.getJSONObject(0).has("functionDeclarations"))
        assertFalse(setup.getJSONObject("sessionResumption").has("handle"))
    }

    @Test fun clearAllDetectionCoversMajorOemsAndHindi() {
        assertTrue(FullAutomationEngine.isClearAllLabel("Clear all"))
        assertTrue(FullAutomationEngine.isClearAllLabel("Close all"))
        assertTrue(FullAutomationEngine.isClearAllLabel("Dismiss all"))
        assertTrue(FullAutomationEngine.isClearAllLabel("सब हटाएं"))
        assertTrue(FullAutomationEngine.isClearAllLabel("सभी बंद करें"))
        assertFalse(FullAutomationEngine.isClearAllLabel("YouTube"))

        assertTrue(FullAutomationEngine.isClearAllResourceId("com.android.systemui:id/button_clear_all"))
        assertTrue(FullAutomationEngine.isClearAllResourceId("com.miui.home:id/clearAnimView"))
        assertTrue(FullAutomationEngine.isClearAllResourceId("com.sec.android.app.launcher:id/clear_all_button"))
        assertFalse(FullAutomationEngine.isClearAllResourceId("com.android.systemui:id/clock"))
    }

    @Test fun realtimeMediaAndAudioStreamEndPayloadsMatchBidiSpec() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        val audioJson = JSONObject(GeminiProtocol.audioChunkMessage(pcm))
        val audioBlob = audioJson.getJSONObject("realtimeInput").getJSONObject("audio")
        assertEquals("audio/pcm;rate=16000", audioBlob.getString("mimeType"))
        assertArrayEquals(pcm, Base64.getDecoder().decode(audioBlob.getString("data")))

        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        val videoJson = JSONObject(GeminiProtocol.videoFrameMessage(jpeg))
        val videoBlob = videoJson.getJSONObject("realtimeInput").getJSONObject("video")
        assertEquals("image/jpeg", videoBlob.getString("mimeType"))
        assertArrayEquals(jpeg, Base64.getDecoder().decode(videoBlob.getString("data")))

        val endJson = JSONObject(GeminiProtocol.audioStreamEndMessage())
        assertTrue(endJson.getJSONObject("realtimeInput").getBoolean("audioStreamEnd"))
    }

    @Test fun parseServerEventsHandlesSetupAudioResumptionErrorsAndToolCalls() {
        val msg = JSONObject()
            .put("setupComplete", JSONObject())
            .put("error", JSONObject().put("message", "Quota exceeded"))
            .put("sessionResumptionUpdate", JSONObject().put("newHandle", "h-999").put("resumable", true))
            .put(
                "serverContent",
                JSONObject()
                    .put("interrupted", true)
                    .put("turnComplete", true)
                    .put("outputTranscription", JSONObject().put("text", "Hi!"))
                    .put(
                        "modelTurn",
                        JSONObject().put(
                            "parts",
                            JSONArray().put(
                                JSONObject().put(
                                    "inlineData",
                                    JSONObject()
                                        .put("mimeType", "audio/pcm;rate=24000")
                                        .put("data", Base64.getEncoder().encodeToString(byteArrayOf(5, 6)))
                                )
                            )
                        )
                    )
            )
            .put(
                "toolCall",
                JSONObject().put(
                    "functionCalls",
                    JSONArray().put(
                        JSONObject()
                            .put("id", "call-1")
                            .put("name", "close_all_apps")
                            .put("args", JSONObject())
                    )
                )
            )
            .toString()

        val events = GeminiProtocol.parseServerMessage(msg)
        assertTrue(events.any { it is GeminiProtocol.ServerEvent.SetupComplete })
        assertTrue(events.any { it is GeminiProtocol.ServerEvent.Interrupted })
        assertTrue(events.any { it is GeminiProtocol.ServerEvent.TurnComplete })
        assertEquals("Quota exceeded", events.filterIsInstance<GeminiProtocol.ServerEvent.ServerError>().single().message)
        val resumption = events.filterIsInstance<GeminiProtocol.ServerEvent.SessionResumption>().single()
        assertEquals("h-999", resumption.handle)
        assertTrue(resumption.resumable)
        assertEquals("Hi!", events.filterIsInstance<GeminiProtocol.ServerEvent.OutputTranscript>().single().text)
        assertArrayEquals(
            byteArrayOf(5, 6),
            events.filterIsInstance<GeminiProtocol.ServerEvent.AudioChunk>().single().pcm24k
        )
        val call = events.filterIsInstance<GeminiProtocol.ServerEvent.ToolCalls>().single().calls.single()
        assertEquals("call-1", call.id)
        assertEquals("close_all_apps", call.name)
    }

    @Test fun normToPixelAndCaptureSizeStaySafeAndEven() {
        assertEquals(0, GeminiProtocol.normToPixel(0.0, 540))
        assertEquals(539, GeminiProtocol.normToPixel(1000.0, 540))
        assertEquals(539, GeminiProtocol.normToPixel(9999.0, 540))
        assertEquals(0, GeminiProtocol.normToPixel(-5.0, 540))
        assertEquals(270, GeminiProtocol.normToPixel(Double.NaN, 540))

        val (pw, ph) = GeminiProtocol.captureSize(1080, 2400, 1024)
        assertEquals(0, pw % 2)
        assertEquals(0, ph % 2)
        assertTrue(ph <= 1024)
        assertTrue(ph > pw)

        val (lw, lh) = GeminiProtocol.captureSize(2400, 1080, 512)
        assertEquals(0, lw % 2)
        assertEquals(0, lh % 2)
        assertTrue(lw <= 512)
        assertTrue(lw > lh)
    }

    @Test fun scrollSwipeDirectionsAreConsistent() {
        val down = GeminiProtocol.scrollSwipe("down", "medium")
        assertTrue("scroll down drags finger upward", down[1] > down[3])
        val up = GeminiProtocol.scrollSwipe("up", "medium")
        assertTrue("scroll up drags finger downward", up[1] < up[3])
        val right = GeminiProtocol.scrollSwipe("right", "large")
        assertTrue("scroll right drags finger left", right[0] > right[2])
    }

    @Test fun geminiAuthHelpersMaskValidateAndParseErrors() {
        assertEquals("AIza••••6789", GeminiAuth.maskKey("AIzaSyDUMMY123456789"))
        assertFalse(GeminiAuth.isPlausibleKey("short"))
        assertFalse(GeminiAuth.isPlausibleKey("AIza has spaces in key 12345678"))
        assertTrue(GeminiAuth.isPlausibleKey("  AIzaSyDUMMY12345678901234567890  "))
        assertEquals(
            "API key not valid. Please pass a valid API key.",
            GeminiAuth.extractApiErrorMessage("""{"error":{"code":400,"message":"API key not valid. Please pass a valid API key."}}""")
        )
        assertNull(GeminiAuth.extractApiErrorMessage("not json"))
    }
}
