package com.autovoice.app.navigation

import android.content.Context
import android.os.SystemClock
import android.util.Log

/** Bounded app-private diagnostics. Only predefined stages and numeric counters leave memory. */
internal class AmapStartJournal(context: Context) {
    enum class Stage {
        REQUEST, NO_MAP, CANCELLED, LOCKED_OR_LEFT, LOOKUP_ERROR, GUIDANCE, NO_BUTTON, AMBIGUOUS_BUTTON, PARKING_REDIRECT, RESTORE_ROUTE,
        RESTORE_SENT, RESTORE_REJECTED, RESTORE_UNKNOWN,
        INCOMPLETE, ORDER_OR_NAME, COUNT, INVALID, TREE_LIMIT, MATCH, TREE_MATCH, RECHECK,
        TIMEOUT, FIRST_SENT, FIRST_REJECTED, RETRY_SENT, RETRY_REJECTED, RETRY_SKIPPED,
        PREVIEW_STILL_VISIBLE, PREVIEW_GONE, BUSY
    }

    private val prefs by lazy { context.getSharedPreferences("amap_start_events", Context.MODE_PRIVATE) }
    private var started = 0L
    private var last: Stage? = null

    fun record(stage: Stage, via: Int = 0) {
        val now = SystemClock.elapsedRealtime()
        if (stage == Stage.REQUEST) started = now
        else if (last == stage) return
        last = stage
        val event = "${System.currentTimeMillis()} +${now - started} $stage" +
            if (stage == Stage.REQUEST) " vias=$via" else ""
        Log.i("AmapExit", event)
        runCatching {
            val index = prefs.getInt("next", 0)
            prefs.edit().putString("event_$index", event).putInt("next", (index + 1) % 256).apply()
        }
    }
}
