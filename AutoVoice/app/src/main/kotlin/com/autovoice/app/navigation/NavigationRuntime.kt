package com.autovoice.app.navigation

import kotlinx.coroutines.*
import com.autovoice.gatewayclient.NavigationRoutePreviewTimeout
import java.util.Date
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
    val lastStart: NavigationActionResult? = null,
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
    private val journal: MapStartJournal? = null,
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
        key, position, refreshPosition, publish, captureOperationRecorder, AndroidMapStartJournal(context),
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var previewJob: Job? = null
    @Volatile var previewRoutes: (suspend (MapPlanRequest) -> List<MapRoute>)? = null
    private val session = NavigationRouteSession(main::elapsedMs)
    internal val operations = NavigationOperationTracker(main::elapsedMs, captureOperationRecorder)
    private var sdk: AndroidNavigationMap? = null
    @Volatile private var sdkEnabled = false
    @Volatile private var closed = false
    private var mapVisible = false
    private var guidanceVolumePercent = 100
    @Volatile private var latest = NavigationRuntimeUi(sdkConfigured = key.isNotBlank())
    @Volatile private var unifiedOpener: ((String) -> Boolean)? = null
    @Volatile private var pending: PendingMapStart? = null
    private var lastStart: NavigationActionResult? = null
    @Volatile private var recoveryBlocked = false
    private var sdkPlan: Pair<String, (List<MapRoute>?) -> Unit>? = null
    private val unified: Boolean get() = unifiedOpener != null
    val embeddedAvailable: Boolean get() = sdkEnabled && !closed

    fun enableUnifiedNavigation(opener: (String) -> Boolean) {
        if (closed || unified) return
        unifiedOpener = opener
        try {
            val saved = journal?.read() ?: return
            operations.claimLaunch(saved.operationId)
            pending = saved
            session.restoreStart(saved.start)
            lastStart = NavigationActionResult(saved.operationId, NavigationActionStatus.UNKNOWN, UNKNOWN_START)
            update(UNKNOWN_START)
            reconcile()
        } catch (_: Exception) {
            recoveryBlocked = true
            update(UNKNOWN_START)
        }
    }

    fun convertGps(point: NavigationTarget): NavigationTarget? {
        if (!embeddedAvailable || !main.isMainThread() || point.coordinateSystem != NavigationCoordinateSystem.WGS84) return null
        return runCatching { sdk?.convertGps(point) }.getOrNull()?.takeIf {
            it.name == point.name && it.coordinateSystem == NavigationCoordinateSystem.GCJ02
        }
    }

    fun enableEmbedded() {
        if (closed || sdkEnabled || key.isBlank()) return
        val adapter = createMap(::onMapEvent)
        sdk = adapter
        sdkEnabled = adapter != null
        guidanceVolumePercent = 100
        update(if (sdkEnabled) "已启用高德内嵌导航" else "高德内嵌导航初始化失败，仍可使用高德地图")
        reconcile()
    }

    fun handleTrip(trip: NavigationTrip): Boolean =
        handleTrip(trip, "", false, null)?.accepted == true

    /** Returning null leaves normal navigation on the established URI handoff path. */
    fun handleTrip(
        trip: NavigationTrip,
        operationId: String,
        gps: Boolean,
        preview: RoutePreference?,
    ): NavigationActionResult? {
        if (unified) return rejected(operationId)
        if (closed || (preview == null && !sdkEnabled)) return null
        val request = MapPlanRequest(operations.begin(PLAN), trip, null, preview ?: RoutePreference.DEFAULT, gps)
        onMain(onClosed = { operations.finish(request.id, UNKNOWN) }) {
            submitPlan(request, allowStart = preview == null, autoStart = preview == null && trip.waypoints.isEmpty())
        }
        return NavigationActionResult(operationId, NavigationActionStatus.PENDING, "正在查询路线")
    }

    fun previewTrip(trip: NavigationTrip, gps: Boolean = false) {
        handleTrip(trip, "", gps, RoutePreference.DEFAULT)
    }

    private var autoStartPlanId: String? = null

    /** Only the bound SDK receives this request. The owner decides what to do with its routes. */
    fun planTrip(request: MapPlanRequest, complete: (List<MapRoute>?) -> Unit) {
        onMain(onClosed = { complete(null) }) {
            val adapter = sdk
            val origin = request.origin ?: position()
            if (!unified || adapter == null || recoveryBlocked || pending != null || !hasLocation() ||
                origin == null || request.id.isBlank() || request.destinationIsGps ||
                !session.beginPlan(request.copy(origin = origin))) {
                if (origin == null) refreshPosition()
                complete(null)
                return@onMain
            }
            val previous = sdkPlan
            sdkPlan = request.id to complete
            previous?.second?.invoke(null)
            if (sdkPlan?.first != request.id) return@onMain
            val plan = requireNotNull(session.snapshot.plan).request
            if (!runCatching { adapter.plan(plan) }.getOrDefault(false)) failPlan(request.id, FAILED)
            else main.postDelayed({ failPlan(request.id, TIMEOUT) }, PLAN_TIMEOUT_MS)
        }
    }

    private fun completeSdkPlan(id: String, routes: List<MapRoute>?) {
        val callback = sdkPlan?.takeIf { it.first == id }?.second ?: return
        sdkPlan = null
        callback(routes)
    }

    private fun submitPlan(request: MapPlanRequest, allowStart: Boolean, autoStart: Boolean = false) {
        if (unified) return operations.finish(request.id, REJECTED)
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
        previewJob?.cancel()
        autoStartPlanId = plan.id.takeIf { autoStart }
        operations.finish(previousPlan, CANCELLED)
        update("正在查询路线")
        if (adapter != null) {
            val accepted = runCatching { adapter.plan(plan) }.getOrDefault(false)
            if (!accepted) onMapEvent(NavigationMapEvent.PlanFailed(plan.id))
            else main.postDelayed({ failPlan(plan.id, TIMEOUT) }, PLAN_TIMEOUT_MS)
            return
        }
        val remote = previewRoutes
        if (remote == null) {
            operations.finish(plan.id, UNSUPPORTED)
            if (session.planFailed(plan.id)) update("路线预览需要连接在线服务")
            return
        }
        previewJob = scope.launch {
            try {
                onMapEvent(NavigationMapEvent.Routes(plan.id, remote(plan)))
            } catch (_: NavigationRoutePreviewTimeout) {
                onMain { failPlan(plan.id, TIMEOUT) }
            } catch (e: CancellationException) {
                operations.finish(plan.id, CANCELLED)
                throw e
            } catch (_: Exception) {
                onMapEvent(NavigationMapEvent.PlanFailed(plan.id))
            }
        }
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
        if (unified) return
        if (!session.dismissPlan(planId)) return
        previewJob?.cancel()
        operations.finish(planId, CANCELLED)
        update()
    }

    fun start(planId: String, routeId: String) {
        if (unified) return
        val id = operations.begin(START)
        val adapter = sdk ?: return operations.finish(id, UNSUPPORTED)
        if (!hasLocation()) {
            operations.finish(id, MISSING_LOCATION)
            update("开始导航需要精确定位权限")
            return
        }
        val request = session.reserveStart(id, planId, routeId) ?: return operations.finish(id, REJECTED)
        launchSdk(adapter, request)
    }

    private fun launchSdk(adapter: AndroidNavigationMap, request: MapStart) {
        val accepted = try {
            adapter.start(request)
        } catch (_: Exception) {
            if (unified) {
                operations.finish(request.tripId, UNKNOWN)
                markUnknown(request)
                return
            }
            false
        }
        if (session.snapshot.starting != request) return // A synchronous receipt wins.
        if (!accepted) {
            onMapEvent(NavigationMapEvent.StartFailed(request))
            return
        }
        update("等待高德确认开始导航")
        main.postDelayed({
            if (session.snapshot.starting == request) {
                operations.finish(request.tripId, TIMEOUT)
                if (unified) markUnknown(request) else update("高德尚未确认开始，导航状态未知")
            }
        }, PLAN_TIMEOUT_MS)
    }

    /** Invoked by NavigationEffects. SDK, URI and recovery share the same serialized map lane. */
    fun dispatchStart(
        operationId: String,
        trip: NavigationTrip,
        planId: String?,
        pathId: String?,
        stillValid: () -> Boolean,
    ): NavigationActionResult {
        if (closed || !unified || !operations.claimLaunch(operationId)) return rejected(operationId)
        val waiting = NavigationActionResult(operationId, NavigationActionStatus.PENDING, "正在确认启动请求")
        fun executeAuthorized(authorization: String): NavigationActionResult {
            if (pending != null || recoveryBlocked || session.snapshot.starting != null ||
                session.snapshot.active != null) return rejected(operationId, "请先确认当前导航状态")
            if (!runCatching(stillValid).getOrDefault(false)) return rejected(operationId)
            val adapter = sdk
            if (planId == null && pathId == null && adapter == null) {
                return handoff(operationId, trip, authorization)
            }
            if (adapter == null || planId == null || pathId == null || !hasLocation() ||
                session.snapshot.plan?.request?.trip != trip) return rejected(operationId)
            val id = operations.begin(START)
            val request = session.reserveStart(id, planId, pathId)
            if (request == null || !save(PendingMapStart(operationId, request))) {
                if (request != null) session.startFailed(request)
                operations.finish(id, REJECTED)
                return rejected(operationId)
            }
            lastStart = waiting
            operations.finish(authorization, SUCCEEDED)
            operations.submitted(id)
            launchSdk(adapter, request)
            return lastStart ?: waiting
        }
        fun execute(): NavigationActionResult {
            val authorization = operations.begin(TRIP_AUTHORIZATION)
            try {
                return executeAuthorized(authorization)
            } finally {
                // A submission consumes this observation first. A refused launch never enters the SDK/URI cohort.
                operations.finish(authorization, REJECTED)
            }
        }
        if (main.isMainThread()) return execute()
        onMain {
            val result = execute()
            if (!result.accepted && result.userFeedback != null) update(result.message)
        }
        return waiting
    }

    private fun rejected(id: String, reason: String = "行程已变更，请重新确认") =
        NavigationActionResult(id, NavigationActionStatus.FAILED, reason, NavigationActionError.INVALID_REQUEST)

    private fun handoff(operationId: String, trip: NavigationTrip, authorization: String): NavigationActionResult {
        val open = unifiedOpener ?: return rejected(operationId)
        val uri = NavigationExecutor.handoffUri(trip)
        operations.finish(authorization, SUCCEEDED)
        val id = operations.begin(URI_SUBMIT)
        val result = try {
            if (open(uri)) {
                operations.finish(id, HANDED_OFF)
                NavigationActionResult(operationId, NavigationActionStatus.HANDED_OFF, "已交给外部地图，请在地图中确认")
            } else {
                operations.finish(id, FAILED)
                NavigationActionResult(operationId, NavigationActionStatus.FAILED,
                    "无法打开外部地图", NavigationActionError.MAP_OPEN_FAILED)
            }
        } catch (_: Exception) {
            recoveryBlocked = true
            operations.finish(id, UNKNOWN)
            NavigationActionResult(operationId, NavigationActionStatus.UNKNOWN, UNKNOWN_START)
        }
        lastStart = result
        update(result.message)
        return result
    }

    private fun save(next: PendingMapStart?): Boolean {
        if (!runCatching { journal?.write(next) ?: true }.getOrDefault(false)) {
            recoveryBlocked = true
            update(UNKNOWN_START)
            return false
        }
        pending = next
        return true
    }

    private fun markUnknown(request: MapStart) {
        val record = pending?.takeIf { it.start == request && session.snapshot.starting == request } ?: return
        lastStart = NavigationActionResult(record.operationId, NavigationActionStatus.UNKNOWN, UNKNOWN_START)
        update(UNKNOWN_START)
        reconcile()
    }

    fun reconcile() {
        val record = pending ?: return
        val adapter = sdk ?: return
        val result = runCatching { adapter.reconcile(record.start) }.getOrDefault(MapObservation.Unknown)
        if (pending != record) return
        when (result) {
            MapObservation.Unknown -> Unit
            MapObservation.NotStarted -> {
                val active = session.snapshot.active
                if (active != null) onMapEvent(NavigationMapEvent.Arrived(active.identity))
                else onMapEvent(NavigationMapEvent.StartFailed(record.start))
            }
            is MapObservation.Active -> confirmStart(record.start, result.identity)
        }
    }

    private fun confirmStart(request: MapStart, identity: MapTripIdentity) {
        val record = pending?.takeIf { it.start == request } ?: return
        if (record.stopTarget != null && record.stopTarget != identity) return
        if (!session.started(request, identity)) return
        operations.finish(request.tripId, SUCCEEDED)
        lastStart = NavigationActionResult(record.operationId, NavigationActionStatus.STARTED, "已确认导航开始")
        mapVisible = true
        if (record.stopId == null) update(lastStart?.message)
        else if (record.stopTarget == null) sendStop(record)
        else {
            session.reserveStop(requireNotNull(record.stopId))
            update("已发送结束请求，请在地图中确认")
        }
    }

    /** A pending start and its first confirmed route share one stop subject. */
    fun activeTrip(): String? {
        val snapshot = latest.snapshot
        val identity = snapshot.active?.identity ?: snapshot.starting?.let { MapTripIdentity(it.tripId, 1, it.pathId) }
        return identity?.let { "${it.tripId}:${it.revision}:${it.pathId}" }
    }

    fun stopTrip(expected: String): String {
        if (closed || !unified || activeTrip() != expected) return "导航行程已变更"
        if (!main.isMainThread()) {
            onMain { stopTrip(expected) }
            return "正在确认导航状态"
        }
        val record = pending ?: return "当前没有可确认的导航"
        if (record.stopTarget != null) {
            reconcile()
            return "已发送结束请求，请在地图中确认"
        }
        val requested = if (record.stopId != null) record else record.copy(stopId = operations.begin(STOP))
        if (!save(requested)) return UNKNOWN_START
        if (session.snapshot.active != null) return sendStop(requested)
        update("正在确认导航状态")
        reconcile()
        return latest.message ?: "正在确认导航状态"
    }

    private fun sendStop(record: PendingMapStart): String {
        val stopId = requireNotNull(record.stopId)
        val adapter = sdk ?: return UNKNOWN_START
        val identity = session.reserveStop(stopId) ?: return "正在确认导航状态"
        // Persist the claim before crossing the port, even if the process dies during stop().
        if (!save(record.copy(stopTarget = identity))) return UNKNOWN_START
        val accepted = runCatching { adapter.stop(stopId, identity) }.getOrNull()
        operations.finish(stopId, when (accepted) {
            true -> ACCEPTED
            false -> FAILED
            null -> UNKNOWN
        })
        val message = if (accepted == true) "已发送结束请求，请在地图中确认" else "结束请求未确认，请在地图中手动结束"
        if (session.snapshot.active?.identity == identity) {
            update(message)
            reconcile()
        }
        return message
    }

    fun requestStop(): String {
        if (unified) return activeTrip()?.let(::stopTrip) ?: "请在地图内确认并结束导航"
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
        if (unified) return reconcile()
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
        if (unified) return "请重新确认行程"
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

    fun stopExternalFromVoice(): String {
        if (closed || recoveryBlocked || pending != null || activeTrip() != null) return "请在地图内确认并结束导航"
        return AmapExitService.requestStop()
    }

    fun stopFromVoice(): String {
        if (unified) return activeTrip()?.let(::stopTrip) ?: stopExternalFromVoice()
        val state = latest
        val target = state.snapshot
        if (target.active == null && target.plan == null) return AmapExitService.requestStop()
        if (target.stopping != null) return "已发送结束导航请求"
        fun stopCurrent(): String {
            val current = session.snapshot
            val adapter = sdk
            if (target.active != null && current.active?.identity == target.active?.identity) return requestStop()
            if (target.starting != null && current.active?.identity?.tripId == target.starting?.tripId) return requestStop()
            val planId = target.plan?.request?.id ?: return "导航行程已变更"
            if (current.plan?.request?.id != planId) return "导航行程已变更"
            if (current.starting != null) return retireGuidance(adapter ?: return "当前没有正在进行的导航")
            dismissPlan(planId)
            return "已取消路线规划"
        }
        if (main.isMainThread()) return stopCurrent()
        onMain { update(stopCurrent()) }
        return "正在请求结束导航"
    }

    private fun recordUnavailable(operation: NavigationOperation, outcome: NavigationOutcome, message: String): String =
        finish(operations.begin(operation), outcome, message)

    /** Voice input can arrive off-main. Read-only answers use a coherent immutable snapshot. */
    fun resolveVoiceCommand(text: String): (() -> String)? {
        val normalized = text.filterNot(Char::isWhitespace).trim { it in "。！？!?.，," }
        if (normalized in setOf("停止导航", "结束导航")) return null
        val routeIndex = ROUTE_ORDINAL.matchEntire(normalized)?.groupValues?.get(1)?.let { ordinal ->
            listOf("一", "二", "三", "四", "五").indexOf(ordinal).takeIf { it >= 0 }
                ?: ordinal.toIntOrNull()?.minus(1)
        }
        if (routeIndex != null) {
            val plan = latest.snapshot.plan ?: return { recordUnavailable(START, REJECTED, "当前没有可选择的路线列表") }
            if (!plan.selectable) return { recordUnavailable(START, UNSUPPORTED, "这是路线预览，高德地图会在出发时重新规划") }
            val route = plan.routes?.getOrNull(routeIndex)
                ?: return { recordUnavailable(START, REJECTED, "路线列表中没有这条路线") }
            return { onMain { start(plan.request.id, route.id) }; "" }
        }
        val current = latest
        val currentPlan = current.snapshot.plan
        when (val command = parseRouteVoiceCommand(normalized)) {
            is RouteVoiceCommand.Preference -> if (currentPlan != null) {
                val planId = currentPlan.request.id
                return {
                    onMain { changePreference(planId, command.value) }
                    "正在按${command.value.label}查询路线"
                }
            }
            RouteVoiceCommand.PrepareStart -> {
                val plan = currentPlan
                    ?: return { recordUnavailable(START, REJECTED, "当前没有路线预览，请先查询路线") }
                if (!current.embeddedEnabled) {
                    return { recordUnavailable(START, UNSUPPORTED, "当前只有高德路线预览，无法按预览路线启动。请重新发起目的地导航。") }
                }
                if (plan.selectable) return { recordUnavailable(START, REJECTED, "请选择一条路线后开始导航") }
                if (plan.routes == null) return { recordUnavailable(START, REJECTED, "路线还在查询，请稍后确认") }
                return {
                    onMain { prepareStart(plan.request.id) }
                    "已请求重新规划，请选择路线后开始导航"
                }
            }
            null -> Unit
        }
        val presentation = parsePresentationVoiceCommand(normalized)
        if (presentation != null) return { applyPresentationCommand(current, presentation) }
        if (normalized !in COMMANDS &&
            MapAlongCategory.entries.none { normalized in it.commands() }) return null
        return { voiceCommand(normalized, current).orEmpty() }
    }

    private fun voiceCommand(normalized: String, state: NavigationRuntimeUi): String? {
        return when (normalized) {
            "剩余里程", "还剩多少公里", "还要走多远", "导航还剩多远", "还剩多远" ->
                state.liveProgress()?.meters?.let { "剩余${distance(it)}" } ?: "当前无法确认导航剩余里程"
            "剩余时间", "还要多久", "还有多久", "还要多久到", "导航还剩多久" ->
                state.liveProgress()?.seconds?.let { "预计还要${duration(it)}" } ?: "当前无法确认导航剩余时间"
            "几点到", "预计几点到", "预计到达时间", "什么时候到" -> {
                val observed = state.liveProgress()
                val seconds = observed?.seconds
                if (seconds != null) {
                    val arrival = System.currentTimeMillis() - (main.elapsedMs() - observed.observedAtMs) + seconds * 1_000L
                    "预计${java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(Date(arrival))}到达"
                } else "当前无法确认预计到达时间"
            }
            "结束导航", "停止导航" -> control(state, STOP, "请在高德地图内结束导航", ::requestStop)
            "确认结束导航" -> control(state, STOP, "当前没有可结束的应用内导航", ::requestStop)
            "继续导航", "恢复导航", "继续刚才的导航" -> when {
                state.snapshot.active != null -> "当前行程状态尚未结束"
                state.snapshot.lastTrip != null -> "可以按原目的地重新规划，请说按原目的地重新规划"
                else -> "当前无法恢复行程，请重新指定目的地"
            }
            "按原目的地重新规划" -> {
                val trip = state.snapshot.lastTrip
                    ?: return recordUnavailable(PLAN, REJECTED, "没有可重新规划的行程")
                enqueue(PLAN, { session.snapshot.lastTrip === trip }, ::recover)
            }
            "取消沿途搜索", "放弃沿途搜索" -> {
                val search = state.snapshot.search
                    ?: return recordUnavailable(CANCEL_SEARCH, REJECTED, "当前没有沿途搜索")
                enqueue(CANCEL_SEARCH, {
                    session.snapshot.active?.identity == search.identity &&
                        session.snapshot.search?.operationId == search.operationId
                }, ::cancelSearch)
            }
            else -> {
                val category = MapAlongCategory.entries.firstOrNull {
                    normalized in it.commands()
                }
                if (category != null) control(state, SEARCH, "当前无法搜索高德路线沿途地点") { search(category) }
                else null
            }
        }
    }

    private fun applyPresentationCommand(state: NavigationRuntimeUi, command: PresentationVoiceCommand): String {
        return when (command) {
            is PresentationVoiceCommand.Mute -> control(state, AUDIO_MUTE, "当前无法调整导航播报") { mute(command.muted) }
            is PresentationVoiceCommand.Volume -> control(state, AUDIO_VOLUME, "当前无法调整导航播报音量") { volume(command.percent) }
            is PresentationVoiceCommand.AdjustVolume -> control(state, AUDIO_VOLUME, "当前无法调整导航播报音量") {
                volume((guidanceVolumePercent + command.delta).coerceIn(0, 100))
            }
            is PresentationVoiceCommand.View -> control(state, MAP_CONTROL, "当前无法调整地图") { mapAction(command.action) }
            PresentationVoiceCommand.ClearHistory ->
                "AutoVoice没有保存导航搜索历史。如需清除高德地图的记录，请在高德地图内操作。"
        }
    }

    private fun MapAlongCategory.commands() =
        (listOf(label) + if (this == MapAlongCategory.TOILET) listOf("厕所", "卫生间") else emptyList())
            .flatMap { name -> listOf("沿途找$name", "沿途找个$name", "找个沿途$name", "找沿途$name", "搜沿途$name") }

    private fun control(
        state: NavigationRuntimeUi,
        operation: NavigationOperation,
        unavailable: String,
        action: () -> String,
    ): String {
        val identity = state.snapshot.active?.identity
        if (!state.embeddedEnabled) return recordUnavailable(operation, UNSUPPORTED, unavailable)
        if (identity == null || !acceptsNavigationControl(state.snapshot, identity)) {
            return recordUnavailable(operation, REJECTED, unavailable)
        }
        return enqueue(operation, { acceptsNavigationControl(session.snapshot, identity) }, action)
    }

    private fun enqueue(operation: NavigationOperation, isCurrent: () -> Boolean, action: () -> String): String {
        fun execute(): String {
            if (!isCurrent()) return recordUnavailable(operation, REJECTED, "")
            return action().also { update(it) }
        }
        if (main.isMainThread()) {
            return if (closed) recordUnavailable(operation, UNKNOWN, "") else execute()
        }
        onMain(onClosed = { recordUnavailable(operation, UNKNOWN, "") }) { execute() }
        return "正在处理导航操作，请查看结果"
    }

    private fun failPlan(id: String, outcome: NavigationOutcome) {
        if (!session.planFailed(id)) return
        if (unified) return completeSdkPlan(id, null)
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

    private fun NavigationRuntimeUi.liveProgress(): MapProgress? =
        freshProgress?.takeIf { main.elapsedMs() - it.observedAtMs in 0..30_000 }

    private fun onMapEvent(event: NavigationMapEvent) = onMain {
        when (event) {
            is NavigationMapEvent.Routes -> {
                if (event.values.isEmpty()) {
                    failPlan(event.operationId, NO_RESULTS)
                } else if (session.routes(event.operationId, event.values)) {
                    if (unified) return@onMain completeSdkPlan(event.operationId, session.snapshot.plan?.routes)
                    operations.finish(event.operationId, SUCCEEDED)
                    update()
                    val plan = session.snapshot.plan
                    // Only a direct, single-stop request may start without an explicit route choice.
                    if (plan?.selectable == true && autoStartPlanId == event.operationId) {
                        start(event.operationId, event.values.first().id)
                    }
                }
            }
            is NavigationMapEvent.PlanFailed -> failPlan(event.operationId, FAILED)
            is NavigationMapEvent.Started -> {
                val request = event.request
                if (unified) confirmStart(request, MapTripIdentity(request.tripId, 1, request.pathId))
                else if (session.started(request)) {
                    operations.finish(request.tripId, SUCCEEDED)
                    mapVisible = true
                    update("已收到高德开始导航的确认")
                }
            }
            is NavigationMapEvent.StartFailed -> if (session.startFailed(event.request)) {
                operations.finish(event.request.tripId, FAILED)
                if (unified) {
                    val record = requireNotNull(pending)
                    operations.finish(record.stopId, CANCELLED)
                    save(null)
                    lastStart = NavigationActionResult(record.operationId, NavigationActionStatus.FAILED, "未启动导航")
                    update(lastStart?.message)
                } else update("高德未接受开始请求，请重试")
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
                    if (unified) save(null)
                    update(if (unified) "已确认行程结束" else "高德报告已到达目的地")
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
            sdkConfigured = key.isNotBlank(), embeddedEnabled = sdkEnabled,
            snapshot = if (unified) session.snapshot.copy(plan = null) else session.snapshot,
            lastStart = lastStart,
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
        scope.cancel()
        operations.finishPending(UNKNOWN)
        main.clear()
        session.close()
        runCatching {
            if (unified && pending != null) sdk?.detachForRecovery() else sdk?.close()
        }
        sdk = null
        sdkEnabled = false
    }

    companion object {
        private const val UNKNOWN_START = "导航状态未知，请到地图确认，暂不能再次启动"
        private const val PLAN_TIMEOUT_MS = 12_000L
        private val COMMANDS = setOf(
            "剩余里程", "还剩多少公里", "还要走多远", "导航还剩多远", "还剩多远",
            "剩余时间", "还要多久", "还有多久", "还要多久到", "导航还剩多久",
            "几点到", "预计几点到", "预计到达时间", "什么时候到",
            "结束导航", "停止导航", "确认结束导航", "继续导航", "恢复导航", "继续刚才的导航", "按原目的地重新规划",
            "取消沿途搜索", "放弃沿途搜索",
        )
        private val ROUTE_ORDINAL = Regex("(?:走|选|选择)第([一二三四五1-5])条(?:路线)?")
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

internal sealed interface RouteVoiceCommand {
    data class Preference(val value: RoutePreference) : RouteVoiceCommand
    data object PrepareStart : RouteVoiceCommand
}

/** Match complete commands so polite negatives do not trigger route changes or departure. */
internal fun parseRouteVoiceCommand(text: String): RouteVoiceCommand? = when (text) {
    "按此目的地开始", "按这个目的地开始" -> RouteVoiceCommand.PrepareStart
    "时间优先", "最快路线", "走最快的路线" -> RouteVoiceCommand.Preference(RoutePreference.FASTEST)
    "少收费" -> RouteVoiceCommand.Preference(RoutePreference.LESS_TOLLS)
    "少走高速", "不走高速" -> RouteVoiceCommand.Preference(RoutePreference.AVOID_HIGHWAYS)
    "高速优先" -> RouteVoiceCommand.Preference(RoutePreference.PREFER_HIGHWAYS)
    "躲避拥堵", "避开拥堵" -> RouteVoiceCommand.Preference(RoutePreference.AVOID_CONGESTION)
    else -> null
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
