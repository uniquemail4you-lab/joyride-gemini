package inc.`fun`.joyride.skydive.jarvis

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Persistent local memory for JARVIS: preferences, frequent commands, task summaries, and reusable routines. */
internal class JarvisMemoryStore(context: Context) {
    private val prefs = context.getSharedPreferences("jarvis_memory", Context.MODE_PRIVATE)
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

    companion object {
        private const val KEY_MEMORIES = "memories_json"
        private const val KEY_ROUTINES = "routines_json"
        private const val KEY_FREQ_CMDS = "freq_cmds_json"
        private const val KEY_TASKS = "task_outcomes_json"
        private const val MAX_MEMORIES = 100
        private const val MAX_ROUTINES = 40
        private const val MAX_TASKS = 50
    }

    data class MemoryItem(val key: String, val value: String, val category: String, val updatedAt: String)
    data class Routine(val name: String, val description: String, val stepsJson: String, val updatedAt: String)

    // --- Memories (with automatic secret filtering) ---
    fun saveMemory(key: String, value: String, category: String = "preference"): Pair<Boolean, String> {
        val cleanKey = key.trim().take(60)
        val cleanVal = value.trim().take(400)
        if (cleanKey.isEmpty() || cleanVal.isEmpty()) return false to "Key and value are required"
        if (!SafetyGuard.isSafeForMemory("$cleanKey $cleanVal")) {
            return false to "Refused to store password, OTP, PIN, or API key in memory"
        }
        val list = loadJsonArray(KEY_MEMORIES)
        val updated = JSONArray()
        val now = fmt.format(Date())
        var replaced = false
        for (i in 0 until list.length()) {
            val obj = list.optJSONObject(i) ?: continue
            if (obj.optString("key").equals(cleanKey, ignoreCase = true)) {
                updated.put(JSONObject().put("key", cleanKey).put("value", cleanVal).put("category", category).put("updatedAt", now))
                replaced = true
            } else {
                updated.put(obj)
            }
        }
        if (!replaced) {
            if (updated.length() >= MAX_MEMORIES) {
                val trimmed = JSONArray()
                for (i in 1 until updated.length()) trimmed.put(updated.get(i))
                trimmed.put(JSONObject().put("key", cleanKey).put("value", cleanVal).put("category", category).put("updatedAt", now))
                prefs.edit().putString(KEY_MEMORIES, trimmed.toString()).apply()
            } else {
                updated.put(JSONObject().put("key", cleanKey).put("value", cleanVal).put("category", category).put("updatedAt", now))
                prefs.edit().putString(KEY_MEMORIES, updated.toString()).apply()
            }
        } else {
            prefs.edit().putString(KEY_MEMORIES, updated.toString()).apply()
        }
        return true to "Saved memory '$cleanKey'"
    }

    fun searchMemories(query: String = ""): List<MemoryItem> {
        val q = query.trim().lowercase(Locale.ROOT)
        val arr = loadJsonArray(KEY_MEMORIES)
        val out = mutableListOf<MemoryItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val item = MemoryItem(
                key = o.optString("key"),
                value = o.optString("value"),
                category = o.optString("category", "preference"),
                updatedAt = o.optString("updatedAt")
            )
            if (q.isEmpty() || item.key.lowercase(Locale.ROOT).contains(q) ||
                item.value.lowercase(Locale.ROOT).contains(q) ||
                item.category.lowercase(Locale.ROOT).contains(q)
            ) out.add(item)
        }
        return out.reversed()
    }

    fun deleteMemory(key: String): Boolean {
        val arr = loadJsonArray(KEY_MEMORIES)
        val next = JSONArray()
        var removed = false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("key").equals(key.trim(), ignoreCase = true)) removed = true
            else next.put(o)
        }
        if (removed) prefs.edit().putString(KEY_MEMORIES, next.toString()).apply()
        return removed
    }

    fun clearAllMemories() {
        prefs.edit().remove(KEY_MEMORIES).remove(KEY_TASKS).remove(KEY_FREQ_CMDS).apply()
    }

    // --- Reusable Multi-Step Routines ---
    fun saveRoutine(name: String, description: String, steps: JSONArray): Pair<Boolean, String> {
        val cleanName = name.trim().take(60)
        if (cleanName.isEmpty() || steps.length() == 0) return false to "Routine name and steps are required"
        val arr = loadJsonArray(KEY_ROUTINES)
        val next = JSONArray()
        val now = fmt.format(Date())
        var replaced = false
        val newObj = JSONObject()
            .put("name", cleanName)
            .put("description", description.trim().take(200))
            .put("steps", steps.toString())
            .put("updatedAt", now)
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("name").equals(cleanName, ignoreCase = true)) {
                next.put(newObj)
                replaced = true
            } else {
                next.put(o)
            }
        }
        if (!replaced && next.length() < MAX_ROUTINES) next.put(newObj)
        prefs.edit().putString(KEY_ROUTINES, next.toString()).apply()
        return true to "Saved routine '$cleanName' (${steps.length()} steps)"
    }

    fun getRoutine(name: String): Routine? = listRoutines().firstOrNull {
        it.name.equals(name.trim(), ignoreCase = true) ||
            it.name.lowercase(Locale.ROOT).contains(name.trim().lowercase(Locale.ROOT))
    }

    fun listRoutines(): List<Routine> {
        val arr = loadJsonArray(KEY_ROUTINES)
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            Routine(
                name = o.optString("name"),
                description = o.optString("description"),
                stepsJson = o.optString("steps", "[]"),
                updatedAt = o.optString("updatedAt")
            )
        }
    }

    fun deleteRoutine(name: String): Boolean {
        val arr = loadJsonArray(KEY_ROUTINES)
        val next = JSONArray()
        var removed = false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("name").equals(name.trim(), ignoreCase = true)) removed = true
            else next.put(o)
        }
        if (removed) prefs.edit().putString(KEY_ROUTINES, next.toString()).apply()
        return removed
    }

    // --- Frequent Commands & Task Outcome History ---
    fun recordCommand(command: String) {
        val clean = SafetyGuard.redactSecrets(command.trim().take(120))
        if (clean.isEmpty() || !SafetyGuard.isSafeForMemory(clean)) return
        val obj = runCatching { JSONObject(prefs.getString(KEY_FREQ_CMDS, "{}") ?: "{}") }.getOrDefault(JSONObject())
        val count = obj.optInt(clean, 0) + 1
        obj.put(clean, count)
        prefs.edit().putString(KEY_FREQ_CMDS, obj.toString()).apply()
    }

    fun recordTaskOutcome(goal: String, status: String, summary: String) {
        val arr = loadJsonArray(KEY_TASKS)
        val next = JSONArray()
        val startIdx = (arr.length() - MAX_TASKS + 1).coerceAtLeast(0)
        for (i in startIdx until arr.length()) arr.optJSONObject(i)?.let(next::put)
        next.put(
            JSONObject()
                .put("goal", SafetyGuard.redactSecrets(goal.take(100)))
                .put("status", status)
                .put("summary", SafetyGuard.redactSecrets(summary.take(180)))
                .put("at", fmt.format(Date()))
        )
        prefs.edit().putString(KEY_TASKS, next.toString()).apply()
    }

    fun recentTaskOutcomes(limit: Int = 10): List<String> {
        val arr = loadJsonArray(KEY_TASKS)
        val out = mutableListOf<String>()
        for (i in (arr.length() - 1) downTo (arr.length() - limit).coerceAtLeast(0)) {
            val o = arr.optJSONObject(i) ?: continue
            out.add("${o.optString("at")} [${o.optString("status")}] ${o.optString("goal")} — ${o.optString("summary")}")
        }
        return out
    }

    /** Short memory summary injected into Gemini system instruction on session start. */
    fun promptContextSummary(): String {
        val memories = searchMemories().take(12)
        val routines = listRoutines().take(10)
        if (memories.isEmpty() && routines.isEmpty()) return ""
        val sb = StringBuilder("\n\nUser Memory Context:")
        for (m in memories) sb.append("\n- ").append(m.key).append(": ").append(m.value)
        if (routines.isNotEmpty()) {
            sb.append("\nSaved Routines (callable via run_routine):")
            for (r in routines) sb.append("\n- ").append(r.name).append(": ").append(r.description)
        }
        return sb.toString()
    }

    private fun loadJsonArray(key: String): JSONArray =
        runCatching { JSONArray(prefs.getString(key, "[]") ?: "[]") }.getOrDefault(JSONArray())
}
