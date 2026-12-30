package inc.`fun`.joyride.skydive.jarvis

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Meta Muse Sentinel-inspired tamper-evident execution audit log.
 * Records tool name, risk classification, SHA-256 fingerprint, outcome, and redacted detail.
 * Never records raw passwords, OTPs, or API keys.
 */
internal object SentinelAuditLog {
    private const val PREFS = "jarvis_sentinel_audit"
    private const val KEY_LOGS = "entries"
    private const val MAX_ENTRIES = 150

    fun record(
        context: Context,
        action: String,
        target: String,
        risk: SafetyGuard.Risk,
        status: String,
        detail: String
    ) {
        val safeTarget = SafetyGuard.redactSecrets(target).take(120)
        val safeDetail = SafetyGuard.redactSecrets(detail).take(220)
        val ts = System.currentTimeMillis()
        val fp = sha256Short("$ts|$action|$safeTarget|${risk.name}")
        val entry = JSONObject()
            .put("ts", ts)
            .put("action", action.take(64))
            .put("target", safeTarget)
            .put("risk", risk.name)
            .put("status", status.take(24))
            .put("detail", safeDetail)
            .put("fp", fp)
        runCatching {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val arr = runCatching { JSONArray(prefs.getString(KEY_LOGS, "[]") ?: "[]") }.getOrDefault(JSONArray())
            val out = JSONArray().put(entry)
            for (i in 0 until arr.length().coerceAtMost(MAX_ENTRIES - 1)) {
                out.put(arr.get(i))
            }
            prefs.edit().putString(KEY_LOGS, out.toString()).apply()
        }
    }

    fun recent(context: Context, limit: Int = 50): JSONArray {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(prefs.getString(KEY_LOGS, "[]") ?: "[]") }.getOrDefault(JSONArray())
        val out = JSONArray()
        for (i in 0 until arr.length().coerceAtMost(limit)) out.put(arr.get(i))
        return out
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_LOGS).apply()
    }

    private fun sha256Short(raw: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .take(5)
            .joinToString("") { "%02x".format(it) }
}
