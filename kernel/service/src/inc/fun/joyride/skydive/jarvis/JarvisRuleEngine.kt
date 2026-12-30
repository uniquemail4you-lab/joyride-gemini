package inc.`fun`.joyride.skydive.jarvis

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import inc.`fun`.joyride.R
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Calendar
import java.util.Locale
import java.util.UUID

/**
 * Argus / Tasker / MacroDroid-inspired deterministic automation rule engine.
 * Gemini compiles natural language into {trigger, trigger_value, action, action_value} rules;
 * Android AlarmManager, BroadcastReceiver, and NotificationListener execute them with zero LLM cost.
 */
internal object JarvisRuleEngine {
    private const val PREFS = "jarvis_rules"
    private const val KEY_RULES = "rules_json"
    private const val CHANNEL_ID = "jarvis_rules_channel"
    private const val MAX_RULES = 50
    private const val DEFAULT_COOLDOWN_MS = 5 * 60_000L

    val SUPPORTED_TRIGGERS = setOf(
        "battery_below",
        "charger_connected",
        "charger_disconnected",
        "time_daily",
        "notification_from"
    )

    val SUPPORTED_ACTIONS = setOf(
        "notify",
        "set_volume",
        "set_brightness",
        "set_flashlight",
        "open_app",
        "webhook_get",
        "webhook_post"
    )

    fun fingerprint(trigger: String, triggerValue: String, action: String, actionValue: String): String {
        val raw = "$trigger|$triggerValue|$action|$actionValue"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.take(6).joinToString("") { "%02x".format(it) }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun listRules(context: Context): JSONArray =
        runCatching { JSONArray(prefs(context).getString(KEY_RULES, "[]") ?: "[]") }.getOrDefault(JSONArray())

    private fun saveRules(context: Context, arr: JSONArray) {
        prefs(context).edit().putString(KEY_RULES, arr.toString()).apply()
    }

    fun addRule(
        context: Context,
        name: String,
        trigger: String,
        triggerValue: String,
        action: String,
        actionValue: String
    ): Pair<Boolean, JSONObject> {
        val t = trigger.trim().lowercase(Locale.ROOT)
        val a = action.trim().lowercase(Locale.ROOT)
        if (t !in SUPPORTED_TRIGGERS) {
            return false to JSONObject().put("error", "Unsupported trigger '$t'. Allowed: $SUPPORTED_TRIGGERS")
        }
        if (a !in SUPPORTED_ACTIONS) {
            return false to JSONObject().put("error", "Unsupported action '$a'. Allowed: $SUPPORTED_ACTIONS")
        }
        if (a.startsWith("webhook_") && !WebAndWeatherClient.isAllowedPublicHttpsUrl(actionValue)) {
            return false to JSONObject().put("error", "Webhook action requires a public https:// URL.")
        }
        val list = listRules(context)
        if (list.length() >= MAX_RULES) {
            return false to JSONObject().put("error", "Rule limit ($MAX_RULES) reached.")
        }
        val id = UUID.randomUUID().toString().take(8)
        val fp = fingerprint(t, triggerValue.trim(), a, actionValue.trim())
        val rule = JSONObject()
            .put("id", id)
            .put("name", name.trim().ifBlank { "$t → $a" }.take(64))
            .put("trigger", t)
            .put("trigger_value", triggerValue.trim().take(120))
            .put("action", a)
            .put("action_value", actionValue.trim().take(400))
            .put("enabled", true)
            .put("fingerprint", fp)
            .put("last_fired_ms", 0L)
            .put("fire_count", 0)
        list.put(rule)
        saveRules(context, list)
        if (t == "time_daily") scheduleDailyAlarm(context, rule)
        return true to rule
    }

    fun toggleRule(context: Context, id: String, enabled: Boolean): Boolean {
        val list = listRules(context)
        var changed = false
        for (i in 0 until list.length()) {
            val r = list.optJSONObject(i) ?: continue
            if (r.optString("id") == id) {
                r.put("enabled", enabled)
                changed = true
                if (r.optString("trigger") == "time_daily") {
                    if (enabled) scheduleDailyAlarm(context, r) else cancelAlarm(context, id)
                }
            }
        }
        if (changed) saveRules(context, list)
        return changed
    }

    fun deleteRule(context: Context, id: String): Boolean {
        val list = listRules(context)
        val kept = JSONArray()
        var removed = false
        for (i in 0 until list.length()) {
            val r = list.optJSONObject(i) ?: continue
            if (r.optString("id") == id) {
                removed = true
                cancelAlarm(context, id)
            } else {
                kept.put(r)
            }
        }
        if (removed) saveRules(context, kept)
        return removed
    }

    fun testRule(context: Context, id: String): Pair<Boolean, String> {
        val list = listRules(context)
        for (i in 0 until list.length()) {
            val r = list.optJSONObject(i) ?: continue
            if (r.optString("id") == id) {
                return executeAction(context, r, "manual-test")
            }
        }
        return false to "Rule '$id' not found."
    }

    fun onBatteryLevel(context: Context, percent: Int) {
        val now = System.currentTimeMillis()
        val list = listRules(context)
        var dirty = false
        for (i in 0 until list.length()) {
            val r = list.optJSONObject(i) ?: continue
            if (!r.optBoolean("enabled", true)) continue
            if (r.optString("trigger") != "battery_below") continue
            val threshold = r.optString("trigger_value").toIntOrNull() ?: continue
            val last = r.optLong("last_fired_ms", 0L)
            if (percent <= threshold && now - last >= DEFAULT_COOLDOWN_MS * 6) {
                executeAction(context, r, "battery=$percent%")
                r.put("last_fired_ms", now).put("fire_count", r.optInt("fire_count") + 1)
                dirty = true
            }
        }
        if (dirty) saveRules(context, list)
    }

    fun onPowerEvent(context: Context, connected: Boolean) {
        val target = if (connected) "charger_connected" else "charger_disconnected"
        fireSimpleTrigger(context, target, target)
    }

    fun onNotificationEvent(context: Context, packageName: String, text: String) {
        val now = System.currentTimeMillis()
        val list = listRules(context)
        var dirty = false
        val lowPkg = packageName.lowercase(Locale.ROOT)
        val lowText = text.lowercase(Locale.ROOT)
        for (i in 0 until list.length()) {
            val r = list.optJSONObject(i) ?: continue
            if (!r.optBoolean("enabled", true)) continue
            if (r.optString("trigger") != "notification_from") continue
            val needle = r.optString("trigger_value").trim().lowercase(Locale.ROOT)
            if (needle.isBlank()) continue
            val last = r.optLong("last_fired_ms", 0L)
            if ((lowPkg.contains(needle) || lowText.contains(needle)) && now - last >= 60_000L) {
                executeAction(context, r, "notif:$packageName")
                r.put("last_fired_ms", now).put("fire_count", r.optInt("fire_count") + 1)
                dirty = true
            }
        }
        if (dirty) saveRules(context, list)
    }

    fun onDailyAlarm(context: Context, ruleId: String) {
        val list = listRules(context)
        for (i in 0 until list.length()) {
            val r = list.optJSONObject(i) ?: continue
            if (r.optString("id") == ruleId && r.optBoolean("enabled", true)) {
                executeAction(context, r, "daily-alarm")
                r.put("last_fired_ms", System.currentTimeMillis()).put("fire_count", r.optInt("fire_count") + 1)
                saveRules(context, list)
                scheduleDailyAlarm(context, r) // reschedule for next day
                return
            }
        }
    }

    private fun fireSimpleTrigger(context: Context, trigger: String, reason: String) {
        val now = System.currentTimeMillis()
        val list = listRules(context)
        var dirty = false
        for (i in 0 until list.length()) {
            val r = list.optJSONObject(i) ?: continue
            if (!r.optBoolean("enabled", true)) continue
            if (r.optString("trigger") != trigger) continue
            if (now - r.optLong("last_fired_ms", 0L) < 15_000L) continue
            executeAction(context, r, reason)
            r.put("last_fired_ms", now).put("fire_count", r.optInt("fire_count") + 1)
            dirty = true
        }
        if (dirty) saveRules(context, list)
    }

    private fun executeAction(context: Context, rule: JSONObject, source: String): Pair<Boolean, String> {
        val action = rule.optString("action")
        val value = rule.optString("action_value")
        val name = rule.optString("name", rule.optString("id"))
        val res = when (action) {
            "notify" -> {
                postNotification(context, name, value.ifBlank { "Rule triggered ($source)" })
                true to "Notification posted"
            }
            "set_volume" -> {
                val pct = value.toIntOrNull()?.coerceIn(0, 100) ?: 50
                val am = context.getSystemService(AudioManager::class.java)
                val max = am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15
                am?.setStreamVolume(AudioManager.STREAM_MUSIC, (max * pct / 100f).toInt(), 0)
                true to "Media volume set to $pct%"
            }
            "set_brightness" -> {
                if (!Settings.System.canWrite(context)) {
                    false to "WRITE_SETTINGS not granted"
                } else {
                    val pct = value.toIntOrNull()?.coerceIn(1, 100) ?: 50
                    Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, (pct * 255 / 100).coerceIn(1, 255))
                    true to "Brightness set to $pct%"
                }
            }
            "set_flashlight" -> {
                val on = value.lowercase(Locale.ROOT) in setOf("on", "true", "1")
                runCatching {
                    val cm = context.getSystemService(CameraManager::class.java)!!
                    val id = cm.cameraIdList.firstOrNull() ?: return@runCatching false to "No flash camera"
                    cm.setTorchMode(id, on)
                    true to "Flashlight ${if (on) "ON" else "OFF"}"
                }.getOrElse { false to "Flashlight failed: ${it.message}" }
            }
            "open_app" -> {
                val launch = context.packageManager.getLaunchIntentForPackage(value)
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(launch) }
                    true to "Launched $value"
                } else false to "App not installed: $value"
            }
            "webhook_get", "webhook_post" -> {
                Thread({
                    WebAndWeatherClient.runWebhook(value, if (action == "webhook_post") "POST" else "GET")
                }, "Jarvis-RuleWebhook").start()
                true to "Dispatched HTTPS webhook"
            }
            else -> false to "Unknown action: $action"
        }
        SentinelAuditLog.record(context, "rule:$action", name, SafetyGuard.Risk.LOW, if (res.first) "OK" else "FAIL", "${res.second} ($source)")
        return res
    }

    private fun postNotification(context: Context, title: String, text: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(CHANNEL_ID, "JARVIS Automation Rules", NotificationManager.IMPORTANCE_HIGH)
        nm.createNotificationChannel(channel)
        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle("JARVIS: $title")
            .setContentText(text)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        runCatching { nm.notify((System.currentTimeMillis() and 0xFFFF).toInt(), notif) }
    }

    private fun scheduleDailyAlarm(context: Context, rule: JSONObject) {
        val id = rule.optString("id")
        val time = rule.optString("trigger_value").trim()
        val parts = time.split(':')
        if (parts.size != 2) return
        val h = parts[0].toIntOrNull()?.coerceIn(0, 23) ?: return
        val m = parts[1].toIntOrNull()?.coerceIn(0, 59) ?: return
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, h)
            set(Calendar.MINUTE, m)
            set(Calendar.SECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            id.hashCode(),
            Intent(context, JarvisRuleReceiver::class.java).apply {
                action = JarvisRuleReceiver.ACTION_DAILY_RULE
                putExtra("rule_id", id)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.timeInMillis, pi) }
    }

    private fun cancelAlarm(context: Context, ruleId: String) {
        val pi = PendingIntent.getBroadcast(
            context,
            ruleId.hashCode(),
            Intent(context, JarvisRuleReceiver::class.java).apply {
                action = JarvisRuleReceiver.ACTION_DAILY_RULE
                putExtra("rule_id", ruleId)
            },
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        ) ?: return
        context.getSystemService(AlarmManager::class.java)?.cancel(pi)
    }

    fun rescheduleAll(context: Context) {
        val list = listRules(context)
        for (i in 0 until list.length()) {
            val r = list.optJSONObject(i) ?: continue
            if (r.optBoolean("enabled", true) && r.optString("trigger") == "time_daily") {
                scheduleDailyAlarm(context, r)
            }
        }
    }
}
