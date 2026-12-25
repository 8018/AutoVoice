package com.autovoice.app.navigation

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.autovoice.voicebusiness.navigation.MapAlongCategory
import com.autovoice.voicebusiness.navigation.MapProgress
import com.autovoice.voicebusiness.navigation.MapTripIdentity
import com.autovoice.voicebusiness.navigation.MapViewAction
import com.autovoice.voicebusiness.navigation.NavigationActionResult
import com.autovoice.voicebusiness.navigation.NavigationRouteSnapshot
import com.autovoice.voicebusiness.navigation.NavigationTrip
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

internal sealed interface PresentationVoiceCommand {
    data class Mute(val muted: Boolean) : PresentationVoiceCommand
    data class Volume(val percent: Int) : PresentationVoiceCommand
    data class AdjustVolume(val delta: Int) : PresentationVoiceCommand
    data class View(val action: MapViewAction) : PresentationVoiceCommand
    data object ClearHistory : PresentationVoiceCommand
}

private val navigationVolumePattern = Regex("导航音量(?:调到|设为|调成|到)?(?:百分之)?([0-9]{1,3})%?")

internal fun parsePresentationVoiceCommand(text: String): PresentationVoiceCommand? = when (text) {
    "导航静音", "关闭导航播报", "导航别说话" -> PresentationVoiceCommand.Mute(true)
    "恢复导航播报", "打开导航播报", "恢复导航语音", "导航取消静音" -> PresentationVoiceCommand.Mute(false)
    "导航声音小一点", "导航音量小一点" -> PresentationVoiceCommand.AdjustVolume(-10)
    "导航声音大一点", "导航音量大一点" -> PresentationVoiceCommand.AdjustVolume(10)
    "放大地图" -> PresentationVoiceCommand.View(MapViewAction.ZOOM_IN)
    "缩小地图" -> PresentationVoiceCommand.View(MapViewAction.ZOOM_OUT)
    "查看全程", "全程总览", "看看全程" -> PresentationVoiceCommand.View(MapViewAction.OVERVIEW)
    "切换路况图" -> PresentationVoiceCommand.View(MapViewAction.TRAFFIC)
    "显示路况", "显示路况图", "打开路况" -> PresentationVoiceCommand.View(MapViewAction.TRAFFIC_ON)
    "关闭路况", "关闭路况图", "关掉路况" -> PresentationVoiceCommand.View(MapViewAction.TRAFFIC_OFF)
    "切换卫星图" -> PresentationVoiceCommand.View(MapViewAction.SATELLITE)
    "显示卫星图", "打开卫星图" -> PresentationVoiceCommand.View(MapViewAction.SATELLITE_ON)
    "关闭卫星图", "关掉卫星图", "显示普通地图" -> PresentationVoiceCommand.View(MapViewAction.SATELLITE_OFF)
    "清除导航记录", "清除搜索记录", "清除导航搜索记录", "删除导航搜索记录" ->
        PresentationVoiceCommand.ClearHistory
    else -> navigationVolumePattern.matchEntire(text)?.groupValues?.get(1)?.toIntOrNull()
        ?.let { PresentationVoiceCommand.Volume(it) }
}

internal fun acceptsNavigationControl(snapshot: NavigationRouteSnapshot, identity: MapTripIdentity): Boolean =
    snapshot.active?.identity == identity && snapshot.stopping == null

internal val NAVIGATION_VOICE_COMMANDS: Set<String> = setOf(
    "剩余里程", "还剩多少公里", "还要走多远", "导航还剩多远", "还剩多远",
    "剩余时间", "还要多久", "还有多久", "还要多久到", "导航还剩多久",
    "几点到", "预计几点到", "预计到达时间", "什么时候到",
    "确认结束导航", "继续导航", "恢复导航", "继续刚才的导航", "按原目的地重新规划",
    "取消沿途搜索", "放弃沿途搜索",
)

internal fun MapAlongCategory.voiceCommands(): List<String> =
    (listOf(label) + if (this == MapAlongCategory.TOILET) listOf("厕所", "卫生间") else emptyList())
        .flatMap { name -> listOf("沿途找$name", "沿途找个$name", "找个沿途$name", "找沿途$name", "搜沿途$name") }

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
