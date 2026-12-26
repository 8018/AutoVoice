package com.autovoice.business.navigation

sealed interface NavigationVoiceCommand {
    data object Changed : NavigationVoiceCommand
    data object Distance : NavigationVoiceCommand
    data object Duration : NavigationVoiceCommand
    data object Eta : NavigationVoiceCommand
    data object Stop : NavigationVoiceCommand
    data class Resume(val stillActive: Boolean) : NavigationVoiceCommand
    data class Cancel(val search: MapSearch?) : NavigationVoiceCommand
    data class Search(val category: MapAlongCategory) : NavigationVoiceCommand
}

sealed interface PresentationVoiceCommand : NavigationVoiceCommand {
    data class Mute(val muted: Boolean) : PresentationVoiceCommand
    data class Volume(val percent: Int) : PresentationVoiceCommand {
        companion object { val range = 0..100 }
    }
    data class AdjustVolume(val delta: Int) : PresentationVoiceCommand {
        fun applyTo(current: Int) = (current + delta).coerceIn(Volume.range)
    }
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

fun acceptsNavigationControl(snapshot: NavigationRouteSnapshot, identity: MapTripIdentity): Boolean =
    snapshot.active?.identity == identity && snapshot.stopping == null

private fun MapAlongCategory.voiceCommands(): List<String> =
    (listOf(label) + if (this == MapAlongCategory.TOILET) listOf("厕所", "卫生间") else emptyList())
        .flatMap { name -> listOf("沿途找$name", "沿途找个$name", "找个沿途$name", "找沿途$name", "搜沿途$name") }

fun NavigationRouteSnapshot.tripKey(): String? {
    val identity = active?.identity ?: starting?.let { MapTripIdentity(it.tripId, 1, it.pathId) }
    return identity?.let { "${it.tripId}:${it.revision}:${it.pathId}" }
}

fun NavigationRouteSnapshot.voiceCommand(
    expectedTrip: String?, text: String, closed: Boolean, elapsedMs: Long,
): NavigationVoiceCommand? {
    val normalized = text.filterNot(Char::isWhitespace).trim { it in "。！？!?.，," }
    val command = parsePresentationVoiceCommand(normalized) ?: when (normalized) {
        "剩余里程", "还剩多少公里", "还要走多远", "导航还剩多远", "还剩多远" -> NavigationVoiceCommand.Distance
        "剩余时间", "还要多久", "还有多久", "还要多久到", "导航还剩多久" -> NavigationVoiceCommand.Duration
        "几点到", "预计几点到", "预计到达时间", "什么时候到" -> NavigationVoiceCommand.Eta
        "确认结束导航" -> NavigationVoiceCommand.Stop
        "继续导航", "恢复导航", "继续刚才的导航", "按原目的地重新规划" -> NavigationVoiceCommand.Resume(expectedTrip != null)
        "取消沿途搜索", "放弃沿途搜索" -> NavigationVoiceCommand.Cancel(currentSearch(elapsedMs))
        else -> MapAlongCategory.entries.firstOrNull { normalized in it.voiceCommands() }
            ?.let(NavigationVoiceCommand::Search) ?: return null
    }
    return if (closed || expectedTrip != tripKey()) NavigationVoiceCommand.Changed else command
}
