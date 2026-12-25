package com.duoopen.overlay

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.WindowManager
import com.duoopen.fold.DuoShader
import com.duoopen.fold.HingeAngleSource
import com.duoopen.fold.TiltFollower
import com.duoopen.fold.isInnerPanel
import com.duoopen.settings.DuoSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The fold effect on one lit display: screenshot → touch-transparent overlay
 * drawn through the shader → tracks the hinge → removed at rest.
 *
 * One engine runs per live built-in panel (see [FoldOverlayService]). On a
 * phone that only ever lights one panel (OnePlus Open) that's a single engine
 * whose display flips between the cover and inner modes mid-fold; on a phone
 * that keeps both panels on, the cover and inner engines run side by side and
 * the effect hands over with no gap.
 *
 * Opening: leaving closed → capture on the cover → frost sweeps in; the inner
 * panel lights up → capture (retried while the panel is still black) → frost
 * clears to flat. Closing is the reverse. A frozen snapshot for the fraction
 * of a second of a fold is invisible in practice; if the hinge stops partway
 * (tent) the overlay fades out so live content isn't hidden.
 *
 * On a stops-only hinge sensor (Galaxy Z Fold 7 and earlier: 0/90/180) the
 * overlay can't follow the hinge, so each stop change plays a timed ease
 * instead — the same path the close-onto-cover already uses.
 *
 * Two ways to draw ([FoldSurface]): a warped screenshot (default), or — when
 * [com.duoopen.settings.DuoConfig.liveBlur] is on and the system allows
 * cross-window blur — the system blur over the live screen, which needs no
 * capture at all and so starts the instant a phase begins.
 */
class PanelEngine(
    private val service: AccessibilityService,
    val display: Display,
    private val hinge: HingeAngleSource,
    private val handler: Handler,
    private val scope: CoroutineScope,
    /** True when another engine is live on an inner panel right now. */
    private val hasLiveInnerElsewhere: () -> Boolean,
    private val onShowingChanged: () -> Unit,
    /** Last capture of each panel kind, shared by all engines (see [SnapshotCache]). */
    private val cache: SnapshotCache,
    /** This display switched on while the service was already running (not a startup sync). */
    private val justLit: Boolean = false,
    /** This cover lit up right after the inner panel was in use: the phone has just been closed. */
    private val justClosed: Boolean = false,
) {
    private enum class Phase { IDLE, CAPTURING, SHOWING }

    private val displayId = display.displayId
    private val windowManager: WindowManager by lazy {
        service.createDisplayContext(display)
            .createWindowContext(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null)
            .getSystemService(WindowManager::class.java)
    }

    private var phase = Phase.IDLE
    private var surface: FoldSurface? = null
    private var follower: TiltFollower? = null

    /** Which panel this display is driving; the effect restarts whenever it flips mid-fold. */
    var innerPanel = display.isInnerPanel()
        private set
    /** Set at a rest pose so leaving it plays once. */
    private var restArmed = true
    private var panelSwitched = false
    private var lastHingeMoveMs = 0L
    private var demoRunning = false
    /** Bumped per capture so a late or hung screenshot can't act on a newer phase. */
    private var captureGen = 0
    /** Attempt number of the capture in flight, so only its own timeout can give up. */
    private var captureAttempt = 0
    /**
     * The cover's half of a close. A Galaxy Z Fold lights the cover only once
     * it is shut, when the hinge already reads 0, so the hinge can't drive
     * it: the cover's last picture, fully frosted, dissolves into the live
     * screen on a timer. No capture, so nothing can arrive late and jump.
     */
    private var landing = false
    /** Nearly shut: the overlay already shows the cover's picture, ready for the swap. */
    private var prepared = false
    /** Overlay is resolving on a timer, ignoring the hinge (see [show]). */
    private var timedResolve = false
    /** Showing a cached picture of this panel while a fresh capture is in flight. */
    private var bridging = false
    /**
     * Hinge angle at which this display took over the inner panel this fold
     * (NaN: unknown — use the learned swap angle). The inner picture is fully
     * frosted right there, wherever "there" turned out to be, and clears from
     * it, so it never pops in half-cleared.
     */
    private var innerFullAt = Float.NaN
    /** The overlay was dropped because the hinge paused mid-fold; it comes back once the hinge moves on. */
    private var stalled = false
    private var stallAngle = Float.NaN
    /** Estimate at the last settle check, so a slow continuous source counts as motion. */
    private var lastSettleEstimate = Float.NaN

    /** The effect on screen is a close on the inner panel: it uses the curve that leads the hand. */
    private var closingCurve = false
    /** This close has had its start; cleared once the hinge turns round. */
    private var closingPlayed = false

    val showing: Boolean get() = phase == Phase.SHOWING

    private val settleCheck = object : Runnable {
        override fun run() {
            val o = surface ?: return
            if (o.tilt < DuoShader.FLAT_EPSILON) return
            // A sparse source (Samsung's HAL log: a reading every ~5°) can go
            // half a second between readings on a slow fold while the tracked
            // estimate keeps moving; that is motion too.
            val est = hinge.estimate()
            if (est.isFinite() && lastSettleEstimate.isFinite() && kotlin.math.abs(est - lastSettleEstimate) > 0.3f) {
                lastHingeMoveMs = SystemClock.uptimeMillis()
            }
            lastSettleEstimate = est
            if (!demoRunning && SystemClock.uptimeMillis() - lastHingeMoveMs >= SETTLE_TIMEOUT_MS) {
                stall()
            } else {
                handler.postDelayed(this, 100)
            }
        }
    }

    /** A timed frost-up that no panel swap has replaced: the fold stalled, let the live screen through. */
    private val peakHold = Runnable {
        if (timedResolve && !demoRunning) stall()
    }

    /**
     * The hinge paused mid-fold (tent / flex): drop the overlay so the live
     * screen shows, but remember where, so the fold resumes — with a fresh
     * capture — once the hinge moves on by [STALL_RESUME_DEG].
     */
    private fun stall() {
        stalled = true
        stallAngle = hinge.lastAngle
        Trace.i(TAG, "display $displayId: stalled at hinge=${hinge.lastAngle}")
        dismiss(fadeMs = FADE_OUT_STALLED_MS)
    }

    private val landingDissolve = Runnable {
        val s = surface
        if (landing && s != null) {
            follower?.let { it.tauS = LANDING_TAU_S; it.setTarget(it.current * LANDING_END) }
            s.fadeOut(LANDING_DISSOLVE_MS) {
                if (surface === s) clearOverlayState()
                s.detach()
            }
        }
    }

    private fun coverPicture(): Bitmap? = cache.latest(innerPanel = false, lockedNow = isLocked())

    private fun isLocked(): Boolean =
        service.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true

    /**
     * Closing and almost shut: nobody sees the inner panel any more, so put
     * the cover's frosted picture into the overlay now. When the panels swap,
     * the cover's very first frame is then already frosted.
     */
    private fun prepareLanding(angle: Float) {
        val s = surface as? SnapshotSurface ?: return
        if (!prepared && angle <= PREPARE_BELOW_HINGE && phase == Phase.SHOWING && innerPanel) {
            val picture = coverPicture() ?: return
            captureGen++ // a late inner capture must not replace it
            bridging = false
            prepared = true
            s.coverLive()
            s.replaceSnapshot(picture)
            Trace.i(TAG, "display $displayId: cover picture prepared at hinge=$angle")
        } else if (prepared && angle >= UNPREPARE_ABOVE_HINGE) {
            // Reopened without shutting: start over with a current picture.
            removeOverlay()
            stalled = true
            stallAngle = angle - STALL_RESUME_DEG
        }
    }

    private fun startLanding() {
        panelSwitched = false
        stalled = false
        restArmed = true // shut: the next opening plays from here
        captureGen++ // orphan any capture of the inner panel
        val picture = coverPicture()
        val reused = (surface as? SnapshotSurface)?.takeIf { phase == Phase.SHOWING && picture != null }
        if (reused == null) removeOverlay() else clearOverlayState()
        if (picture == null) {
            Trace.i(TAG, "display $displayId: closed; no cover picture to dissolve from")
            return
        }
        val config = DuoSettings.config.value
        val s = reused ?: SnapshotSurface(service, windowManager, picture, config) { w, h, c ->
            DuoShader.foldFor(innerPanel, w, h, c)
        }
        if (!s.attached) return
        s.coverLive() // until the dissolve: the cover is still waking up
        if (reused != null) s.replaceSnapshot(picture)
        val peak = DuoShader.MAX_TILT * config.intensity.coerceAtMost(1f)
        s.tilt = peak
        surface = s
        phase = Phase.SHOWING
        landing = true
        follower = TiltFollower { s.tilt = it }.also { it.snap(peak) }
        onShowingChanged()
        Trace.i(TAG, "display $displayId: closed onto the cover at hinge=${hinge.lastAngle} reused=${reused != null}")
        handler.postDelayed(landingDissolve, LANDING_HOLD_MS)
    }

    init {
        // A panel that lights up mid-fold is the second half of a fold in
        // progress; one that is already at rest just waits to leave it.
        val tilt = currentTilt()
        panelSwitched = tilt >= DuoShader.FLAT_EPSILON
        restArmed = !panelSwitched
        if (panelSwitched && innerPanel && hinge.canFollow) {
            // A separate inner display that lit mid-fold (phones that keep both
            // panels on): this is where the cover hands over.
            innerFullAt = hinge.lastAngle
            if (justLit) hinge.learnSwap(hinge.lastAngle)
        }
        Trace.i(TAG, "engine display=$displayId inner=$innerPanel midFold=$panelSwitched justLit=$justLit justClosed=$justClosed")
        if (justClosed && !innerPanel && display.state == Display.STATE_ON) startLanding()
    }

    /** Whether this cover panel is lit alongside an inner panel (no swap will hand over). */
    private fun concurrentCover(): Boolean = !innerPanel && hasLiveInnerElsewhere()

    private fun tiltFor(angle: Float): Float {
        if (angle.isNaN()) return 0f
        val config = DuoSettings.config.value
        val swap = hinge.panelSwapHinge
        return if (innerPanel && closingCurve) {
            DuoShader.closingTiltForHinge(angle, config)
        } else if (innerPanel) {
            DuoShader.tiltForHinge(angle, config, innerFullAt.takeIf { it.isFinite() } ?: swap)
        } else {
            // One curve whether or not the inner panel is lit alongside: it
            // must not jump when the inner panel switches on or off.
            DuoShader.coverTiltForHinge(angle, config, swap, staysLit = concurrentCover())
        }
    }

    private fun currentTilt(): Float = tiltFor(hinge.lastAngle)

    /** Follow the hinge every frame: the lead on a fine sensor, the tracked glide between a sparse source's readings. */
    private fun followHinge(f: TiltFollower) {
        f.tauS = if (closingCurve) CLOSING_FOLLOW_TAU_S else if (hinge.externalActive) TiltFollower.FOLLOW_TAU_S else TiltFollower.DEFAULT_TAU_S
        f.follow { now -> tiltFor(hinge.estimate(now)) }
    }

    fun onHinge(angle: Float) {
        lastHingeMoveMs = SystemClock.uptimeMillis()
        evaluate()
        if (landing) return // on its own timer
        if (hinge.canFollow && !demoRunning) prepareLanding(angle)
        val tilt = tiltFor(angle)
        val f = follower
        if (timedResolve && hinge.externalActive && phase == Phase.SHOWING && !demoRunning && f != null &&
            (innerPanel || concurrentCover())
        ) {
            // A continuous angle (sensor log) arrived mid-ease: follow the hand from here.
            Trace.i(TAG, "display $displayId: continuous angle $angle mid-ease; following")
            timedResolve = false
            handler.removeCallbacks(peakHold)
            handler.removeCallbacks(settleCheck)
            handler.postDelayed(settleCheck, SETTLE_TIMEOUT_MS)
        }
        if (tilt < DuoShader.FLAT_EPSILON && phase == Phase.SHOWING && !demoRunning) {
            if (timedResolve && f != null && f.target < DuoShader.FLAT_EPSILON) {
                // Already easing out to flat on a timer (cover after a close);
                // a "shut" from the posture or hall sensor mustn't cut it short.
                // The follower dismisses at flat.
                return
            }
            if (timedResolve && hinge.isCoarse && f != null && f.current > DuoShader.FLAT_EPSILON) {
                // Stops-only sensor: the rest stop (180° / 0°) is the first news
                // that the fold has finished, so clear from here — the frost
                // was held meanwhile. The follower dismisses at flat.
                handler.removeCallbacks(peakHold)
                f.tauS = COARSE_CLEAR_TAU_S
                f.setTarget(0f)
            } else if (hinge.externalActive && !timedResolve && f != null && f.current > DuoShader.FLAT_EPSILON) {
                // Continuous but sparse source: a quick final push can jump
                // 10° in one reading; let the frost clear rather than cut it.
                // The follower dismisses at flat.
                f.setTarget(0f)
            } else {
                // At rest: drop the overlay now rather than easing the last degrees.
                dismiss(fadeMs = FADE_OUT_FLAT_MS)
            }
        } else if (!timedResolve && f != null) {
            if (hinge.canFollow) followHinge(f) else f.setTarget(tilt)
        }
    }

    /**
     * Drives the effect from two signals: which panel this display shows and
     * the hinge angle. The picture is flat at the panel's rest pose and fully
     * frosted at the swap, so an open or a close is one continuous frost-up on
     * the first panel and frost-down on the second. A capture starts on
     * leaving rest and again on each swap.
     */
    fun evaluate() {
        if (demoRunning) return
        val inner = display.isInnerPanel()
        if (inner != innerPanel) {
            innerPanel = inner
            panelSwitched = true
            stalled = false
            val at = hinge.lastAngle
            if (inner && hinge.canFollow && at.isFinite()) {
                // The swap on a one-panel-at-a-time phone: display 0 just flipped
                // to the inner mode. Full frost here; and learn where "here" is.
                innerFullAt = at
                hinge.learnSwap(at)
            } else {
                innerFullAt = Float.NaN
            }
            if (!inner && !concurrentCover() && display.state == Display.STATE_ON) {
                startLanding()
                return
            }
            if (phase != Phase.IDLE) removeOverlay() // old panel's snapshot is meaningless now
        }
        val angle = hinge.lastAngle
        if (angle.isNaN()) return
        if (!hinge.closing) closingPlayed = false
        if (phase == Phase.IDLE) {
            closingCurve = false
            // The hinge has turned downwards: start at once. This doesn't ask
            // for a rest pose first — Samsung's sensors report in ~10° steps,
            // so the last reading of an opening is often short of flat and
            // the rest pose is never seen.
            if (inner && !panelSwitched && !closingPlayed && hinge.canFollow && hinge.closing &&
                angle < com.duoopen.fold.CLOSING_REST_HINGE && angle > PREPARE_BELOW_HINGE
            ) {
                closingPlayed = true
                closingCurve = true
                restArmed = false
                stalled = false
                Trace.i(TAG, "display $displayId: closing seen at hinge=$angle est=${hinge.estimate()}")
                startEffect(afterSwap = false)
                return
            }
        }
        val tilt = tiltFor(angle)
        if (tilt < DuoShader.FLAT_EPSILON) {
            restArmed = true
            panelSwitched = false
            stalled = false
            if (!innerPanel) innerFullAt = Float.NaN
            return
        }
        if (phase != Phase.IDLE) return
        when {
            stalled && hinge.canFollow && stallAngle.isFinite() && kotlin.math.abs(angle - stallAngle) >= STALL_RESUME_DEG -> {
                stalled = false
                closingCurve = inner && hinge.closing
                Trace.i(TAG, "display $displayId: hinge moved on after a stall (inner=$inner) at hinge=$angle; resuming")
                startEffect(afterSwap = false)
            }
            panelSwitched -> {
                panelSwitched = false
                restArmed = false
                Trace.i(TAG, "display $displayId: panel swapped (inner=$inner) at hinge=$angle")
                // The fresh panel may still be lighting up: retry if black.
                startEffect(afterSwap = true)
            }
            restArmed && tilt >= REST_LEAVE_TILT -> {
                restArmed = false
                Trace.i(TAG, "display $displayId: leaving rest (inner=$inner) at hinge=$angle")
                startEffect(afterSwap = false)
            }
        }
    }

    /** Live blur needs no capture: the system blurs whatever is on screen. */
    private fun liveMode(): Boolean =
        DuoSettings.config.value.liveBlur &&
            runCatching { windowManager.isCrossWindowBlurEnabled }.getOrDefault(false)

    private fun startEffect(afterSwap: Boolean, startTilt: Float? = null) {
        if (liveMode()) {
            phase = Phase.CAPTURING // same gate as a capture in flight, resolved synchronously
            present(bitmap = null, afterSwap = afterSwap, startTilt = startTilt, t0 = SystemClock.uptimeMillis())
            return
        }
        // Closing: every frame counts. Shade the live screen now; the frost
        // comes up over it when the capture lands (or never, on secure content).
        if (closingCurve && startTilt == null && DuoSettings.config.value.liveThrough) {
            phase = Phase.CAPTURING
            val blank = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            present(blank, afterSwap = false, startTilt = null, t0 = SystemClock.uptimeMillis())
            bridging = phase == Phase.SHOWING
            if (bridging) (surface as? SnapshotSurface)?.shadeOnly()
        }
        // A panel that has just switched on takes ~0.3 s to screenshot. Start
        // at once with the picture it showed last time and swap in the fresh
        // capture when it lands — the frost hides the difference.
        if (afterSwap && startTilt == null && DuoSettings.config.value.instantStart) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            val stale = cache.get(innerPanel, bounds.width(), bounds.height())
            if (stale != null) {
                phase = Phase.CAPTURING
                Trace.i(TAG, "display $displayId: bridging with a ${cache.ageMs(innerPanel)}ms-old snapshot")
                present(stale, afterSwap = true, startTilt = null, t0 = SystemClock.uptimeMillis())
                bridging = phase == Phase.SHOWING
                // An old picture over a panel that is still lighting up: stay opaque until the capture lands.
                if (bridging) (surface as? SnapshotSurface)?.coverLive()
            }
        }
        startCapture(afterSwap, startTilt)
    }

    private fun startCapture(afterSwap: Boolean, startTilt: Float? = null) {
        if (!bridging) phase = Phase.CAPTURING
        capture(gen = ++captureGen, attempt = 1, afterSwap = afterSwap, startTilt = startTilt)
    }

    private fun capture(gen: Int, attempt: Int, afterSwap: Boolean, startTilt: Float?) {
        val t0 = SystemClock.uptimeMillis()
        captureAttempt = attempt
        fun stale() = gen != captureGen || (phase != Phase.CAPTURING && !bridging)
        // The framework refuses captures closer than ~333 ms apart, measured
        // from the previous request — so a slow capture costs no extra wait.
        fun retry() {
            val wait = (t0 + SCREENSHOT_MIN_INTERVAL_MS - SystemClock.uptimeMillis()).coerceAtLeast(0L)
            handler.postDelayed({ if (!stale()) capture(gen, attempt + 1, afterSwap, startTilt) }, wait)
        }
        // A screenshot requested as a panel switches off may never call back.
        // Only the latest attempt's timeout counts: an earlier one must not
        // give up on behalf of a retry that is still in flight.
        handler.postDelayed({
            if (!stale() && captureAttempt == attempt) {
                Log.w(TAG, "display $displayId: capture $attempt timed out; giving up")
                if (bridging) {
                    endBridge() // keep playing on the stale picture
                } else {
                    phase = Phase.IDLE
                    demoRunning = false
                }
            }
        }, CAPTURE_TIMEOUT_MS)
        accessibilityCapture(gen, attempt, afterSwap, startTilt, t0, ::retry, ::stale)
    }

    private fun accessibilityCapture(
        gen: Int,
        attempt: Int,
        afterSwap: Boolean,
        startTilt: Float?,
        t0: Long,
        retry: () -> Unit,
        stale: () -> Boolean,
    ) {
        service.takeScreenshot(displayId, service.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                val buffer = result.hardwareBuffer
                val bitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                buffer.close()
                if (stale()) {
                    Trace.i(TAG, "display $displayId: stale capture after ${SystemClock.uptimeMillis() - t0}ms; dropped")
                    bitmap?.recycle()
                    return
                }
                if (bitmap == null) {
                    Log.w(TAG, "display $displayId: screenshot buffer could not be wrapped")
                    if (bridging) endBridge() else phase = Phase.IDLE
                    return
                }
                if (!afterSwap || attempt >= MAX_CAPTURE_ATTEMPTS) {
                    onCaptured(bitmap, afterSwap, startTilt, t0)
                    return
                }
                scope.launch {
                    val black = withContext(Dispatchers.Default) { isMostlyBlack(bitmap) }
                    if (stale()) {
                        bitmap.recycle()
                        return@launch
                    }
                    if (black && !demoRunning) {
                        bitmap.recycle()
                        Trace.i(TAG, "display $displayId: capture $attempt is black after ${SystemClock.uptimeMillis() - t0}ms; retrying")
                        retry()
                    } else {
                        onCaptured(bitmap, afterSwap, startTilt, t0)
                    }
                }
            }

            override fun onFailure(errorCode: Int) {
                if (stale()) return
                // Secure content (banking, DRM video) and rate limits land here.
                Log.w(TAG, "display $displayId: screenshot failed: $errorCode")
                if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT &&
                    attempt < MAX_CAPTURE_ATTEMPTS
                ) {
                    retry()
                } else if (bridging) {
                    endBridge() // secure content etc.: keep playing on the stale picture
                } else {
                    phase = Phase.IDLE
                    demoRunning = false
                }
            }
        })
    }

    /** The panel is up (or as up as we'll learn): the live screen may show through from here. */
    private fun endBridge() {
        bridging = false
        if (phase == Phase.SHOWING && !prepared && !landing) (surface as? SnapshotSurface)?.revealLive(LIVE_REVEAL_MS)
    }

    private fun onCaptured(bitmap: Bitmap, afterSwap: Boolean, startTilt: Float?, t0: Long) {
        cache.put(innerPanel, bitmap, isLocked())
        if (bridging) {
            endBridge()
            val s = surface as? SnapshotSurface
            if (s != null && phase == Phase.SHOWING) {
                Trace.i(TAG, "display $displayId: fresh capture (${SystemClock.uptimeMillis() - t0}ms) replaces the bridge at tilt=${s.tilt}")
                s.replaceSnapshot(bitmap)
                s.showPicture(PICTURE_IN_MS)
            }
            return
        }
        present(bitmap, afterSwap, startTilt, t0)
    }

    /**
     * Puts the effect on screen: [bitmap] through the shader, or with no
     * bitmap the live blur over whatever is there.
     */
    private fun present(bitmap: Bitmap?, afterSwap: Boolean, startTilt: Float?, t0: Long) {
        if (phase != Phase.CAPTURING) {
            return
        }
        val angle = hinge.lastAngle
        val live = startTilt == null
        val coarse = live && hinge.isCoarse
        val peak = DuoShader.MAX_TILT * DuoSettings.config.value.intensity.coerceAtMost(1f)
        // A stops-only sensor can't be followed. Between stops the fold is in
        // motion, so: frost in on leaving rest and hold; on the fresh panel
        // start frosted and hold; clear only when the rest stop arrives (see
        // onHinge) or the hold cap expires.
        val tilt = startTilt ?: if (coarse) (if (afterSwap) peak else DuoShader.FLAT_EPSILON * 1.2f) else tiltFor(hinge.estimate())
        // A capture lands late; the live blur is instant, so it's never "too late".
        val nearlyDone = bitmap != null && afterSwap && live &&
            if (innerPanel) angle > SKIP_INNER_ABOVE_HINGE else angle < SKIP_COVER_BELOW_HINGE
        if (tilt < DuoShader.FLAT_EPSILON || nearlyDone) {
            // Too late to be worth a pop-in: the fold is (almost) over.
            Trace.i(TAG, "display $displayId: hinge=$angle by capture time (${SystemClock.uptimeMillis() - t0}ms); skipping")
            phase = Phase.IDLE
            return
        }
        // Closing onto a cover that only lights after the swap: the hinge HAL
        // goes quiet around 30°, so the overlay would never hear "closed".
        // Resolve on a timer instead — by the time this capture lands the
        // phone is shut anyway, so it reads as the cover settling into focus.
        // A cover lit alongside the inner panel keeps hearing the hinge.
        val easeTo = when {
            coarse -> peak
            afterSwap && !innerPanel && !concurrentCover() && live -> 0f
            else -> null
        }
        val how = if (bitmap != null) "${bitmap.width}x${bitmap.height} snapshot (capture ${SystemClock.uptimeMillis() - t0}ms)" else "live blur"
        Trace.i(TAG, "display $displayId: showing $how at tilt=$tilt${easeTo?.let { " easing to $it" } ?: ""}")
        // A close is first heard of some 10° in: ease up to there instead of popping.
        val from = if (closingCurve && live) DuoShader.FLAT_EPSILON * 1.2f else tilt
        show(bitmap, from, fadeIn = afterSwap, easeTo = easeTo)
    }

    /** Samples a coarse grid; true when nothing on screen is brighter than near-black. */
    private fun isMostlyBlack(hw: Bitmap): Boolean {
        val sw = runCatching { hw.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return false
        try {
            val n = 24
            var maxSum = 0
            for (iy in 0 until n) {
                val y = ((iy + 0.5f) * sw.height / n).toInt()
                for (ix in 0 until n) {
                    val x = ((ix + 0.5f) * sw.width / n).toInt()
                    val c = sw.getPixel(x, y)
                    val sum = ((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF)
                    if (sum > maxSum) maxSum = sum
                }
            }
            return maxSum < BLACK_THRESHOLD
        } finally {
            sw.recycle()
        }
    }

    /**
     * [easeTo] non-null plays a timed ease to that tilt, ignoring the hinge
     * until it's back at rest; easing up to a frosted peak holds there
     * briefly, then fades unless a panel swap has replaced it.
     */
    private fun show(bitmap: Bitmap?, startTilt: Float, fadeIn: Boolean = false, easeTo: Float? = null) {
        val inner = innerPanel
        val config = DuoSettings.config.value
        // Read live: the same window can carry on across the swap to the cover.
        val foldLine = { w: Float, h: Float, c: com.duoopen.settings.DuoConfig -> DuoShader.foldFor(innerPanel && !prepared, w, h, c) }
        val created: FoldSurface? = if (bitmap != null) {
            SnapshotSurface(service, windowManager, bitmap, config, foldLine).takeIf { it.attached }
        } else {
            LiveBlurSurface(service, windowManager, config, DuoShader.pxPerMm(service.createDisplayContext(display)), foldLine)
                .takeIf { it.attached }
        }
        if (created == null) {
            Log.e(TAG, "display $displayId: could not attach overlay")
            phase = Phase.IDLE
            return
        }
        created.tilt = startTilt
        (created as? SnapshotSurface)?.revealLive(0L)
        surface = created
        phase = Phase.SHOWING
        onShowingChanged()
        if (fadeIn) {
            // Content was already live on this panel; ease the frost in.
            created.fadeIn(FADE_IN_MS)
        }
        val f = TiltFollower { t ->
            created.tilt = t
            if (t < DuoShader.FLAT_EPSILON && !demoRunning) dismiss(fadeMs = FADE_OUT_FLAT_MS)
        }.also { it.snap(startTilt) }
        follower = f
        lastHingeMoveMs = SystemClock.uptimeMillis()
        lastSettleEstimate = hinge.estimate()
        timedResolve = easeTo != null
        if (easeTo != null) {
            f.tauS = when {
                // Opening from shut on a stops-only sensor with a posture: the
                // cover is lit from TENT until the panels swap (~1–1.5 s on a Z
                // Fold), and nothing reports the angle meanwhile — spread the
                // frost-in over that rather than snapping to full.
                !inner && easeTo > DuoShader.FLAT_EPSILON && hinge.isCoarse && hinge.posture == com.duoopen.fold.HingePosture.TENT -> COVER_OPEN_TAU_S
                // Leaving flat = closing; the inner panel is dark again within ~0.3 s.
                inner && !fadeIn -> CLOSING_TAU_S
                hinge.isCoarse -> COARSE_EASE_TAU_S
                else -> TIMED_RESOLVE_TAU_S
            }
            f.setTarget(easeTo)
            if (easeTo > DuoShader.FLAT_EPSILON) {
                handler.postDelayed(peakHold, if (hinge.isCoarse) COARSE_PEAK_HOLD_MS else PEAK_HOLD_MS)
            }
        } else {
            if (hinge.canFollow && !demoRunning) followHinge(f)
            handler.postDelayed(settleCheck, SETTLE_TIMEOUT_MS)
        }
    }

    private fun dismiss(fadeMs: Long) {
        val s = surface ?: return
        Trace.i(TAG, "display $displayId: dismiss (fade ${fadeMs}ms) at tilt=${s.tilt}")
        clearOverlayState()
        s.fadeOut(fadeMs) { s.detach() }
    }

    private fun removeOverlay() {
        phase = Phase.IDLE
        timedResolve = false
        val s = surface ?: return
        clearOverlayState()
        s.detach()
    }

    private fun clearOverlayState() {
        handler.removeCallbacks(settleCheck)
        handler.removeCallbacks(peakHold)
        handler.removeCallbacks(landingDissolve)
        landing = false
        prepared = false
        follower?.cancel()
        follower = null
        surface = null
        timedResolve = false
        bridging = false
        phase = Phase.IDLE
        onShowingChanged()
    }

    /** The display went away or the service is stopping. */
    fun destroy() {
        captureGen++ // orphan any capture in flight
        removeOverlay()
        Trace.i(TAG, "engine display=$displayId destroyed")
    }

    /**
     * Manual check without folding: snapshot the screen and play what this
     * panel shows during a fold. Inner panel: an unfold from full frost to
     * flat. Cover panel: frost sweeping in (opening) then back out (closing).
     */
    fun playDemo(durationMs: Long = 1400) {
        if (phase != Phase.IDLE || demoRunning) return
        demoRunning = true
        val inner = innerPanel
        val peak = DuoShader.MAX_TILT * DuoSettings.config.value.intensity.coerceAtMost(1f)
        // Frost at the very start so the overlay is visibly there; on the
        // cover it starts flat and sweeps in first.
        startEffect(afterSwap = false, startTilt = if (inner) peak else 0.06f)
        handler.postDelayed({
            val f = follower
            if (f == null) {
                demoRunning = false
                return@postDelayed
            }
            // Slow ease so the demo reads as a fold rather than a snap.
            f.tauS = durationMs / 4000f
            if (inner) {
                f.setTarget(0f)
                handler.postDelayed({
                    demoRunning = false
                    dismiss(fadeMs = FADE_OUT_FLAT_MS)
                }, durationMs)
            } else {
                f.setTarget(peak)
                handler.postDelayed({ f.setTarget(0f) }, durationMs)
                handler.postDelayed({
                    demoRunning = false
                    dismiss(fadeMs = FADE_OUT_FLAT_MS)
                }, durationMs * 2)
            }
        }, 450)
    }

    private companion object {
        const val TAG = "DuoOverlay"
        /** The framework rejects screenshots closer together than ~333 ms. */
        const val SCREENSHOT_MIN_INTERVAL_MS = 340L
        const val MAX_CAPTURE_ATTEMPTS = 3
        /** A screenshot of a panel that is still lighting up can take most of a second. */
        const val CAPTURE_TIMEOUT_MS = 1_100L
        const val BLACK_THRESHOLD = 30
        /** Ease time constant for the timed resolve (≈ 250 ms to settle). */
        const val TIMED_RESOLVE_TAU_S = 0.07f
        /** Slower ease for stops-only sensors, so a frost-in reads as a fold (≈ 450 ms). */
        const val COARSE_EASE_TAU_S = 0.12f
        /** Cover frost-in from TENT on a stops-only sensor: the swap is ~1–1.5 s away. */
        const val COVER_OPEN_TAU_S = 0.4f
        /** Clear-out once a stops-only sensor reports the rest stop (≈ 300 ms). */
        const val COARSE_CLEAR_TAU_S = 0.08f
        /** Inner panel frosting in as the phone starts to close, on a stops-only sensor. */
        const val CLOSING_TAU_S = 0.07f
        /** Closing: how long the cover stays frosted while the panel wakes, then how it dissolves. */
        const val LANDING_HOLD_MS = 180L
        const val LANDING_DISSOLVE_MS = 480L
        const val LANDING_TAU_S = 0.18f
        const val LANDING_END = 0.25f
        /** The sensor log's last word on a close is ~5–10°. */
        const val PREPARE_BELOW_HINGE = 14f
        const val UNPREPARE_ABOVE_HINGE = 24f
        /** How long a timed frost-up stays before it fades, absent a panel swap. */
        const val PEAK_HOLD_MS = 1_200L
        /** Stops-only sensors: hold the frost between stops, but not forever (flex mode). */
        const val COARSE_PEAK_HOLD_MS = 2_500L
        /** Tilt hysteresis for leaving a rest pose, so hinge jitter doesn't fire. */
        const val REST_LEAVE_TILT = 3f
        /** After a mid-fold pause dropped the overlay, this much further movement brings it back. */
        const val STALL_RESUME_DEG = 6f
        /** After a swap, don't bother if the fold is nearly finished by capture time. */
        const val SKIP_INNER_ABOVE_HINGE = 135f
        const val SKIP_COVER_BELOW_HINGE = 10f
        const val SETTLE_TIMEOUT_MS = 700L
        /** How fast the live screen comes through once the new panel is up. */
        const val LIVE_REVEAL_MS = 180L
        /** Closing: the frost coming up over the shading once the screenshot is in. */
        const val PICTURE_IN_MS = 90L
        /** Closing: a softer follow, so the start is a quick sweep rather than a jump. */
        const val CLOSING_FOLLOW_TAU_S = 0.05f
        const val FADE_IN_MS = 140L
        const val FADE_OUT_FLAT_MS = 120L
        const val FADE_OUT_STALLED_MS = 300L
    }
}
