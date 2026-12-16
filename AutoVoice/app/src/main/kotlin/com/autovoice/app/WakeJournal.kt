package com.autovoice.app

import android.content.Context
import android.os.SystemClock
import android.util.Log

/** Private, bounded diagnostic history. No audio, recognition results or user identifiers. */
internal class WakeJournal(context: Context) {
    private val prefs = context.getSharedPreferences("wake_events", Context.MODE_PRIVATE)

    @Synchronized fun record(event: String) {
        Log.i("AutoVoiceWake", event)
        val next = prefs.getInt("next", 0)
        prefs.edit().putString("event_$next", "${System.currentTimeMillis()} ${SystemClock.elapsedRealtime()} $event")
            .putInt("next", (next + 1) % 96).apply()
    }
}
