package inc.`fun`.joyride

import inc.`fun`.joyride.skydive.GeminiProtocol
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class GeminiProtocolTest {
    @Test fun setupMessageIncludesModelVoiceAndTools() {
        val raw = GeminiProtocol.setupMessage("gemini-live-1", "Aoede")
        val root = JSONObject(raw)
        val setup = root.getJSONObject("setup")
        assertEquals("models/gemini-live-1", setup.getString("model"))
        val gen = setup.getJSONObject("generationConfig")
        assertEquals("AUDIO", gen.getJSONArray("responseModalities").getString(0))
        assertEquals(
            "Aoede",
            gen.getJSONObject("speechConfig").getJSONObject("voiceConfig")
                .getJSONObject("prebuiltVoiceConfig").getString("voiceName")
        )
        val decls = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        val names = (0 until decls.length()).map { decls.getJSONObject(it).getString("name") }.toSet()
        assertTrue(names.containsAll(setOf("tap", "swipe", "scroll", "type_text", "press_key", "show_label", "draw_annotation", "clear_annotations", "stop_session")))
    }

    @Test fun realtimeMediaPayloadsMatchBidiSpec() {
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
    }

    @Test fun parseServerEventsHandlesSetupAudioInterruptAndToolCalls() {
        val msg = JSONObject()
            .put("setupComplete", JSONObject())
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
                            .put("name", "tap")
                            .put("args", JSONObject().put("x", 500).put("y", 250))
                    )
                )
            )
            .toString()

        val events = GeminiProtocol.parseServerMessage(msg)
        assertTrue(events.any { it is GeminiProtocol.ServerEvent.SetupComplete })
        assertTrue(events.any { it is GeminiProtocol.ServerEvent.Interrupted })
        assertTrue(events.any { it is GeminiProtocol.ServerEvent.TurnComplete })
        assertEquals("Hi!", events.filterIsInstance<GeminiProtocol.ServerEvent.OutputTranscript>().single().text)
        assertArrayEquals(
            byteArrayOf(5, 6),
            events.filterIsInstance<GeminiProtocol.ServerEvent.AudioChunk>().single().pcm24k
        )
        val call = events.filterIsInstance<GeminiProtocol.ServerEvent.ToolCalls>().single().calls.single()
        assertEquals("call-1", call.id)
        assertEquals("tap", call.name)
        assertEquals(500, call.args.getInt("x"))
    }

    @Test fun normToPixelAndCaptureSizeStaySafeAndEven() {
        assertEquals(0, GeminiProtocol.normToPixel(0.0, 540))
        assertEquals(539, GeminiProtocol.normToPixel(1000.0, 540))
        assertEquals(539, GeminiProtocol.normToPixel(9999.0, 540))
        assertEquals(0, GeminiProtocol.normToPixel(-5.0, 540))
        assertEquals(270, GeminiProtocol.normToPixel(Double.NaN, 540))

        val (pw, ph) = GeminiProtocol.captureSize(1080, 2400)
        assertEquals(0, pw % 2)
        assertEquals(0, ph % 2)
        assertTrue(ph <= 768)
        assertTrue(ph > pw)

        val (lw, lh) = GeminiProtocol.captureSize(2400, 1080)
        assertEquals(0, lw % 2)
        assertEquals(0, lh % 2)
        assertTrue(lw <= 768)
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

    @Test fun geminiAuthHelpersMaskAndValidateKeys() {
        assertEquals("AIza••••6789", GeminiAuth.maskKey("AIzaSyDUMMY123456789"))
        assertFalse(GeminiAuth.isPlausibleKey("short"))
        assertFalse(GeminiAuth.isPlausibleKey("AIza has spaces in key 12345678"))
        assertTrue(GeminiAuth.isPlausibleKey("  AIzaSyDUMMY12345678901234567890  "))
    }
}
