package inc.`fun`.joyride

import android.Manifest
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.app.StatusBarManager
import android.content.*
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.*
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.animation.DecelerateInterpolator
import android.widget.*
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.ComponentActivity
import inc.`fun`.joyride.art.*
import inc.`fun`.joyride.skydive.SkydiveForeground
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.net.UnknownHostException

class MainActivity : ComponentActivity() {
    private enum class Page { WELCOME, SIGN_IN, ACCESS, HOME }
    private val auth by lazy { GeminiAuth(applicationContext) }
    private val setup by lazy { getSharedPreferences("setup", MODE_PRIVATE) }
    private val live get() = SkydiveForeground.active != null
    private val connected get() = SkydiveWindows.instance != null
    private val controls by lazy { ComponentName(this, SkydiveWindows::class.java) }
    private val accessGuide = AccessGuide.current()
    // A service can still be enabled while Android is rebinding it after an update.
    private val controlsEnabled get() = connected || isServiceEnabled(contentResolver, controls)
    private val controlsWait = ControlsWait()
    private val main = Handler(Looper.getMainLooper())
    private val reconnectTimeout = Runnable { refresh() }
    private val back = OnBackInvokedCallback { goBack() }
    private lateinit var container: ScrollView
    private lateinit var pages: FrameLayout
    private val current get() = pages.getChildAt(pages.childCount - 1)
    private lateinit var page: Page
    private var unwrapped = false
    private enum class AccessStep { INTRO, GUIDE, RETRY }
    private var accessStep = AccessStep.INTRO
    private var accessDenied = false
    private var widgetStart = false
    private var offerWidget = false
    private var pendingStart = false
    // A tile or widget start returns to the app underneath instead of the home screen.
    private var quickStart = false
    private var popup: PopupMenu? = null
    private var dialog: AlertDialog? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        container = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            setOnApplyWindowInsetsListener { v, insets ->
                val safe = insets.getInsets(
                    WindowInsets.Type.systemBars() or
                        WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
                )
                val pad = ((windowManager.currentWindowMetrics.bounds.width() - safe.left - safe.right - dp(520)) / 2)
                    .coerceAtLeast(0)
                v.setPadding(safe.left + pad, safe.top, safe.right + pad, safe.bottom)
                insets
            }
        }
        pages = FrameLayout(this)
        container.addView(pages, MATCH_PARENT, MATCH_PARENT)
        setContentView(container)
        unwrapped = state?.getBoolean("unwrapped") == true
        accessStep = state?.getString("accessStep")?.let(AccessStep::valueOf) ?: AccessStep.INTRO
        pendingStart = state?.getBoolean("pendingStart") == true
        quickStart = state?.getBoolean("quickStart") == true
        controlsWait.deadline = state?.getLong("controlsDeadline") ?: 0L
        accessDenied = state?.getBoolean("accessDenied") == true
        widgetStart = state?.getBoolean("widgetStart") ?: isWidgetStart(intent)
        val saved = state?.getString("page")?.let(Page::valueOf)
        show(
            when {
                live -> Page.HOME
                saved != null -> saved
                !setup.getBoolean("welcomed", false) -> Page.WELCOME
                !auth.signedIn -> Page.SIGN_IN
                !setup.getBoolean("finished", false) -> Page.ACCESS
                else -> Page.HOME
            }
        )
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("page", page.name)
        out.putBoolean("unwrapped", (current as? WelcomeView)?.unwrapped ?: unwrapped)
        out.putString("accessStep", accessStep.name)
        out.putBoolean("accessDenied", accessDenied)
        out.putBoolean("widgetStart", widgetStart)
        out.putBoolean("pendingStart", pendingStart)
        out.putBoolean("quickStart", quickStart)
        out.putLong("controlsDeadline", controlsWait.deadline)
    }

    private fun show(next: Page, rebuild: Boolean = false) {
        if (::page.isInitialized && page == next && !rebuild) return
        offerWidget = false
        page = next
        val intro = (current as? WelcomeView)?.takeIf {
            next == Page.SIGN_IN && it.width > 0 && ValueAnimator.areAnimatorsEnabled()
        }
        if (intro == null) pages.removeAllViews()
        val screen = when (next) {
            Page.WELCOME -> WelcomeView(this, unwrapped) {
                unwrapped = true
                setup.edit().putBoolean("welcomed", true).apply()
                show(Page.SIGN_IN)
            }
            Page.SIGN_IN -> SetupView(this, false, ::goBack, ::saveGeminiKey) {}
            Page.ACCESS -> SetupView(this, true, ::goBack, ::enableAccess, ::skip)
            Page.HOME -> HomeView(this, {
                if (live) SkydiveForeground.active?.end() else startVoice()
            }, ::options) { browse(Uri.parse(GeminiAuth.KEY_PAGE_URL)) }
        }
        pages.addView(screen, MATCH_PARENT, MATCH_PARENT)
        if (intro != null) {
            // Cover the greeting in place. Joy stays at his final pose until the new page passes.
            intro.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            screen.setBackgroundColor(Color.BLACK)
            screen.translationX = intro.width.toFloat()
            screen.animate().translationX(0f).setDuration(300).setInterpolator(DecelerateInterpolator())
                .withEndAction { pages.removeView(intro) }.start()
        }
        container.scrollTo(0, 0)
        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back)
        if (next == Page.SIGN_IN || next == Page.ACCESS)
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        refresh()
    }

    private fun goBack() {
        when (page) {
            Page.SIGN_IN -> {
                if (auth.signedIn && setup.getBoolean("finished", false)) show(Page.HOME)
                else {
                    unwrapped = true
                    show(Page.WELCOME)
                }
            }
            Page.ACCESS -> {
                if (accessStep != AccessStep.INTRO && controlsEnabled) return finishSetup()
                when (accessStep) {
                    AccessStep.RETRY -> showAccessGuide()
                    AccessStep.GUIDE -> {
                        accessStep = AccessStep.INTRO
                        show(Page.ACCESS, rebuild = true)
                    }
                    AccessStep.INTRO -> if (pendingStart) skip() else show(Page.SIGN_IN)
                }
            }
            else -> Unit
        }
    }

    private fun refresh() {
        if (page == Page.HOME && denialPending && !live) {
            denialPending = false
            accessDenied = true
            widgetStart = false
            pendingStart = false
            controlsWait.deadline = 0L
            keyError = null
            offerWidget = false
        }
        if ((page == Page.ACCESS || page == Page.HOME) && !auth.signedIn && !live) {
            pendingStart = false
            controlsWait.deadline = 0L
            return show(Page.SIGN_IN)
        }
        if (page == Page.ACCESS && (accessStep != AccessStep.INTRO || pendingStart) && controlsEnabled) return finishSetup()
        when (val view = current) {
            is SetupView -> if (page == Page.SIGN_IN) {
                val title = "I'm powered by Gemini"
                val masked = auth.maskedKey()
                val body: CharSequence = when {
                    validatingKey -> "Checking your Gemini API key…"
                    keyError != null -> keyError!!
                    masked != null -> "Saved key: $masked\nPaste a new key below to replace it, or tap Continue."
                    else -> getString(R.string.sharing_notice)
                }
                val primaryLabel = when {
                    validatingKey -> "Validating…"
                    view.enteredKey.isBlank() && auth.signedIn -> "Continue"
                    else -> "Save & Continue"
                }
                view.showGeminiKey(
                    title = title,
                    body = body,
                    button = primaryLabel,
                    secondaryLabel = getString(R.string.get_api_key),
                    busy = validatingKey,
                    onSecondary = { browse(Uri.parse(GeminiAuth.KEY_PAGE_URL)) }
                )
            } else {
                val title = "I can use any app you ask me to"
                val controls = getString(R.string.controls_name)
                if (controlsEnabled) view.show(title, "You can turn off $controls in Accessibility at any time.", "Continue")
                else if (accessStep != AccessStep.INTRO)
                    view.showAccessHelp(accessStep == AccessStep.RETRY, ::openAppInfo, ::showAccessGuide, accessGuide)
                else view.show(
                    title,
                    getString(R.string.enable_controls, controls),
                    "Enable app access",
                    canSkip = true
                )
            }
            is HomeView -> {
                if (accessDenied && !live) {
                    return view.showAccount(false, false, false, keyError ?: denialDetail) {
                        accessDenied = false
                        keyError = null
                        denialDetail = null
                        show(Page.SIGN_IN)
                    }
                }
                if (controlsWait.deadline != 0L && visible.value === this) {
                    main.removeCallbacks(reconnectTimeout)
                    when (controlsWait.advance(SystemClock.uptimeMillis(), connected, controlsEnabled)) {
                        ControlsWait.Result.ENABLE -> return show(Page.ACCESS)
                        ControlsWait.Result.WAIT -> main.postAtTime(reconnectTimeout, controlsWait.deadline)
                        ControlsWait.Result.READY -> requestVoicePermissions()
                        ControlsWait.Result.TIMEOUT -> {
                            pendingStart = false
                            message = getString(R.string.controls_timeout)
                        }
                        ControlsWait.Result.IDLE -> Unit
                    }
                }
                if (!widgetStart && !live && !pendingStart && message.isEmpty() && visible.value === this) {
                    offerWidget = offerWidget || StartWidget.takeOffer(this, setup)
                }
                val status = when {
                    controlsWait.deadline != 0L -> getString(R.string.controls_wait)
                    message.isNotEmpty() -> message
                    !live && !pendingStart -> auth.summaryLine()
                    else -> ""
                }
                view.show(live, pendingStart, status, if (offerWidget) ::addWidget else null)
            }
        }
    }

    private fun browse(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "A web browser is required.", Toast.LENGTH_LONG).show()
        }
    }

    private fun saveGeminiKey() {
        if (validatingKey) return
        val setupView = current as? SetupView ?: return
        val raw = GeminiAuth.normalizeKey(setupView.enteredKey)
        if (raw.isEmpty() && auth.signedIn) {
            keyError = null
            accessDenied = false
            return show(if (setup.getBoolean("finished", false)) Page.HOME else Page.ACCESS)
        }
        if (!GeminiAuth.isPlausibleKey(raw)) {
            keyError = "Please paste a valid Gemini API key from Google AI Studio."
            return refresh()
        }
        validatingKey = true
        keyError = null
        refresh()
        val store = auth
        authScope.launch {
            val failure = runCatching {
                store.validateKey(raw)
                store.saveApiKey(raw)
            }.exceptionOrNull()
            withContext(Dispatchers.Main) {
                validatingKey = false
                keyError = when (failure) {
                    null -> null
                    is UnknownHostException -> "Couldn’t reach Gemini. Check your connection and try again."
                    is java.net.SocketTimeoutException -> "Connection timed out while checking your key. Try again."
                    is GeminiAuth.InvalidKeyException -> failure.detail ?: "Gemini rejected that API key (HTTP ${failure.status})."
                    is GeminiAuth.RateLimitedException -> null // Key works, just temporarily rate-limited.
                    else -> failure.message ?: "Couldn’t verify that key. Try again."
                }
                if (failure is GeminiAuth.RateLimitedException) {
                    runCatching { store.saveApiKey(raw) }
                }
                if (keyError == null) {
                    accessDenied = false
                    visible.value?.let { activity ->
                        if (activity.setup.getBoolean("finished", false) && activity.controlsEnabled) {
                            activity.show(Page.HOME)
                        } else {
                            activity.show(Page.ACCESS)
                        }
                    }
                } else {
                    visible.value?.refresh()
                }
            }
        }
    }

    private fun showAccessGuide() {
        accessStep = AccessStep.GUIDE
        refresh()
    }

    private fun openAppInfo() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            accessStep = AccessStep.RETRY
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Touch and hold Joyride, then tap App info.", Toast.LENGTH_LONG).show()
        }
    }

    private fun enableAccess() {
        if (controlsEnabled) return finishSetup()
        try {
            // Stock Settings scrolls to and highlights this preference. Other Settings apps can ignore it.
            startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .putExtra(":settings:fragment_args_key", controls.flattenToString())
            )
            accessStep = AccessStep.GUIDE
            val hint = if (accessGuide == AccessGuide.ANDROID) R.string.controls_hint else R.string.galaxy_hint
            Toast.makeText(this, getString(hint, getString(R.string.controls_name)), Toast.LENGTH_LONG).show()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Open Accessibility in Android Settings.", Toast.LENGTH_LONG).show()
        }
    }

    private fun skip() {
        pendingStart = false
        finishSetup()
    }

    private fun finishSetup() {
        accessStep = AccessStep.INTRO
        setup.edit().putBoolean("finished", true).apply()
        val resumeStart = pendingStart
        pendingStart = false
        show(Page.HOME)
        if (resumeStart) startVoice(quick = quickStart)
    }

    private fun addWidget() {
        offerWidget = false
        refresh()
        if (!StartWidget.requestPin(this, setup)) {
            dialog = AlertDialog.Builder(this).setTitle(R.string.add_widget).setMessage(R.string.manual_widget)
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private fun addTile() {
        val manager = getSystemService(StatusBarManager::class.java)
        if (manager == null) {
            Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            return
        }
        manager.requestAddTileService(
            ComponentName(this, StartTile::class.java),
            getString(R.string.app_name),
            Icon.createWithResource(this, R.drawable.notification_cursor),
            mainExecutor
        ) { result ->
            when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> Unit
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                    Toast.makeText(this, R.string.tile_already_added, Toast.LENGTH_SHORT).show()
                else -> Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun chooseSessionLimit() {
        val limit = SessionLimit(this)
        val labels = limit.choices.map {
            resources.getQuantityString(R.plurals.session_minutes, it, it)
        }.toTypedArray()
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.session_limit)
            .setSingleChoiceItems(labels, limit.choices.indexOf(limit.minutes)) { picker, index ->
                limit.minutes = limit.choices[index]
                picker.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun chooseModel() {
        val models = GeminiAuth.AVAILABLE_MODELS
        val labels = models.map { it.second }.toTypedArray()
        val selected = models.indexOfFirst { it.first == auth.model }.coerceAtLeast(0)
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.choose_model)
            .setSingleChoiceItems(labels, selected) { picker, index ->
                auth.model = models[index].first
                picker.dismiss()
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun chooseVoice() {
        val voices = GeminiAuth.AVAILABLE_VOICES
        val labels = voices.toTypedArray()
        val selected = voices.indexOf(auth.voice).coerceAtLeast(0)
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.choose_voice)
            .setSingleChoiceItems(labels, selected) { picker, index ->
                auth.voice = voices[index]
                picker.dismiss()
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun chooseLanguage() {
        val modes = GeminiAuth.LanguageMode.entries
        val labels = modes.map { it.label }.toTypedArray()
        val selected = modes.indexOf(auth.language).coerceAtLeast(0)
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.choose_language)
            .setSingleChoiceItems(labels, selected) { picker, index ->
                auth.language = modes[index]
                picker.dismiss()
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun chooseVisionQuality() {
        val presets = GeminiAuth.VisionQuality.entries
        val labels = presets.map { it.label }.toTypedArray()
        val selected = presets.indexOf(auth.visionQuality).coerceAtLeast(0)
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.choose_vision)
            .setSingleChoiceItems(labels, selected) { picker, index ->
                auth.visionQuality = presets[index]
                picker.dismiss()
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun chooseLiveFeatures() {
        val labels = arrayOf(
            "Full Auto Mode (no step confirmations)",
            "Google Search grounding",
            "Floating control pill",
            "Live voice captions",
            "Auto loudspeaker (when no BT/headset)",
            "Auto-pause mic on call / media"
        )
        val checked = booleanArrayOf(
            auth.fullAutoMode,
            auth.googleSearchEnabled,
            auth.floatingPillEnabled,
            auth.liveCaptionsEnabled,
            auth.autoSpeakerphone,
            auth.autoPauseOnMediaOrCall
        )
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.live_features)
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                when (which) {
                    0 -> auth.fullAutoMode = isChecked
                    1 -> auth.googleSearchEnabled = isChecked
                    2 -> auth.floatingPillEnabled = isChecked
                    3 -> auth.liveCaptionsEnabled = isChecked
                    4 -> auth.autoSpeakerphone = isChecked
                    5 -> auth.autoPauseOnMediaOrCall = isChecked
                }
            }
            .setPositiveButton(android.R.string.ok) { _, _ -> refresh() }
            .show()
    }

    private fun showPermissionsPanel() {
        val pm = getSystemService(android.os.PowerManager::class.java)
        val nm = getSystemService(android.app.NotificationManager::class.java)
        val accOk = controlsEnabled
        val micOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notifOk = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val batteryOk = pm?.isIgnoringBatteryOptimizations(packageName) == true
        val writeSettingsOk = Settings.System.canWrite(this)
        val dndOk = nm?.isNotificationPolicyAccessGranted == true
        val notifListenerOk = inc.`fun`.joyride.skydive.jarvis.JarvisNotificationListener.isPermissionGranted(this)
        val contactsOk = checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

        val items = arrayOf(
            "${if (accOk) "✅" else "⚠️"} Accessibility (Unique Operator Controls)",
            "${if (micOk) "✅" else "⚠️"} Microphone access",
            "${if (notifOk) "✅" else "⚠️"} Notifications (Android 13+)",
            "${if (batteryOk) "✅" else "⚠️"} Battery unrestricted (no background kill)",
            "${if (writeSettingsOk) "✅" else "⚠️"} Modify System Settings (brightness / timeout / rotate)",
            "${if (dndOk) "✅" else "⚠️"} Do Not Disturb access",
            "${if (notifListenerOk) "✅" else "⚠️"} Notification Access (read & quick-reply WhatsApp/TG)",
            "${if (contactsOk) "✅" else "⚠️"} Contacts access (optional lookup)"
        )
        dialog = AlertDialog.Builder(this)
            .setTitle("Unique Operator permissions & readiness")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> runCatching {
                        startActivity(
                            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                .putExtra(":settings:fragment_args_key", controls.flattenToString())
                        )
                    }
                    1 -> requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
                    2 -> if (Build.VERSION.SDK_INT >= 33) {
                        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), MICROPHONE)
                    }
                    3 -> runCatching {
                        startActivity(
                            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                                .setData(Uri.parse("package:$packageName"))
                        )
                    }.onFailure {
                        runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                    }
                    4 -> runCatching {
                        startActivity(
                            Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS)
                                .setData(Uri.parse("package:$packageName"))
                        )
                    }
                    5 -> runCatching {
                        startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                    }
                    6 -> runCatching {
                        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    }
                    7 -> requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), MICROPHONE)
                }
            }
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showBriefingPanel() {
        val ws = inc.`fun`.joyride.skydive.jarvis.JarvisWorkspace(this)
        val mem = inc.`fun`.joyride.skydive.jarvis.JarvisMemoryStore(this)
        val b = inc.`fun`.joyride.skydive.jarvis.DeviceTelemetry.buildDailyBriefing(this, ws, mem)
        val t = b.optJSONObject("telemetry") ?: org.json.JSONObject()
        val msg = buildString {
            append("${b.optString("greeting")}\n\n")
            append("Device: ${t.optString("model")} · ${t.optString("android")}\n")
            append("Battery: ${t.optInt("battery_pct")}% (${if (t.optBoolean("charging")) "Charging" else "Discharging"}) · ${t.optDouble("battery_temp_c")}°C\n")
            append("RAM: ${t.optLong("ram_used_mb")}/${t.optLong("ram_total_mb")} MB · Storage Free: ${t.optString("storage_free_gb")} GB\n")
            append("Network: ${t.optString("network")} · VPN: ${t.optBoolean("vpn_active")}\n")
            append("Active Audio: ${t.optString("active_comm_device")}\n")
            append("Shizuku: ${t.optString("shizuku")}\n")
            append("Notification Access: ${if (t.optBoolean("notification_access")) "ON (${t.optInt("active_notifications")} active)" else "OFF"}\n\n")
            append("Rules: ${b.optInt("automation_rules_count")} · Workspace files: ${b.optInt("workspace_files_count")}\n")
            append("Collections: ${b.optInt("collections_count")} · Memories: ${b.optInt("saved_memories_count")} · Routines: ${b.optInt("saved_routines_count")}")
        }
        dialog = AlertDialog.Builder(this)
            .setTitle("JARVIS Daily Briefing")
            .setMessage(msg)
            .setPositiveButton("Share") { _, _ -> ws.shareText("Unique Operator Briefing", msg) }
            .setNegativeButton(android.R.string.ok, null)
            .show()
    }

    private fun showRulesPanel() {
        val rules = inc.`fun`.joyride.skydive.jarvis.JarvisRuleEngine.listRules(this)
        if (rules.length() == 0) {
            dialog = AlertDialog.Builder(this)
                .setTitle("Automation Rules")
                .setMessage("No rules yet. Tell Unique Operator e.g.:\n• \"When battery drops below 20%, notify me to plug in\"\n• \"Every day at 08:30 remind me to drink water\"\n• \"When charger connects, set volume to 70%\"")
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        val labels = Array(rules.length()) { i ->
            val r = rules.optJSONObject(i) ?: org.json.JSONObject()
            val on = if (r.optBoolean("enabled", true)) "✅" else "⏸"
            "$on ${r.optString("name")} [${r.optString("trigger")} → ${r.optString("action")}] (${r.optInt("fire_count")}x)"
        }
        dialog = AlertDialog.Builder(this)
            .setTitle("Automation Rules (${rules.length()})")
            .setItems(labels) { _, idx ->
                val r = rules.optJSONObject(idx) ?: return@setItems
                val id = r.optString("id")
                val enabled = r.optBoolean("enabled", true)
                dialog = AlertDialog.Builder(this)
                    .setTitle(r.optString("name"))
                    .setMessage("Trigger: ${r.optString("trigger")} (${r.optString("trigger_value")})\nAction: ${r.optString("action")} (${r.optString("action_value")})\nFingerprint: ${r.optString("fingerprint")}")
                    .setPositiveButton(if (enabled) "Disable" else "Enable") { _, _ ->
                        inc.`fun`.joyride.skydive.jarvis.JarvisRuleEngine.toggleRule(this, id, !enabled)
                        showRulesPanel()
                    }
                    .setNeutralButton("Test") { _, _ ->
                        val (_, res) = inc.`fun`.joyride.skydive.jarvis.JarvisRuleEngine.testRule(this, id)
                        Toast.makeText(this, res, Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Delete") { _, _ ->
                        inc.`fun`.joyride.skydive.jarvis.JarvisRuleEngine.deleteRule(this, id)
                        showRulesPanel()
                    }
                    .show()
            }
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showWorkspacePanel() {
        val ws = inc.`fun`.joyride.skydive.jarvis.JarvisWorkspace(this)
        val files = ws.listFiles()
        val collections = ws.listCollections()
        val text = buildString {
            append("Workspace Files (${files.size}):\n")
            if (files.isEmpty()) append("  Ask Unique Operator to save notes, plans, or code!\n")
            else files.take(20).forEach { append("  • ${it.optString("path")} (${it.optLong("bytes")} B)\n") }
            append("\nSmart Collections (${collections.length()}):\n")
            if (collections.length() == 0) append("  None yet (e.g. Groceries, Trip Plan, Ideas).\n")
            else {
                for (i in 0 until collections.length()) {
                    val c = collections.optJSONObject(i) ?: continue
                    append("  • ${c.optString("name")} (${c.optInt("count")} items)\n")
                }
            }
        }
        dialog = AlertDialog.Builder(this)
            .setTitle("Workspace & Collections")
            .setMessage(text)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showAuditLogPanel() {
        val entries = inc.`fun`.joyride.skydive.jarvis.SentinelAuditLog.recent(this, 30)
        val text = if (entries.length() == 0) {
            "No audited actions yet."
        } else {
            buildString {
                for (i in 0 until entries.length()) {
                    val e = entries.optJSONObject(i) ?: continue
                    append("[${e.optString("status")}] ${e.optString("action")} (${e.optString("risk")}) #${e.optString("fp")}\n")
                    append("  ${e.optString("detail")}\n")
                }
            }
        }
        dialog = AlertDialog.Builder(this)
            .setTitle("Sentinel Audit Log")
            .setMessage(text)
            .setNegativeButton("Clear") { _, _ ->
                inc.`fun`.joyride.skydive.jarvis.SentinelAuditLog.clear(this)
                Toast.makeText(this, "Audit log cleared", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showMemoryPanel() {
        val store = inc.`fun`.joyride.skydive.jarvis.JarvisMemoryStore(this)
        val memories = store.searchMemories()
        val routines = store.listRoutines()
        val outcomes = store.recentTaskOutcomes(8)
        val text = buildString {
            append("Memories (${memories.size}):\n")
            if (memories.isEmpty()) append("  None saved yet.\n")
            else memories.take(15).forEach { append("  • ${it.key}: ${it.value}\n") }
            append("\nRoutines (${routines.size}):\n")
            if (routines.isEmpty()) append("  Ask Unique Operator to save a routine!\n")
            else routines.forEach { append("  • ${it.name} — ${it.description}\n") }
            append("\nRecent Tasks (${outcomes.size}):\n")
            if (outcomes.isEmpty()) append("  No task history yet.")
            else outcomes.forEach { append("  • $it\n") }
        }
        dialog = AlertDialog.Builder(this)
            .setTitle("Unique Operator Memory & Routines")
            .setMessage(text)
            .setNegativeButton("Clear All") { _, _ ->
                store.clearAllMemories()
                Toast.makeText(this, "Memory cleared", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showCommandDialog() {
        val session = SkydiveForeground.active ?: run {
            Toast.makeText(this, "Start JARVIS first to send a command.", Toast.LENGTH_SHORT).show()
            return
        }
        val input = EditText(this).apply {
            hint = "e.g. Turn on hotspot, open WhatsApp, find Rahul and prepare I am coming"
            setSingleLine(false)
            maxLines = 4
            setPadding(dp(20), dp(14), dp(20), dp(14))
        }
        dialog = AlertDialog.Builder(this)
            .setTitle("Send command to JARVIS")
            .setView(input)
            .setPositiveButton("Execute") { _, _ ->
                val text = input.text?.toString()?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    if (session.sendTextCommand(text)) {
                        moveTaskToBack(true)
                    } else {
                        Toast.makeText(this, "JARVIS is still connecting. Try again.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showDiagnostics() {
        val dump = inc.`fun`.joyride.skydive.SessionLog.dump()
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.diagnostics_log)
            .setMessage(dump)
            .setPositiveButton("Copy") { _, _ ->
                getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("JARVIS log", dump))
                Toast.makeText(this, "Diagnostics copied", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.ok, null)
            .show()
    }

    private fun options(anchor: View) {
        if (pendingStart || validatingKey || popup != null) return
        val options = PopupMenu(this, anchor, Gravity.END, 0, R.style.InstantPopupMenu)
        val session = SkydiveForeground.active
        if (session != null) {
            val current = session.muted ?: return
            options.menu.add("Send command to JARVIS").setOnMenuItemClickListener {
                showCommandDialog()
                true
            }
            options.menu.add("Cancel running task").setOnMenuItemClickListener {
                val cancelled = session.cancelActiveTask()
                Toast.makeText(this, if (cancelled) "Task cancelled" else "No active task", Toast.LENGTH_SHORT).show()
                true
            }
            options.menu.add(if (current) R.string.unmute_microphone else R.string.mute_microphone)
                .setOnMenuItemClickListener {
                    session.setMicrophoneMuted(!current)
                    true
                }
            options.menu.add("Pause / Resume screen").setOnMenuItemClickListener {
                session.toggleScreenPause()
                true
            }
            options.menu.add("Daily Briefing").setOnMenuItemClickListener {
                showBriefingPanel()
                true
            }
            options.menu.add("Unique Operator Memory & Routines").setOnMenuItemClickListener {
                showMemoryPanel()
                true
            }
            options.menu.add("Automation Rules").setOnMenuItemClickListener {
                showRulesPanel()
                true
            }
            options.menu.add("Workspace & Collections").setOnMenuItemClickListener {
                showWorkspacePanel()
                true
            }
            options.menu.add("Sentinel Audit Log").setOnMenuItemClickListener {
                showAuditLogPanel()
                true
            }
            options.menu.add(R.string.diagnostics_log).setOnMenuItemClickListener {
                showDiagnostics()
                true
            }
            options.setOnDismissListener { popup = null }
            popup = options
            return options.show()
        }
        options.menu.add("Daily Briefing").setOnMenuItemClickListener { showBriefingPanel(); true }
        options.menu.add("Automation Rules").setOnMenuItemClickListener { showRulesPanel(); true }
        options.menu.add("Workspace & Collections").setOnMenuItemClickListener { showWorkspacePanel(); true }
        options.menu.add("Unique Operator Memory & Routines").setOnMenuItemClickListener { showMemoryPanel(); true }
        options.menu.add("Sentinel Audit Log").setOnMenuItemClickListener { showAuditLogPanel(); true }
        options.menu.add("Unique Operator permissions & readiness").setOnMenuItemClickListener { showPermissionsPanel(); true }
        options.menu.add(R.string.live_features).setOnMenuItemClickListener { chooseLiveFeatures(); true }
        options.menu.add(R.string.choose_model).setOnMenuItemClickListener { chooseModel(); true }
        options.menu.add(R.string.choose_voice).setOnMenuItemClickListener { chooseVoice(); true }
        options.menu.add(R.string.choose_language).setOnMenuItemClickListener { chooseLanguage(); true }
        options.menu.add(R.string.choose_vision).setOnMenuItemClickListener { chooseVisionQuality(); true }
        options.menu.add(R.string.session_limit).setOnMenuItemClickListener { chooseSessionLimit(); true }
        options.menu.add(R.string.diagnostics_log).setOnMenuItemClickListener { showDiagnostics(); true }
        options.menu.add(R.string.add_widget).setOnMenuItemClickListener { addWidget(); true }
        options.menu.add(R.string.add_tile).setOnMenuItemClickListener { addTile(); true }
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            options.menu.add(R.string.replay_setup).setOnMenuItemClickListener {
                unwrapped = false
                show(Page.WELCOME)
                true
            }
        }
        options.menu.add(R.string.switch_account).setOnMenuItemClickListener {
            accessDenied = false
            keyError = null
            denialDetail = null
            show(Page.SIGN_IN)
            true
        }
        options.menu.add(R.string.sign_out).setOnMenuItemClickListener {
            accessDenied = false
            keyError = null
            denialDetail = null
            auth.signOut()
            setup.edit().remove("finished").apply()
            message = ""
            show(Page.SIGN_IN)
            true
        }
        options.setOnDismissListener { popup = null }
        popup = options
        options.show()
    }

    private fun startVoice(quick: Boolean = false) {
        if (page != Page.HOME || accessDenied || validatingKey || live || pendingStart) return
        quickStart = quick
        offerWidget = false
        message = ""
        if (!auth.signedIn) return show(Page.SIGN_IN)
        pendingStart = true
        controlsWait.begin(SystemClock.uptimeMillis())
        refresh()
    }

    private fun requestVoicePermissions() {
        val missing = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), MICROPHONE)
        else share()
    }

    private fun share() {
        val manager = getSystemService(MediaProjectionManager::class.java)!!
        val prompt = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        startActivityForResult(prompt, SCREEN)
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        if (code != MICROPHONE || !pendingStart) return
        val micGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (micGranted) share()
        else {
            pendingStart = false
            message = "Allow microphone access to start a voice session."
            refresh()
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code != SCREEN || !pendingStart) return
        pendingStart = false
        if (result == RESULT_OK && data != null && auth.signedIn && !live) {
            if (!connected) message = getString(R.string.controls_timeout)
            else {
                startForegroundService(
                    Intent(this, SkydiveForeground::class.java)
                        .putExtra("projection", data).putExtra("task", "").putExtra("home", !quickStart)
                )
                if (quickStart) moveTaskToBack(true)
            }
        }
        quickStart = false
        refresh()
    }

    // Only the private widget alias may request Start. Recents and ordinary launches just open the UI.
    private fun isWidgetStart(source: Intent) = source.component?.className == "$packageName.WidgetStart" &&
        source.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

    private var openCommandPending = false

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        widgetStart = isWidgetStart(intent)
        if (intent.getBooleanExtra("open_command", false)) {
            openCommandPending = true
        }
    }

    override fun onResume() {
        super.onResume()
        visible.value = this
        refresh()
        if (openCommandPending) {
            openCommandPending = false
            if (live) showCommandDialog()
        } else if (widgetStart) {
            widgetStart = false
            if (page == Page.HOME && !live && !pendingStart) {
                dialog?.dismiss()
                startVoice(quick = true)
            }
        }
    }

    override fun onPause() {
        main.removeCallbacks(reconnectTimeout)
        popup?.dismiss()
        offerWidget = false
        visible.compareAndSet(this, null)
        super.onPause()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    companion object {
        internal fun isServiceEnabled(resolver: ContentResolver, service: ComponentName): Boolean {
            val enabled = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            return enabled?.split(':')?.any { ComponentName.unflattenFromString(it) == service } == true
        }

        private const val MICROPHONE = 1
        private const val SCREEN = 2
        private val visible = MutableStateFlow<MainActivity?>(null)
        private val authScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("Gemini key validation"))

        private var validatingKey = false
        private var keyError: String? = null
        private var denialDetail: String? = null
        private var message = ""
        private var denialPending = false

        internal fun skydiveDenied(reason: String? = null) {
            denialPending = true
            denialDetail = reason
            update("")
        }

        fun update(text: String? = null) {
            if (text != null) message = text
            visible.value?.refresh()
        }
    }
}
