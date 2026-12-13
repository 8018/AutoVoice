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

/** Retry only a rejected request. A submitted request may already be opening a window. */
internal suspend fun requestWakeWindow(
    eligible: () -> Boolean,
    submit: () -> Boolean,
    wait: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
): Boolean {
    repeat(5) { attempt ->
        if (attempt > 0) wait(250)
        if (!eligible()) return false
        if (submit()) return true
    }
    return false
}
