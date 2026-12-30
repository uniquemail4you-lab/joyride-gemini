package inc.`fun`.joyride.skydive.jarvis

import org.json.JSONArray
import org.json.JSONObject

/**
 * Claude Code-inspired structured live todo / plan checklist for complex multi-step workflows.
 */
internal class TodoTracker {
    enum class Status(val key: String, val glyph: String) {
        PENDING("pending", "○"),
        IN_PROGRESS("in_progress", "◐"),
        DONE("done", "✓"),
        FAILED("failed", "✕"),
        SKIPPED("skipped", "–");

        companion object {
            fun parse(raw: String): Status = entries.firstOrNull {
                it.key.equals(raw.trim(), ignoreCase = true)
            } ?: PENDING
        }
    }

    data class Item(val title: String, val status: Status)

    @Volatile private var items: List<Item> = emptyList()

    fun replace(newItems: List<Item>) {
        items = newItems.take(25)
    }

    fun updateFromJson(arr: JSONArray): Int {
        val parsed = mutableListOf<Item>()
        for (i in 0 until arr.length().coerceAtMost(25)) {
            val obj = arr.optJSONObject(i) ?: continue
            val title = obj.optString("title").trim().take(100)
            if (title.isBlank()) continue
            val status = Status.parse(obj.optString("status", "pending"))
            parsed.add(Item(title, status))
        }
        items = parsed
        return parsed.size
    }

    fun clear() {
        items = emptyList()
    }

    fun snapshot(): List<Item> = items

    fun compactSummary(): String {
        val list = items
        if (list.isEmpty()) return ""
        val done = list.count { it.status == Status.DONE }
        val active = list.firstOrNull { it.status == Status.IN_PROGRESS }?.title
        return if (active != null) "[$done/${list.size}] $active" else "[$done/${list.size}] done"
    }

    fun toJson(): JSONArray = JSONArray().apply {
        for (item in items) {
            put(JSONObject().put("title", item.title).put("status", item.status.key))
        }
    }
}
