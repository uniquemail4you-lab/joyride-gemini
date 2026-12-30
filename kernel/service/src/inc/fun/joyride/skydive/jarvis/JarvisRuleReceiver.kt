package inc.`fun`.joyride.skydive.jarvis

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Receives AlarmManager daily triggers, power events, and boot completion for JarvisRuleEngine. */
class JarvisRuleReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_DAILY_RULE = "inc.fun.joyride.gemini.ACTION_DAILY_RULE"
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_DAILY_RULE -> {
                val id = intent.getStringExtra("rule_id").orEmpty()
                if (id.isNotBlank()) JarvisRuleEngine.onDailyAlarm(context.applicationContext, id)
            }
            Intent.ACTION_POWER_CONNECTED -> JarvisRuleEngine.onPowerEvent(context.applicationContext, connected = true)
            Intent.ACTION_POWER_DISCONNECTED -> JarvisRuleEngine.onPowerEvent(context.applicationContext, connected = false)
            Intent.ACTION_BOOT_COMPLETED -> JarvisRuleEngine.rescheduleAll(context.applicationContext)
        }
    }
}
