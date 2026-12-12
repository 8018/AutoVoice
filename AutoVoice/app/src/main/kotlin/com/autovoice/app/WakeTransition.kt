package com.autovoice.app

internal enum class WakeTransition { NONE, PAUSE, RESUME, STOP }

/** Only evaluated for a user-started foreground service. Screen-on alone is not an unlock. */
internal fun wakeTransition(
    paused: Boolean,
    permitted: Boolean,
    unlocked: Boolean,
    canListen: Boolean,
): WakeTransition = when {
    !permitted -> WakeTransition.STOP
    !unlocked && !paused -> WakeTransition.PAUSE
    !unlocked -> WakeTransition.NONE
    paused && canListen -> WakeTransition.RESUME
    paused -> WakeTransition.NONE
    !canListen -> WakeTransition.STOP
    else -> WakeTransition.NONE
}
