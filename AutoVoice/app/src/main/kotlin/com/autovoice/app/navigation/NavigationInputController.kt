package com.autovoice.app.navigation

import com.autovoice.business.api.AdoptedInputHandler
import com.autovoice.business.api.AdoptedTurn
import com.autovoice.business.api.DomainSummary
import com.autovoice.business.api.TaskCoordinator
import com.autovoice.business.api.TaskEndReason
import com.autovoice.business.dialog.DialogActResolver
import com.autovoice.navigation.*
import com.autovoice.protocol.navigation.NavigationWire
import com.autovoice.voicecore.Intent
import com.autovoice.business.api.DialogueTask
import com.autovoice.business.api.TaskKey
import com.autovoice.voicebusiness.navigation.*
import com.autovoice.voicebusiness.navigation.NavigationOperation as TripOperation
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The UI only receives labels, opaque target IDs and the identity of this exact question. */
class NavigationPanel internal constructor(
    val identity: TaskKey,
    val expectationId: String,
    val prompt: String,
    val options: List<Pair<String, String>>,
    val confirm: String?,
    internal val step: Step,
    internal val target: String?,
    internal val startOffered: Boolean,
    val cancelLabel: String = "取消草稿",
) {
    internal fun choices() = if (options.isEmpty() || target == null) null
        else PresentedChoices(identity, expectationId, target, options.map { it.first }, startOffered)
}

private fun DialogueTask<TripState>.panel(): NavigationPanel {
    val state = context
    val trip = state.trip
    val stop = trip.stops.firstOrNull { it.id == state.expectedStopId }
    val plan = state.plan
    val offerStart = state.step == Step.CHOOSE_STOP && trip.purpose == Purpose.NAVIGATE &&
        trip.stops.size == 1 && state.replacing == null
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
        Step.NEED_STOP -> if (stop == null) "请补充目的地" else "请补充第${trip.stops.indexOf(stop) + 1}站的地点"
        Step.DETAILS -> "已选择$summary"
        Step.ROUTES -> if (plan!!.executable) "请选择本机地图路线" else "仅供预览，开始前需重新规划"
        Step.BLOCKED -> "暂时无法验证行程或路线条件，请修改后重新确认"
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

// Keep exact command matching aligned with Classic ChatEntryPolicy.
private val chatEntrySeparators = Regex("""[\p{P}\p{Z}\s]+""")
private val chatEntryCommands = setOf(
    "进入闲聊", "进入闲聊模式", "陪我聊会天", "陪我聊会儿天", "陪我聊天", "陪我聊聊天", "我们聊聊天吧",
)

/** Freezes input evidence before any suspension. Only adopt() or an actual rendered button submits. */
internal class NavigationInputController(
    private val publish: (NavigationPanel?) -> Unit,
    private val dispatch: (TripOperation) -> Unit,
    private val savedPlace: (String) -> Place? = { null },
    private val activeTrip: () -> String? = { null },
    private val stopNavigation: (String) -> String = { "请在地图中结束导航" },
    private val mapCommand: (String?, String) -> String? = { _, _ -> null },
    private val stopExternal: () -> String = { "请在地图中结束导航" },
    private val exitDialogue: () -> Unit = {},
    private val editSaved: (String, SavedPlaceCommand) -> String? = { _, _ -> null },
    private val editing: InTripEditing? = null,
    private val supportsEdit: () -> Boolean = { false },
    private val now: () -> Long = System::currentTimeMillis,
    private val timerScope: CoroutineScope? = null,
) : AdoptedInputHandler {
    private class Turn(
        val input: InputSnapshot, val shown: NavigationPanel?, val active: String?, val text: String?,
        val edit: InTripEditing.Input?,
        val paused: NavigationPanel?,
        val summary: DomainSummary?,
        var finalText: String? = null,
    )
    private val turns = linkedMapOf<String, Turn>()
    private val adapter = NavigationWireAdapter(savedPlace)
    private var sharedTaskCoordinator: TaskCoordinator<Any>? = null
    private var sessionIdProvider: () -> String? = { null }
    @Volatile private var epoch = 1L
    private var expiryJob: Job? = null
    @Volatile private var rendered: NavigationPanel? = null
    @Volatile private var paused: NavigationPanel? = null
    @Volatile private var projection: NavigationPanel? = null
    @Volatile private var expiresAt = 0L
    @Volatile private var tasks = newOwner(epoch)
    val current get() = tasks.current

    @Synchronized fun capturedSummary(turnId: String): DomainSummary? = turns[turnId]?.summary

    @Synchronized fun summary(): DomainSummary? =
        summary(rendered?.takeIf { now() < expiresAt }, activeTrip() != null, editing?.activeKey() != null)

    private fun summary(question: NavigationPanel?, sdkActive: Boolean, editable: Boolean): DomainSummary? {
        // Only the editor can reference a handoff. It never becomes an observed SDK
        // route, a stop target, or a replacement token for a new destination.
        val active = sdkActive || editable
        if (!active && question == null) return null
        val edit = if (active) editing?.facts().orEmpty() else emptyMap()
        return DomainSummary("navigation", buildMap {
            put("status", if (active) "ACTIVE" else "PLANNING")
            if (editable && !sdkActive) put("source", "EXTERNAL_HANDOFF")
            question?.let { put("expectation", it.step.name) }
            putAll(edit)
        }, question != null || "expectation" in edit)
    }

    private fun newOwner(generation: Long) = NavigationTaskUseCase(
        generation,
        sharedTasks = sharedTaskCoordinator,
        currentSessionId = { sessionIdProvider() ?: "navigation-session-$generation" },
        onChanged = { task, _ ->
            if (generation == epoch) {
                cancelExpiry()
                rendered = null
                paused = null
                projection = task?.panel()
                publish(projection)
            }
        },
        dispatch = { if (generation == epoch) dispatch(it) },
    )

    /**
     * Attaches this UI boundary to the single TaskCoordinator owned by the active DM instance.
     * Called by the composition root before the engine starts accepting input.
     */
    @Synchronized fun bindTaskCoordinator(
        coordinator: TaskCoordinator<Any>,
        sessionId: () -> String? = { null },
    ) {
        if (sharedTaskCoordinator === coordinator) return
        cancelExpiry()
        tasks.close()
        sharedTaskCoordinator = coordinator
        sessionIdProvider = sessionId
        ++epoch
        editing?.clear()
        turns.clear()
        rendered = null
        paused = null
        projection = null
        tasks = newOwner(epoch)
        publish(null)
    }

    /** An online reconnection never reactivates a pending offer or authorization. */
    fun connectionLost() = reset()

    override fun endInteraction() = reset()

    @Synchronized fun reset() {
        cancelExpiry()
        tasks.close()
        ++epoch
        sharedTaskCoordinator?.abortActive(TaskEndReason.CANCELLED)
        editing?.clear()
        turns.clear()
        tasks = newOwner(epoch)
        rendered = null
        paused = null
        projection = null
        publish(null)
    }

    @Synchronized fun presented(panel: NavigationPanel) {
        if (editing?.presented(panel) == true) return
        val task = current ?: return
        if (projection === panel && panel !== rendered && panel.identity == task.key) {
            if (paused == null) expiresAt = now() + (task.expectation?.listenWindowMs ?: 30_000L)
            paused = null
            rendered = panel
            armExpiry(epoch, task.key, expiresAt)
        }
    }

    private fun cancelExpiry() {
        expiryJob?.cancel()
        expiryJob = null
    }

    private fun armExpiry(generation: Long, key: TaskKey, deadline: Long) {
        cancelExpiry()
        val scope = timerScope ?: return
        expiryJob = scope.launch {
            delay((deadline - now()).coerceAtLeast(0))
            synchronized(this@NavigationInputController) {
                if (generation == epoch && now() >= deadline && current?.key == key) {
                    tasks.expireWaiting(key)
                }
            }
        }
    }

    @Synchronized override fun capture(turnId: String, text: String?) {
        if (turnId in turns || turnId.isBlank()) return
        val panel = rendered?.takeIf { now() < expiresAt }
        val suspended = paused
        val input = tasks.capture(turnId, epoch, (panel ?: suspended?.takeIf { now() < expiresAt })?.choices())
        val shown = panel?.takeIf { it.identity == input.stamp.key }
        val active = activeTrip()
        val edit = editing?.capture()
        turns[turnId] = Turn(input, shown, active, text, edit, suspended, summary(shown, active != null, edit?.active != null))
        if (turns.size > 64) turns.remove(turns.keys.first())
    }

    @Synchronized override fun transcript(turnId: String, text: String) {
        turns[turnId]?.finalText = text
    }

    @Synchronized fun wireContext(turnId: String): NavigationWire.Reference {
        capture(turnId)
        val turn = turns.getValue(turnId)
        val base = turn.input.stamp.key?.base()
        return NavigationWire.Reference(turnId, base, base?.let { turn.shown?.expectationId ?: "pending-${it.revision()}" })
    }

    fun contextFor(operation: TripOperation): NavigationWire.Reference? {
        if (!tasks.owns(operation)) return null
        return NavigationWire.Reference(operation.effect.operationId, operation.identity.base(),
            "expect-${operation.identity.ver}")
    }

    fun complete(operation: TripOperation, event: TripEvent): Admission = tasks.complete(operation, event)
    fun dispatched(operation: TripOperation) = tasks.dispatched(operation)

    /** Saving a place consumes only this displayed question and never selects a destination. */
    fun takeForAddressBook(panel: NavigationPanel, id: String): Place? {
        val task = current ?: return null
        if (panel !== rendered || panel.identity != task.key || panel.step != Step.CHOOSE_STOP ||
            now() >= expiresAt || panel.options.none { it.first == id }) return null
        val stop = task.context.trip.stops.singleOrNull { it.id == panel.target } ?: return null
        val place = stop.choices.singleOrNull { it.id == id && it.savedVersion == null } ?: return null
        val input = tasks.capture(UUID.randomUUID().toString(), epoch, panel.choices())
        if (input.stamp.key != panel.identity || panel !== rendered) return null
        return place.takeIf { tasks.submit(input, TripEvent.Cancel) == Admission.ACCEPTED }
    }

    fun click(panel: NavigationPanel, id: String?): String {
        editing?.click(panel, id)?.let { return it }
        if (panel !== rendered || panel.identity != current?.key) return ""
        if (id != null && now() >= expiresAt) return "选择已过期，请重新查询"
        val turnId = UUID.randomUUID().toString()
        val input = tasks.capture(turnId, epoch, panel.choices())
        if (input.stamp.key != panel.identity || panel !== rendered) return ""
        val event = if (id == null) TripEvent.Cancel else if (id == panel.confirm) {
            confirmation(panel, turnId)
        } else select(panel, id, turnId)
        return submit(input, event)
    }

    @Synchronized private fun pauseQuestion(captured: Turn) {
        val panel = captured.shown ?: return
        if (panel !== rendered || panel.identity != current?.key) return
        paused = panel
        rendered = null
        projection = null
        publish(null)
    }

    @Synchronized private fun resumeQuestion(captured: Turn, text: String): String? {
        val panel = captured.paused ?: return null
        val choice = Regex("刚才(?:那个)?(.+?)选第([一二三123])个").matchEntire(text)
        if (choice == null && text !in setOf("继续导航", "继续刚才的导航", "返回上一个任务")) return null
        val task = current ?: return ""
        if (paused !== panel || task.key != panel.identity || now() >= expiresAt ||
            captured.active != activeTrip() || task.context.replacing != captured.active)
            return "行程或选择已变化，请重新查询"
        if (choice != null && panel.step == Step.CHOOSE_STOP) {
            val index = "一二三123".indexOf(choice.groupValues[2]) % 3
            val option = panel.options.getOrNull(index)
            if (option != null && option.second.contains(choice.groupValues[1])) {
                return submit(captured.input, select(panel, option.first, captured.input.turnId))
            }
        }
        // Re-present the original question with a fresh click identity and the original deadline.
        val refreshed = task.panel()
        projection = refreshed
        publish(refreshed)
        return refreshed.prompt
    }

    override fun adopt(turn: AdoptedTurn): String? {
        val captured = synchronized(this) { turns.remove(turn.turnId) }
        val proposal = turn.proposal
        val hasList = captured?.shown?.options?.isNotEmpty() == true || captured?.edit?.visible?.options?.isNotEmpty() == true
        val intent = turn.intent?.takeUnless { hasList && it.isUnknown() }
        val navigation = proposal != null || intent?.domain == "navigation"
        if (captured == null) return if (navigation) "" else null
        val input = captured.input
        val shown = captured.shown
        val raw = (captured.text?.takeIf { it.isNotBlank() } ?: (if (turn.cloud) captured.finalText else null) ?: turn.text)
            .filterNot(Char::isWhitespace).trimEnd('。', '！', '!', '.')
        // Let the cloud entry policy explain the pending task without editing the draft.
        if (turn.cloud && intent == null && proposal == null && raw.replace(chatEntrySeparators, "") in chatEntryCommands) return null
        val text = if (shown?.options?.isNotEmpty() == true) DialogActResolver.normalizeCandidateAnswer(raw) else raw
        if (input.sessionEpoch != epoch) return if (navigation || shown != null) "" else null
        if (turn.cloud && intent?.domain == "navigation") return "导航回复已失效，请重新查询"
        // Stopping the active map and exiting speech are independent of the editable draft.
        if (text == "结束这次语音对话" || text == "退出对话") {
            reset()
            exitDialogue()
            return ""
        }
        val localStop = !turn.cloud && intent?.isNavigationStop() == true && intent.slots.isEmpty()
        if (text in Intent.STOP_NAVIGATION_COMMANDS || (text.isEmpty() && localStop)) {
            if (captured.active != activeTrip() || captured.edit?.active != editing?.activeKey())
                return "导航行程已变更"
            editing?.clear()
            return captured.active?.let(stopNavigation) ?: stopExternal()
        }
        mapCommand(captured.active, text)?.let { return it }
        val interruption = shown != null &&
            Regex("天气(?:怎么样|如何|预报|情况)?[?？]?$|空调|车窗|播放|下一首|音量").containsMatchIn(text)
        if (!navigation && (intent != null || interruption)) {
            if (input.stamp.key == current?.key) {
                if (intent != null) editing?.pause(captured.edit)
                pauseQuestion(captured)
            }
            return null
        }
        if (input.stamp.key != current?.key) {
            return if (navigation || shown != null) "" else null
        }
        if (shown != null && (shown !== rendered || now() >= expiresAt)) return "选择已过期，请重新查询"
        if (shown != null && shown.options.isNotEmpty() && intent == null)
            DialogActResolver.reminder(shown.prompt, text)?.let { return it }
        val decoded = if (proposal == null) null else {
            if (!turn.cloud || intent != null) return ""
            adapter.decode(proposal, input) ?: return "导航回复已失效，请重新查询"
        }
        resumeQuestion(captured, text)?.let { return it }
        val saved = SavedPlaceCommand.parse(text)
        if (saved !is SavedPlaceCommand.Navigate && current == null && editing != null && captured.edit != null &&
            (intent == null || intent.domain == "navigation")) {
            val enabled = !turn.cloud || supportsEdit()
            if (!enabled && (text.contains("途经点") || text.contains("途径点") ||
                (captured.edit.active != null && InTripEditing.isEditRequest(text)))) {
                return "当前连接不支持途中修改，请在地图中操作"
            }
            val offer = decoded?.trip?.takeIf { enabled }
            if (enabled) editing.accept(captured.edit, text, offer)?.let { return it }
        }
        if (text in setOf("不用导航了", "取消导航", "取消", "放弃行程")) {
            if (input.stamp.key == null && !navigation && text == "取消") return null
            return submit(input, TripEvent.Cancel)
        }
        when (val command = saved) {
            null -> Unit
            is SavedPlaceCommand.Navigate -> {
                val ref = command.kind.name.lowercase()
                val place = savedPlace(ref) ?: return "请先设置${command.kind.label}的常用地址"
                val trip = Trip(Purpose.NAVIGATE, listOf(Stop(ref, place.name, listOf(place))))
                return propose(captured, place.name, TripEvent.SavedShortcut(trip, turn.turnId, captured.active))
            }
            else -> return editSaved(turn.turnId, command)
        }
        if (text.isNotEmpty() && Regex("不要去|别去|翻译|怎么说|[“”「」\"《》]|他说|她说|我说的是").containsMatchIn(text)) {
            return if (navigation) "请直接说明要选择的地点" else null
        }
        val selectedIndex = DialogActResolver.resolve(text).selectedIndex
        if (selectedIndex != null) {
            val id = shown?.options?.getOrNull(selectedIndex)?.first
            if (id == null) {
                if (shown == null) return if (navigation) "" else null
                if (tasks.refresh(input) != Admission.ACCEPTED) return ""
                return "只有${shown.options.size}个选项，请说列表中的序号或地点名称"
            }
            return submit(input, select(shown, id, turn.turnId))
        }
        if (text in setOf("好", "好的", "确认", "确认导航", "确认预览", "去这里", "导航去这里", "开始导航")) {
            if (shown == null) return if (navigation) "" else null
            if (shown.startOffered && shown.options.size == 1 && text != "确认预览") {
                return submit(input, select(shown, shown.options.single().first, turn.turnId))
            }
            val allowed = when (shown.step) {
                Step.CONFIRM_TRIP -> text != "确认预览"
                Step.CONFIRM_PREVIEW -> text in setOf("好", "好的", "确认", "确认预览")
                Step.DETAILS, Step.ROUTES -> text == "导航去这里" || text == "开始导航"
                else -> false
            }
            return if (allowed) submit(input, confirmation(shown, turn.turnId)) else ""
        }
        if (shown?.step == Step.NEED_STOP && shown.target != null && (intent == null || intent.domain == "navigation")) {
            if (text.isBlank()) return "请补充当前站点"
            return submit(input, TripEvent.Refine(shown.target, text, turn.turnId))
        }
        if (!navigation) return null
        val offer = decoded ?: return "暂时无法验证该导航请求，请重新查询"
        // A resolution may narrow a request. It cannot silently promote it or relax a hard condition.
        val trip = offer.trip
        if (trip.purpose == Purpose.NAVIGATE && (text.contains("看看") || text.contains("预览") ||
                Regex("^(请)?(找|查|搜)").containsMatchIn(text))) return "请重新说明是查找、预览还是导航"
        if (Regex("(别走|不走|不要走|避开)高速").containsMatchIn(text) &&
            Routing.AVOID_HIGHWAYS !in trip.requirements) return "无法确认避开高速，请重新查询"
        return propose(captured, trip.stops.lastOrNull()?.query.orEmpty(), offer.copy(replacing = captured.active))
    }

    private fun propose(captured: Turn, destination: String, event: TripEvent): String {
        val submitProposal = { submit(captured.input, event) }
        return if (editing != null && captured.edit != null)
            editing.startProposal(captured.edit, destination, submitProposal)
        else submitProposal()
    }

    private fun select(panel: NavigationPanel, id: String, turnId: String): TripEvent? {
        if (panel.options.none { it.first == id }) return null
        val target = panel.target ?: return null
        return if (panel.step == Step.ROUTES) TripEvent.ChooseRoute(target, id, now())
            else TripEvent.Choose(target, id, turnId)
    }

    private fun confirmation(panel: NavigationPanel, turnId: String): TripEvent? = when (panel.step) {
        Step.CONFIRM_PREVIEW, Step.CONFIRM_TRIP -> TripEvent.Confirm(turnId)
        Step.DETAILS, Step.ROUTES -> TripEvent.Navigate(turnId, now())
        else -> null
    }

    private fun submit(input: InputSnapshot, event: TripEvent?): String {
        if (event == null || tasks.submit(input, event) != Admission.ACCEPTED) return ""
        return if (event == TripEvent.Cancel) "已取消行程草稿" else projection?.prompt.orEmpty()
    }
}
