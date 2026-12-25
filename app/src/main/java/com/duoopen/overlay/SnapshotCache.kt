package com.duoopen.overlay

import android.graphics.Bitmap
import android.os.SystemClock

/**
 * The last screenshot taken of each panel kind, so a panel that has just
 * switched on can start frosted *immediately* — before the ~0.3 s it takes
 * the system to hand back a fresh capture of a waking panel — using the
 * picture it showed last time. Under heavy frost the difference is
 * invisible, and the fresh capture replaces it as soon as it lands.
 */
class SnapshotCache(private val maxAgeMs: Long) {
    private class Entry(val bitmap: Bitmap, val at: Long, val locked: Boolean)

    private val entries = HashMap<Boolean, Entry>()

    fun put(innerPanel: Boolean, bitmap: Bitmap, locked: Boolean) {
        entries[innerPanel] = Entry(bitmap, SystemClock.uptimeMillis(), locked)
    }

    /** A recent, same-sized picture of this panel kind, or null. */
    fun get(innerPanel: Boolean, width: Int, height: Int): Bitmap? {
        val e = entries[innerPanel] ?: return null
        val b = e.bitmap
        if (b.isRecycled || b.width != width || b.height != height) return null
        if (SystemClock.uptimeMillis() - e.at > maxAgeMs) return null
        return b
    }

    /**
     * The panel's last picture whatever its age, for a dissolve that never
     * shows it sharp. A picture taken unlocked is not shown over a lock screen.
     */
    fun latest(innerPanel: Boolean, lockedNow: Boolean): Bitmap? =
        entries[innerPanel]?.takeIf { !it.bitmap.isRecycled && (it.locked || !lockedNow) }?.bitmap

    fun ageMs(innerPanel: Boolean): Long? = entries[innerPanel]?.let { SystemClock.uptimeMillis() - it.at }
}
