package com.autovoice.app.navigation

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.autovoice.business.navigation.*
import java.util.Date

data class NavigationRuntimeUi(
    val sdkConfigured: Boolean = false,
    val embeddedEnabled: Boolean = false,
    val snapshot: NavigationRouteSnapshot = NavigationRouteSnapshot(),
    val message: String? = null,
    val showMap: Boolean = false,
    val freshProgress: MapProgress? = null,
    val lastStart: NavigationActionResult? = null,
    // Last requested route only. External maps do not report actual guidance or progress.
    val externalKey: String? = null,
    val externalTrip: NavigationTrip? = null,
)

internal interface NavigationDispatcher {
    fun elapsedMs(): Long
    fun isMainThread(): Boolean
    fun post(task: Runnable)
    fun postDelayed(task: Runnable, delayMs: Long)
    fun removeCallbacks(task: Runnable)
    fun clear()
}

internal class AndroidNavigationDispatcher : NavigationDispatcher {
    private val handler = Handler(Looper.getMainLooper())
    override fun elapsedMs() = SystemClock.elapsedRealtime()
    override fun isMainThread() = Looper.myLooper() == handler.looper
    override fun post(task: Runnable) { handler.post(task) }
    override fun postDelayed(task: Runnable, delayMs: Long) { handler.postDelayed(task, delayMs) }
    override fun removeCallbacks(task: Runnable) { handler.removeCallbacks(task) }
    override fun clear() { handler.removeCallbacksAndMessages(null) }
}

internal fun formatNavigationDistance(meters: Int): String = if (meters < 1_000) {
    "${meters}米"
} else {
    "${String.format(java.util.Locale.ROOT, "%.1f", meters / 1000.0)}公里"
}

internal fun formatNavigationDuration(seconds: Int): String =
    if (seconds < 60) "${seconds}秒" else "约${(seconds + 59) / 60}分钟"

internal fun formatNavigationEta(observed: MapProgress?, nowElapsedMs: Long): String {
    val seconds = observed?.seconds ?: return "当前无法确认预计到达时间"
    val arrival = System.currentTimeMillis() - (nowElapsedMs - observed.observedAtMs) + seconds * 1_000L
    return "预计${java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(Date(arrival))}到达"
}

internal fun formatRouteSummary(route: com.autovoice.business.navigation.MapRoute): String {
    val time = route.seconds?.let(::formatNavigationDuration) ?: "时间未知"
    val length = route.meters?.let(::formatNavigationDistance) ?: "距离未知"
    val toll = route.tollYuan?.let { "收费约${it.toBigDecimal().stripTrailingZeros().toPlainString()}元" } ?: "收费未知"
    return "$time · $length · $toll"
}

internal fun NavigationRuntimeUi.liveProgress(nowElapsedMs: Long): MapProgress? =
    freshProgress?.takeIf { it.isFresh(nowElapsedMs) }

internal fun dispatchNavigationVoiceCommand(
    expectedTrip: String?,
    text: String,
    closed: Boolean,
    state: NavigationRuntimeUi,
    elapsedMs: () -> Long,
    currentGuidanceVolume: () -> Int,
    recordUnavailable: (NavigationOperation, NavigationOutcome, String) -> String,
    control: (NavigationRuntimeUi, NavigationOperation, String, () -> String) -> String,
    enqueue: (NavigationOperation, () -> Boolean, () -> String) -> String,
    isActiveSearch: (MapSearch) -> Boolean,
    requestStop: (NavigationRouteSnapshot) -> String,
    cancelSearch: () -> String,
    search: (MapAlongCategory) -> String,
    mute: (Boolean) -> String,
    volume: (Int) -> String,
    mapAction: (MapViewAction) -> String,
): String? {
    val now = elapsedMs()
    return when (val command = state.snapshot.voiceCommand(expectedTrip, text, closed, now)) {
        null -> null
        NavigationVoiceCommand.Changed -> "导航行程已变更"
        is PresentationVoiceCommand.Mute ->
            control(state, NavigationOperation.AUDIO_MUTE, "当前无法调整导航播报") { mute(command.muted) }
        is PresentationVoiceCommand.Volume ->
            control(state, NavigationOperation.AUDIO_VOLUME, "当前无法调整导航播报音量") { volume(command.percent) }
        is PresentationVoiceCommand.AdjustVolume ->
            control(state, NavigationOperation.AUDIO_VOLUME, "当前无法调整导航播报音量") {
                volume(command.applyTo(currentGuidanceVolume()))
            }
        is PresentationVoiceCommand.View ->
            control(state, NavigationOperation.MAP_CONTROL, "当前无法调整地图") { mapAction(command.action) }
        PresentationVoiceCommand.ClearHistory ->
            "AutoVoice没有保存导航搜索历史。如需清除高德地图的记录，请在高德地图内操作。"
        NavigationVoiceCommand.Distance ->
            state.liveProgress(now)?.meters?.let { "剩余${formatNavigationDistance(it)}" } ?: "当前无法确认导航剩余里程"
        NavigationVoiceCommand.Duration ->
            state.liveProgress(now)?.seconds?.let { "预计还要${formatNavigationDuration(it)}" } ?: "当前无法确认导航剩余时间"
        NavigationVoiceCommand.Eta -> formatNavigationEta(state.liveProgress(now), now)
        NavigationVoiceCommand.Stop ->
            control(state, NavigationOperation.STOP, "当前没有可结束的应用内导航") { requestStop(state.snapshot) }
        is NavigationVoiceCommand.Resume -> if (command.stillActive) "当前行程状态尚未结束" else "请重新确认行程"
        is NavigationVoiceCommand.Cancel -> {
            val activeSearch = command.search
                ?: return recordUnavailable(NavigationOperation.CANCEL_SEARCH, NavigationOutcome.REJECTED, "当前没有沿途搜索")
            enqueue(NavigationOperation.CANCEL_SEARCH, { isActiveSearch(activeSearch) }, cancelSearch)
        }
        is NavigationVoiceCommand.Search ->
            control(state, NavigationOperation.SEARCH, "当前无法搜索高德路线沿途地点") { search(command.category) }
    }
}

internal fun executeMapAction(
    adapter: AndroidNavigationMap?,
    action: MapViewAction,
    operations: NavigationOperationTracker,
): String {
    val id = operations.begin(NavigationOperation.MAP_CONTROL)
    val unavailable = "当前无法调整地图，请打开应用内导航地图"
    if (adapter == null) {
        operations.finish(id, NavigationOutcome.UNSUPPORTED)
        return unavailable
    }
    val ok = runCatching { adapter.applyView(action) }.getOrDefault(false)
    operations.finish(id, if (ok) NavigationOutcome.ACCEPTED else NavigationOutcome.FAILED)
    return if (ok) "已发送地图操作" else unavailable
}

internal fun executeGuidanceMute(
    adapter: AndroidNavigationMap?,
    muted: Boolean,
    operations: NavigationOperationTracker,
): String {
    val id = operations.begin(NavigationOperation.AUDIO_MUTE)
    val unavailable = "当前无法调整导航播报"
    if (adapter == null) {
        operations.finish(id, NavigationOutcome.UNSUPPORTED)
        return unavailable
    }
    val ok = runCatching { adapter.setGuidanceMuted(muted) }.getOrDefault(false)
    operations.finish(id, if (ok) NavigationOutcome.SUCCEEDED else NavigationOutcome.FAILED)
    return if (ok) (if (muted) "已静音导航播报" else "已恢复导航播报") else unavailable
}

internal fun executeGuidanceVolume(
    adapter: AndroidNavigationMap?,
    percent: Int,
    operations: NavigationOperationTracker,
    onApplied: (Int) -> Unit,
): String {
    val id = operations.begin(NavigationOperation.AUDIO_VOLUME)
    if (percent !in PresentationVoiceCommand.Volume.range) {
        operations.finish(id, NavigationOutcome.REJECTED)
        return "导航音量请输入0到100"
    }
    val unavailable = "当前无法调整导航播报音量"
    if (adapter == null) {
        operations.finish(id, NavigationOutcome.UNSUPPORTED)
        return unavailable
    }
    val ok = runCatching { adapter.setGuidanceVolume(percent / 100f) }.getOrDefault(false)
    if (ok) onApplied(percent)
    operations.finish(id, if (ok) NavigationOutcome.SUCCEEDED else NavigationOutcome.FAILED)
    return if (ok) "导航播报音量已设为百分之$percent" else unavailable
}
