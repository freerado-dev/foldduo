package com.duoopen.shell

import android.os.SystemClock
import android.util.Log
import com.duoopen.settings.DuoSettings

/**
 * The app's end of the adb helper (assets/cover.sh). They talk through two
 * log tags, so the app needs no network permission: the app writes the two
 * angles, the helper answers with the ones it is using.
 */
object HelperLink {
    const val TAG_HELPER = "FoldDuoHelper"
    private const val TAG_APP = "FoldDuoCtl"
    private const val FRESH_MS = 8_000L

    @Volatile private var heardAt = 0L
    /** What the helper says it is using, "80 60". */
    @Volatile private var inUse = ""

    fun send() {
        val c = DuoSettings.config.value
        // Warning level: survives phones set to drop quieter logs.
        Log.w(TAG_APP, message(c.coverOnAngle, c.innerOnAngle))
    }

    /** Answered within the last few seconds; only meaningful while the settings screen keeps asking. */
    val running: Boolean get() = heardAt != 0L && SystemClock.uptimeMillis() - heardAt < FRESH_MS

    /** The helper has taken over exactly the angles set in the app. */
    val inStep: Boolean
        get() = DuoSettings.config.value.let { inUse == "${it.coverOnAngle} ${it.innerOnAngle}" }

    fun onLine(line: String) {
        val said = parse(line) ?: return
        if (said == "hello") {
            send()
            return
        }
        heardAt = SystemClock.uptimeMillis()
        inUse = said.removePrefix("alive ")
    }

    fun message(cover: Int, inner: Int) = "cover=$cover inner=$inner"

    /** "hello" or "alive <cover> <inner>"; null for anything else. */
    fun parse(line: String): String? {
        val at = line.indexOf(TAG_HELPER)
        if (at < 0) return null
        val said = line.substring(at + TAG_HELPER.length).substringAfter(':', "").trim()
        return said.takeIf { it == "hello" || ALIVE.matches(it) }
    }

    private val ALIVE = Regex("""alive \d+ \d+""")
}
