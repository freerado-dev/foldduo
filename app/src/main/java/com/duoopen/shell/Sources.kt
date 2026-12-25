package com.duoopen.shell

/** Which Samsung component a hinge reading came from (first two match HingeTracker's values). */
object ShellProtocol {
    const val SOURCE_FOLDING = 0
    const val SOURCE_LID = 1
    /** Samsung's Fold interactive wallpaper (1°, on every command we send it). */
    const val SOURCE_WALLPAPER = 2
    /** Not a reading: the hall sensor says the phone has just shut (angle 0) or opened. */
    const val SOURCE_SHUT = 3
    const val SOURCE_UNSHUT = 4
}
