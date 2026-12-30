package inc.`fun`.joyride.skydive.jarvis

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.VibratorManager
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import inc.`fun`.joyride.skydive.AudioRoutePolicy
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalTime
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Full hardware telemetry, sensor snapshot, Bluetooth route diagnostics, Shizuku status,
 * contacts lookup, camera launcher, haptics, and proactive Tony Stark Daily Briefing.
 */
internal object DeviceTelemetry {

    fun shizukuStatus(context: Context): String {
        val installed = runCatching {
            context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            true
        }.getOrDefault(false)
        return if (installed) "installed_optional_bridge" else "not_installed"
    }

    fun getFullTelemetry(context: Context): JSONObject {
        val bm = context.getSystemService(BatteryManager::class.java)
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryPct = if (level >= 0 && scale > 0) (level * 100 / scale) else bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val tempC = (batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        val voltageMv = batteryIntent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val statusInt = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = statusInt == BatteryManager.BATTERY_STATUS_CHARGING || statusInt == BatteryManager.BATTERY_STATUS_FULL

        val actMgr = context.getSystemService(ActivityManager::class.java)
        val memInfo = ActivityManager.MemoryInfo()
        actMgr?.getMemoryInfo(memInfo)
        val totalRamMb = memInfo.totalMem / (1024 * 1024)
        val availRamMb = memInfo.availMem / (1024 * 1024)

        val stat = runCatching { StatFs(Environment.getDataDirectory().path) }.getOrNull()
        val totalGb = stat?.let { (it.totalBytes / 1_073_741_824.0) } ?: 0.0
        val freeGb = stat?.let { (it.availableBytes / 1_073_741_824.0) } ?: 0.0

        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val transport = when {
            caps == null -> "offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }

        val am = context.getSystemService(AudioManager::class.java)
        val btOutputs = JSONArray()
        am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.forEach { d ->
            if (AudioRoutePolicy.isBluetoothOutputType(d.type)) {
                btOutputs.put("${AudioRoutePolicy.deviceTypeLabel(d.type)}: ${d.productName}")
            }
        }
        val activeComm = am?.communicationDevice?.let {
            "${AudioRoutePolicy.deviceTypeLabel(it.type)}: ${it.productName}"
        } ?: "none"

        val brightness = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrDefault(-1)

        return JSONObject()
            .put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("android", "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            .put("abi", Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown")
            .put("uptime_min", SystemClock.elapsedRealtime() / 60_000L)
            .put("battery_pct", batteryPct)
            .put("battery_temp_c", tempC)
            .put("battery_voltage_mv", voltageMv)
            .put("charging", charging)
            .put("ram_used_mb", totalRamMb - availRamMb)
            .put("ram_avail_mb", availRamMb)
            .put("ram_total_mb", totalRamMb)
            .put("storage_free_gb", "%.1f".format(Locale.US, freeGb))
            .put("storage_total_gb", "%.1f".format(Locale.US, totalGb))
            .put("network", transport)
            .put("vpn_active", caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true)
            .put("downlink_kbps", caps?.linkDownstreamBandwidthKbps ?: 0)
            .put("bt_audio_outputs", btOutputs)
            .put("active_comm_device", activeComm)
            .put("brightness_0_255", brightness)
            .put("notification_access", JarvisNotificationListener.isPermissionGranted(context))
            .put("active_notifications", JarvisNotificationListener.count())
            .put("shizuku", shizukuStatus(context))
    }

    fun readAmbientLightLux(context: Context): Float? {
        val sm = context.getSystemService(SensorManager::class.java) ?: return null
        val sensor = sm.getDefaultSensor(Sensor.TYPE_LIGHT) ?: return null
        var value: Float? = null
        val latch = CountDownLatch(1)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent?) {
                if (event != null && event.values.isNotEmpty()) {
                    value = event.values[0]
                    latch.countDown()
                }
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_FASTEST)
        runCatching { latch.await(450L, TimeUnit.MILLISECONDS) }
        sm.unregisterListener(listener)
        return value
    }

    fun vibrate(context: Context, pattern: String = "confirm"): Boolean = runCatching {
        val vm = context.getSystemService(VibratorManager::class.java) ?: return@runCatching false
        val vib = vm.defaultVibrator
        val effect = when (pattern.lowercase(Locale.ROOT)) {
            "alert", "warning" -> VibrationEffect.createWaveform(longArrayOf(0, 90, 60, 90, 60, 140), -1)
            "pulse", "thinking" -> VibrationEffect.createWaveform(longArrayOf(0, 40, 80, 40), -1)
            "heavy" -> VibrationEffect.createOneShot(180, VibrationEffect.DEFAULT_AMPLITUDE)
            else -> VibrationEffect.createOneShot(60, 180)
        }
        vib.vibrate(effect)
        true
    }.getOrDefault(false)

    fun openCamera(context: Context, mode: String = "photo"): Boolean = runCatching {
        val action = if (mode.lowercase(Locale.ROOT) == "video") {
            MediaStore.ACTION_VIDEO_CAPTURE
        } else {
            MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA
        }
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (mode.lowercase(Locale.ROOT) == "selfie") {
            intent.putExtra("android.intent.extras.CAMERA_FACING", 1)
        }
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    fun searchContacts(context: Context, query: String): JSONObject {
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return JSONObject()
                .put("ok", false)
                .put("error", "READ_CONTACTS permission not granted. Enable Contacts in JARVIS Permissions panel.")
        }
        val q = query.trim()
        if (q.isBlank()) return JSONObject().put("ok", false).put("error", "Query is empty.")
        val matches = JSONArray()
        runCatching {
            val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val proj = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            context.contentResolver.query(
                uri, proj,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf("%$q%"),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )?.use { cursor ->
                while (cursor.moveToNext() && matches.length() < 10) {
                    matches.put(
                        JSONObject()
                            .put("name", cursor.getString(0).orEmpty())
                            .put("number", cursor.getString(1).orEmpty())
                    )
                }
            }
        }
        return JSONObject().put("ok", true).put("count", matches.length()).put("contacts", matches)
    }

    /** Tony Stark proactive briefing summarizing device vitals, rules, workspace, and notifications. */
    fun buildDailyBriefing(context: Context, workspace: JarvisWorkspace, memory: JarvisMemoryStore): JSONObject {
        val hour = LocalTime.now().hour
        val greeting = when (hour) {
            in 4..11 -> "Good morning, sir."
            in 12..16 -> "Good afternoon, sir."
            in 17..21 -> "Good evening, sir."
            else -> "Online and standing by, sir."
        }
        val telemetry = getFullTelemetry(context)
        val rulesCount = JarvisRuleEngine.listRules(context).length()
        val notifs = if (JarvisNotificationListener.isPermissionGranted(context)) {
            JarvisNotificationListener.getRecent(limit = 5)
        } else {
            JSONArray()
        }
        return JSONObject()
            .put("greeting", greeting)
            .put("telemetry", telemetry)
            .put("automation_rules_count", rulesCount)
            .put("workspace_files_count", workspace.fileCount())
            .put("collections_count", workspace.collectionCount())
            .put("saved_memories_count", memory.searchMemories().size)
            .put("saved_routines_count", memory.listRoutines().size)
            .put("recent_notifications", notifs)
    }
}
