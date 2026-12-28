package com.autovoice.app.navigation

import com.autovoice.navigation.*
import com.autovoice.protocol.navigation.NavigationWire
import com.autovoice.business.api.DialogueTask
import com.autovoice.business.navigation.*
import com.autovoice.business.navigation.NavigationOperation as TripOperation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun DialogueTask<TripState>.panel(): NavigationPanel {
    val state = context
    val trip = state.trip
    val stop = trip.stops.firstOrNull { it.id == state.expectedStopId }
    val plan = state.plan
    val offerStart = state.canOfferStart
    fun label(value: Routing, hard: Boolean) = when (value) {
        Routing.AVOID_HIGHWAYS -> if (hard) "避开高速" else "少走高速"
        Routing.PREFER_HIGHWAYS -> "高速优先"
        Routing.AVOID_CONGESTION -> "避开拥堵"
        Routing.FASTEST -> "时间最短"
        Routing.LESS_TOLLS -> "少收费"
    }
    val constraints = trip.requirements.map { "必须" + label(it, true) } +
        trip.preferences.map { "偏好" + label(it, false) }
    val summary = (listOf(trip.stops.joinToString("，再到") { it.selected?.name ?: it.query }) +
        constraints).joinToString("，")
    val options = when (state.step) {
        Step.CHOOSE_STOP -> stop!!.choices.map { it.id to it.name }
        Step.ROUTES -> plan!!.paths.take(3).mapIndexed { i, path ->
            path to ("路线 ${i + 1}" + if (state.pathId == path) "（已选）" else "")
        }
        else -> emptyList()
    }
    val question = when (state.step) {
        Step.CHOOSE_STOP -> when {
            offerStart && options.size == 1 -> "$summary，去这里开始导航吗？"
            offerStart -> (if (constraints.isEmpty()) "" else constraints.joinToString("，") + "，") + "选哪家开始导航？"
            trip.purpose == Purpose.SEARCH -> "查看哪个地点？"
            else -> "请选择第${trip.stops.indexOf(stop) + 1}站的地点"
        }
        Step.CONFIRM_TRIP -> if (state.replacing == null) "$summary，确认开始导航吗？"
            else "$summary，确认替换当前行程吗？"
        Step.CONFIRM_PREVIEW -> "$summary，确认预览路线吗？"
        Step.NEED_STOP -> if (stop == null) "请补充目的地" else
            "没有找到匹配的地点，请补充第${trip.stops.indexOf(stop) + 1}站的城市和地点全名"
        Step.DETAILS -> "已选择$summary"
        Step.ROUTES -> if (plan!!.executable) "请选择本机地图路线" else "仅供预览，开始前需重新规划"
        Step.BLOCKED -> if (stop?.choices?.isEmpty() == true) "暂时无法查询地点，请重新查询完整行程"
            else "暂时无法验证行程或路线条件，请修改后重新确认"
        Step.PREPARING -> "正在核对行程"
        Step.PLANNING -> "正在查询路线"
        Step.RESOLVING -> "正在查询地点"
        Step.STARTING -> "正在确认地图状态"
        else -> ""
    }
    val prompt = if (options.isEmpty()) question else question + options.mapIndexed { i, item ->
        "第${i + 1}个，${item.second}"
    }.joinToString("。")
    val confirm = when (state.step) {
        Step.CONFIRM_TRIP -> "确认导航"
        Step.CONFIRM_PREVIEW -> "确认预览"
        Step.DETAILS -> "导航去这里"
        Step.ROUTES -> if (state.pathId == null) null else "开始导航"
        else -> null
    }
    val prefix = if (state.step == Step.NEED_STOP && stop != null) NavigationWire.REFINE_EXPECTATION_PREFIX else "expect-"
    return NavigationPanel(key, prefix + key.ver, prompt, options, confirm,
        state.step, stop?.id ?: plan?.id, offerStart)
}

/** Map wire identities, panel rendering and coroutine scheduling to the JVM session. */
internal class NavigationInputController(
    publish: (NavigationPanel?) -> Unit,
    dispatch: (TripOperation) -> Unit,
    savedPlace: (String) -> Place? = { null },
    activeTrip: () -> String? = { null },
    stopNavigation: (String) -> String = { "请在地图中结束导航" },
    mapCommand: (String?, String) -> String? = { _, _ -> null },
    stopExternal: () -> String = { "请在地图中结束导航" },
    exitDialogue: () -> Unit = {},
    editSaved: (String, SavedPlaceCommand) -> String? = { _, _ -> null },
    editing: InTripEditing? = null,
    supportsEdit: () -> Boolean = { false },
    now: () -> Long = NavigationTiming::monotonicMs,
    timerScope: CoroutineScope? = null,
) : NavigationInputSession(
    publish, dispatch, savedPlace, activeTrip, stopNavigation, mapCommand, stopExternal, exitDialogue,
    editSaved, editing, supportsEdit, now,
    localPorts = { accepts -> com.autovoice.dm.dialog.localTaskPorts("navigation", accepts) },
    render = { it.panel() },
    decode = NavigationWireAdapter(savedPlace).let { adapter ->
        { turn, input -> turn.proposal?.let { adapter.decode(it, input) } }
    },
    schedule = { delayMs, expire ->
        timerScope?.let { scope ->
            val job = scope.launch { delay(delayMs); expire() }
            val cancel: () -> Unit = { job.cancel() }
            cancel
        }
    },
) {
    fun wireContext(turnId: String): NavigationWire.Reference {
        val (key, expectation) = capturedContext(turnId)
        val base = key?.base()
        return NavigationWire.Reference(turnId, base, base?.let { expectation ?: "pending-${it.revision()}" })
    }

    fun contextFor(operation: TripOperation): NavigationWire.Reference? {
        if (!owns(operation)) return null
        return NavigationWire.Reference(operation.effect.operationId, operation.identity.base(),
            "expect-${operation.identity.ver}")
    }
}
