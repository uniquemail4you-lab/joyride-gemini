package inc.`fun`.joyride.skydive.jarvis

import inc.`fun`.joyride.skydive.GeminiProtocol
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class JarvisUltraTest {

    @Test fun mathEvaluatorHandlesPrecedenceFunctionsAndErrors() {
        assertEquals(42.0, LocalComputeTools.evaluateMath("sqrt(144) + 15 * 2"), 1e-6)
        assertEquals(8.0, LocalComputeTools.evaluateMath("2^3"), 1e-6)
        assertEquals(1.0, LocalComputeTools.evaluateMath("sin(90)"), 1e-6)
        assertEquals(2.0, LocalComputeTools.evaluateMath("log(100)"), 1e-6)
        assertEquals(14.0, LocalComputeTools.evaluateMath("(3 + 4) * 2"), 1e-6)
        assertEquals(-5.0, LocalComputeTools.evaluateMath("-(2 + 3)"), 1e-6)
        try {
            LocalComputeTools.evaluateMath("10 / 0")
            fail("Expected division by zero exception")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test fun unitConverterHandlesAllPhysicalCategories() {
        assertEquals(1000.0, LocalComputeTools.convertUnit(1.0, "km", "m"), 1e-6)
        assertEquals(6.21371, LocalComputeTools.convertUnit(10.0, "km", "mi"), 1e-3)
        assertEquals(212.0, LocalComputeTools.convertUnit(100.0, "c", "f"), 1e-4)
        assertEquals(0.0, LocalComputeTools.convertUnit(273.15, "k", "c"), 1e-4)
        assertEquals(1024.0, LocalComputeTools.convertUnit(1.0, "gb", "mb"), 1e-4)
        assertEquals(10.0, LocalComputeTools.convertUnit(36.0, "kmh", "ms"), 1e-4)
        assertEquals(2.20462, LocalComputeTools.convertUnit(1.0, "kg", "lb"), 1e-3)
    }

    @Test fun textDevToolsWorkDeterministically() {
        val sha = LocalComputeTools.textTool("sha256", "hello").getString("output")
        assertEquals("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824", sha)

        val enc = LocalComputeTools.textTool("base64_encode", "JARVIS").getString("output")
        val dec = LocalComputeTools.textTool("base64_decode", enc).getString("output")
        assertEquals("JARVIS", dec)

        val wc = LocalComputeTools.textTool("word_count", "one two\nthree four")
        assertEquals(4, wc.getInt("words"))
        assertEquals(2, wc.getInt("lines"))

        val regex = LocalComputeTools.textTool("regex_find", "call 123 or 4567 now", "\\d+")
        assertEquals(2, regex.getInt("count"))
        assertEquals("123", regex.getJSONArray("matches").getString(0))

        val diff = LocalComputeTools.textTool("date_diff_days", "2026-01-01", "2026-01-11")
        assertEquals(10L, diff.getLong("days"))

        val uuid = LocalComputeTools.textTool("uuid", "").getString("output")
        assertTrue(uuid.length >= 32)
    }

    @Test fun webClientBlocksSsrfAndStripsHtml() {
        assertFalse(WebAndWeatherClient.isAllowedPublicHttpsUrl("http://example.com"))
        assertFalse(WebAndWeatherClient.isAllowedPublicHttpsUrl("https://localhost/admin"))
        assertFalse(WebAndWeatherClient.isAllowedPublicHttpsUrl("https://127.0.0.1/secret"))
        assertFalse(WebAndWeatherClient.isAllowedPublicHttpsUrl("https://192.168.1.1/"))
        assertFalse(WebAndWeatherClient.isAllowedPublicHttpsUrl("https://10.0.0.5/"))
        assertFalse(WebAndWeatherClient.isAllowedPublicHttpsUrl("file:///etc/passwd"))
        assertTrue(WebAndWeatherClient.isAllowedPublicHttpsUrl("https://api.open-meteo.com/v1/forecast"))

        val clean = WebAndWeatherClient.stripHtml("<html><script>alert(1)</script><body><h1>Hello</h1>&nbsp;<b>World</b></body></html>")
        assertEquals("Hello World", clean)
    }

    @Test fun todoTrackerTracksProgressAndClear() {
        val tracker = TodoTracker()
        val arr = JSONArray()
            .put(JSONObject().put("title", "Scan UI").put("status", "done"))
            .put(JSONObject().put("title", "Tap Send").put("status", "in_progress"))
            .put(JSONObject().put("title", "Verify").put("status", "pending"))
        assertEquals(3, tracker.updateFromJson(arr))
        assertEquals("[1/3] Tap Send", tracker.compactSummary())
        assertEquals(3, tracker.toJson().length())
        tracker.clear()
        assertEquals("", tracker.compactSummary())
    }

    @Test fun ruleEngineFingerprintsAreStable() {
        val fp1 = JarvisRuleEngine.fingerprint("battery_below", "20", "notify", "Plug in charger")
        val fp2 = JarvisRuleEngine.fingerprint("battery_below", "20", "notify", "Plug in charger")
        val fp3 = JarvisRuleEngine.fingerprint("battery_below", "15", "notify", "Plug in charger")
        assertEquals(fp1, fp2)
        assertNotEquals(fp1, fp3)
        assertTrue(JarvisRuleEngine.SUPPORTED_TRIGGERS.contains("time_daily"))
        assertTrue(JarvisRuleEngine.SUPPORTED_ACTIONS.contains("set_flashlight"))
    }

    @Test fun protocolRegistersAllUniqueJarvisUltraTools() {
        val setup = JSONObject(GeminiProtocol.setupMessage("gemini-live-1", "Aoede"))
            .getJSONObject("setup")
        val decls = setup.getJSONArray("tools").getJSONObject(1).getJSONArray("functionDeclarations")
        val names = (0 until decls.length()).map { decls.getJSONObject(it).getString("name") }.toSet()
        val required = setOf(
            "get_ui_tree", "tap_element_index", "type_into_element_index", "toggle_ui_marks",
            "update_todo", "get_notifications", "reply_notification", "dismiss_notification",
            "create_automation_rule", "list_automation_rules", "toggle_automation_rule",
            "delete_automation_rule", "test_automation_rule",
            "workspace_write_file", "workspace_read_file", "workspace_list_files",
            "workspace_search", "workspace_delete_file",
            "collection_add", "collection_list", "collection_delete",
            "calculate_math", "convert_units", "text_dev_tool",
            "web_fetch", "get_weather", "http_webhook",
            "get_daily_briefing", "get_full_telemetry", "get_ambient_light",
            "search_contacts", "open_camera", "vibrate", "share_text",
            "get_clipboard", "get_audit_log"
        )
        assertTrue("Missing tools: ${required - names}", names.containsAll(required))
    }
}
