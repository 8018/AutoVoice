package com.autovoice.business.navigation

import com.autovoice.business.api.AdoptedInputHandler
import com.autovoice.business.api.AdoptedTurn
import com.autovoice.business.api.DomainSummary
import com.autovoice.business.api.TaskCoordinator
import com.autovoice.business.api.TaskEndReason
import com.autovoice.business.dialog.DialogActResolver
import com.autovoice.navigation.*
import com.autovoice.voicecore.DeviceCommand
import com.autovoice.business.api.DialogueTask
import com.autovoice.business.api.TaskKey
import java.util.UUID

enum class ExternalRouteAction { ADD, DELETE, FORGET }

// Keep exact command matching aligned with Classic ChatEntryPolicy.
private val chatEntrySeparators = Regex("""[\p{P}\p{Z}\s]+""")
private val chatEntryCommands = setOf(
    "进入闲聊", "进入闲聊模式", "陪我聊会天", "陪我聊会儿天", "陪我聊天", "陪我聊聊天", "我们聊聊天吧",
)

// Keep the missing-stop grammar aligned with NavigationQuery.refinementName on the gateway.
private val destinationPrefix = Regex("^(?:请)?(?:帮我)?(?:导航到|导航去|导航至|带我去|我要去|去)[，,：:]*")

private val notSinglePlace = Regex(
    "[？?]|不要(?:去|导航)|别(?:去|导航)|不用导航|翻译|是什么意思|只看|看看|预览|比较路线|怎么走|多远|多久|路线有几" +
        "|(?:再|然后|接着|最后)(?:去|到|回|前往)|(?:别走|不走|不要走|避开)高速",
)
private val destinationFirst = Regex(
    "^(?:请|帮我|麻烦|我要|我想|带我|开车|现在|直接|开始)*+(?:导航(?:去|到|至|回)?|去|回)" +
        "[^，,。！？]{1,256}?[，,]?(?:路上|中途|途中|顺路|顺便)?(?:先去|先到|先回|途[经径]|经过|路过|顺路去|顺便去).+$",
)

internal fun refinementName(transcript: String): String? {
    val text = transcript.trim().trimEnd('。', '！', '!', '.').trimEnd()
    if (notSinglePlace.containsMatchIn(text) || destinationFirst.matches(text)) return null
    val name = text.replaceFirst(destinationPrefix, "").trim()
    return name.takeIf { it.length in 1..256 && it != "导航" && !destinationPrefix.containsMatchIn(it) }
}

/** Freezes input evidence before any suspension. Only adopt() or an actual rendered button submits. */
open class NavigationInputSession(
    private val publish: (NavigationPanel?) -> Unit,
    private val dispatch: (NavigationOperation) -> Unit,
    private val savedPlace: (String) -> Place? = { null },
    private val activeTrip: () -> String? = { null },
    private val stopNavigation: (String) -> String = { "请在地图中结束导航" },
    private val mapCommand: (String?, String) -> String? = { _, _ -> null },
    private val stopExternal: () -> String = { "请在地图中结束导航" },
    private val exitDialogue: () -> Unit = {},
    private val editSaved: (String, SavedPlaceCommand) -> String? = { _, _ -> null },
    private val editing: InTripEditing? = null,
    private val supportsEdit: () -> Boolean = { false },
    private val now: () -> Long = NavigationTiming::monotonicMs,
    private val render: (DialogueTask<TripState>) -> NavigationPanel,
    private val decode: (AdoptedTurn, InputSnapshot) -> TripEvent.Offer?,
    private val schedule: (Long, () -> Unit) -> (() -> Unit)? = { _, _ -> null },
) : AdoptedInputHandler {
    private class Turn(
        val input: InputSnapshot, val shown: NavigationPanel?, val active: String?, val text: String?,
        val edit: InTripEditing.Input?,
        val paused: NavigationPanel?,
        val summary: DomainSummary?,
        var finalText: String? = null,
    )
    private val turns = linkedMapOf<String, Turn>()
    private var sharedTaskCoordinator: TaskCoordinator<Any>? = null
    private var sessionIdProvider: () -> String? = { null }
    @Volatile private var epoch = 1L
    private var cancelTimer: (() -> Unit)? = null
    @Volatile private var rendered: NavigationPanel? = null
    @Volatile private var paused: NavigationPanel? = null
    @Volatile private var projection: NavigationPanel? = null
    private data class Window(val start: Long, val end: Long)
    @Volatile private var window = Window(0, 0)
    private var timerRevision = 0L
    private class RefinementReply(val key: TaskKey, val deliver: (String) -> Unit)
    private var refinementReply: RefinementReply? = null

    private fun accepting(): Boolean = window.let { now() in it.start until it.end }

    @Volatile private var tasks = newOwner(epoch)
    val current get() = tasks.current

    @Synchronized fun capturedSummary(turnId: String): DomainSummary? = turns[turnId]?.summary

    @Synchronized fun summary(): DomainSummary? =
        summary(rendered?.takeIf { accepting() }, activeTrip() != null, editing?.activeKey() != null)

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
        onChanged = { task, _ -> project(generation, task) },
        dispatch = { op ->
            if (generation == epoch) {
                if (op.effect is TripEffect.ResolveStop) armResolutionTimeout(op)
                dispatch(op)
            }
        },
    )

    @Synchronized private fun project(generation: Long, task: DialogueTask<TripState>?) {
        if (generation != epoch) return
        cancelExpiry()
        rendered = null
        paused = null
        val panel = task?.let(render)
        projection = panel
        val pending = refinementReply
        publish(panel)
        if (pending != null && pending === refinementReply && panel?.identity != pending.key) {
            finishRefinement(panel)
        }
    }

    private fun finishRefinement(panel: NavigationPanel? = null) {
        val pending = refinementReply ?: return
        refinementReply = null
        val next = pending.key.copy(ver = pending.key.ver + 1)
        val valid = panel?.identity == next && current?.key == next && projection === panel
        pending.deliver(if (valid) panel.prompt else "")
    }

    @Synchronized private fun armResolutionTimeout(op: NavigationOperation) {
        if (!owns(op)) return
        cancelTimer = schedule(NavigationTiming.SEARCH_RESPONSE_MS) {
            complete(op, TripEvent.OperationFailed(op.effect.operationId))
        }
    }

    /**
     * Attaches this UI boundary to the single TaskCoordinator owned by the active DM instance.
     * Called by the composition root before the engine starts accepting input.
     */
    @Synchronized fun bindTaskCoordinator(
        coordinator: TaskCoordinator<Any>,
        sessionId: () -> String? = { null },
    ) {
        if (sharedTaskCoordinator !== coordinator) replaceCoordinator(coordinator, sessionId)
    }

    @Synchronized fun unbindTaskCoordinator(coordinator: TaskCoordinator<Any>) {
        if (sharedTaskCoordinator === coordinator) replaceCoordinator(null) { null }
    }

    private fun replaceCoordinator(coordinator: TaskCoordinator<Any>?, sessionId: () -> String?) {
        cancelExpiry()
        finishRefinement()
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
        finishRefinement()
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
            if (paused == null) {
                val start = now()
                window = Window(start, start + (task.expectation?.listenWindowMs ?: 30_000L))
            }
            paused = null
            rendered = panel
            if (task.expectation != null) armExpiry(epoch, task.key, window.end)
        }
    }

    private fun cancelExpiry() {
        ++timerRevision
        cancelTimer?.invoke()
        cancelTimer = null
    }

    private fun armExpiry(generation: Long, key: TaskKey, deadline: Long) {
        cancelExpiry()
        val revision = timerRevision
        cancelTimer = schedule((deadline - now()).coerceAtLeast(0)) {
            synchronized(this@NavigationInputSession) {
                // The scheduler signals expiry. A second clock read must never extend the window.
                if (generation == epoch && revision == timerRevision && current?.key == key) {
                    ++timerRevision
                    tasks.expireWaiting(key)
                }
            }
        }
    }

    @Synchronized override fun capture(turnId: String, text: String?) {
        if (turnId in turns || turnId.isBlank()) return
        val panel = rendered?.takeIf { accepting() }
        val suspended = paused
        val input = tasks.capture(turnId, epoch, (panel ?: suspended?.takeIf { accepting() })?.choices())
        val shown = panel?.takeIf { it.identity == input.stamp.key }
        val active = activeTrip()
        val edit = editing?.capture()
        turns[turnId] = Turn(input, shown, active, text, edit, suspended, summary(shown, active != null, edit?.active != null))
        if (turns.size > 64) turns.remove(turns.keys.first())
    }

    @Synchronized override fun transcript(turnId: String, text: String) {
        turns[turnId]?.finalText = text
    }

    @Synchronized protected fun capturedContext(turnId: String): Pair<TaskKey?, String?> {
        capture(turnId)
        val turn = turns.getValue(turnId)
        return turn.input.stamp.key to turn.shown?.expectationId
    }

    fun owns(operation: NavigationOperation) = tasks.owns(operation)

    fun complete(operation: NavigationOperation, event: TripEvent): Admission = tasks.complete(operation, event)
    fun dispatched(operation: NavigationOperation) = tasks.dispatched(operation)

    /** Saving a place consumes only this displayed question and never selects a destination. */
    fun takeForAddressBook(panel: NavigationPanel, id: String): Place? {
        val task = current ?: return null
        if (panel !== rendered || panel.identity != task.key || panel.step != Step.CHOOSE_STOP ||
            !accepting() || panel.options.none { it.first == id }) return null
        val stop = task.context.trip.stops.singleOrNull { it.id == panel.target } ?: return null
        val place = stop.choices.singleOrNull { it.id == id && it.savedVersion == null } ?: return null
        val input = tasks.capture(UUID.randomUUID().toString(), epoch, panel.choices())
        if (input.stamp.key != panel.identity || panel !== rendered) return null
        return place.takeIf { tasks.submit(input, TripEvent.Cancel) == Admission.ACCEPTED }
    }

    @Synchronized fun editExternalRoute(
        shown: NavigationMapState, action: ExternalRouteAction, forget: (String) -> String,
    ): String {
        val key = shown.externalKey ?: return "行程记录已变化，请重新选择"
        val edit = when (action) {
            ExternalRouteAction.FORGET -> return forget(key)
            ExternalRouteAction.ADD -> WaypointEdit.ADD
            ExternalRouteAction.DELETE -> WaypointEdit.DELETE
        }
        if (current != null) return "请先完成或取消当前导航任务"
        return editing?.fromExternal(key, shown.externalTrip, edit) ?: "行程记录已变化，请重新选择"
    }

    @Synchronized fun editRoute(shown: NavigationMapState, latest: NavigationMapState, index: Int?): String? {
        val snapshot = shown.snapshot
        val live = latest.snapshot
        if (current != null || live.active != snapshot.active || live.stopping != null ||
            (index != null && live.search != snapshot.search)) return "当前任务或行程已变化，请重新选择"
        return editing?.fromMap(snapshot, index)
    }

    fun click(panel: NavigationPanel, id: String?): String {
        editing?.click(panel, id)?.let { return it }
        if (panel !== rendered || panel.identity != current?.key) return ""
        if (id != null && !accepting()) return "选择已过期，请重新查询"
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
        if (paused !== panel || task.key != panel.identity || !accepting() ||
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
        val refreshed = render(task)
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
        val localStop = !turn.cloud && intent != null && intent.slots.isEmpty() &&
            DeviceCommand.NAVIGATION_STOP_NAVIGATION.matches(intent)
        if (text in DeviceCommand.STOP_NAVIGATION_COMMANDS || (text.isEmpty() && localStop)) {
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
        if (shown != null && (shown !== rendered || !accepting())) return "选择已过期，请重新查询"
        if (shown != null && shown.options.isNotEmpty() && intent == null)
            DialogActResolver.reminder(shown.prompt, text)?.let { return it }
        val decoded = if (proposal == null) null else {
            if (!turn.cloud || intent != null) return ""
            decode(turn, input) ?: return "导航回复已失效，请重新查询"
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
        val refineTarget = shown?.target
        if (shown?.step == Step.NEED_STOP && refineTarget != null && (intent == null || intent.domain == "navigation")) {
            val place = refinementName(text) ?: return "请补充当前站点的城市和地点全名"
            return refine(input, TripEvent.Refine(refineTarget, place, turn.turnId), turn)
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

    /** Register before commit: the coordinator can either complete inline or queue its notifications. */
    @Synchronized private fun refine(input: InputSnapshot, event: TripEvent.Refine, turn: AdoptedTurn): String {
        val defer = turn.deferReply ?: return submit(input, event)
        val key = input.stamp.key ?: return ""
        if (input.sessionEpoch != epoch || current?.key != key || refinementReply != null) return ""
        refinementReply = RefinementReply(key.copy(ver = key.ver + 1), defer())
        if (tasks.submit(input, event) != Admission.ACCEPTED) {
            finishRefinement()
            return ""
        }
        return projection?.prompt.orEmpty()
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
