package com.autovoice.app.navigation

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import com.autovoice.app.navigation.NavigationOperation.*
import com.autovoice.app.navigation.NavigationOutcome.*
import com.autovoice.voicebusiness.navigation.*

data class NavigationRuntimeUi(
    val sdkConfigured: Boolean = false,
    val embeddedEnabled: Boolean = false,
    val snapshot: NavigationRouteSnapshot = NavigationRouteSnapshot(),
    val message: String? = null,
    val showMap: Boolean = false,
    val freshProgress: MapProgress? = null,
)

internal class NavigationRuntime(
    private val main: NavigationDispatcher,
    private val hasLocation: () -> Boolean,
    private val createMap: ((NavigationMapEvent) -> Unit) -> AndroidNavigationMap?,
    private val key: String,
    private val position: () -> NavigationTarget?,
    private val refreshPosition: () -> Unit,
    private val publish: (NavigationRuntimeUi) -> Unit,
    captureOperationRecorder: () -> ((NavigationOperationSample) -> Unit)?,
) : AutoCloseable {
    constructor(
        context: Context,
        key: String,
        position: () -> NavigationTarget?,
        refreshPosition: () -> Unit,
        publish: (NavigationRuntimeUi) -> Unit,
        captureOperationRecorder: () -> ((NavigationOperationSample) -> Unit)?,
    ) : this(
        AndroidNavigationDispatcher(),
        { context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED },
        { listener -> createAmapNavigation(context, key, listener) },
        key, position, refreshPosition, publish, captureOperationRecorder,
    )

    private val session = NavigationRouteSession(main::elapsedMs)
    private val operations = NavigationOperationTracker(main::elapsedMs, captureOperationRecorder)
    private var sdk: AndroidNavigationMap? = null
    @Volatile private var sdkEnabled = false
    @Volatile private var closed = false
    private var mapVisible = false
    private var guidanceVolumePercent = 100
    @Volatile private var latest = NavigationRuntimeUi(sdkConfigured = key.isNotBlank())

    fun enableEmbedded() {
        if (closed || sdkEnabled || key.isBlank()) return
        val adapter = createMap(::onMapEvent)
        sdk = adapter
        sdkEnabled = adapter != null
        guidanceVolumePercent = 100
        update(if (sdkEnabled) "已启用高德内嵌导航" else "高德内嵌导航初始化失败，仍可使用高德地图")
    }

    fun handleTrip(trip: NavigationTrip): Boolean {
        if (!sdkEnabled || closed) return false
        onMain {
            submitPlan(MapPlanRequest(operations.begin(PLAN), trip, null, RoutePreference.DEFAULT), true)
        }
        return true
    }

    private fun submitPlan(request: MapPlanRequest, allowStart: Boolean) {
        val adapter = sdk
        if (session.snapshot.active != null || session.snapshot.starting != null) {
            operations.finish(request.id, REJECTED)
            update("当前导航仍在进行，无法另外规划路线")
            return
        }
        val freshOrigin = position()
        if (freshOrigin == null) {
            operations.finish(request.id, MISSING_LOCATION)
            refreshPosition()
            update("获取近期精确定位后才能规划路线，请稍后重试")
            return
        }
        val plan = request.copy(origin = freshOrigin)
        val previousPlan = session.snapshot.plan?.request?.id
        if (!session.beginPlan(plan, selectable = allowStart && adapter != null)) {
            operations.finish(plan.id, REJECTED)
            return
        }
        operations.finish(previousPlan, CANCELLED)
        update("正在查询路线")
        if (adapter != null) {
            val accepted = runCatching { adapter.plan(plan) }.getOrDefault(false)
            if (!accepted) onMapEvent(NavigationMapEvent.PlanFailed(plan.id))
            else main.postDelayed({ failPlan(plan.id, TIMEOUT) }, PLAN_TIMEOUT_MS)
            return
        }
        failPlan(plan.id, UNSUPPORTED)
    }

    fun prepareStart(planId: String) {
        val id = operations.begin(PLAN)
        val plan = session.snapshot.plan?.takeIf { it.request.id == planId && !it.selectable }
            ?: return operations.finish(id, REJECTED)
        if (sdk == null) return operations.finish(id, UNSUPPORTED)
        submitPlan(plan.request.copy(id = id), allowStart = true)
    }

    fun changePreference(planId: String, preference: RoutePreference) {
        val id = operations.begin(PLAN)
        val plan = session.snapshot.plan?.takeIf { it.request.id == planId }
            ?: return operations.finish(id, REJECTED)
        submitPlan(plan.request.copy(id = id, preference = preference), plan.selectable)
    }

    fun dismissPlan(planId: String) {
        if (!session.dismissPlan(planId)) return
        operations.finish(planId, CANCELLED)
        update()
    }

    fun start(planId: String, routeId: String) {
        val id = operations.begin(START)
        val adapter = sdk ?: return operations.finish(id, UNSUPPORTED)
        if (!hasLocation()) {
            operations.finish(id, MISSING_LOCATION)
            update("开始导航需要精确定位权限")
            return
        }
        val request = session.reserveStart(id, planId, routeId) ?: return operations.finish(id, REJECTED)
        if (!runCatching { adapter.start(request) }.getOrDefault(false)) {
            onMapEvent(NavigationMapEvent.StartFailed(request))
            return
        }
        update("等待高德确认开始导航")
        main.postDelayed({
            if (session.snapshot.starting == request) {
                operations.finish(id, TIMEOUT)
                update("高德尚未确认开始，导航状态未知")
            }
        }, PLAN_TIMEOUT_MS)
    }

    fun requestStop(): String {
        val operationId = operations.begin(STOP)
        val adapter = sdk ?: return finish(operationId, UNSUPPORTED, "请在高德地图内结束导航")
        val identity = session.reserveStop(operationId) ?: return finish(
            operationId, REJECTED,
            if (session.snapshot.stopping != null) "结束请求已发出，等待高德确认" else "当前没有可确认的导航",
        )
        if (!runCatching { adapter.stop(operationId, identity) }.getOrDefault(false)) {
            session.stopFailed(operationId, identity)
            return finish(operationId, FAILED, "未能提交结束请求")
        }
        // stopNavi has no trusted completion acknowledgement.
        operations.finish(operationId, ACCEPTED)
        // Retire the SDK instance so late callbacks cannot affect the next trip.
        return retireGuidance(adapter)
    }

    private fun retireGuidance(adapter: AndroidNavigationMap): String {
        val previous = session.snapshot
        if (!session.leaveTracking()) return "导航行程已变更"
        operations.finish(previous.starting?.tripId, CANCELLED)
        operations.finish(previous.search?.operationId, CANCELLED)
        mapVisible = false
        sdk = null
        sdkEnabled = false
        val released = runCatching { adapter.close() }.isSuccess
        if (released) enableEmbedded()
        val message = when {
            !released -> "未能确认导航结束，请检查导航状态"
            !sdkEnabled -> "已发送结束导航请求，下次出发前请重新启用内嵌导航"
            else -> "已发送结束导航请求"
        }
        update(message)
        return message
    }

    fun leaveTracking() {
        val previous = session.snapshot
        if (!session.leaveTracking()) return
        operations.finish(previous.starting?.tripId, UNKNOWN)
        operations.finish(previous.search?.operationId, UNKNOWN)
        mapVisible = false
        val old = sdk
        sdk = null
        sdkEnabled = false
        runCatching { old?.close() }
        update("已退出本地跟踪，导航结束状态未知。可重新启用内嵌导航或在高德地图中确认。")
    }

    fun report(message: String) { update(message) }

    fun search(category: MapAlongCategory): String {
        val id = operations.begin(SEARCH)
        val adapter = sdk ?: return finish(id, UNSUPPORTED, "当前无法搜索高德路线沿途地点")
        val previous = session.snapshot.search
        val identity = session.beginSearch(id) ?: return finish(id, REJECTED, "当前没有可查询的活动路线")
        operations.finish(previous?.operationId, CANCELLED)
        if (!runCatching { adapter.search(id, identity, category) }.getOrDefault(false)) {
            session.cancelSearch()
            update("暂时无法读取剩余路线")
            return finish(id, FAILED, "暂时无法读取剩余路线")
        }
        update("正在搜索沿途${category.label}")
        main.postDelayed({
            failSearch(id, identity, TIMEOUT)
        }, PLAN_TIMEOUT_MS)
        return "正在搜索沿途${category.label}"
    }

    fun cancelSearch(): String {
        val id = operations.begin(CANCEL_SEARCH)
        val search = session.snapshot.search
        if (!session.cancelSearch()) return finish(id, REJECTED, "当前没有沿途搜索")
        operations.finish(search?.operationId, CANCELLED)
        update()
        return finish(id, SUCCEEDED, "已放弃沿途搜索")
    }

    fun setMapVisible(visible: Boolean) {
        val id = operations.begin(MAP_VISIBILITY)
        if (visible && session.snapshot.active == null) return operations.finish(id, REJECTED)
        mapVisible = visible
        update()
        operations.finish(id, SUCCEEDED)
    }

    fun createMapView(context: Context): View? = runCatching { sdk?.createView(context) }.getOrNull()
    fun resumeMapView(view: View) { runCatching { sdk?.resumeView(view) } }
    fun pauseMapView(view: View) { runCatching { sdk?.pauseView(view) } }
    fun releaseMapView(view: View) { runCatching { sdk?.releaseView(view) } }

    fun mapAction(action: MapViewAction): String {
        val id = operations.begin(MAP_CONTROL)
        val unavailable = "当前无法调整地图，请打开应用内导航地图"
        val adapter = sdk ?: return finish(id, UNSUPPORTED, unavailable)
        return if (runCatching { adapter.applyView(action) }.getOrDefault(false)) {
            finish(id, ACCEPTED, "已发送地图操作")
        } else finish(id, FAILED, unavailable)
    }

    fun mute(muted: Boolean): String {
        val id = operations.begin(AUDIO_MUTE)
        val unavailable = "当前无法调整导航播报"
        val adapter = sdk ?: return finish(id, UNSUPPORTED, unavailable)
        return if (runCatching { adapter.setGuidanceMuted(muted) }.getOrDefault(false)) {
            finish(id, SUCCEEDED, if (muted) "已静音导航播报" else "已恢复导航播报")
        } else finish(id, FAILED, unavailable)
    }

    fun volume(percent: Int): String {
        val id = operations.begin(AUDIO_VOLUME)
        if (percent !in 0..100) return finish(id, REJECTED, "导航音量请输入0到100")
        val unavailable = "当前无法调整导航播报音量"
        val adapter = sdk ?: return finish(id, UNSUPPORTED, unavailable)
        return if (runCatching { adapter.setGuidanceVolume(percent / 100f) }.getOrDefault(false)) {
            guidanceVolumePercent = percent
            finish(id, SUCCEEDED, "导航播报音量已设为百分之$percent")
        } else finish(id, FAILED, unavailable)
    }

    fun recover(): String {
        val id = operations.begin(PLAN)
        val trip = session.snapshot.lastTrip
            ?: return finish(id, REJECTED, "当前没有可重新规划的应用内行程")
        if (session.snapshot.active != null || session.snapshot.starting != null) {
            return finish(id, REJECTED, "当前导航状态尚未结束")
        }
        submitPlan(MapPlanRequest(id, trip, position(), RoutePreference.DEFAULT), allowStart = true)
        return "正在按原目的地重新规划，请选择路线后开始"
    }

    private fun finish(id: String, outcome: NavigationOutcome, message: String): String {
        operations.finish(id, outcome)
        return message
    }

    fun stopFromVoice(): String {
        val state = latest
        val target = state.snapshot
        if (target.active == null && target.plan == null) return AmapExitService.requestStop()
        if (target.stopping != null) return "已发送结束导航请求"
        fun stopCurrent(): String {
            val current = session.snapshot
            val adapter = sdk ?: return "当前没有正在进行的导航"
            if (target.active != null && current.active?.identity == target.active?.identity) return requestStop()
            if (target.starting != null && current.active?.identity?.tripId == target.starting?.tripId) return requestStop()
            val planId = target.plan?.request?.id ?: return "导航行程已变更"
            if (current.plan?.request?.id != planId) return "导航行程已变更"
            if (current.starting != null) return retireGuidance(adapter)
            dismissPlan(planId)
            return "已取消路线规划"
        }
        if (main.isMainThread()) return stopCurrent()
        onMain { update(stopCurrent()) }
        return "正在请求结束导航"
    }

    private fun failPlan(id: String, outcome: NavigationOutcome) {
        if (!session.planFailed(id)) return
        operations.finish(id, outcome)
        update(if (outcome == NO_RESULTS) "高德未返回可用路线，请调整地点或偏好" else "暂未取得高德路线，请稍后重试")
    }

    private fun failSearch(id: String, identity: MapTripIdentity, outcome: NavigationOutcome) {
        val search = session.snapshot.search
        if (search?.operationId != id || search.identity != identity || search.results != null) return
        session.cancelSearch()
        operations.finish(id, outcome)
        update("暂未取得沿途地点")
    }

    private fun onMapEvent(event: NavigationMapEvent) = onMain {
        when (event) {
            is NavigationMapEvent.Routes -> {
                if (event.values.isEmpty()) {
                    failPlan(event.operationId, NO_RESULTS)
                } else if (session.routes(event.operationId, event.values)) {
                    operations.finish(event.operationId, SUCCEEDED)
                    update()
                    val plan = session.snapshot.plan
                    // Preserve explicit route choice for trips with waypoints.
                    if (plan?.selectable == true && plan.request.trip.waypoints.isEmpty()) {
                        start(event.operationId, event.values.first().id)
                    }
                }
            }
            is NavigationMapEvent.PlanFailed -> failPlan(event.operationId, FAILED)
            is NavigationMapEvent.Started -> if (session.started(event.request)) {
                operations.finish(event.request.tripId, SUCCEEDED)
                mapVisible = true
                update("已收到高德开始导航的确认")
            }
            is NavigationMapEvent.StartFailed -> if (session.startFailed(event.request)) {
                operations.finish(event.request.tripId, FAILED)
                update("高德未接受开始请求，请重试")
            }
            is NavigationMapEvent.Progress -> if (session.progress(event.value)) {
                update(keepMessage = true)
                main.removeCallbacks(expireProgress)
                main.postDelayed(expireProgress, 30_001)
            }
            is NavigationMapEvent.RouteChanged -> {
                val search = session.snapshot.search
                if (session.changeRoute(event.previous, event.pathId)) {
                    operations.finish(search?.operationId, CANCELLED)
                    update("高德已更新当前路线")
                }
            }
            is NavigationMapEvent.Arrived -> {
                val search = session.snapshot.search
                if (session.arrived(event.identity)) {
                    operations.finish(search?.operationId, CANCELLED)
                    mapVisible = false
                    update("高德报告已到达目的地")
                }
            }
            is NavigationMapEvent.SearchResults -> {
                val values = event.values
                if (values == null) {
                    failSearch(event.operationId, event.identity, FAILED)
                } else if (session.searchResults(event.operationId, event.identity, values)) {
                    operations.finish(event.operationId, if (values.isEmpty()) NO_RESULTS else SUCCEEDED)
                    update(if (values.isEmpty()) "这段剩余路线没有返回符合类别的地点" else null)
                }
            }
        }
    }

    private val expireProgress = Runnable { update(keepMessage = true) }

    private fun update(message: String? = null, keepMessage: Boolean = false) {
        if (closed) return
        val state = NavigationRuntimeUi(
            sdkConfigured = key.isNotBlank(), embeddedEnabled = sdkEnabled, snapshot = session.snapshot,
            message = if (keepMessage) latest.message else message, showMap = mapVisible,
            freshProgress = session.freshProgress(),
        )
        latest = state
        publish(state)
    }

    private fun onMain(onClosed: () -> Unit = {}, action: () -> Unit) {
        val run = Runnable { if (closed) onClosed() else action() }
        if (main.isMainThread()) run.run()
        else main.post(run)
    }

    override fun close() {
        closed = true
        operations.finishPending(UNKNOWN)
        main.clear()
        session.close()
        runCatching { sdk?.close() }
        sdk = null
        sdkEnabled = false
    }

    companion object {
        private const val PLAN_TIMEOUT_MS = 12_000L
        fun distance(meters: Int) = if (meters < 1_000) "${meters}米" else
            "${String.format(java.util.Locale.ROOT, "%.1f", meters / 1000.0)}公里"
        fun duration(seconds: Int) = if (seconds < 60) "${seconds}秒" else "约${(seconds + 59) / 60}分钟"
    }
}

internal interface NavigationDispatcher {
    fun elapsedMs(): Long
    fun isMainThread(): Boolean
    fun post(task: Runnable)
    fun postDelayed(task: Runnable, delayMs: Long)
    fun removeCallbacks(task: Runnable)
    fun clear()
}

private class AndroidNavigationDispatcher : NavigationDispatcher {
    private val handler = Handler(Looper.getMainLooper())
    override fun elapsedMs() = SystemClock.elapsedRealtime()
    override fun isMainThread() = Looper.myLooper() == handler.looper
    override fun post(task: Runnable) { handler.post(task) }
    override fun postDelayed(task: Runnable, delayMs: Long) { handler.postDelayed(task, delayMs) }
    override fun removeCallbacks(task: Runnable) { handler.removeCallbacks(task) }
    override fun clear() { handler.removeCallbacksAndMessages(null) }
}
