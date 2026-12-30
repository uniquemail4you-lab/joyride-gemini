package inc.`fun`.joyride.skydive.jarvis

import android.app.Notification
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Real Android NotificationListenerService providing:
 * 1. Privacy-sanitized active notification summaries (OTPs/secrets redacted, prompt-injection flagged)
 * 2. Official RemoteInput quick-replies for WhatsApp, Telegram, Instagram, Google Messages, etc.
 * 3. Live notification trigger feed for JarvisRuleEngine.
 */
class JarvisNotificationListener : NotificationListenerService() {
    data class NotifEntry(
        val key: String,
        val packageName: String,
        val appLabel: String,
        val title: String,
        val text: String,
        val postTime: Long,
        val canReply: Boolean,
        val replyAction: Notification.Action?
    )

    companion object {
        @Volatile var instance: JarvisNotificationListener? = null
            private set

        private val cache = ConcurrentHashMap<String, NotifEntry>()

        fun isPermissionGranted(context: Context): Boolean {
            val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
            val cn = ComponentName(context, JarvisNotificationListener::class.java).flattenToString()
            val cnShort = ComponentName(context, JarvisNotificationListener::class.java).flattenToShortString()
            return flat.contains(cn) || flat.contains(cnShort)
        }

        fun getRecent(appFilter: String = "", limit: Int = 20): JSONArray {
            val filter = appFilter.trim().lowercase()
            val out = JSONArray()
            cache.values
                .filter {
                    filter.isBlank() ||
                        it.packageName.lowercase().contains(filter) ||
                        it.appLabel.lowercase().contains(filter) ||
                        it.title.lowercase().contains(filter)
                }
                .sortedByDescending { it.postTime }
                .take(limit.coerceIn(1, 40))
                .forEach { n ->
                    val safeTitle = SafetyGuard.sanitizeUntrustedScreenText(n.title)
                    val safeText = SafetyGuard.sanitizeUntrustedScreenText(n.text)
                    val inj = SafetyGuard.containsPromptInjection(n.title) || SafetyGuard.containsPromptInjection(n.text)
                    out.put(
                        JSONObject()
                            .put("key", n.key)
                            .put("package", n.packageName)
                            .put("app", n.appLabel)
                            .put("title", safeTitle)
                            .put("text", safeText)
                            .put("time_ms", n.postTime)
                            .put("can_reply", n.canReply)
                            .put("prompt_injection_detected", inj)
                    )
                }
            return out
        }

        fun count(): Int = cache.size

        fun replyTo(context: Context, key: String, message: String): Pair<Boolean, String> {
            val entry = cache[key] ?: return false to "Notification not found or expired."
            val action = entry.replyAction ?: return false to "This notification does not support quick reply."
            val remoteInputs = action.remoteInputs ?: return false to "No reply input attached."
            return runCatching {
                val intent = Intent()
                val bundle = Bundle()
                for (ri in remoteInputs) {
                    bundle.putCharSequence(ri.resultKey, SafetyGuard.sanitizeInputText(message, 1000))
                }
                RemoteInput.addResultsToIntent(remoteInputs, intent, bundle)
                action.actionIntent.send(context, 0, intent)
                true to "Reply sent to ${entry.appLabel} (${SafetyGuard.redactSecrets(entry.title)})"
            }.getOrElse {
                false to "Quick reply failed: ${it.message ?: it.javaClass.simpleName}"
            }
        }

        fun dismiss(key: String): Pair<Boolean, String> {
            val svc = instance ?: return false to "Notification Listener not connected."
            return runCatching {
                svc.cancelNotification(key)
                cache.remove(key)
                true to "Notification dismissed."
            }.getOrElse { false to "Dismiss failed: ${it.message}" }
        }

        fun clearAll(): Pair<Boolean, String> {
            val svc = instance ?: return false to "Notification Listener not connected."
            return runCatching {
                svc.cancelAllNotifications()
                cache.clear()
                true to "Cleared all dismissible notifications."
            }.getOrElse { false to "Clear failed: ${it.message}" }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        cache.clear()
        runCatching {
            activeNotifications?.forEach { ingest(it, triggerRules = false) }
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        instance = null
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn != null) ingest(sbn, triggerRules = true)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn != null) cache.remove(sbn.key)
    }

    private fun ingest(sbn: StatusBarNotification, triggerRules: Boolean) {
        if (sbn.packageName == packageName) return
        val notif = sbn.notification ?: return
        val extras = notif.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val text = bigText.ifBlank { extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty() }
        if (title.isBlank() && text.isBlank()) return

        val appLabel = runCatching {
            val ai = packageManager.getApplicationInfo(sbn.packageName, 0)
            packageManager.getApplicationLabel(ai).toString()
        }.getOrDefault(sbn.packageName.substringAfterLast('.'))

        val replyAction = notif.actions?.firstOrNull { act ->
            act.remoteInputs?.any { it.allowFreeFormInput } == true && act.actionIntent != null
        }

        val entry = NotifEntry(
            key = sbn.key,
            packageName = sbn.packageName,
            appLabel = appLabel,
            title = title,
            text = text,
            postTime = sbn.postTime,
            canReply = replyAction != null,
            replyAction = replyAction
        )
        cache[sbn.key] = entry
        if (cache.size > 60) {
            val oldest = cache.values.minByOrNull { it.postTime }?.key
            if (oldest != null) cache.remove(oldest)
        }
        if (triggerRules) {
            runCatching {
                JarvisRuleEngine.onNotificationEvent(
                    context = applicationContext,
                    packageName = sbn.packageName,
                    text = "$title $text"
                )
            }
        }
    }
}
