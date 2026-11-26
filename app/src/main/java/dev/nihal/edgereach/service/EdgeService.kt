package dev.nihal.edgereach.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.pm.ServiceInfo
import android.os.Build
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import dev.nihal.edgereach.MainActivity
import dev.nihal.edgereach.R
import dev.nihal.edgereach.data.BackGestureControl
import dev.nihal.edgereach.data.Config
import dev.nihal.edgereach.data.DiagLog
import dev.nihal.edgereach.data.PreviewBus
import dev.nihal.edgereach.data.SettingsRepo
import dev.nihal.edgereach.data.Side
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.EnumMap

class EdgeService : AccessibilityService(), HandleHost {

    companion object {
        private const val CHANNEL = "keepalive"
        private const val NOTIFICATION_ID = 1
        private const val SOFT_INPUT_WINDOW = "android.inputmethodservice.SoftInputWindow"
        private val runningState = MutableStateFlow(false)
        @Volatile private var current: EdgeService? = null
        val running: StateFlow<Boolean> = runningState
    }

    private val main = Handler(Looper.getMainLooper())
    private var scope: CoroutineScope? = null
    private var wm: WindowManager? = null
    private val handles = EnumMap<Side, HandleWindow>(Side::class.java)
    private var runner: ActionRunner? = null
    private var highlight: Side? = null

    override var cfg: Config = Config()
        private set
    override var indicator: IndicatorOverlay? = null
        private set
    private var zoneOverlay: ZoneOverlay? = null
    private var zonesShown = false

    // What's on screen right now.
    private var foregroundPkg: String? = null
    private val appHistory = ArrayDeque<String>()
    private var imeVisible = false
    private var screenOn = true
    private var homePackages: Set<String> = emptySet()
    private val replayTokens = IntArray(Side.entries.size)
    private var connected = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            screenOn = intent?.action != Intent.ACTION_SCREEN_OFF
            syncHandles()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        SettingsRepo.init(this)
        DiagLog.init(this)
        DiagLog.add("Service connected")
        val w = getSystemService(WindowManager::class.java)
        wm = w
        runner = ActionRunner(this)
        homePackages = resolveHomePackages()
        screenOn = getSystemService(PowerManager::class.java).isInteractive
        indicator = IndicatorOverlay(this, w).also {
            it.dark = isDark()
            it.attach()
        }
        zoneOverlay = ZoneOverlay(this, w)
        ContextCompat.registerReceiver(
            this, screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            ContextCompat.RECEIVER_EXPORTED,
        )
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = s
        s.launch {
            SettingsRepo.config.collect {
                cfg = it
                syncHandles()
                refreshZones()
                updateKeepAlive()
                BackGestureControl.sync(this@EdgeService, it, serviceAlive = true)
            }
        }
        s.launch {
            PreviewBus.zones.collect { on ->
                zonesShown = on
                refreshZones()
            }
        }
        s.launch {
            PreviewBus.highlight.collect { side ->
                highlight = side
                syncHandles()
            }
        }
        connected = true
        current = this
        runningState.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        try {
            if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
            val pkg = event.packageName?.toString() ?: return
            val cls = event.className?.toString() ?: return
            when {
                cls == SOFT_INPUT_WINDOW -> onKeyboardEvent(event.contentChangeTypes, cls)
                isActivity(pkg, cls) -> onAppChanged(pkg)
                isKeyboardApp(pkg) -> onKeyboardEvent(event.contentChangeTypes, cls)
            }
        } catch (t: Throwable) {
            DiagLog.add("Window update failed: $t")
        }
    }

    override fun onInterrupt() = Unit

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        indicator?.dark = isDark()
        // Wait a frame so window metrics reflect the new rotation.
        main.post { syncHandles() }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        DiagLog.add("Service unbound (switched off in Accessibility, or stopped by the system)")
        teardown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    private fun teardown() {
        if (!connected) return
        connected = false
        // An old instance can finish shutting down after a new one has connected; only the
        // current instance may report the service as stopped.
        if (current === this) {
            current = null
            runningState.value = false
            BackGestureControl.sync(this, cfg, serviceAlive = false)
        }
        if (foreground) runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        foreground = false
        scope?.cancel(); scope = null
        main.removeCallbacksAndMessages(null)
        handles.values.forEach { it.remove() }
        handles.clear()
        indicator?.detach(); indicator = null
        zoneOverlay?.destroy(); zoneOverlay = null
        runner?.release(); runner = null
        runCatching { unregisterReceiver(screenReceiver) }
    }

    // ---- handles ----

    private fun syncHandles() {
        try {
            syncHandlesInner()
        } catch (t: Throwable) {
            DiagLog.add("Handle update failed: $t")
        }
    }

    private fun syncHandlesInner() {
        val w = wm ?: return
        val c = cfg
        val bounds = screenBounds(w)
        // The handle windows lift Android's 200 dp exclusion cap (see HandleView.onAttachedToWindow),
        // so the whole handle is protected from the system back swipe.
        val protectedPx = Int.MAX_VALUE
        val reason = hideReason()
        val show = reason == null
        if (reason != lastHideReason) {
            DiagLog.add(if (reason == null) "Handles shown (app: ${foregroundPkg ?: "?"})" else "Handles hidden: $reason")
            lastHideReason = reason
        }
        for (side in Side.entries) {
            val hc = c.handle(side)
            if (!c.enabled || !hc.enabled) {
                handles.remove(side)?.remove()
                continue
            }
            val win = handles.getOrPut(side) { HandleWindow(this, w, side, this).also { it.add() } }
            win.apply(hc, hc.color ?: accentColor(), bounds, show || highlight == side, protectedPx)
            win.view.highlighted = highlight == side
        }
    }

    private fun refreshZones() {
        val z = zoneOverlay ?: return
        val w = wm ?: return
        if (!zonesShown) {
            z.hide()
            return
        }
        runCatching {
            val centers = handles.filterValues { it.view.visibility == android.view.View.VISIBLE }
                .mapValues { (_, win) -> win.centerY }
            z.show(cfg, centers, screenBounds(w).height())
        }.onFailure { DiagLog.add("Zone preview failed: $it") }
    }

    private var lastHideReason: String? = "starting"

    /** Why the handles should be hidden right now, or null if they should show. */
    private fun hideReason(): String? {
        val c = cfg
        if (!c.enabled) return "paused"
        if (!screenOn) return "screen off"
        if (c.hideLandscape && resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) return "landscape"
        if (c.hideKeyboard && imeVisible) return "keyboard open"
        if (!c.showOnLockscreen && getSystemService(KeyguardManager::class.java).isKeyguardLocked) return "lock screen"
        val fg = foregroundPkg
        if (fg != null && fg in c.excluded) return "excluded app $fg"
        return null
    }

    override fun onWindowShownChanged(side: Side, shown: Boolean) {
        DiagLog.add(
            if (shown) "System showed the ${side.name.lowercase()} handle again"
            else "System hid the ${side.name.lowercase()} handle (app: ${foregroundPkg ?: "?"})",
        )
    }

    private fun screenBounds(w: WindowManager): Rect = runCatching { w.currentWindowMetrics.bounds }
        .getOrElse { Rect(0, 0, resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) }

    private fun accentColor(): Int = getColor(android.R.color.system_accent1_400)

    private fun isDark() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
        Configuration.UI_MODE_NIGHT_YES

    // ---- keep-alive notification ----

    private var foreground = false

    private fun updateKeepAlive() {
        if (cfg.keepAlive && !foreground) {
            try {
                val nm = getSystemService(NotificationManager::class.java)
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Running in background", NotificationManager.IMPORTANCE_MIN).apply {
                        description = "Stops your phone closing the edge handles. You can hide this channel."
                        setShowBadge(false)
                    },
                )
                val open = PendingIntent.getActivity(
                    this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
                )
                val n = Notification.Builder(this, CHANNEL)
                    .setSmallIcon(R.drawable.ic_tile)
                    .setContentTitle("Edge handles are on")
                    .setContentText("This stops your phone closing EdgeReach")
                    .setContentIntent(open)
                    .setOngoing(true)
                    .setShowWhen(false)
                    .build()
                if (Build.VERSION.SDK_INT >= 34) {
                    startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                } else {
                    startForeground(NOTIFICATION_ID, n)
                }
                foreground = true
                DiagLog.add("Keep-alive notification on")
            } catch (t: Throwable) {
                DiagLog.add("Keep-alive notification failed: $t")
            }
        } else if (!cfg.keepAlive && foreground) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            foreground = false
            DiagLog.add("Keep-alive notification off")
        }
    }

    // ---- foreground app / keyboard tracking ----

    // Android tells every accessibility service when a new window comes to the front, with its
    // app and class name. Only activity windows count as "the app on screen"; dialogs, the
    // notification shade and the keyboard are ignored. This needs no access to screen content.
    private val activityCache = HashMap<String, Boolean>()

    private fun isActivity(pkg: String, cls: String): Boolean = activityCache.getOrPut("$pkg/$cls") {
        runCatching { packageManager.getActivityInfo(android.content.ComponentName(pkg, cls), 0) }.isSuccess
    }

    private fun onAppChanged(pkg: String) {
        if (pkg == foregroundPkg) return
        setKeyboard(false)
        foregroundPkg = pkg
        if (pkg !in homePackages) {
            appHistory.remove(pkg)
            appHistory.addFirst(pkg)
            while (appHistory.size > 10) appHistory.removeLast()
        }
        syncHandles()
    }

    // The keyboard announces itself: its window comes up as a SoftInputWindow (or a pane
    // appearing), and closing it makes the pane disappear. Switching apps also counts as closed;
    // if the next app opens the keyboard, that notice arrives right after it.
    private var imePackages: Set<String> = emptySet()
    private var imePackagesAt = 0L

    private fun isKeyboardApp(pkg: String): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - imePackagesAt > 30_000) {
            imePackagesAt = now
            imePackages = runCatching {
                getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                    .enabledInputMethodList.map { it.packageName }.toSet()
            }.getOrDefault(emptySet())
        }
        return pkg in imePackages
    }

    private fun onKeyboardEvent(changes: Int, cls: String) {
        val open = when {
            changes and AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_DISAPPEARED != 0 -> false
            changes and AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED != 0 -> true
            cls == SOFT_INPUT_WINDOW -> true
            else -> return
        }
        setKeyboard(open)
    }

    private fun setKeyboard(open: Boolean) {
        if (open == imeVisible) return
        imeVisible = open
        syncHandles()
    }

    fun previousAppPackage(): String? {
        val fg = foregroundPkg
        return appHistory.firstOrNull { it != fg }
    }

    private fun resolveHomePackages(): Set<String> {
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        @Suppress("DEPRECATION")
        return packageManager.queryIntentActivities(i, PackageManager.MATCH_ALL)
            .map { it.activityInfo.packageName }.toSet()
    }

    // ---- HandleHost ----

    override fun perform(side: Side, action: String) {
        runner?.run(action)
    }

    /** Re-sends a tap or drag that started on a handle to whatever is underneath it. */
    override fun replay(side: Side, xs: FloatArray, ys: FloatArray, count: Int, durationMs: Long) {
        val win = handles[side] ?: return
        val w = wm ?: return
        if (count <= 0) return
        val b = screenBounds(w)
        val maxX = (b.width() - 1).toFloat()
        val maxY = (b.height() - 1).toFloat()
        val path = Path()
        path.moveTo(xs[0].coerceIn(0f, maxX), ys[0].coerceIn(0f, maxY))
        for (i in 1 until count) path.lineTo(xs[i].coerceIn(0f, maxX), ys[i].coerceIn(0f, maxY))
        val duration = durationMs.coerceIn(40L, 4000L)
        // One counter per side: a replay on the other handle must not cancel this one's restore.
        val token = ++replayTokens[side.ordinal]
        val restore = Runnable { if (token == replayTokens[side.ordinal]) win.setTouchable(true) }

        win.setTouchable(false)
        main.postDelayed({
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
                .build()
            val ok = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) { main.post(restore) }
                override fun onCancelled(gestureDescription: GestureDescription?) { main.post(restore) }
            }, main)
            if (!ok) restore.run()
        }, 48)
        main.postDelayed(restore, duration + 1500)
    }
}
