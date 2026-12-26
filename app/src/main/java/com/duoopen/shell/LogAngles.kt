package com.duoopen.shell

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Reads Samsung's hinge angle from the system log in the app's own process.
 * No Shizuku: it needs READ_LOGS, granted once from a computer with
 * `adb shell pm grant sk.freerado.foldduo android.permission.READ_LOGS`.
 *
 * logcat is started with filters for two tags only (see [SamsungHingeLog]);
 * nothing it prints is stored or sent anywhere.
 */
object LogAngles {
    private const val TAG = "FoldDuoLog"
    /** Older lines are history, not the hinge's position now. */
    private const val MAX_AGE_MS = 1_500L

    private class Reader(
        val action: String,
        val onReading: (angle: Float, sampleUptimeMs: Long, source: Int) -> Unit,
        val onEnded: () -> Unit,
    ) : Thread("fold-duo-log") {
        @Volatile var stopped = false
        @Volatile var child: Process? = null

        override fun run() {
            try {
                val p = ProcessBuilder(
                    listOf("logcat", "-b", "main", "-v", "epoch", "-T", "1", "-s", "${HelperLink.TAG_HELPER}:V") + SamsungHingeLog.LOGCAT_FILTERS,
                ).redirectErrorStream(true).start()
                child = p
                if (stopped) p.destroy()
                BufferedReader(InputStreamReader(p.inputStream)).use { input ->
                    while (!stopped) {
                        val line = input.readLine() ?: break
                        if (line.contains(HelperLink.TAG_HELPER)) {
                            val old = SamsungHingeLog.lineAgeMs(line, System.currentTimeMillis()) ?: continue
                            if (old in -100..MAX_AGE_MS) HelperLink.onLine(line)
                            continue
                        }
                        val reading = SamsungHingeLog.parse(line, action) ?: continue
                        val age = SamsungHingeLog.lineAgeMs(line, System.currentTimeMillis()) ?: continue
                        if (age < -100 || age > MAX_AGE_MS) continue
                        // The sensor stamps each reading with when it was sampled.
                        val sensorAge = if (reading.halTimestampNs > 0) {
                            (SystemClock.elapsedRealtimeNanos() - reading.halTimestampNs) / 1_000_000
                        } else {
                            -1L
                        }
                        val late = if (sensorAge in 0..MAX_AGE_MS) sensorAge else age.coerceAtLeast(0)
                        onReading(reading.angle, SystemClock.uptimeMillis() - late, reading.source)
                    }
                }
            } catch (e: Exception) {
                if (!stopped) Log.w(TAG, "log reader: $e")
            } finally {
                child?.destroy()
                if (!stopped) onEnded()
            }
        }
    }

    private var reader: Reader? = null

    fun permitted(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_LOGS) == PackageManager.PERMISSION_GRANTED

    @Synchronized
    fun start(action: String, onReading: (Float, Long, Int) -> Unit, onEnded: () -> Unit) {
        stop()
        reader = Reader(action, onReading, onEnded).also { it.isDaemon = true; it.start() }
    }

    @Synchronized
    fun stop() {
        reader?.let {
            it.stopped = true
            it.child?.destroy()
        }
        reader = null
    }
}
