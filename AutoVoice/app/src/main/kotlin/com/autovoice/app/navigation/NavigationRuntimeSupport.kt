package com.autovoice.app.navigation

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.autovoice.business.navigation.*
import java.util.Date

typealias NavigationRuntimeUi = com.autovoice.business.navigation.NavigationMapState
internal typealias NavigationDispatcher = com.autovoice.business.navigation.NavigationDispatcher

internal class AndroidNavigationDispatcher : NavigationDispatcher {
    private val handler = Handler(Looper.getMainLooper())
    override fun elapsedMs() = SystemClock.elapsedRealtime()
    override fun isMainThread() = Looper.myLooper() == handler.looper
    override fun post(task: Runnable) { handler.post(task) }
    override fun postDelayed(task: Runnable, delayMs: Long) { handler.postDelayed(task, delayMs) }
    override fun removeCallbacks(task: Runnable) { handler.removeCallbacks(task) }
    override fun clear() { handler.removeCallbacksAndMessages(null) }
}

internal fun formatNavigationEta(observed: MapProgress?, nowElapsedMs: Long): String {
    val seconds = observed?.seconds ?: return "当前无法确认预计到达时间"
    val arrival = System.currentTimeMillis() - (nowElapsedMs - observed.observedAtMs) + seconds * 1_000L
    return "预计${java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(Date(arrival))}到达"
}
