package com.autovoice.app

internal enum class WakeTransition { NONE, PAUSE, RESUME, STOP }

/** Only evaluated for a user-started foreground service. Screen-on alone is not an unlock. */
internal fun wakeTransition(
    paused: Boolean,
    permitted: Boolean,
    unlocked: Boolean,
    canListen: Boolean,
    capturing: Boolean = true,
): WakeTransition = when {
    !permitted -> WakeTransition.STOP
    !unlocked && !paused -> WakeTransition.PAUSE
    !unlocked -> WakeTransition.NONE
    paused && canListen -> WakeTransition.RESUME
    paused -> WakeTransition.NONE
    !canListen -> WakeTransition.STOP
    !capturing -> WakeTransition.RESUME
    else -> WakeTransition.NONE
}

internal enum class Recovery { WAIT, RETRY, STOP }

/** Called only for an idle, eligible monitor. The engine reports turns and keyword listening separately. */
internal class WakeHealth {
    private var since: Long? = null
    private var retries = 0

    fun reset() {
        since = null
        retries = 0
    }

    fun check(now: Long, healthy: Boolean): Recovery {
        if (healthy) {
            reset()
            return Recovery.WAIT
        }
        val start = since ?: now.also { since = it }
        if (now - start < 2000) return Recovery.WAIT
        if (retries >= 2) return Recovery.STOP
        since = now
        retries++
        return Recovery.RETRY
    }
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
