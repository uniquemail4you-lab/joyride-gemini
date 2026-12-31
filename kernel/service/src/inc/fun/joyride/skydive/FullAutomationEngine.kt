package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.net.URLEncoder
import java.util.Locale

/** OEM-aware full Android automation helpers (Recents cleaner, multi-window text tapper, system controls, intents). */
internal object FullAutomationEngine {
    // Exact & substring labels used across AOSP/Pixel, Samsung One UI, Xiaomi MIUI/HyperOS,
    // OnePlus OxygenOS, Realme/ColorOS, Oppo, Vivo Funtouch, Motorola, Nothing OS, and Hindi locales.
    private val CLEAR_ALL_LABELS = listOf(
        "clear all", "close all", "dismiss all", "remove all", "kill all",
        "clear all apps", "close all apps", "clear recent", "clean all",
        "सब हटाएं", "सभी हटाएं", "सभी बंद करें", "क्लियर ऑल", "सब बंद करें"
    )
    private val CLEAR_ALL_IDS = listOf(
        "clear_all", "clear_all_button", "button_clear_all", "btn_clear_all",
        "recents_clear_all", "clear_all_recents", "btn_clear_all_task",
        "clear_button", "clearAnimView", "dismiss_all", "kill_all", "tv_clear_all"
    )

    internal fun isClearAllLabel(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        val s = raw.trim().lowercase(Locale.ROOT)
        return CLEAR_ALL_LABELS.any { s == it || s.contains(it) }
    }

    internal fun isClearAllResourceId(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        val idPart = raw.substringAfter(":id/", raw).lowercase(Locale.ROOT)
        return CLEAR_ALL_IDS.any { idPart == it.lowercase(Locale.ROOT) || idPart.contains("clear_all") || idPart.contains("close_all") }
    }

    fun allWindowRoots(ax: AccessibilityService): List<AccessibilityNodeInfo> {
        val list = mutableListOf<AccessibilityNodeInfo>()
        val seen = HashSet<Int>()
        val windows = runCatching { ax.windows }.getOrNull().orEmpty()
        // Prefer focused/active windows first.
        val ordered = windows.sortedByDescending {
            (if (it.isFocused) 4 else 0) + (if (it.isActive) 2 else 0)
        }
        for (w in ordered) {
            if (w.displayId != 0) continue
            val root = runCatching { w.root }.getOrNull() ?: continue
            if (seen.add(w.id)) list.add(root)
        }
        if (list.isEmpty()) {
            runCatching { ax.rootInActiveWindow }.getOrNull()?.let { list.add(it) }
        }
        return list
    }

    /** Returns true if a node or one of its parents was clicked, or falls back to coordinate tap. */
    fun clickNode(
        ax: AccessibilityService,
        node: AccessibilityNodeInfo,
        main: Handler,
        longPress: Boolean = false,
        done: (Boolean) -> Unit
    ) {
        val action = if (longPress) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 5) {
            val capable = if (longPress) cur.isLongClickable else cur.isClickable
            if (capable) {
                val ok = runCatching { cur.performAction(action) }.getOrDefault(false)
                if (ok) return done(true)
            }
            cur = cur.parent
            depth++
        }
        // Fallback: dispatch physical Accessibility gesture at node's center!
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() <= 0 || rect.height() <= 0) return done(false)
        tapCoords(ax, rect.centerX().toFloat(), rect.centerY().toFloat(), if (longPress) 600L else 45L, main, done)
    }

    fun tapCoords(
        ax: AccessibilityService,
        x: Float,
        y: Float,
        durationMs: Long,
        main: Handler,
        done: (Boolean) -> Unit
    ) {
        val path = Path().apply { moveTo(x.coerceAtLeast(1f), y.coerceAtLeast(1f)) }
        val gesture = GestureDescription.Builder()
            .addStroke(StrokeDescription(path, 0, durationMs))
            .build()
        val ok = runCatching {
            ax.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(description: GestureDescription) = done(true)
                override fun onCancelled(description: GestureDescription) = done(false)
            }, main)
        }.getOrDefault(false)
        if (!ok) done(false)
    }

    fun swipeCoords(
        ax: AccessibilityService,
        x1: Float, y1: Float, x2: Float, y2: Float,
        durationMs: Long,
        main: Handler,
        done: (Boolean) -> Unit
    ) {
        val path = Path().apply {
            moveTo(x1.coerceAtLeast(1f), y1.coerceAtLeast(1f))
            lineTo(x2.coerceAtLeast(1f), y2.coerceAtLeast(1f))
        }
        val gesture = GestureDescription.Builder()
            .addStroke(StrokeDescription(path, 0, durationMs))
            .build()
        val ok = runCatching {
            ax.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(description: GestureDescription) = done(true)
                override fun onCancelled(description: GestureDescription) = done(false)
            }, main)
        }.getOrDefault(false)
        if (!ok) done(false)
    }

    fun findNodeByText(
        ax: AccessibilityService,
        query: String,
        exact: Boolean = false,
        index: Int = 0
    ): AccessibilityNodeInfo? {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return null
        val exactMatches = mutableListOf<AccessibilityNodeInfo>()
        val prefixMatches = mutableListOf<AccessibilityNodeInfo>()
        val containsMatches = mutableListOf<AccessibilityNodeInfo>()

        for (root in allWindowRoots(ax)) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty() && visited < 1200) {
                val node = queue.removeFirst()
                visited++
                if (node.isVisibleToUser && !node.isPassword) {
                    val t = node.text?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    val d = node.contentDescription?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    val h = if (Build.VERSION.SDK_INT >= 26) node.hintText?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty() else ""
                    val candidates = listOf(t, d, h).filter { it.isNotEmpty() }
                    when {
                        candidates.any { it == q } -> exactMatches.add(node)
                        !exact && candidates.any { it.startsWith(q) } -> prefixMatches.add(node)
                        !exact && candidates.any { it.contains(q) } -> containsMatches.add(node)
                    }
                }
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let(queue::addLast)
                }
            }
        }
        val combined = exactMatches + prefixMatches + containsMatches
        return combined.getOrNull(index.coerceAtLeast(0))
    }

    /** Multi-OEM Recents cleaner: opens Recents, finds Clear/Close All (even off-screen on Pixel), or swipes cards away. */
    fun closeAllBackgroundApps(
        ax: AccessibilityService,
        screen: Rect,
        main: Handler,
        done: (Boolean, String) -> Unit
    ) {
        val opened = runCatching { ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS) }.getOrDefault(false)
        if (!opened) {
            return done(false, "Could not open Recents screen")
        }

        fun findClearAllButton(): Pair<AccessibilityNodeInfo, String>? {
            for (root in allWindowRoots(ax)) {
                val queue = ArrayDeque<AccessibilityNodeInfo>()
                queue.add(root)
                var visited = 0
                while (queue.isNotEmpty() && visited < 450) {
                    val node = queue.removeFirst()
                    visited++
                    if (node.isVisibleToUser) {
                        val txt = node.text?.toString()?.trim()
                        val desc = node.contentDescription?.toString()?.trim()
                        val rid = node.viewIdResourceName
                        if (isClearAllLabel(txt) || isClearAllLabel(desc) || isClearAllResourceId(rid)) {
                            val label = txt?.takeIf { it.isNotBlank() } ?: desc?.takeIf { it.isNotBlank() } ?: rid ?: "Clear all"
                            return node to label
                        }
                    }
                    for (i in 0 until node.childCount) {
                        node.getChild(i)?.let(queue::addLast)
                    }
                }
            }
            return null
        }

        fun trySwipeCards(remaining: Int, swipedCount: Int) {
            if (remaining <= 0) {
                runCatching { ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) }
                return done(swipedCount > 0, if (swipedCount > 0) "Closed $swipedCount recent app card(s) and returned Home" else "No Clear All button or cards found in Recents")
            }
            // Check if a Clear All button became visible while swiping.
            findClearAllButton()?.let { (btn, label) ->
                return clickNode(ax, btn, main) { ok ->
                    main.postDelayed({
                        runCatching { ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) }
                        done(ok, if (ok) "Closed all background apps via '$label'" else "Found '$label' but click failed")
                    }, 350L)
                }
            }
            val cx = screen.width() * 0.5f
            val y1 = screen.height() * 0.62f
            val y2 = screen.height() * 0.12f
            swipeCoords(ax, cx, y1, cx, y2, 180L, main) { ok ->
                main.postDelayed({
                    trySwipeCards(remaining - 1, if (ok) swipedCount + 1 else swipedCount)
                }, 320L)
            }
        }

        // Pixel/Stock Android puts "Clear all" on the far left of the horizontal carousel.
        fun searchWithSwipeRight(attemptsLeft: Int) {
            findClearAllButton()?.let { (btn, label) ->
                return clickNode(ax, btn, main) { ok ->
                    main.postDelayed({
                        runCatching { ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) }
                        done(ok, if (ok) "Closed all background apps via '$label'" else "Found '$label' but click failed")
                    }, 400L)
                }
            }
            if (attemptsLeft <= 0) {
                // Fallback: look for a bottom-center circular 'X' button (MIUI/HyperOS/Realme/Vivo)
                // or swipe away visible cards.
                return trySwipeCards(remaining = 5, swipedCount = 0)
            }
            val y = screen.height() * 0.48f
            val x1 = screen.width() * 0.18f
            val x2 = screen.width() * 0.85f
            swipeCoords(ax, x1, y, x2, y, 220L, main) {
                main.postDelayed({ searchWithSwipeRight(attemptsLeft - 1) }, 350L)
            }
        }

        main.postDelayed({ searchWithSwipeRight(attemptsLeft = 6) }, 650L)
    }

    fun getInstalledApps(pm: PackageManager): List<String> {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return runCatching {
            pm.queryIntentActivities(launcher, PackageManager.MATCH_ALL)
                .map { it.loadLabel(pm).toString().trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .sortedBy { it.lowercase(Locale.ROOT) }
                .take(80)
        }.getOrDefault(emptyList())
    }

    fun toggleFlashlight(context: Context, enabled: Boolean): Pair<Boolean, String> {
        return runCatching {
            val cm = context.getSystemService(CameraManager::class.java) ?: return false to "CameraManager unavailable"
            val cameraId = cm.cameraIdList.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return false to "No flashlight available on this device"
            cm.setTorchMode(cameraId, enabled)
            true to if (enabled) "Flashlight turned on" else "Flashlight turned off"
        }.getOrElse { false to "Could not toggle flashlight: ${it.message ?: it.javaClass.simpleName}" }
    }

    fun setVolume(context: Context, streamName: String, percent: Int): Pair<Boolean, String> {
        val am = context.getSystemService(AudioManager::class.java) ?: return false to "AudioManager unavailable"
        val stream = when (streamName.lowercase(Locale.ROOT)) {
            "ring", "ringer" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            "notification", "notif" -> AudioManager.STREAM_NOTIFICATION
            "call", "voice" -> AudioManager.STREAM_VOICE_CALL
            else -> AudioManager.STREAM_MUSIC
        }
        val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
        val clamped = percent.coerceIn(0, 100)
        val target = ((clamped / 100.0) * max).toInt().coerceIn(0, max)
        return runCatching {
            am.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI)
            true to "$streamName volume set to $clamped%"
        }.getOrElse { false to "Volume change denied (DND or system restriction)" }
    }

    fun mediaControl(context: Context, action: String): Pair<Boolean, String> {
        val am = context.getSystemService(AudioManager::class.java) ?: return false to "AudioManager unavailable"
        val keyCode = when (action.lowercase(Locale.ROOT)) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "next", "skip" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        val now = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        return true to "Media action '$action' sent"
    }

    fun setBrightness(context: Context, percent: Int): Pair<Boolean, String> {
        if (!Settings.System.canWrite(context)) {
            openSettings(context, "display")
            return false to "Modify System Settings permission not granted yet. Opened Display settings."
        }
        val clamped = percent.coerceIn(1, 100)
        val value = ((clamped / 100.0) * 255).toInt().coerceIn(1, 255)
        return runCatching {
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, value)
            true to "Brightness set to $clamped%"
        }.getOrElse { false to "Could not set brightness" }
    }

    fun setAutoRotate(context: Context, enabled: Boolean): Pair<Boolean, String> {
        if (!Settings.System.canWrite(context)) {
            openSettings(context, "display")
            return false to "Modify System Settings permission not granted yet. Opened Display settings."
        }
        return runCatching {
            Settings.System.putInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, if (enabled) 1 else 0)
            true to if (enabled) "Auto-rotate enabled" else "Auto-rotate locked"
        }.getOrElse { false to "Could not change auto-rotate" }
    }

    fun setAlarm(context: Context, hour: Int, minute: Int, label: String?): Pair<Boolean, String> {
        val h = hour.coerceIn(0, 23)
        val m = minute.coerceIn(0, 59)
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, h)
            putExtra(AlarmClock.EXTRA_MINUTES, m)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            if (!label.isNullOrBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            true to "Alarm set for %02d:%02d".format(h, m)
        }.getOrElse { false to "Could not set alarm" }
    }

    fun setTimer(context: Context, seconds: Int, label: String?): Pair<Boolean, String> {
        val s = seconds.coerceIn(1, 86400)
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, s)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            if (!label.isNullOrBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            true to "Timer set for ${s}s"
        }.getOrElse { false to "Could not set timer" }
    }

    fun openSettings(context: Context, section: String): Pair<Boolean, String> {
        val action = when (section.lowercase(Locale.ROOT).replace(" ", "_").replace("-", "_")) {
            "wifi", "wi_fi", "internet" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth", "bt" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "mobile_data", "data", "cellular" -> Settings.ACTION_DATA_ROAMING_SETTINGS
            "airplane", "flight" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
            "display", "brightness", "dark_mode", "screen" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound", "volume", "audio" -> Settings.ACTION_SOUND_SETTINGS
            "battery", "power" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "storage" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
            "apps", "applications" -> Settings.ACTION_APPLICATION_SETTINGS
            "location", "gps" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "notifications" -> Settings.ACTION_APP_NOTIFICATION_SETTINGS
            "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            "security" -> Settings.ACTION_SECURITY_SETTINGS
            "date", "time", "date_time" -> Settings.ACTION_DATE_SETTINGS
            "default_apps" -> Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS
            "developer" -> Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
            "hotspot", "tethering" -> Settings.ACTION_WIRELESS_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (action == Settings.ACTION_APP_NOTIFICATION_SETTINGS) {
            intent.putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        }
        return runCatching {
            context.startActivity(intent)
            true to "Opened $section settings"
        }.getOrElse {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true to "Opened main Settings"
            }.getOrElse { false to "Could not open Settings" }
        }
    }

    fun webSearch(context: Context, query: String): Pair<Boolean, String> {
        val url = "https://www.google.com/search?q=${URLEncoder.encode(query.trim(), "UTF-8")}"
        return startView(context, url, "Searching web for '$query'")
    }

    fun youtubeSearch(context: Context, query: String): Pair<Boolean, String> {
        val url = "https://www.youtube.com/results?search_query=${URLEncoder.encode(query.trim(), "UTF-8")}"
        return startView(context, url, "Searching YouTube for '$query'")
    }

    fun mapsNavigate(context: Context, destination: String): Pair<Boolean, String> {
        val encoded = URLEncoder.encode(destination.trim(), "UTF-8")
        return startView(context, "google.navigation:q=$encoded", "Navigating to $destination")
            .takeIf { it.first }
            ?: startView(context, "https://www.google.com/maps/search/?api=1&query=$encoded", "Opening Maps for $destination")
    }

    fun whatsappMessage(context: Context, phone: String?, text: String): Pair<Boolean, String> {
        val cleanPhone = phone?.replace(Regex("[^0-9+]"), "")?.removePrefix("+").orEmpty()
        val encodedText = URLEncoder.encode(text, "UTF-8")
        if (cleanPhone.isNotEmpty()) {
            return startView(context, "https://wa.me/$cleanPhone?text=$encodedText", "Opened WhatsApp chat")
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            `package` = "com.whatsapp"
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            true to "Opened WhatsApp with draft message"
        }.getOrElse {
            startView(context, "https://api.whatsapp.com/send?text=$encodedText", "Opened WhatsApp composer")
        }
    }

    fun dialNumber(context: Context, phone: String): Pair<Boolean, String> {
        val clean = phone.trim().replace(Regex("[^0-9+*#]"), "")
        if (clean.isEmpty()) return false to "Invalid phone number"
        return startView(context, "tel:$clean", "Opened dialer for $clean")
    }

    private fun startView(context: Context, uri: String, success: String): Pair<Boolean, String> =
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true to success
        }.getOrElse { false to "Could not open $uri" }
}
