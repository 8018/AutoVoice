package com.autovoice.app.navigation

import com.autovoice.navigation.TripEditPolicy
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
    // Last requested route only. External maps do not report actual guidance or progress.
    val externalKey: String? = null,
    val externalTrip: NavigationTrip? = null,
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

    private val session = NavigationRouteSession(main::elapsedMs)
    internal val operations = NavigationOperationTracker(main::elapsedMs, captureOperationRecorder)
    private var sdk: AndroidNavigationMap? = null
    @Volatile private var sdkEnabled = false
    @Volatile private var closed = false
    private var mapVisible = false
    private var guidanceVolumePercent = 100
    @Volatile private var latest = NavigationRuntimeUi(sdkConfigured = key.isNotBlank())
    @Volatile private var uriOpener: ((String) -> Boolean)? = null
    @Volatile private var pending: PendingMapStart? = null
    private var lastStart: NavigationActionResult? = null
    private data class ExternalRoute(
        val id: String, val revision: Long, val trip: NavigationTrip, val sentAt: Long,
    ) {
        val key = "$id:$revision:handoff"
    }
    private data class ExternalPreview(val route: ExternalRoute, val trip: NavigationTrip, val at: Long)
    @Volatile private var external: ExternalRoute? = null
    private var externalPreview: ExternalPreview? = null
    private var handingOff = false
    @Volatile private var recoveryBlocked = false
    private var sdkPlan: Pair<String, (List<MapRoute>?) -> Unit>? = null
    val embeddedAvailable: Boolean get() = sdkEnabled && !closed

    fun enableUnifiedNavigation(opener: (String) -> Boolean) {
        if (closed || uriOpener != null) return
        uriOpener = opener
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
        if (sdkEnabled) clearExternal()
        guidanceVolumePercent = 100
        update(if (sdkEnabled) "已启用高德内嵌导航" else "高德内嵌导航初始化失败，仍可使用高德地图")
        reconcile()
    }

    /** Only the bound SDK receives this request. The owner decides what to do with its routes. */
    fun planTrip(request: MapPlanRequest, complete: (List<MapRoute>?) -> Unit) {
        onMain(onClosed = { complete(null) }) {
            val adapter = sdk
            val origin = request.origin ?: position()
            if (uriOpener == null || adapter == null || recoveryBlocked || pending != null || !hasLocation() ||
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
            if (!runCatching { adapter.plan(plan) }.getOrDefault(false)) failPlan(request.id)
            else main.postDelayed({ failPlan(request.id) }, PLAN_TIMEOUT_MS)
        }
    }

    private fun completeSdkPlan(id: String, routes: List<MapRoute>?) {
        val callback = sdkPlan?.takeIf { it.first == id }?.second ?: return
        sdkPlan = null
        callback(routes)
    }

    /** A path ID can recur in later plans. Never look up an estimate by ordinal or path alone. */
    fun routeSummary(planId: String, pathId: String): String? {
        if (closed || !main.isMainThread()) return null
        val plan = session.snapshot.plan?.takeIf { it.request.id == planId } ?: return null
        val route = plan.routes?.singleOrNull { it.id == pathId } ?: return null
        val time = route.seconds?.let(::duration) ?: "时间未知"
        val length = route.meters?.let(::distance) ?: "距离未知"
        val toll = route.tollYuan?.let { "收费约${it.toBigDecimal().stripTrailingZeros().toPlainString()}元" } ?: "收费未知"
        return "$time · $length · $toll"
    }

    private fun launchSdk(adapter: AndroidNavigationMap, request: MapStart) {
        val accepted = try {
            adapter.start(request)
        } catch (_: Exception) {
            operations.finish(request.tripId, UNKNOWN)
            markUnknown(request)
            return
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
                markUnknown(request)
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
        if (closed || uriOpener == null || !operations.claimLaunch(operationId)) return rejected(operationId)
        val requested = trip.copy(waypoints = trip.waypoints.toList())
        val waiting = NavigationActionResult(operationId, NavigationActionStatus.PENDING, "正在确认启动请求")
        fun executeAuthorized(authorization: String): NavigationActionResult {
            if (pending != null || recoveryBlocked || session.snapshot.starting != null ||
                session.snapshot.active != null) return rejected(operationId, "请先确认当前导航状态")
            if (!runCatching(stillValid).getOrDefault(false)) return rejected(operationId)
            val adapter = sdk
            if (planId == null && pathId == null && adapter == null) {
                return handoff(operationId, requested, authorization)
            }
            if (adapter == null || planId == null || pathId == null || !hasLocation() ||
                session.snapshot.plan?.request?.trip != requested) return rejected(operationId)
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

    private fun handoff(
        operationId: String, trip: NavigationTrip, authorization: String, previous: ExternalRoute? = null,
    ): NavigationActionResult {
        val open = uriOpener ?: return rejected(operationId)
        if (handingOff || closed || sdkEnabled || recoveryBlocked || pending != null ||
            (previous != null && previous !== externalRoute())) return rejected(operationId)
        if (!NavigationHandoff.canHandoff(trip)) return rejected(operationId, "外部地图无法使用这些途经点，请重新选择")
        val uri = NavigationHandoff.handoffUri(trip)
        handingOff = true
        externalPreview = null
        operations.finish(authorization, SUCCEEDED)
        val id = operations.begin(URI_SUBMIT)
        val result = try {
            if (open(uri)) {
                if (!closed && !sdkEnabled) rememberExternal(trip, previous)
                operations.finish(id, HANDED_OFF)
                val route = externalRoute()
                val automatic = route != null && trip.waypoints.isNotEmpty() &&
                    AmapExitService.requestStart(trip.waypoints.map { it.name } + trip.destination.name,
                        restore = if (previous == null) null else ({ check(open(uri)) })) {
                        externalRoute() === route
                    }
                NavigationActionResult(operationId, NavigationActionStatus.HANDED_OFF,
                    when {
                        automatic -> "已交给高德，正在核对途经点并尝试开始导航"
                        trip.waypoints.isNotEmpty() && !AmapExitService.enabled.value ->
                            "已交给外部地图，高德导航辅助未连接，请手动开始导航"
                        else -> "已交给外部地图，请在地图中确认"
                    })
            } else {
                operations.finish(id, FAILED)
                NavigationActionResult(operationId, NavigationActionStatus.FAILED,
                    "无法打开外部地图", NavigationActionError.MAP_OPEN_FAILED)
            }
        } catch (_: Exception) {
            recoveryBlocked = true
            clearExternal()
            operations.finish(id, UNKNOWN)
            NavigationActionResult(operationId, NavigationActionStatus.UNKNOWN, UNKNOWN_START)
        } finally {
            handingOff = false
        }
        lastStart = result
        update(result.message)
        return result
    }

    private fun rememberExternal(trip: NavigationTrip, previous: ExternalRoute?) {
        val route = ExternalRoute(
            previous?.id ?: "external-${java.util.UUID.randomUUID()}",
            (previous?.revision ?: 0L) + 1, trip, main.elapsedMs(),
        )
        external = route
        val expected = route.key
        main.postDelayed({
            if (external?.key == expected) {
                clearExternal()
                update(keepMessage = true)
            }
        }, EXTERNAL_MEMORY_MS)
    }

    private fun externalRoute(): ExternalRoute? = external?.takeIf {
        !closed && !sdkEnabled && !recoveryBlocked && pending == null &&
            main.elapsedMs() - it.sentAt in 0L until EXTERNAL_MEMORY_MS
    }

    fun externalTripKey(): String? = externalRoute()?.key

    private fun clearExternal() {
        external = null
        externalPreview = null
    }

    fun forgetExternal(expected: String): String {
        if (!main.isMainThread() || handingOff || external?.key != expected) return "行程记录已变化"
        clearExternal()
        return "已清除行程记录，不影响高德导航".also { update(it) }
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
            is MapObservation.Active -> confirmStart(record.start, result.identity, result.recovered, result.outstanding)
        }
    }

    private fun confirmStart(
        request: MapStart, identity: MapTripIdentity, recovered: MapActiveTrip? = null, outstanding: MapEdit? = null,
    ) {
        val record = pending?.takeIf { it.start == request } ?: return
        if (record.stopTarget != null && record.stopTarget != identity) return
        if (outstanding != null && outstanding.previous.tripId != identity.tripId) return
        if (!session.started(request, identity, recovered)) return
        // Restore the receipt guard only. Never restore a preview, action or failure callback.
        submitting = outstanding?.let { Submission(it) {} }
        operations.finish(request.tripId, SUCCEEDED)
        lastStart = NavigationActionResult(record.operationId, NavigationActionStatus.STARTED, "已确认导航开始")
        mapVisible = true
        if (record.stopId == null) update(if (outstanding != null) UNKNOWN_EDIT else lastStart?.message)
        else if (record.stopTarget == null) sendStop(record)
        else {
            session.reserveStop(requireNotNull(record.stopId))
            update("已发送结束请求，请在地图中确认")
        }
    }

    /** A pending start and its first confirmed route share one stop subject. */
    fun activeTrip(): String? = latest.snapshot.tripKey()

    private fun NavigationRouteSnapshot.tripKey(): String? {
        val identity = active?.identity ?: starting?.let { MapTripIdentity(it.tripId, 1, it.pathId) }
        return identity?.let { "${it.tripId}:${it.revision}:${it.pathId}" }
    }

    private data class Preview(val edit: MapEdit, val done: (String?) -> Unit)
    private data class ConfirmedPreview(val edit: MapEdit, val confirmedAtMs: Long)
    private var preview: Preview? = null
    private var confirmedPreview: ConfirmedPreview? = null
    private class Submission(val edit: MapEdit, val onFailure: () -> Unit)
    @Volatile private var submitting: Submission? = null

    fun editableTrip(): NavigationTrip? {
        externalRoute()?.trip?.let { return it.copy(waypoints = it.waypoints.toList()) }
        val state = latest
        if (!embeddedAvailable || recoveryBlocked || submitting != null || state.snapshot.stopping != null ||
            state.liveProgress()?.remainingVerified != true) return null
        return state.snapshot.active?.trip?.let { it.copy(waypoints = it.waypoints.toList()) }
    }

    private fun invalidatePreview() {
        externalPreview = null
        confirmedPreview = null
        val old = preview
        preview = null
        old?.done?.invoke(null)
    }

    fun previewEdit(expected: String, trip: NavigationTrip, done: (String?) -> Unit) {
        val frozen = trip.copy(waypoints = trip.waypoints.toList())
        onMain(onClosed = { done(null) }) {
            invalidatePreview()
            val outside = externalRoute()
            if (outside != null) {
                // External AMap can only plan after handoff. Show the exact ordered
                // stops for approval without claiming a calculated route or ETA.
                if (handingOff || outside.key != expected || frozen.destination != outside.trip.destination ||
                    frozen == outside.trip || !NavigationHandoff.canHandoff(frozen)) {
                    done(null)
                } else {
                    externalPreview = ExternalPreview(outside, frozen, main.elapsedMs())
                    done("外部高德路线")
                }
                return@onMain
            }
            val active = session.snapshot.active
            val remaining = editableTrip()
            val origin = position()
            val adapter = sdk
            if (active == null || remaining == null || adapter == null || expected != activeTrip() ||
                frozen == remaining || frozen.waypoints.size > 4 || origin == null || !hasLocation() ||
                (frozen.waypoints + frozen.destination).any { it.coordinateSystem != NavigationCoordinateSystem.GCJ02 }) {
                done(null)
                return@onMain
            }
            val edit = MapEdit(active.identity, remaining, MapPlanRequest(
                java.util.UUID.randomUUID().toString(), frozen, origin, active.preference,
                requirements = active.requirements,
            ))
            val attempt = Preview(edit, done)
            preview = attempt
            // Handler timers pause during deep sleep. Check elapsed time at both authorization points.
            val requestedAtMs = main.elapsedMs()
            fun finish(route: MapRoute?) {
                if (preview !== attempt) return
                preview = null
                val now = main.elapsedMs()
                if (now - requestedAtMs !in 0L until PLAN_TIMEOUT_MS ||
                    route == null || route.id.isBlank() || !route.provenRequirements.containsAll(active.requirements) ||
                    expected != activeTrip() || editableTrip() != remaining) {
                    done(null)
                    return
                }
                val confirmed = ConfirmedPreview(edit, now)
                confirmedPreview = confirmed
                main.postDelayed({ if (confirmedPreview === confirmed) confirmedPreview = null }, EDIT_CONFIRMATION_MS)
                val time = route.seconds?.takeIf { it > 0 }?.let(::duration) ?: "时间未知"
                val length = route.meters?.takeIf { it > 0 }?.let(::distance) ?: "距离未知"
                done("$time · $length · ${active.preference.label}")
            }
            val accepted = runCatching {
                adapter.previewEdit(edit) { route -> onMain { finish(route) } }
            }.getOrDefault(false)
            if (!accepted) finish(null) else main.postDelayed({ finish(null) }, PLAN_TIMEOUT_MS)
        }
    }

    /** Bind the lookup to the exact map preview, even if a later preview has identical stops. */
    fun editVerification(expected: String, trip: NavigationTrip, ticket: InTripEditing.Ticket): (Boolean) -> String? {
        val embedded = confirmedPreview
        val outside = externalPreview
        return { verified ->
            val result = ticket.finish(verified) { failed ->
                if ((embedded == null && outside == null) ||
                    embedded !== confirmedPreview || outside !== externalPreview) {
                    failed()
                    "行程或预览已变更，请重新预览"
                } else {
                    commitEdit(expected, trip, failed)
                }
            }
            // A rejected verification must not leave a reusable map authorization.
            if (confirmedPreview === embedded) confirmedPreview = null
            if (externalPreview === outside) externalPreview = null
            result
        }
    }

    fun commitEdit(expected: String, trip: NavigationTrip, onFailure: () -> Unit = {}): String {
        val expired = "行程或预览已变更，请重新预览"
        if (!main.isMainThread()) return expired
        if (submitting != null) return "正在核对上次改线，请查看地图"
        externalPreview?.let { confirmation ->
            externalPreview = null
            val valid = TripEditPolicy.previewValid(
                confirmation.at, main.elapsedMs(), EDIT_CONFIRMATION_MS,
                sameRoute = confirmation.route === externalRoute() && confirmation.route.key == expected,
                sameTrip = confirmation.trip == trip,
            )
            if (!valid) return expired.also { onFailure() }
            // Consume the preview before crossing the URI boundary. Never stop first
            // and never mutate SDK state based on the external activity's acceptance.
            val authorization = operations.begin(TRIP_AUTHORIZATION)
            val result = try {
                handoff(authorization, confirmation.trip, authorization, confirmation.route)
            } finally {
                operations.finish(authorization, REJECTED)
            }
            if (result.status == NavigationActionStatus.FAILED) onFailure()
            return result.message
        }
        val confirmed = confirmedPreview ?: return expired
        confirmedPreview = null
        val edit = confirmed.edit
        val adapter = sdk ?: return expired.also { onFailure() }
        val valid = TripEditPolicy.previewValid(
            confirmed.confirmedAtMs, main.elapsedMs(), EDIT_CONFIRMATION_MS,
            sameRoute = expected == activeTrip() && session.snapshot.active?.identity == edit.previous,
            sameTrip = edit.request.trip == trip && editableTrip() == edit.remaining,
        )
        if (!valid || !hasLocation()) return expired.also { onFailure() }
        val attempt = Submission(edit, onFailure)
        submitting = attempt
        val accepted = runCatching { adapter.commitEdit(edit) }.getOrNull()
        // The provider can deliver a terminal receipt before returning from commitEdit.
        if (submitting !== attempt) return latest.message ?: UNKNOWN_EDIT
        if (accepted == false) {
            submitting = null
            onFailure()
            return "地图未受理改线，请重新预览"
        }
        main.postDelayed({
            if (submitting === attempt && session.snapshot.stopping == null) update(UNKNOWN_EDIT)
        }, PLAN_TIMEOUT_MS)
        return if (accepted == true) "已提交改线，等待地图确认" else UNKNOWN_EDIT
    }

    fun stopTrip(expected: String): String {
        if (closed || uriOpener == null || activeTrip() != expected) return "导航行程已变更"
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
        session.snapshot.search?.let {
            session.cancelSearch()
            operations.finish(it.operationId, CANCELLED)
        }
        // Persist the claim before crossing the port, even if the process dies during stop().
        if (!save(record.copy(stopTarget = identity))) return UNKNOWN_START
        invalidatePreview()
        val accepted = runCatching { adapter.stop(stopId, identity) }.getOrNull()
        if (accepted == true) submitting = null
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

    fun requestStop(rendered: NavigationRouteSnapshot): String =
        rendered.tripKey()?.let(::stopTrip) ?: "请在地图内确认并结束导航"

    fun report(message: String) { update(message) }

    // Handler deadlines can pause in deep sleep. Also check elapsed time when consuming
    // a response or resolving a displayed candidate, including off-main voice input.
    private data class SearchWindow(val operationId: String, val untilMs: Long)
    @Volatile private var searchWindow: SearchWindow? = null

    fun currentSearch(): MapSearch? {
        val window = searchWindow ?: return null
        return latest.snapshot.search?.takeIf {
            !closed && it.operationId == window.operationId && main.elapsedMs() < window.untilMs
        }
    }

    fun search(category: MapAlongCategory): String {
        val id = operations.begin(SEARCH)
        val adapter = sdk ?: return finish(id, UNSUPPORTED, "当前无法搜索高德路线沿途地点")
        val previous = session.snapshot.search
        val identity = session.beginSearch(id) ?: return finish(id, REJECTED, "当前没有可查询的活动路线")
        operations.finish(previous?.operationId, CANCELLED)
        searchWindow = SearchWindow(id, main.elapsedMs() + PLAN_TIMEOUT_MS)
        val accepted = runCatching { adapter.search(id, identity, category) }.getOrDefault(false)
        // A synchronous result (or cancellation) takes precedence over the SDK return value.
        val search = session.snapshot.search
        if (search?.operationId != id) return latest.message ?: "沿途搜索已结束"
        if (search.results != null) return latest.message ?: "已取得沿途地点"
        if (!accepted) {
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

    private fun finish(id: String, outcome: NavigationOutcome, message: String): String {
        operations.finish(id, outcome)
        return message
    }

    fun stopExternalFromVoice(): String {
        if (closed || recoveryBlocked || pending != null || activeTrip() != null) return "请在地图内确认并结束导航"
        val expected = externalTripKey()
        val result = AmapExitService.requestStop()
        if (expected != null && AmapExitService.enabled.value) onMain {
            if (external?.key == expected) {
                clearExternal()
                update(result)
            }
        }
        return result
    }

    private fun recordUnavailable(operation: NavigationOperation, outcome: NavigationOutcome, message: String): String =
        finish(operations.begin(operation), outcome, message)

    /** Voice input can arrive off-main. Read-only answers use a coherent immutable snapshot. */
    fun mapCommand(expectedTrip: String?, text: String): String? {
        val normalized = text.filterNot(Char::isWhitespace).trim { it in "。！？!?.，," }
        val presentation = parsePresentationVoiceCommand(normalized)
        if (presentation == null && normalized !in COMMANDS &&
            MapAlongCategory.entries.none { normalized in it.commands() }) return null
        val state = latest
        if (closed || expectedTrip != state.snapshot.tripKey()) return "导航行程已变更"
        if (presentation != null) return applyPresentationCommand(state, presentation)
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
            "确认结束导航" -> control(state, STOP, "当前没有可结束的应用内导航") { requestStop(state.snapshot) }
            "继续导航", "恢复导航", "继续刚才的导航", "按原目的地重新规划" ->
                if (expectedTrip != null) "当前行程状态尚未结束" else "请重新确认行程"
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

    private fun failPlan(id: String) {
        if (session.planFailed(id)) completeSdkPlan(id, null)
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
                    failPlan(event.operationId)
                } else if (session.routes(event.operationId, event.values)) {
                    completeSdkPlan(event.operationId, session.snapshot.plan?.routes)
                }
            }
            is NavigationMapEvent.PlanFailed -> failPlan(event.operationId)
            is NavigationMapEvent.Started -> {
                val request = event.request
                confirmStart(request, MapTripIdentity(request.tripId, 1, request.pathId))
            }
            is NavigationMapEvent.StartFailed -> if (session.startFailed(event.request)) {
                operations.finish(event.request.tripId, FAILED)
                val record = requireNotNull(pending)
                operations.finish(record.stopId, CANCELLED)
                save(null)
                lastStart = NavigationActionResult(record.operationId, NavigationActionStatus.FAILED, "未启动导航")
                update(lastStart?.message)
            }
            is NavigationMapEvent.Progress -> {
                // A detached provider can first expose its verified path on a live guidance frame.
                if (session.snapshot.starting?.tripId == event.value.identity.tripId && session.snapshot.plan == null)
                    reconcile()
                if (session.progress(event.value)) {
                    update(keepMessage = !event.value.remainingVerified || latest.message != CHECKING_ROUTE)
                    if (!event.value.remainingVerified) invalidatePreview()
                    main.removeCallbacks(expireProgress)
                    main.postDelayed(expireProgress, 30_001)
                }
            }
            is NavigationMapEvent.RouteUnverified -> {
                val search = session.snapshot.search
                if (session.invalidateProgress(event.identity)) {
                    operations.finish(search?.operationId, CANCELLED)
                    update(if (submitting != null) UNKNOWN_EDIT else CHECKING_ROUTE)
                    invalidatePreview()
                }
            }
            is NavigationMapEvent.WaypointsPassed -> {
                val search = session.snapshot.search
                if (session.passed(event.previous, event.count)) {
                    operations.finish(search?.operationId, CANCELLED)
                    update(if (submitting != null) UNKNOWN_EDIT else "已更新剩余途经点")
                    invalidatePreview()
                }
            }
            is NavigationMapEvent.EditApplied -> {
                val search = session.snapshot.search
                if (submitting?.edit == event.edit && session.snapshot.stopping == null &&
                    event.observed.tripId == event.edit.previous.tripId &&
                    session.changeRoute(event.observed, event.pathId, event.edit.request.trip)) {
                    submitting = null
                    operations.finish(search?.operationId, CANCELLED)
                    update("已确认改线")
                }
            }
            is NavigationMapEvent.EditFailed -> {
                val attempt = submitting
                if (attempt != null && attempt.edit == event.edit && session.snapshot.stopping == null &&
                    event.observed.tripId == event.edit.previous.tripId &&
                    session.snapshot.active?.identity == event.observed) {
                    submitting = null
                    update("地图改线失败，请重新预览")
                    if (event.observed == event.edit.previous) attempt.onFailure()
                }
            }
            is NavigationMapEvent.RouteChanged -> {
                val search = session.snapshot.search
                if (session.changeRoute(event.previous, event.pathId)) {
                    operations.finish(search?.operationId, CANCELLED)
                    update(if (submitting == null) "高德已更新当前路线" else UNKNOWN_EDIT)
                    invalidatePreview()
                }
            }
            is NavigationMapEvent.Arrived -> {
                val search = session.snapshot.search
                if (session.arrived(event.identity)) {
                    operations.finish(search?.operationId, CANCELLED)
                    mapVisible = false
                    save(null)
                    submitting = null
                    update("已确认行程结束")
                    invalidatePreview()
                }
            }
            is NavigationMapEvent.SearchResults -> {
                val values = event.values
                val window = searchWindow
                if (window == null || window.operationId != event.operationId || main.elapsedMs() >= window.untilMs) {
                    failSearch(event.operationId, event.identity, TIMEOUT)
                } else if (values == null) {
                    failSearch(event.operationId, event.identity, FAILED)
                } else if (session.searchResults(event.operationId, event.identity, values)) {
                    val candidates = SearchWindow(event.operationId, main.elapsedMs() + SEARCH_RESULTS_MS)
                    searchWindow = candidates
                    main.postDelayed({
                        if (searchWindow === candidates && session.cancelSearch()) update(keepMessage = true)
                    }, SEARCH_RESULTS_MS)
                    operations.finish(event.operationId, if (values.isEmpty()) NO_RESULTS else SUCCEEDED)
                    update(if (values.isEmpty()) "这段剩余路线没有返回符合类别的地点" else null)
                }
            }
        }
    }

    private val expireProgress = Runnable { update(keepMessage = true) }

    private fun update(message: String? = null, keepMessage: Boolean = false) {
        if (closed) return
        val outside = externalRoute()
        val state = NavigationRuntimeUi(
            externalKey = outside?.key,
            externalTrip = outside?.trip?.let { it.copy(waypoints = it.waypoints.toList()) },
            sdkConfigured = key.isNotBlank(), embeddedEnabled = sdkEnabled,
            snapshot = session.snapshot.copy(plan = null),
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
        clearExternal()
        sdkPlan?.first?.let { completeSdkPlan(it, null) }
        invalidatePreview()
        submitting = null
        operations.finishPending(UNKNOWN)
        main.clear()
        val active = session.snapshot.active
        session.close()
        runCatching {
            if (pending != null) sdk?.detachForRecovery(active) else sdk?.close()
        }
        sdk = null
        sdkEnabled = false
    }

    companion object {
        private const val UNKNOWN_START = "导航状态未知，请到地图确认，暂不能再次启动"
        private const val UNKNOWN_EDIT = "改线结果未知，请在地图中确认"
        private const val CHECKING_ROUTE = "正在核对剩余路线"
        private const val PLAN_TIMEOUT_MS = 12_000L
        private const val EDIT_CONFIRMATION_MS = 60_000L
        private const val EXTERNAL_MEMORY_MS = 4 * 60 * 60 * 1000L
        private const val SEARCH_RESULTS_MS = 30_000L
        private val COMMANDS = setOf(
            "剩余里程", "还剩多少公里", "还要走多远", "导航还剩多远", "还剩多远",
            "剩余时间", "还要多久", "还有多久", "还要多久到", "导航还剩多久",
            "几点到", "预计几点到", "预计到达时间", "什么时候到",
            "确认结束导航", "继续导航", "恢复导航", "继续刚才的导航", "按原目的地重新规划",
            "取消沿途搜索", "放弃沿途搜索",
        )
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
