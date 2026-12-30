package inc.`fun`.joyride.skydive.jarvis

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import inc.`fun`.joyride.skydive.FullAutomationEngine
import inc.`fun`.joyride.skydive.SkydiveEditor
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Extensible App Automation Registry with generic Accessibility lookup, dialog/loading detection, and optional app adapters. */
internal object AppAutomationRegistry {
    interface AppAdapter {
        val packagePrefixes: List<String>
        val displayName: String
        fun searchHints(): List<String> = listOf("Search", "Type a message", "Ask Meta AI or Search")
        fun sendHints(): List<String> = listOf("Send", "Submit", "Go")
    }

    private val adapters: List<AppAdapter> = listOf(
        object : AppAdapter {
            override val packagePrefixes = listOf("com.whatsapp")
            override val displayName = "WhatsApp"
            override fun searchHints() = listOf("Ask Meta AI or Search", "Search", "Search…")
            override fun sendHints() = listOf("Send")
        },
        object : AppAdapter {
            override val packagePrefixes = listOf("com.google.android.youtube")
            override val displayName = "YouTube"
            override fun searchHints() = listOf("Search YouTube", "Search")
        },
        object : AppAdapter {
            override val packagePrefixes = listOf("com.android.chrome", "com.brave.browser", "org.mozilla.firefox")
            override val displayName = "Browser"
            override fun searchHints() = listOf("Search or type URL", "Search or type web address", "Search")
        },
        object : AppAdapter {
            override val packagePrefixes = listOf("com.android.settings")
            override val displayName = "Settings"
            override fun searchHints() = listOf("Search settings", "Search")
        },
        object : AppAdapter {
            override val packagePrefixes = listOf("com.google.android.apps.photos", "com.sec.android.gallery3d", "com.miui.gallery")
            override val displayName = "Gallery"
            override fun searchHints() = listOf("Search")
        }
    )

    fun adapterForPackage(pkg: String?): AppAdapter? {
        if (pkg.isNullOrBlank()) return null
        return adapters.firstOrNull { adapter -> adapter.packagePrefixes.any { pkg.startsWith(it) } }
    }

    /** Multi-signal UI element finder: matches text, contentDescription, viewId, or className across all windows. */
    fun findElement(
        ax: AccessibilityService,
        query: String,
        by: String = "any",
        screenW: Int,
        screenH: Int
    ): JSONObject {
        val q = query.trim().lowercase(Locale.ROOT)
        val matches = JSONArray()
        val rect = Rect()
        val sw = screenW.coerceAtLeast(1)
        val sh = screenH.coerceAtLeast(1)

        for (root in FullAutomationEngine.allWindowRoots(ax)) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty() && visited < 450 && matches.length() < 15) {
                val node = queue.removeFirst()
                visited++
                if (node.isVisibleToUser && !node.isPassword && !SkydiveEditor.sensitive(node.inputType)) {
                    val t = node.text?.toString()?.trim().orEmpty()
                    val d = node.contentDescription?.toString()?.trim().orEmpty()
                    val id = node.viewIdResourceName.orEmpty()
                    val cls = node.className?.toString().orEmpty()
                    val matched = when (by.lowercase(Locale.ROOT)) {
                        "text" -> t.lowercase(Locale.ROOT).contains(q)
                        "desc", "description" -> d.lowercase(Locale.ROOT).contains(q)
                        "id", "view_id" -> id.lowercase(Locale.ROOT).contains(q)
                        "class" -> cls.lowercase(Locale.ROOT).contains(q)
                        else -> t.lowercase(Locale.ROOT).contains(q) ||
                            d.lowercase(Locale.ROOT).contains(q) ||
                            id.lowercase(Locale.ROOT).contains(q)
                    }
                    if (matched) {
                        node.getBoundsInScreen(rect)
                        if (rect.width() > 0 && rect.height() > 0) {
                            matches.put(
                                JSONObject()
                                    .put("text", SafetyGuard.sanitizeUntrustedScreenText(t.ifEmpty { d }))
                                    .put("view_id", id.substringAfter(":id/", id))
                                    .put("class", cls.substringAfterLast('.'))
                                    .put("x", (rect.centerX() * 1000.0 / sw).toInt().coerceIn(0, 1000))
                                    .put("y", (rect.centerY() * 1000.0 / sh).toInt().coerceIn(0, 1000))
                                    .put("clickable", node.isClickable)
                                    .put("checkable", node.isCheckable)
                                    .put("checked", node.isChecked)
                                    .put("editable", node.isEditable)
                            )
                        }
                    }
                }
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let(queue::addLast)
                }
            }
        }
        return JSONObject()
            .put("query", query)
            .put("count", matches.length())
            .put("matches", matches)
    }

    /** Detects current foreground app, adapter name, dialogs, permission popups, and loading indicators. */
    fun inspectScreenContext(ax: AccessibilityService, screenW: Int, screenH: Int): JSONObject {
        val roots = FullAutomationEngine.allWindowRoots(ax)
        val pkg = roots.firstOrNull()?.packageName?.toString().orEmpty()
        val adapter = adapterForPackage(pkg)
        var hasDialog = false
        var hasPermissionPopup = pkg.contains("permissioncontroller") || pkg.contains("packageinstaller")
        var isLoading = false
        var injectionDetected = false
        val elements = JSONArray()
        val rect = Rect()
        val sw = screenW.coerceAtLeast(1)
        val sh = screenH.coerceAtLeast(1)

        val queue = ArrayDeque<AccessibilityNodeInfo>()
        roots.forEach(queue::addLast)
        var visited = 0
        while (queue.isNotEmpty() && visited < 420 && elements.length() < 80) {
            val node = queue.removeFirst()
            visited++
            if (!node.isVisibleToUser) continue
            val cls = node.className?.toString().orEmpty()
            if (cls.contains("AlertDialog") || cls.contains("Dialog")) hasDialog = true
            if (cls.contains("ProgressBar")) isLoading = true
            val isSecret = node.isPassword || SkydiveEditor.sensitive(node.inputType)
            val rawText = if (isSecret) "[password field]" else (node.text?.toString()?.trim().orEmpty())
            val rawDesc = if (isSecret) "" else (node.contentDescription?.toString()?.trim().orEmpty())
            val label = rawText.ifEmpty { rawDesc }
            if (label.isNotEmpty()) {
                if (SafetyGuard.containsPromptInjection(label)) injectionDetected = true
                if (label.contains("allow", ignoreCase = true) && hasPermissionPopup) hasDialog = true
                if (node.isClickable || node.isEditable || node.isCheckable || node.isScrollable || label.length <= 70) {
                    node.getBoundsInScreen(rect)
                    if (rect.width() > 0 && rect.height() > 0 && rect.centerX() in 0..sw && rect.centerY() in 0..sh) {
                        elements.put(
                            JSONObject()
                                .put("text", SafetyGuard.sanitizeUntrustedScreenText(label))
                                .put("x", (rect.centerX() * 1000.0 / sw).toInt().coerceIn(0, 1000))
                                .put("y", (rect.centerY() * 1000.0 / sh).toInt().coerceIn(0, 1000))
                                .put("clickable", node.isClickable)
                                .put("editable", node.isEditable)
                                .put("checkable", node.isCheckable)
                                .put("checked", if (node.isCheckable) node.isChecked else JSONObject.NULL)
                        )
                    }
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::addLast)
            }
        }
        return JSONObject()
            .put("untrusted_screen_data", true)
            .put("app", pkg)
            .put("adapter", adapter?.displayName ?: "Generic")
            .put("has_dialog", hasDialog)
            .put("has_permission_popup", hasPermissionPopup)
            .put("is_loading", isLoading)
            .put("prompt_injection_filtered", injectionDetected)
            .put("elements", elements)
    }
}
