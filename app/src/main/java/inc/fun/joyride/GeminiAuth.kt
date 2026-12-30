package inc.`fun`.joyride

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.Key
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/** Stores the user's Gemini API key encrypted with Android Keystore AES-GCM. */
class GeminiAuth(context: Context) {
    companion object {
        const val KEY_PAGE_URL = "https://aistudio.google.com/apikey"
        const val DEFAULT_MODEL = "gemini-live-1"
        const val PREF_MODEL = "gemini_live_model"
        val AVAILABLE_MODELS = listOf(
            "gemini-live-1" to "Gemini Live 1 (Recommended)",
            "gemini-4-live" to "Gemini 4 Live",
            "gemini-3.8-live" to "Gemini 3.8 Live",
        )
        const val DEFAULT_VOICE = "Aoede"
        val AVAILABLE_VOICES = listOf("Aoede", "Puck", "Charon", "Kore", "Fenrir")
        const val PREF_VOICE = "gemini_live_voice"

        internal fun normalizeKey(raw: String): String = raw.trim()

        internal fun maskKey(key: String): String {
            val clean = key.trim()
            if (clean.length <= 8) return "••••"
            return "${clean.take(4)}••••${clean.takeLast(4)}"
        }

        internal fun isPlausibleKey(raw: String): Boolean {
            val clean = normalizeKey(raw)
            return clean.length >= 20 && clean.none { it.isWhitespace() }
        }
    }

    class InvalidKeyException(val status: Int) : IOException("Invalid Gemini API key (HTTP $status)")
    class RateLimitedException : IOException("Gemini rate limit reached")

    private val account = context.getSharedPreferences("account", Context.MODE_PRIVATE)
    private val setup = context.getSharedPreferences("setup", Context.MODE_PRIVATE)
    private val alias = "joyride.gemini.key"

    val signedIn: Boolean get() = account.contains("gemini_key")

    var model: String
        get() = setup.getString(PREF_MODEL, null)?.takeIf { id -> AVAILABLE_MODELS.any { it.first == id } }
            ?: DEFAULT_MODEL
        set(value) {
            require(AVAILABLE_MODELS.any { it.first == value })
            setup.edit().putString(PREF_MODEL, value).apply()
        }

    var voice: String
        get() = setup.getString(PREF_VOICE, null)?.takeIf { it in AVAILABLE_VOICES }
            ?: DEFAULT_VOICE
        set(value) {
            require(value in AVAILABLE_VOICES)
            setup.edit().putString(PREF_VOICE, value).apply()
        }

    private fun secretKey(): Key {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return keys.getKey(alias, null) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    fun saveApiKey(rawKey: String) {
        val clean = normalizeKey(rawKey)
        require(isPlausibleKey(clean)) { "Please enter a valid Gemini API key." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
        val payload = JSONObject()
            .put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .put("ct", Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .toString()
        account.edit().putString("gemini_key", payload).apply()
    }

    fun apiKey(): String {
        val raw = account.getString("gemini_key", null) ?: throw InvalidKeyException(401)
        return try {
            val payload = JSONObject(raw)
            val iv = Base64.decode(payload.getString("iv"), Base64.NO_WRAP)
            val ct = Base64.decode(payload.getString("ct"), Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            signOut()
            throw InvalidKeyException(401)
        }
    }

    fun maskedKey(): String? = runCatching { maskKey(apiKey()) }.getOrNull()

    fun signOut() {
        account.edit().clear().apply()
        runCatching {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
        }
    }

    /** Verifies the API key over HTTPS without putting it in the URL query string. */
    fun validateKey(rawKey: String) {
        val clean = normalizeKey(rawKey)
        if (!isPlausibleKey(clean)) throw InvalidKeyException(400)
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models?pageSize=1")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 10_000
            useCaches = false
            setRequestProperty("x-goog-api-key", clean)
            setRequestProperty("User-Agent", "Joyride-Gemini-Android/1")
        }
        try {
            val status = conn.responseCode
            when (status) {
                in 200..299 -> Unit
                429 -> throw RateLimitedException()
                400, 401, 403 -> throw InvalidKeyException(status)
                else -> throw IOException("Gemini returned HTTP $status")
            }
        } finally {
            conn.disconnect()
        }
    }
}
