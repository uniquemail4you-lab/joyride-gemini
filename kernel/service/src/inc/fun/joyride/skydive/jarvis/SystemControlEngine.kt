package inc.`fun`.joyride.skydive.jarvis

import android.accessibilityservice.AccessibilityService
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.provider.CalendarContract
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import inc.`fun`.joyride.skydive.FullAutomationEngine
import inc.`fun`.joyride.skydive.SkydiveWindows
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Official Android API + Settings Panel + Accessibility-verified system settings control engine. */
internal object SystemControlEngine {
    private val HOTSPOT_LABELS = listOf(
        "wi-fi hotspot", "wifi hotspot", "mobile hotspot", "portable hotspot",
        "personal hotspot", "hotspot", "हॉटस्पॉट", "use wi-fi hotspot"
    )
    private val WIFI_LABELS = listOf("wi-fi", "wifi", "use wi-fi", "वाई-फाई")
    private val BT_LABELS = listOf("bluetooth", "use bluetooth", "ब्लूटूथ")
    private val MOBILE_DATA_LABELS = listOf("mobile data", "cellular data", "मोबाइल डेटा")

    data class ToggleState(val found: Boolean, val checked: Boolean?, val node: AccessibilityNodeInfo?, val label: String)

    fun isWifiEnabled(context: Context): Boolean? = runCatching {
        context.applicationContext.getSystemService(WifiManager::class.java)?.isWifiEnabled
    }.getOrNull()

    fun isBluetoothEnabled(context: Context): Boolean? = runCatching {
        context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled
    }.getOrNull()

    fun isDndEnabled(context: Context): Boolean? = runCatching {
        val nm = context.getSystemService(android.app.NotificationManager::class.java) ?: return@runCatching null
        nm.currentInterruptionFilter != android.app.NotificationManager.INTERRUPTION_FILTER_ALL
    }.getOrNull()

    /** Finds a toggle switch (Switch / CheckBox / CompoundButton) matching any of the given labels across active windows. */
    fun findToggle(ax: AccessibilityService, labels: List<String>): ToggleState {
        for (root in FullAutomationEngine.allWindowRoots(ax)) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty() && visited < 450) {
                val node = queue.removeFirst()
                visited++
                if (node.isVisibleToUser) {
                    val t = node.text?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    val d = node.contentDescription?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    val matchedLabel = labels.firstOrNull { l -> t == l || d == l || t.contains(l) || d.contains(l) }
                    if (matchedLabel != null) {
                        val sw = findCheckableNearby(node)
                        if (sw != null) {
                            return ToggleState(true, sw.isChecked, sw, matchedLabel)
                        }
                        if (node.isClickable) {
                            return ToggleState(true, if (node.isCheckable) node.isChecked else null, node, matchedLabel)
                        }
                    }
                }
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let(queue::addLast)
                }
            }
        }
        return ToggleState(false, null, null, "")
    }

    private fun findCheckableNearby(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isCheckable) return node
        // Check siblings inside the parent row (standard Android Settings row layout).
        val parent = node.parent ?: return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(parent)
        var visited = 0
        while (queue.isNotEmpty() && visited < 24) {
            val cur = queue.removeFirst()
            visited++
            if (cur.isCheckable) return cur
            for (i in 0 until cur.childCount) {
                cur.getChild(i)?.let(queue::addLast)
            }
        }
        return null
    }

    private fun toggleViaSettings(
        context: Context,
        ax: AccessibilityService,
        intents: List<Intent>,
        labels: List<String>,
        desiredEnabled: Boolean,
        settingName: String,
        main: Handler,
        stateVerifier: (() -> Boolean?)? = null,
        done: (Boolean, String, JSONObject) -> Unit
    ) {
        // Check native state first if available!
        val before = stateVerifier?.invoke()
        if (before != null && before == desiredEnabled) {
            return done(
                true,
                "$settingName is already ${if (desiredEnabled) "ON" else "OFF"}",
                JSONObject().put("verified", true).put("enabled", desiredEnabled)
            )
        }

        // Open the most specific official Settings screen or panel.
        var opened = false
        for (intent in intents) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { context.startActivity(intent) }.isSuccess) {
                opened = true
                break
            }
        }
        if (!opened) {
            return done(
                false,
                "Could not open $settingName settings on this device",
                JSONObject().put("verified", false).put("manual_required", true)
            )
        }

        // Wait for the Settings UI to render, then locate & toggle the real switch and verify state change.
        main.postDelayed({
            val toggle = findToggle(ax, labels)
            if (!toggle.found || toggle.node == null) {
                return@postDelayed done(
                    false,
                    "Opened $settingName settings, but could not locate the toggle switch. Manual tap required.",
                    JSONObject().put("verified", false).put("manual_required", true)
                )
            }
            if (toggle.checked != null && toggle.checked == desiredEnabled) {
                return@postDelayed done(
                    true,
                    "$settingName is already ${if (desiredEnabled) "ON" else "OFF"}",
                    JSONObject().put("verified", true).put("enabled", desiredEnabled)
                )
            }
            FullAutomationEngine.clickNode(ax, toggle.node, main) { clicked ->
                if (!clicked) {
                    return@clickNode done(
                        false,
                        "Found $settingName toggle but click was rejected. Manual tap required.",
                        JSONObject().put("verified", false).put("manual_required", true)
                    )
                }
                main.postDelayed({
                    val apiAfter = stateVerifier?.invoke()
                    val uiAfter = findToggle(ax, labels).checked
                    val finalState = apiAfter ?: uiAfter
                    if (finalState != null && finalState == desiredEnabled) {
                        done(
                            true,
                            "$settingName verified ${if (desiredEnabled) "ON" else "OFF"}",
                            JSONObject().put("verified", true).put("enabled", finalState)
                        )
                    } else if (finalState != null) {
                        done(
                            false,
                            "$settingName remained ${if (finalState) "ON" else "OFF"} after tap (manual interaction may be required).",
                            JSONObject().put("verified", true).put("enabled", finalState).put("manual_required", true)
                        )
                    } else {
                        done(
                            true,
                            "Tapped $settingName toggle (${toggle.label}). Please confirm visually.",
                            JSONObject().put("verified", false).put("manual_required", false)
                        )
                    }
                }, 750L)
            }
        }, 850L)
    }

    fun setHotspotState(context: Context, ax: AccessibilityService, enabled: Boolean, main: Handler, done: (Boolean, String, JSONObject) -> Unit) {
        val intents = listOf(
            Intent("android.settings.TETHER_SETTINGS"),
            Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"),
            Intent(Settings.ACTION_WIRELESS_SETTINGS)
        )
        toggleViaSettings(context, ax, intents, HOTSPOT_LABELS, enabled, "Hotspot", main, null, done)
    }

    fun setWifiState(context: Context, ax: AccessibilityService, enabled: Boolean, main: Handler, done: (Boolean, String, JSONObject) -> Unit) {
        val intents = listOf(
            Intent(Settings.Panel.ACTION_WIFI),
            Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY),
            Intent(Settings.ACTION_WIFI_SETTINGS)
        )
        toggleViaSettings(context, ax, intents, WIFI_LABELS, enabled, "Wi-Fi", main, { isWifiEnabled(context) }, done)
    }

    fun setBluetoothState(context: Context, ax: AccessibilityService, enabled: Boolean, main: Handler, done: (Boolean, String, JSONObject) -> Unit) {
        val intents = listOf(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        toggleViaSettings(context, ax, intents, BT_LABELS, enabled, "Bluetooth", main, { isBluetoothEnabled(context) }, done)
    }

    fun setMobileDataState(context: Context, ax: AccessibilityService, enabled: Boolean, main: Handler, done: (Boolean, String, JSONObject) -> Unit) {
        val intents = listOf(
            Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY),
            Intent(Settings.ACTION_DATA_ROAMING_SETTINGS),
            Intent(Settings.ACTION_WIRELESS_SETTINGS)
        )
        toggleViaSettings(context, ax, intents, MOBILE_DATA_LABELS, enabled, "Mobile Data", main, null, done)
    }

    fun setDndState(context: Context, enabled: Boolean): Triple<Boolean, String, JSONObject> {
        val nm = context.getSystemService(android.app.NotificationManager::class.java)
            ?: return Triple(false, "NotificationManager unavailable", JSONObject().put("verified", false))
        if (!nm.isNotificationPolicyAccessGranted) {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            return Triple(
                false,
                "Do Not Disturb access not granted. Opened DND access settings.",
                JSONObject().put("verified", false).put("manual_required", true)
            )
        }
        val filter = if (enabled) android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY
        else android.app.NotificationManager.INTERRUPTION_FILTER_ALL
        nm.setInterruptionFilter(filter)
        val verified = isDndEnabled(context) == enabled
        return Triple(
            verified,
            if (verified) "Do Not Disturb verified ${if (enabled) "ON" else "OFF"}" else "Requested DND change but state did not match",
            JSONObject().put("verified", verified).put("enabled", isDndEnabled(context))
        )
    }

    fun setScreenTimeout(context: Context, seconds: Int): Triple<Boolean, String, JSONObject> {
        if (!Settings.System.canWrite(context)) {
            FullAutomationEngine.openSettings(context, "display")
            return Triple(
                false,
                "Modify System Settings permission not granted. Opened Display settings.",
                JSONObject().put("verified", false).put("manual_required", true)
            )
        }
        val clampedMs = (seconds.coerceIn(15, 1800) * 1000)
        val ok = runCatching {
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, clampedMs)
            val actual = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, -1)
            actual == clampedMs
        }.getOrDefault(false)
        return Triple(
            ok,
            if (ok) "Screen timeout verified at ${clampedMs / 1000}s" else "Could not verify screen timeout change",
            JSONObject().put("verified", ok).put("timeout_seconds", clampedMs / 1000)
        )
    }

    fun getDeviceState(context: Context, screenW: Int, screenH: Int): JSONObject {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL

        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        val network = when {
            caps == null -> "OFFLINE"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
            else -> "CONNECTED"
        }
        val am = context.getSystemService(AudioManager::class.java)
        fun volPct(stream: Int): Int {
            if (am == null) return -1
            val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
            return (am.getStreamVolume(stream) * 100) / max
        }
        val brightness = runCatching {
            val raw = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
            ((raw * 100) / 255).coerceIn(0, 100)
        }.getOrDefault(-1)

        val fgApp = SkydiveWindows.instance?.windows?.firstOrNull { it.isFocused }?.root?.packageName?.toString().orEmpty()
        return JSONObject()
            .put("battery_percent", pct)
            .put("charging", charging)
            .put("network", network)
            .put("wifi_enabled", isWifiEnabled(context) ?: JSONObject.NULL)
            .put("bluetooth_enabled", isBluetoothEnabled(context) ?: JSONObject.NULL)
            .put("dnd_enabled", isDndEnabled(context) ?: JSONObject.NULL)
            .put("brightness_percent", brightness)
            .put("media_volume_percent", volPct(AudioManager.STREAM_MUSIC))
            .put("ring_volume_percent", volPct(AudioManager.STREAM_RING))
            .put("alarm_volume_percent", volPct(AudioManager.STREAM_ALARM))
            .put("foreground_app", fgApp)
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("android_version", Build.VERSION.RELEASE)
            .put("sdk_int", Build.VERSION.SDK_INT)
            .put("orientation", if (screenW > screenH) "landscape" else "portrait")
            .put("time", SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date()))
    }

    fun createCalendarEvent(context: Context, title: String, description: String?, startMillis: Long?): Pair<Boolean, String> {
        val intent = Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            putExtra(CalendarContract.Events.TITLE, title.trim())
            if (!description.isNullOrBlank()) putExtra(CalendarContract.Events.DESCRIPTION, description.trim())
            val start = startMillis ?: (System.currentTimeMillis() + 3600_000L)
            putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, start)
            putExtra(CalendarContract.EXTRA_EVENT_END_TIME, start + 3600_000L)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            true to "Opened calendar event draft '$title'"
        }.getOrElse { false to "Could not open Calendar app" }
    }

    fun prepareSms(context: Context, phone: String?, body: String): Pair<Boolean, String> {
        val cleanPhone = phone?.replace(Regex("[^0-9+*#]"), "").orEmpty()
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$cleanPhone")).apply {
            putExtra("sms_body", body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            true to "Prepared SMS draft (user must confirm before sending)"
        }.getOrElse { false to "Could not open SMS app" }
    }

    fun openAppPermissions(context: Context, packageName: String): Pair<Boolean, String> {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            true to "Opened app settings for $packageName"
        }.getOrElse { false to "Could not open app settings for $packageName" }
    }
}
