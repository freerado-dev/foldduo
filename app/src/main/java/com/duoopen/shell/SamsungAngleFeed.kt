package com.duoopen.shell

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.duoopen.fold.HingeAngleSource
import com.duoopen.fold.HingeTracker
import com.duoopen.overlay.Trace

/**
 * The real hinge angle on Samsung foldables, where the public sensor only
 * reports 0/90/180. The log reader ([LogAngles]) follows
 * two of Samsung's own components:
 *
 * - the **sensor HAL's** hinge-sensor lines — a reading every 10–11° per
 *   sensor, two sensors interleaved, over the whole fold, whatever is on
 *   screen, nothing to set up (technique: Duo Open for Galaxy, MIT);
 * - the **Fold interactive wallpaper**, which logs the angle to 1° whenever
 *   it's sent a wallpaper command and is visible. If that wallpaper is the
 *   home wallpaper, a 1×1 wallpaper-showing anchor window pings it at
 *   [POLL_MS] (technique: Duo Fold Live, MIT).
 *
 * Both are fed into [HingeAngleSource]; the wallpaper's readings win while
 * they flow (finer, faster), the HAL's take over the moment they stop (an
 * app in front hides the wallpaper), and the tracker fills in between the
 * HAL's steps. Requires: READ_LOGS, granted once over adb.
 */
class SamsungAngleFeed(
    private val context: Context,
    private val handler: Handler,
    private val hinge: HingeAngleSource,
    /** The log reader died by itself; only the app on screen can restart it. */
    private val onEnded: () -> Unit,
) {
    private var running = false
    private var session: Any? = null
    private var action = ""
    private var anchor: View? = null
    private var anchorWm: WindowManager? = null
    private var anchorKey = ""
    private var lastCallbackUptime = 0L
    private var lastWallpaperUptime = 0L
    private var lastSensorUptime = 0L
    private var polling = false
    private var ticking = false
    private var halReadings = 0
    private var wallpaperReadings = 0

    /** One line for the UI. */
    @Volatile
    var status: String = "Idle"
        private set

    val active: Boolean get() = running
    val proven: Boolean get() = running && halReadings + wallpaperReadings > 0

    private val poll = object : Runnable {
        override fun run() {
            // Only while the hinge is moving; at rest nothing here runs.
            if (!running || SystemClock.uptimeMillis() - lastSensorUptime > MOVING_MS || !foldWallpaperActive(context)) {
                polling = false
                removeAnchor()
                return
            }
            val pm = context.getSystemService(PowerManager::class.java)
            if (pm?.isInteractive != false) {
                runCatching { ensureAnchor() }.onFailure { Log.w(TAG, "anchor: ${it.message}") }
                val a = anchor
                if (a != null && a.windowToken != null) {
                    runCatching {
                        WallpaperManager.getInstance(a.context).sendWallpaperCommand(a.windowToken, action, 0, 0, 0, null)
                    }.onFailure { Log.w(TAG, "wallpaper command: ${it.message}") }
                }
            }
            handler.postDelayed(this, POLL_MS)
        }
    }

    private val statusTick = object : Runnable {
        override fun run() {
            if (!running) return
            val age = if (lastCallbackUptime == 0L) -1 else SystemClock.uptimeMillis() - lastCallbackUptime
            status = "log: $halReadings sensor + $wallpaperReadings wallpaper readings, last $age ms ago"
            // Nothing is logged while the hinge is still; let the posture and
            // the stops sensor speak for it until it moves again.
            if (age < 0 || age > STALE_MS) {
                ticking = false
                hinge.clearExternal()
            } else {
                handler.postDelayed(this, 1_000)
            }
        }
    }

    fun start() {
        if (running) return
        action = "sk.freerado.foldduo.READ_${SystemClock.elapsedRealtime()}"
        halReadings = 0
        wallpaperReadings = 0
        lastCallbackUptime = 0L
        lastWallpaperUptime = 0L
        val token = Any()
        session = token
        LogAngles.start(
            action,
            onReading = { angle, at, source -> handler.post { if (session === token) onReading(angle, at, source) } },
            onEnded = { handler.post { if (session === token && running) { stop(); onEnded() } } },
        )
        running = true
        status = "Starting"
        Log.i(TAG, "Samsung angle feed started ($action)")
    }

    fun stop() {
        if (!running) return
        running = false
        handler.removeCallbacks(poll)
        handler.removeCallbacks(statusTick)
        polling = false
        ticking = false
        session = null
        LogAngles.stop()
        hinge.externalFeedRunning = false
        hinge.clearExternal()
        removeAnchor()
        status = "Stopped"
        Log.i(TAG, "Samsung angle feed stopped")
    }

    /** Re-check the anchor after a panel swap. */
    fun onDisplayChanged() {
        if (polling) runCatching { ensureAnchor() }
    }

    private fun onReading(angle: Float, sampleUptimeMs: Long, source: Int) {
        if (!running) return
        val now = SystemClock.uptimeMillis()
        if (!ticking) {
            ticking = true
            handler.postDelayed(statusTick, 1_000)
        }
        if (source != ShellProtocol.SOURCE_WALLPAPER) {
            Trace.i(TAG, "sensor $source: $angle° (${now - sampleUptimeMs}ms old)")
            lastSensorUptime = now
            if (!polling && source != ShellProtocol.SOURCE_SHUT) {
                polling = true
                handler.post(poll)
            }
        }
        when (source) {
            ShellProtocol.SOURCE_UNSHUT -> return
            ShellProtocol.SOURCE_SHUT -> {
                // The hall sensor: the phone is shut, whatever the last angle line said.
                lastCallbackUptime = now
                hinge.feedExternal(0f, sampleUptimeMs, HingeTracker.SOURCE_OTHER)
                return
            }
            ShellProtocol.SOURCE_WALLPAPER -> {
                lastWallpaperUptime = now
                wallpaperReadings++
                lastCallbackUptime = now
                hinge.externalFeedRunning = true
                hinge.feedExternal(angle, sampleUptimeMs, HingeTracker.SOURCE_OTHER)
            }
            ShellProtocol.SOURCE_FOLDING, ShellProtocol.SOURCE_LID -> {
                halReadings++
                lastCallbackUptime = now
                // Proven to work: real angles come from every posture, so the
                // device state needn't stand in for them from now on.
                hinge.externalFeedRunning = true
                // The wallpaper is finer and faster while it's visible; the
                // HAL's steps only matter once it has gone quiet.
                if (now - lastWallpaperUptime < WALLPAPER_PRIORITY_MS) return
                hinge.feedExternal(angle, sampleUptimeMs, source)
            }
        }
    }

    private fun displayKey(d: Display): String {
        val m = runCatching { d.mode }.getOrNull() ?: return "${d.displayId}"
        return "${d.displayId}:${m.physicalWidth}x${m.physicalHeight}"
    }

    /**
     * The wallpaper only answers commands from its current target window, so
     * the anchor shows wallpaper and lives on the default display; it is
     * re-created when that display swaps panels.
     */
    private fun ensureAnchor() {
        val dm = context.getSystemService(DisplayManager::class.java)
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return
        val key = displayKey(display)
        if (anchor != null && key == anchorKey) return
        removeAnchor()
        val c = context.createDisplayContext(display)
            .createWindowContext(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null)
        val wm = c.getSystemService(WindowManager::class.java)
        val v = View(c)
        val params = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "DuoOpenAngleAnchor"
        }
        wm.addView(v, params)
        anchor = v
        anchorWm = wm
        anchorKey = key
    }

    private fun removeAnchor() {
        val v = anchor ?: return
        runCatching { anchorWm?.removeViewImmediate(v) }
        anchor = null
        anchorWm = null
        anchorKey = ""
    }

    companion object {
        private const val TAG = "DuoAngleFeed"
        const val POLL_MS = 33L
        /** Keep asking the wallpaper this long after the sensor log last spoke. */
        private const val MOVING_MS = 1_500L
        private const val STALE_MS = 2_500L
        /** A HAL step this soon after a wallpaper reading adds nothing. */
        private const val WALLPAPER_PRIORITY_MS = 300L
        val FOLD_WALLPAPER = ComponentName(
            "com.samsung.android.wallpaper.live",
            "com.samsung.android.wallpaper.live.fold.FoldInteractive",
        )

        /** Whether Samsung's fold-reactive wallpaper is the current home wallpaper. */
        fun foldWallpaperActive(context: Context): Boolean {
            val info = runCatching { WallpaperManager.getInstance(context).wallpaperInfo }.getOrNull() ?: return false
            return info.packageName == FOLD_WALLPAPER.packageName &&
                (info.serviceName == FOLD_WALLPAPER.className || info.serviceName.contains("FoldInteractive"))
        }
    }
}
