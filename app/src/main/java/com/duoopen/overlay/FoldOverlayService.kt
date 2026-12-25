package com.duoopen.overlay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import com.duoopen.fold.HingeAngleSource
import com.duoopen.fold.isLivePanel
import com.duoopen.shell.ResumeNotice
import com.duoopen.shell.LogAngles
import com.duoopen.shell.SamsungAngleFeed
import com.duoopen.fold.DeviceStateFeed
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel

/**
 * System-wide fold effect. Accessibility services may screenshot any display
 * and draw above every other window, which is what lets the fold cover the
 * launcher, lock screen and apps — not just the wallpaper.
 *
 * Runs one [PanelEngine] per lit built-in display and keeps that set in step
 * with the DisplayManager: a panel that lights up mid-fold gets an engine
 * (which captures it as the second half of the fold), one that switches off
 * loses its engine. Phones that only ever light one panel (OnePlus Open)
 * therefore run a single engine whose display flips mode at the swap; phones
 * that keep both panels on run the cover and inner engines together, so the
 * handover has no gap.
 */
class FoldOverlayService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val scope = MainScope()
    private lateinit var hinge: HingeAngleSource
    private lateinit var displayManager: DisplayManager
    private val engines = LinkedHashMap<Int, PanelEngine>()
    private val snapshots = SnapshotCache(maxAgeMs = SNAPSHOT_MAX_AGE_MS)
    private var angleFeed: SamsungAngleFeed? = null
    private var deviceState: DeviceStateFeed? = null
    /** The first display sync has run; later additions are panels that lit up. */
    private var initialSyncDone = false
    /** When an inner panel was last seen lit, to recognise a cover that lights up because of a close. */
    private var innerLitAt = 0L

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = syncDisplays()
        override fun onDisplayRemoved(displayId: Int) = syncDisplays()
        override fun onDisplayChanged(displayId: Int) = syncDisplays()
    }

    /** `adb shell am broadcast -a sk.freerado.foldduo.DEMO` plays the effect over whatever is on screen. */
    private val demoReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = playDemo()
    }
    private var receiverRegistered = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        if (!receiverRegistered) {
            registerReceiver(demoReceiver, IntentFilter(ACTION_DEMO), RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
        }
        displayManager = getSystemService(DisplayManager::class.java)
        displayManager.registerDisplayListener(displayListener, handler)
        hinge = HingeAngleSource(this) { onHinge(it) }
        hinge.start()
        // The system's own fold posture: earliest news of a fold on a Z Fold,
        // and the one reliable "shut" everywhere. Best effort (hidden API).
        deviceState = DeviceStateFeed(this, mainExecutor) { posture ->
            Trace.i(TAG, "posture $posture")
            hinge.feedPosture(posture)
            syncDisplays()
        }.also {
            it.start()
            hinge.deviceStates = it.supportedStates
        }
        angleFeed = SamsungAngleFeed(this, handler, hinge, onEnded = { ResumeNotice.show(this) })
        // Android only grants log access to an app that is on screen, so the
        // reader can't be started from here: ask for one tap instead.
        if (LogAngles.permitted(this)) ResumeNotice.show(this)
        syncDisplays()
        Trace.i(TAG, "connected; hinge=${hinge.sensor?.name} posture=${deviceState?.active} live displays=${engines.keys}")
    }

    override fun onDestroy() {
        instance = null
        angleFeed?.stop()
        deviceState?.stop()
        if (receiverRegistered) unregisterReceiver(demoReceiver)
        hinge.stop()
        displayManager.unregisterDisplayListener(displayListener)
        for (e in engines.values) e.destroy()
        engines.clear()
        OverlayState.setRunning(false)
        scope.cancel()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    private fun onHinge(angle: Float) {
        syncDisplays()
        for (e in engines.values.toList()) e.onHinge(angle)
    }

    /** Starts engines for panels that lit up, stops those that went dark, then lets each re-evaluate. */
    private fun syncDisplays() {
        // `adb shell settings put global duoopen_test_displays 1` lets a
        // simulated secondary display stand in for a second panel (see Panels.kt).
        val testDisplays = Settings.Global.getInt(contentResolver, TEST_DISPLAYS_SETTING, 0) != 0
        val defaultName = runCatching { displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.name }.getOrNull()
        val live = displayManager.displays
            .filter { it.isLivePanel(defaultDisplayName = defaultName, includePresentation = testDisplays) }
            .associateBy { it.displayId }
        // Engines still describe the panels as they were before this change.
        val now = SystemClock.uptimeMillis()
        if (engines.values.any { it.innerPanel }) innerLitAt = now
        val gone = engines.keys.filter { it !in live }
        for (id in gone) {
            engines.remove(id)?.destroy()
        }
        for ((id, display) in live) {
            if (id !in engines) {
                engines[id] = PanelEngine(
                    service = this,
                    display = display,
                    hinge = hinge,
                    handler = handler,
                    scope = scope,
                    hasLiveInnerElsewhere = { engines.values.any { it !== engines[id] && it.innerPanel } },
                    onShowingChanged = ::updateRunning,
                    cache = snapshots,
                    justLit = initialSyncDone,
                    justClosed = innerLitAt != 0L && now - innerLitAt < CLOSE_WINDOW_MS,
                )
            }
        }
        initialSyncDone = true
        if (gone.isNotEmpty()) updateRunning()
        for (e in engines.values.toList()) e.evaluate()
        angleFeed?.onDisplayChanged()
    }

    /**
     * Starts the smooth mode (Samsung's hinge angle from the system log).
     * Call only while the app is on screen: Android refuses log access to
     * apps in the background, and remembers the refusal for a minute.
     */
    fun startAngleFeed(restart: Boolean = false) {
        val feed = angleFeed ?: return
        if (!LogAngles.permitted(this)) return
        if (restart) feed.stop()
        if (!feed.active) feed.start()
        if (feed.active) ResumeNotice.cancel(this)
    }

    val angleFeedActive: Boolean get() = angleFeed?.active == true
    /** At least one real angle has arrived, so log access demonstrably works. */
    val angleFeedProven: Boolean get() = angleFeed?.proven == true
    fun hingeReport(): String = hinge.report() + "\n" + angleFeedStatus() + "\n" + Trace.dump()

    /** Angle at which the adb helper lit the cover during a close; NaN if not seen yet. */
    val earlyCoverAt: Float get() = if (::hinge.isInitialized) hinge.earlyCoverAt else Float.NaN

    fun angleFeedStatus(): String = angleFeed?.status ?: "Idle"

    private fun updateRunning() {
        OverlayState.setRunning(engines.values.any { it.showing })
    }

    /** Replays the effect on every lit panel — the default display is the one you're looking at. */
    fun playDemo() {
        syncDisplays()
        (engines[Display.DEFAULT_DISPLAY]?.let { listOf(it) } ?: engines.values.toList())
            .forEach { it.playDemo() }
    }

    companion object {
        private const val TAG = "DuoOverlay"
        const val ACTION_DEMO = "sk.freerado.foldduo.DEMO"
        /** Inner panel off → cover on takes well under this when the phone is being closed. */
        private const val CLOSE_WINDOW_MS = 2_500L
        private const val TEST_DISPLAYS_SETTING = "duoopen_test_displays"
        /** How old a panel's last picture may be and still bridge the next fold. */
        private const val SNAPSHOT_MAX_AGE_MS = 15 * 60_000L

        /** The connected service, for in-process control from the app. */
        @Volatile
        var instance: FoldOverlayService? = null
            private set

        fun isEnabled(context: Context): Boolean {
            val am = context.getSystemService(AccessibilityManager::class.java) ?: return false
            val self = ComponentName(context, FoldOverlayService::class.java)
            return am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { it.resolveInfo.serviceInfo.let { s -> ComponentName(s.packageName, s.name) } == self }
        }
    }
}
