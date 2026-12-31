package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.*
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import inc.`fun`.joyride.GeminiAuth
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.SessionLimit
import inc.`fun`.joyride.StartWidget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

class SkydiveForeground : android.app.Service() {
    companion object {
        private val current = MutableStateFlow<SkydiveForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value
    }
    private val main = Handler(Looper.getMainLooper())
    val handshake get() = JoyrideTiming.HANDSHAKE_TIMEOUT_MS.toInt()
    private val deadline = Runnable { end("Connection timed out") }
    private val start = SystemClock.elapsedRealtime()
    private lateinit var ax: SkydiveWindows
    private lateinit var screen: Rect
    private var controls: SkydiveOverlays? = null
    private var gesture: SkydiveGesture? = null
    private var peer: GeminiLiveSession? = null
    private var microphone: SessionMicrophone? = null
    internal val muted get() = microphone?.muted
    private var screenPaused = false
    private var target: SkydiveWindows.Target? = null
    private var serial = 0L
    @Volatile private var w = 0
    @Volatile private var h = 0
    @Volatile private var count = 0
    // Use the capture clock. Main-thread delivery can batch several callbacks.
    private var secondStart = 0L
    private var inSecond = 0
    private var peak = 0
    @Volatile var generation = -1L
        private set
    private val locked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end("Screen locked")
    }
    private val batteryWatcher = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val lvl = intent.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
            if (lvl >= 0 && scale > 0) {
                inc.`fun`.joyride.skydive.jarvis.JarvisRuleEngine.onBatteryLevel(context.applicationContext, lvl * 100 / scale)
            }
        }
    }
    override fun onBind(intent: Intent?) = null

    fun screenBounds(): Rect = if (::screen.isInitialized) Rect(screen) else Rect(0, 0, 1080, 2400)
    internal fun showUiMarks(list: List<inc.`fun`.joyride.skydive.jarvis.UiTreeIndexer.IndexedElement>) {
        main.post { controls?.showUiMarks(list) }
    }
    internal fun clearUiMarks() {
        main.post { controls?.clearUiMarks() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { end(); stopSelf(); return START_NOT_STICKY }
        if (active != null) return START_NOT_STICKY
        val projection = intent?.getParcelableExtra("projection", Intent::class.java)
        val task = intent?.getStringExtra("task") ?: ""
        val access = SkydiveWindows.instance
        if (access == null || projection == null) { stopSelf(); return START_NOT_STICKY }
        ax = access
        ax.dismissEndAlert()
        val manager = getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(
            NotificationChannel("session", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getService(
            this, 0, Intent(this, javaClass).setAction("stop"), PendingIntent.FLAG_IMMUTABLE
        )
        val note = Notification.Builder(this, "session").setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.session_active)).setContentText("Tap to stop sharing and control")
            .setContentIntent(stop).setOngoing(true).build()
        val audio = if (task.isEmpty()) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or audio)
        microphone = if (task.isEmpty()) SessionMicrophone(
            record = { enabled, applied -> peer?.setRecording(enabled, applied) },
            status = {
                if (active === this) {
                    val text = getString(it)
                    MainActivity.update(text)
                    controls?.setStatus(text)
                }
            }
        ) else null
        current.value = this
        registerReceiver(locked, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        registerReceiver(batteryWatcher, IntentFilter(Intent.ACTION_BATTERY_CHANGED), RECEIVER_NOT_EXPORTED)
        try {
            val auth = GeminiAuth(this)
            screen = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            val size = captureSize()
            w = size.first
            h = size.second
            controls = SkydiveOverlays(
                ax = ax,
                announcementMs = JoyrideTiming.ANNOUNCEMENT_MS,
                showControlPill = auth.floatingPillEnabled,
                showCaptions = auth.liveCaptionsEnabled,
                onToggleMute = { setMicrophoneMuted(!(muted ?: false)) },
                onTogglePause = { toggleScreenPause() },
                onOpenCommand = {
                    runCatching {
                        startActivity(
                            Intent(this, MainActivity::class.java)
                                .putExtra("open_command", true)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        )
                    }
                },
                onCancelTask = { cancelActiveTask() },
                onStop = { end() }
            )
            gesture = SkydiveGesture(ax, screen, controls!!, JoyrideTiming.HOLD_LIMIT_MS)
            MainActivity.update(getString(R.string.connecting))
            StartWidget.refresh(this)
            if (intent.getBooleanExtra("home", true)) {
                runCatching { ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) }
            }
            observe()
            peer = GeminiLiveSession(
                owner = this,
                projectionData = projection,
                initialSize = size,
                onTranscript = { text -> controls?.setTranscript(text) },
                onSpectrum = { levels, speaking ->
                    main.post { if (active === this) controls?.setLevels(levels, speaking) }
                },
                onStatus = { status -> controls?.setStatus(status) },
                onAgentState = { snap ->
                    val running = snap.state in setOf(
                        inc.`fun`.joyride.skydive.jarvis.AgentStateMachine.State.UNDERSTANDING,
                        inc.`fun`.joyride.skydive.jarvis.AgentStateMachine.State.PLANNING,
                        inc.`fun`.joyride.skydive.jarvis.AgentStateMachine.State.EXECUTING,
                        inc.`fun`.joyride.skydive.jarvis.AgentStateMachine.State.VERIFYING,
                        inc.`fun`.joyride.skydive.jarvis.AgentStateMachine.State.RETRYING
                    )
                    controls?.setAgentVisualState(snap.state.name, running)
                }
            ).also { it.start() }
            main.postDelayed(deadline, handshake.toLong())
            main.postDelayed(
                { end(getString(R.string.pill_timeout), timedOut = true) },
                SessionLimit(this).timeoutMs
            )
        } catch (e: Exception) {
            SessionLog.error("Service", "Start failed: ${e.message ?: e.javaClass.simpleName}")
            end("Could not start screen sharing: ${e.message ?: e.javaClass.simpleName}")
        }
        return START_NOT_STICKY
    }

    fun connected(voice: Boolean) {
        if (active !== this) return
        main.removeCallbacks(deadline)
        controls?.connected(voice)
        if (voice) microphone?.connect() else MainActivity.update(getString(R.string.working))
        observe()
        Log.i("Joyride", "Connected in ${SystemClock.elapsedRealtime() - start} ms")
    }

    internal fun setMicrophoneMuted(value: Boolean) {
        if (active !== this) return
        microphone?.mute(value)
        controls?.setMuted(value)
    }

    internal fun toggleScreenPause() {
        if (active !== this) return
        screenPaused = !screenPaused
        peer?.setScreenPaused(screenPaused)
        controls?.setPaused(screenPaused)
    }

    internal fun cancelActiveTask(): Boolean {
        if (active !== this) return false
        return peer?.cancelActiveTask() == true
    }

    internal fun sendTextCommand(text: String): Boolean {
        if (active !== this) return false
        return peer?.sendTextCommand(text) == true
    }

    private fun captureSize(): Pair<Int, Int> {
        val edge = GeminiAuth(this).visionQuality.maxLongEdge
        return GeminiProtocol.captureSize(screen.width(), screen.height(), edge)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized) observe()
    }

    fun observe() {
        if (active !== this) return
        val bounds = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        val resized = bounds != screen
        val next = runCatching { ax.target() }.getOrNull()
        if (!resized && target == next) return
        if (resized) {
            screen.set(bounds)
            val size = captureSize()
            w = size.first
            h = size.second
            peer?.resize(size)
        }
        controls?.targetChanged(next != null)
        target = next
        interruptInput()
    }

    fun interruptInput() {
        generation = if (target == null) -1L else ++serial
        gesture?.cancel()
        peer?.onWindowChanged()
    }

    /** Thread-safe capture gate: always admits frames matching current orientation without deadlocking on window transitions. */
    fun acceptCaptureFrame(stamp: Long, width: Int, height: Int): Boolean {
        if (active !== this || !::screen.isInitialized || width <= 0 || height <= 0) return false
        if ((width > height) != (screen.width() > screen.height())) return false
        w = width
        h = height
        if (stamp - secondStart >= 1000) {
            secondStart = stamp
            inSecond = 0
        }
        peak = maxOf(peak, ++inSecond)
        if (++count == 1) Log.i("Joyride", "First picture ${w}x$h in ${SystemClock.elapsedRealtime() - start} ms")
        return true
    }

    fun frame(epoch: Long, stamp: Long, width: Int, height: Int): Boolean =
        acceptCaptureFrame(stamp, width, height)

    fun dispatch(method: String, p: JSONObject, done: (Boolean) -> Unit) {
        if (active !== this) return done(false)
        if (method == "drag" && p.optString("phase") == "cancel") {
            gesture?.cancel(p.optLong("gesture_id", -1))
            return done(true)
        }
        observe()
        // Allow overlay banners, ink, and global navigation keys even if no app window tree is focused.
        if (method == "skydive_label") return done(controls?.announce(p.getString("text")) == true)
        if (method == "skydive_ink") return done(controls?.draw(p, w.coerceAtLeast(1), h.coerceAtLeast(1)) == true)
        if (method == "press_key") {
            val key = p.getString("key").lowercase()
            val globalOk = when (key) {
                "back", "esc", "escape", "browser_back", "browserback", "alt+left" ->
                    ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                "home" ->
                    ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                "recents", "overview" ->
                    ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
                "notifications" ->
                    ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                "quick_settings" ->
                    ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
                "spotlight", "all_apps" -> {
                    val home = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
                    val pkg = home?.activityInfo?.packageName ?: return done(false)
                    runCatching {
                        ax.startActivity(Intent(Intent.ACTION_ALL_APPS).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        true
                    }.getOrDefault(false)
                }
                else -> null
            }
            if (globalOk != null) {
                controls?.dismissGreeting()
                return done(globalOk)
            }
        }
        val window = target
        if (w == 0) return done(false)
        if (method == "press_key" || method == "type_text") {
            if (window == null) return done(false)
            controls?.dismissGreeting()
        } else if (window == null) {
            val km = ax.getSystemService(KeyguardManager::class.java)
            val pm = ax.getSystemService(PowerManager::class.java)
            if (km?.isKeyguardLocked == true || pm?.isInteractive == false) return done(false)
            val focusedPkg = runCatching {
                ax.windows.firstOrNull { it.isFocused }?.root?.packageName?.toString()
                    ?: ax.rootInActiveWindow?.packageName?.toString()
            }.getOrNull().orEmpty()
            if (focusedPkg == packageName ||
                focusedPkg.endsWith("permissioncontroller") ||
                focusedPkg.endsWith("packageinstaller")
            ) {
                return done(false)
            }
        }
        try {
            when (method) {
                "type_text" -> {
                    val ok = SkydiveEditor.apply(ax, window!!, p, p.getString("text"))
                    if (ok && p.optBoolean("submit", false)) {
                        main.postDelayed({
                            runCatching {
                                SkydiveEditor.apply(ax, window, JSONObject().put("key", "enter"), null)
                            }
                        }, 120L)
                    }
                    done(ok)
                }
                "press_key" -> {
                    val key = p.getString("key").lowercase()
                    val mapped = if (key == "select_all") JSONObject(p.toString()).put("key", "ctrl+a") else p
                    done(SkydiveEditor.apply(ax, window!!, mapped, null))
                }
                else -> gesture!!.apply(method, p, w, h, done)
            }
        } catch (_: Exception) { done(false) }
    }

    fun end(reason: String? = null, timedOut: Boolean = false, accessDenied: Boolean = false) {
        if (active !== this) return
        current.value = null
        ax.clearBinding()
        generation = -1
        main.removeCallbacksAndMessages(null)
        gesture?.cancel()
        runCatching { unregisterReceiver(locked) }
        runCatching { unregisterReceiver(batteryWatcher) }
        peer?.close()
        peer = null
        val pillShown = try {
            timedOut && reason != null && controls?.showEndPill(reason) == true
        } catch (e: RuntimeException) {
            Log.w("Joyride", "Could not show timeout message", e)
            false
        }
        if (!pillShown) controls?.close()
        StartWidget.refresh(this)
        if (reason == null && count > 0) StartWidget.sessionCompleted(this)
        if (accessDenied) {
            MainActivity.skydiveDenied(reason)
            runCatching {
                val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                val launcher = packageManager.resolveActivity(home, 0)?.activityInfo?.packageName
                if (launcher != null && ax.target()?.app == launcher) {
                    ax.startActivity(Intent(ax, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }.onFailure { Log.w("Joyride", "Could not return to Joyride") }
        } else MainActivity.update(reason.orEmpty())
        val message = reason ?: "Session ended"
        if (reason != null && !pillShown && !accessDenied) Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
        Log.i("Joyride", "$message · $count usable frames · peak $peak in one second")
        SessionLog.add("Session", "$message ($count frames)")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onDestroy() { end(); super.onDestroy() }
}
