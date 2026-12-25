package com.duoopen.overlay

import android.os.SystemClock
import android.util.Log

/** The last few events of the animation, kept in memory for "Kopírovať diagnostiku". */
object Trace {
    private const val MAX = 240
    private val lines = ArrayDeque<String>()

    @Synchronized
    fun i(tag: String, message: String) {
        Log.i(tag, message)
        if (lines.size >= MAX) lines.removeFirst()
        lines.addLast("${SystemClock.uptimeMillis()} $message")
    }

    @Synchronized
    fun dump(): String = lines.joinToString("\n")
}
