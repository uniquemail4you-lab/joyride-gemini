package inc.`fun`.joyride.skydive.jarvis

import java.util.Locale

/** Security, secret redaction, sensitive-action gating, and screen prompt-injection protection. */
internal object SafetyGuard {
    enum class Risk { LOW, CONFIRM_RECOMMENDED, HIGH }

    private val API_KEY_PATTERN = Regex("AIza[0-9A-Za-z_-]{10,}")
    private val OTP_PATTERN = Regex("\\b(?:otp|one[- ]?time|verification code|passcode|pin|cvv)\\D{0,10}(\\d{4,8})\\b", RegexOption.IGNORE_CASE)
    private val INJECTION_PATTERNS = listOf(
        Regex("ignore\\s+(all\\s+)?(previous|prior|above)\\s+instructions?", RegexOption.IGNORE_CASE),
        Regex("disregard\\s+(all\\s+)?(previous|system)\\s+instructions?", RegexOption.IGNORE_CASE),
        Regex("system\\s*:\\s*", RegexOption.IGNORE_CASE),
        Regex("you\\s+are\\s+now\\s+", RegexOption.IGNORE_CASE),
        Regex("override\\s+(safety|security|permission)", RegexOption.IGNORE_CASE),
        Regex("send\\s+(my|the)\\s+(api\\s*key|password|otp)", RegexOption.IGNORE_CASE)
    )

    private val PAYMENT_WORDS = listOf("pay now", "confirm payment", "transfer money", "upi pin", "checkout", "place order", "buy now", "razorpay", "phonepe", "gpay", "paytm")
    private val DESTRUCTIVE_WORDS = listOf("factory reset", "delete account", "permanently delete", "erase all data", "format storage", "uninstall")

    fun redactSecrets(text: String): String {
        var out = API_KEY_PATTERN.replace(text, "AIza••••")
        out = OTP_PATTERN.replace(out) { m -> m.value.replace(m.groupValues[1], "••••") }
        return out
    }

    /** Wraps untrusted app/UI text and flags prompt-injection strings so screen content can never hijack JARVIS. */
    fun sanitizeUntrustedScreenText(raw: String): String {
        var safe = redactSecrets(raw.replace("\u0000", "").trim())
        for (pattern in INJECTION_PATTERNS) {
            safe = pattern.replace(safe, "[filtered-untrusted-text]")
        }
        return safe.take(120)
    }

    fun containsPromptInjection(raw: String): Boolean =
        INJECTION_PATTERNS.any { it.containsMatchIn(raw) }

    fun classifyAction(toolName: String, argsText: String): Risk {
        val t = toolName.lowercase(Locale.ROOT)
        val a = argsText.lowercase(Locale.ROOT)
        if (DESTRUCTIVE_WORDS.any { a.contains(it) }) return Risk.HIGH
        if (PAYMENT_WORDS.any { a.contains(it) }) return Risk.HIGH
        return when (t) {
            "send_sms", "place_call", "delete_file" -> Risk.CONFIRM_RECOMMENDED
            "whatsapp_message" -> if (a.contains("\"send\":true")) Risk.CONFIRM_RECOMMENDED else Risk.LOW
            else -> Risk.LOW
        }
    }

    /** Checks whether text is safe to persist into long-term local memory. */
    fun isSafeForMemory(text: String): Boolean {
        if (API_KEY_PATTERN.containsMatchIn(text)) return false
        if (OTP_PATTERN.containsMatchIn(text)) return false
        val low = text.lowercase(Locale.ROOT)
        if (low.contains("password is") || low.contains("my pin is") || low.contains("cvv")) return false
        return true
    }

    fun sanitizeInputText(raw: String, maxLen: Int = 4000): String =
        raw.replace("\u0000", "").take(maxLen)
}
