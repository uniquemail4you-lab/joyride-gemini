package inc.`fun`.joyride.skydive

import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/** Bounded in-memory session diagnostics log. Never logs API keys or user passwords. */
internal object SessionLog {
    private const val MAX_LINES = 120
    private val lines = ArrayDeque<String>(MAX_LINES)
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Volatile var framesSent: Int = 0
    @Volatile var toolCalls: Int = 0
    @Volatile var reconnects: Int = 0
    @Volatile var lastError: String = ""

    @Synchronized fun reset() {
        lines.clear()
        framesSent = 0
        toolCalls = 0
        reconnects = 0
        lastError = ""
    }

    @Synchronized fun add(tag: String, message: String) {
        val safe = message.replace(Regex("AIza[0-9A-Za-z_-]{10,}"), "AIza••••")
        val stamp = fmt.format(Date())
        if (lines.size >= MAX_LINES) lines.removeFirst()
        lines.addLast("$stamp [$tag] $safe")
    }

    @Synchronized fun error(tag: String, message: String) {
        val safe = message.replace(Regex("AIza[0-9A-Za-z_-]{10,}"), "AIza••••")
        lastError = safe
        add(tag, "ERROR: $safe")
    }

    @Synchronized fun dump(): String {
        val header = "Frames sent: $framesSent · Tools: $toolCalls · Reconnects: $reconnects"
        return if (lines.isEmpty()) "$header\n\nNo session events yet."
        else "$header\n\n" + lines.joinToString("\n")
    }
}
