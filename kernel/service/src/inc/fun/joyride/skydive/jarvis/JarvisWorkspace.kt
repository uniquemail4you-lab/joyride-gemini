package inc.`fun`.joyride.skydive.jarvis

import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Claude Code + Meta Muse-inspired sandboxed local workspace & smart collections.
 * Stores notes, code snippets, checklists, trip plans, and grocery lists strictly inside
 * app-private filesDir/jarvis_workspace (with strict path-traversal protection).
 */
internal class JarvisWorkspace(context: Context) {
    private val rootDir = File(context.filesDir, "jarvis_workspace").apply { mkdirs() }
    private val collectionsPrefs = context.getSharedPreferences("jarvis_collections", Context.MODE_PRIVATE)
    private val appContext = context.applicationContext

    companion object {
        private const val MAX_FILE_BYTES = 512_000
        private const val MAX_FILES = 150
        private const val MAX_COLLECTIONS = 40
        private const val MAX_ITEMS_PER_COLLECTION = 100
        private val SAFE_NAME = Regex("[^a-zA-Z0-9._-]")
    }

    private fun resolveSafe(path: String): File? {
        val cleaned = path.trim().replace('\\', '/').trimStart('/')
        if (cleaned.isBlank() || cleaned.contains("..")) return null
        val safeParts = cleaned.split('/')
            .filter { it.isNotBlank() && it != "." }
            .map { SAFE_NAME.replace(it, "_").take(64) }
        if (safeParts.isEmpty()) return null
        val target = File(rootDir, safeParts.joinToString("/"))
        val rootCanonical = rootDir.canonicalPath
        val targetCanonical = runCatching { target.canonicalPath }.getOrNull() ?: return null
        if (!targetCanonical.startsWith("$rootCanonical${File.separator}")) return null
        return target
    }

    fun writeFile(path: String, content: String, append: Boolean = false): Pair<Boolean, String> {
        val file = resolveSafe(path) ?: return false to "Invalid workspace path."
        if (!SafetyGuard.isSafeForMemory(content) && path.lowercase(Locale.ROOT).let {
                it.contains("pass") || it.contains("otp") || it.contains("secret") || it.contains("key")
            }
        ) {
            return false to "Refused to store potential secret/OTP/API key in workspace file."
        }
        if (content.toByteArray(Charsets.UTF_8).size > MAX_FILE_BYTES) {
            return false to "Content exceeds 500 KB limit."
        }
        if (!file.exists() && listFiles().size >= MAX_FILES) {
            return false to "Workspace file limit ($MAX_FILES) reached."
        }
        return runCatching {
            file.parentFile?.mkdirs()
            if (append) file.appendText(content, Charsets.UTF_8)
            else file.writeText(content, Charsets.UTF_8)
            val rel = file.relativeTo(rootDir).path
            true to "${if (append) "Appended to" else "Saved"} $rel (${file.length()} bytes)"
        }.getOrElse { false to "Write failed: ${it.message}" }
    }

    fun readFile(path: String, maxChars: Int = 8000): Pair<Boolean, String> {
        val file = resolveSafe(path) ?: return false to "Invalid workspace path."
        if (!file.exists() || !file.isFile) return false to "File not found: $path"
        return runCatching {
            val text = file.readText(Charsets.UTF_8)
            val truncated = if (text.length > maxChars) "${text.take(maxChars)}\n…[truncated ${text.length - maxChars} chars]" else text
            true to truncated
        }.getOrElse { false to "Read failed: ${it.message}" }
    }

    fun deleteFile(path: String): Pair<Boolean, String> {
        val file = resolveSafe(path) ?: return false to "Invalid workspace path."
        if (!file.exists()) return false to "File not found: $path"
        return if (file.delete()) true to "Deleted $path" else false to "Could not delete $path"
    }

    fun listFiles(): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        rootDir.walkTopDown().filter { it.isFile }.sortedByDescending { it.lastModified() }.take(MAX_FILES).forEach { f ->
            out.add(
                JSONObject()
                    .put("path", f.relativeTo(rootDir).path)
                    .put("bytes", f.length())
                    .put("updated_ms", f.lastModified())
            )
        }
        return out
    }

    fun searchFiles(query: String, limit: Int = 20): List<JSONObject> {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isBlank()) return emptyList()
        val hits = mutableListOf<JSONObject>()
        rootDir.walkTopDown().filter { it.isFile }.forEach { f ->
            if (hits.size >= limit) return@forEach
            val rel = f.relativeTo(rootDir).path
            val text = runCatching { f.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
            val idx = text.lowercase(Locale.ROOT).indexOf(q)
            if (rel.lowercase(Locale.ROOT).contains(q) || idx >= 0) {
                val snippet = if (idx >= 0) {
                    text.substring((idx - 30).coerceAtLeast(0), (idx + q.length + 50).coerceAtMost(text.length))
                        .replace('\n', ' ')
                } else ""
                hits.add(JSONObject().put("path", rel).put("snippet", snippet))
            }
        }
        return hits
    }

    fun shareText(title: String, text: String): Boolean = runCatching {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, title.take(80))
            putExtra(Intent.EXTRA_TEXT, text)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val chooser = Intent.createChooser(send, title.ifBlank { "Share from JARVIS" })
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        appContext.startActivity(chooser)
        true
    }.getOrDefault(false)

    // --- Meta Muse-style Smart Collections (groceries, trip itineraries, bookmarks, ideas) ---

    private fun loadCollections(): JSONObject =
        runCatching { JSONObject(collectionsPrefs.getString("data", "{}") ?: "{}") }.getOrDefault(JSONObject())

    private fun saveCollections(obj: JSONObject) {
        collectionsPrefs.edit().putString("data", obj.toString()).apply()
    }

    fun addToCollection(collection: String, item: String): Pair<Boolean, String> {
        val col = collection.trim().take(48)
        val value = item.trim().take(240)
        if (col.isBlank() || value.isBlank()) return false to "Collection name and item are required."
        if (!SafetyGuard.isSafeForMemory(value)) return false to "Refused to store potential secret/OTP in collection."
        val root = loadCollections()
        val key = col.lowercase(Locale.ROOT)
        if (!root.has(key) && root.length() >= MAX_COLLECTIONS) {
            return false to "Collection limit ($MAX_COLLECTIONS) reached."
        }
        val entry = root.optJSONObject(key) ?: JSONObject().put("name", col).put("items", JSONArray())
        val arr = entry.optJSONArray("items") ?: JSONArray()
        if (arr.length() >= MAX_ITEMS_PER_COLLECTION) return false to "Collection '$col' is full."
        arr.put(JSONObject().put("text", value).put("done", false).put("ts", System.currentTimeMillis()))
        entry.put("items", arr)
        root.put(key, entry)
        saveCollections(root)
        return true to "Added to '$col' (${arr.length()} items)."
    }

    fun listCollections(): JSONArray {
        val root = loadCollections()
        val out = JSONArray()
        val keys = root.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val entry = root.optJSONObject(k) ?: continue
            val items = entry.optJSONArray("items") ?: JSONArray()
            out.put(JSONObject().put("name", entry.optString("name", k)).put("count", items.length()).put("items", items))
        }
        return out
    }

    fun deleteCollection(collection: String): Boolean {
        val root = loadCollections()
        val key = collection.trim().lowercase(Locale.ROOT)
        if (!root.has(key)) return false
        root.remove(key)
        saveCollections(root)
        return true
    }

    fun fileCount(): Int = listFiles().size
    fun collectionCount(): Int = loadCollections().length()
}
