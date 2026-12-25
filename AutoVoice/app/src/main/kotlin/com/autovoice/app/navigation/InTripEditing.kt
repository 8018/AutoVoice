package com.autovoice.app.navigation

import com.autovoice.navigation.*
import com.autovoice.navigation.TripEditPolicy.Placement
import com.autovoice.business.dialog.DialogActResolver
import com.autovoice.business.api.TaskKey
import com.autovoice.voicebusiness.navigation.*
import java.util.UUID

internal data class EditEvidence(val query: String, val stop: String, val place: Place)

/** One draft bound to one SDK route or versioned external handoff. Only a rendered preview can authorize it. */
internal class InTripEditing(
    private val active: () -> String?,
    private val remaining: () -> NavigationTrip?,
    private val publish: (NavigationPanel?) -> Unit,
    private val preview: (String, NavigationTrip, (String?) -> Unit) -> Unit,
    private val commit: (String, NavigationTrip, List<EditEvidence>, TaskKey, Ticket) -> Unit,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val along: () -> MapSearch? = { null },
    private val searchAlong: ((MapAlongCategory, () -> Boolean, (MapSearch?) -> Unit) -> Unit)? = null,
    private val activeRoute: () -> MapActiveTrip? = { null },
    private val external: () -> Boolean = { false },
) {
    companion object {
        fun isEditRequest(text: String) = TripEditPolicy.isEditRequest(text)
    }

    data class Input(val active: String?, val version: Long, val visible: NavigationPanel?, val search: MapSearch?)
    private data class Candidate(
        val id: String, val target: NavigationTarget, val proof: EditEvidence? = null, val search: MapSearch? = null,
    )
    private sealed class RouteQuestion(val prompt: String) {
        data object Delete : RouteQuestion("要删除哪个途经点？")
        class Move(val move: TripEditor.MoveQuestion) : RouteQuestion(move.prompt)
        class Place(val placement: Placement, val choices: List<Candidate>, val category: MapAlongCategory?) :
            RouteQuestion(when (placement) {
                Placement.REPLACE -> "要替换哪个途经点？"
                Placement.BEFORE -> "要加在哪个途经点前面？"
                Placement.AFTER -> "要加在哪个途经点后面？"
                Placement.REMOVE_THEN_ADD -> "要先删除哪个途经点？"
            })
    }

    private class Draft(
        var key: String, var original: NavigationTrip, var base: MapActiveTrip?, val external: Boolean,
    ) {
        val id = UUID.randomUUID().toString()
        val points = original.waypoints.mapIndexed { i, p -> (base?.remainingWaypoints?.getOrNull(i)?.stopId ?: "via$i") to p }.toMap().toMutableMap()
        val editor = TripEditor(points.map { EditStop(it.key, it.value.name) }) { a, b ->
            val first = points.getValue(a.id)
            val second = points.getValue(b.id)
            first.latitude == second.latitude && first.longitude == second.longitude
        }
        val evidence = mutableMapOf<String, EditEvidence>()
        var replace: String? = null
        var asking = false
        var question: RouteQuestion? = null
        var listingRoute = false
        var choices = emptyList<Candidate>()
        val alternatives = mutableMapOf<String, List<Candidate>>()
        var remove: String? = null
        var startingSearch = false
        var searchId: String? = null
        val searching get() = startingSearch || searchId != null
        var awaitingProgress = false
        var before: String? = null
        var after: String? = null
        fun suspendSearch() {
            if (!searching) return
            startingSearch = false
            searchId = null
            asking = true
        }
        fun resetQuestion() {
            question = null
            listingRoute = false
            asking = false
            choices = emptyList()
            replace = null
            remove = null
            startingSearch = false
            searchId = null
            before = null
            after = null
        }
        fun route() = original.copy(waypoints = editor.stops.map { points.getValue(it.id) })
    }

    private fun newDraft(key: String, route: NavigationTrip) = Draft(key, route, activeRoute()?.takeIf {
        it.identity.key() == key && it.trip == route && it.remainingWaypoints.map { p -> p.target } == route.waypoints
    }, external())

    private fun MapTripIdentity.key() = "$tripId:$revision:$pathId"

    private data class Recent(val key: String, val trip: NavigationTrip, val added: NavigationTarget, val until: Long)
    private var recent: Recent? = null
    private var draft: Draft? = null
    private var switchRequest: (() -> String)? = null

    /** Discarding edits only admits a new proposal. It never authorizes replacing the active route. */
    @Synchronized fun startProposal(input: Input, destination: String, submit: () -> String): String {
        if (input.version != version || input.active != active()) return "行程已变化，请重新说明"
        val d = draft
        if (d == null) {
            clear()
            return submit()
        }
        if (now() >= expires || d.key != input.active) {
            clear()
            return "修改草稿已过期，请重新说明"
        }
        d.suspendSearch()
        return show(d, "还有未提交的途经点修改，放弃修改并查看前往${destination.ifBlank { "新地点" }}的行程吗？", switch = submit)
    }

    class Ticket(
        val pending: () -> Boolean,
        val finish: (verified: Boolean, submit: (onFailure: () -> Unit) -> String) -> String?,
    )

    private class Submitted(val question: NavigationPanel, val grant: TripEditPolicy.Snapshot, val draft: Draft) {
        val identity = question.identity
        val version = grant.version
        var claimed = false
    }

    @Synchronized private fun owns(attempt: Submitted) =
        submitted === attempt && !attempt.claimed && version == attempt.version && draft == null &&
            active() == attempt.draft.key && now() < expires

    @Synchronized private fun finishVerification(
        attempt: Submitted, verified: Boolean, submit: (() -> Unit) -> String,
    ): String? {
        if (!owns(attempt)) return null
        attempt.claimed = true
        val d = attempt.draft
        val route = remaining()
        if ((route != null && route != d.original) || activeRoute()?.trip?.let { it != d.original } == true) {
            clear()
            return "剩余行程已变化，请重新规划"
        }
        val current = TripEditPolicy.Current(active(), version, attempt.question.expectationId, now())
        val message = when {
            !verified -> "未能核实地点，已保留修改。请重新查询，原路线未修改"
            route == null -> "暂时无法核实剩余行程，已保留修改。请等待进度刷新后重新预览"
            TripEditPolicy.authorize(attempt.grant, current, attempt.grant.previewId) != TripEditPolicy.EditDecision.ALLOW ->
                "确认已过期，已保留修改。请重新预览"
            else -> return submit { submissionFailed(attempt.identity) }
        }
        submissionFailed(attempt.identity, message)
        return message
    }

    private var submitted: Submitted? = null
    private var version = 0L
    private var expires = 0L
    private var visibleUntil = 0L
    private var panel: NavigationPanel? = null
    private var visible: NavigationPanel? = null
    // A paused question can identify an explicitly named list, never an authorization.
    private var pausedList: NavigationPanel? = null

    /** Consume only the bound search or a verified passage on this very path. */
    @Synchronized fun routeUpdated(value: NavigationRouteSnapshot) {
        val d = draft ?: return
        if (now() >= expires) return clear()
        val next = value.active
        if (next == null) {
            if (active() == null) clear()
            return
        }
        activeRoute()?.let { if (next != it) return }
        if (next.identity.key() != active()) return
        if (d.key != next.identity.key()) {
            val base = d.base ?: return clear()
            val count = next.passedWaypoints.size - base.passedWaypoints.size
            val passed = base.remainingWaypoints.take(count.coerceAtLeast(0))
            if (count <= 0 || count > base.remainingWaypoints.size ||
                next.identity.tripId != base.identity.tripId || next.identity.pathId != base.identity.pathId ||
                next.identity.revision <= base.identity.revision ||
                next.passedWaypoints != base.passedWaypoints + passed ||
                next.remainingWaypoints != base.remainingWaypoints.drop(count) ||
                next.trip != d.original.copy(waypoints = d.original.waypoints.drop(count)) ||
                d.question != null || d.asking || d.searching || panel == null || switchRequest != null ||
                !d.editor.passPrefix(passed.map { it.stopId })) return clear()
            d.original = requireNotNull(next.trip)
            d.base = next
            d.key = next.identity.key()
            d.awaitingProgress = true
            show(d, "已通过途经点，正在核对剩余行程")
        }
        if (value.stopping != null) return clear()
        // Even a same-path recalculation invalidates the preview shown before verification was lost.
        if ((panel?.step == Step.PLANNING || panel?.step == Step.CONFIRM_TRIP) && remaining() == null) {
            d.awaitingProgress = true
            show(d, "正在重新核对剩余行程")
            return
        }
        if (d.awaitingProgress && remaining() == d.original) {
            d.awaitingProgress = false
            if (panel != null) plan(d)
        } else if (value.search == along()) {
            val listed = d.choices.firstOrNull()?.search
            when {
                d.searchId != null -> consumeSearch(d, value.search)
                listed != null && listed != value.search && switchRequest == null && panel != null -> searchFailed(d)
            }
        }
    }

    fun activeKey(): String? = active()

    @Synchronized fun capture(): Input {
        submitted?.let {
            if (now() >= expires || it.version != version || it.draft.key != active()) submitted = null
        }
        if (draft != null && (now() >= expires || draft?.key != active())) clear()
        return Input(active(), version, visible?.takeIf { now() < visibleUntil }, along())
    }

    @Synchronized fun facts(): Map<String, String> = buildMap {
        remaining()?.let { put("waypointCount", it.waypoints.size.toString()) }
        draft?.let { d ->
            put("draftRevision", d.editor.revision.toString())
            // With candidates on-device, the next turn is a selection, not another POI lookup.
            if (switchRequest == null && d.asking && d.choices.isEmpty())
                put("pendingEdit", if (d.replace == null) "ADD" else "REPLACE")
            d.editor.lastAction?.let { put("lastAction", it.take(60)) }
            d.editor.focused?.let { put("focusedStop", it.name.take(60)) }
            if (visible != null && now() < visibleUntil)
                put("expectation", if (switchRequest != null) "DISCARD_DRAFT" else panel!!.step.name)
        }
    }

    @Synchronized fun clear() {
        version++
        submitted = null
        switchRequest = null
        pausedList = null
        recent = null
        draft = null
        visible = null
        if (panel != null) publish(null)
        panel = null
    }

    /** Restore the edits, never the previous confirmation or its authorization. */
    @Synchronized fun submissionFailed(
        identity: TaskKey,
        message: String = "地图改线失败，已保留修改。可说重新预览",
    ) {
        val failed = submitted?.takeIf { it.identity == identity } ?: return
        submitted = null
        if (failed.version != version || draft != null || now() >= expires || failed.draft.key != active()) return
        if (remaining()?.let { it != failed.draft.original } == true) return clear()
        recent = null
        failed.draft.editor.submissionFailed()
        draft = failed.draft
        show(failed.draft, message)
    }

    @Synchronized fun pause(input: Input? = null) {
        if (input != null && (input.version != version || input.active != active())) return
        if (draft == null || panel == null) return
        switchRequest = null
        draft?.suspendSearch()
        pausedList = visible?.takeIf { it.options.isNotEmpty() && now() < visibleUntil }
        version++
        visible = null
        panel = null
        publish(null)
    }

    @Synchronized fun presented(value: NavigationPanel): Boolean {
        if (panel !== value) return false
        if (visible !== value) {
            visible = value
            visibleUntil = now() + 30_000
        }
        return true
    }

    @Synchronized fun fromMap(shown: NavigationRouteSnapshot, index: Int?): String? {
        val input = capture()
        val id = shown.active?.identity ?: return null
        if (input.active != "${id.tripId}:${id.revision}:${id.pathId}") return "导航行程已变化"
        if (index == null) return accept(input, "删除一个途经点", null)
        if (shown.search?.identity != id || input.search != shown.search) return "请重新搜索沿途地点"
        val point = shown.search?.results?.getOrNull(index)?.target ?: return "该地点已失效"
        val route = remaining() ?: return "暂时无法核实剩余行程"
        val d = draft ?: newDraft(input.active, route)
        val indexInDraft = d.choices.indexOfFirst {
            it.search == shown.search && it.id == "${shown.search?.operationId}:$index"
        }
        if (indexInDraft >= 0) {
            if (input.visible?.options?.getOrNull(indexInDraft)?.first != d.choices[indexInDraft].id)
                return "请先查看最新候选再选择"
            return choose(d, indexInDraft)
        }
        return addMapPoint(d, point)
    }

    private fun addMapPoint(d: Draft, point: NavigationTarget): String {
        if (d.searching || d.question != null || d.choices.isNotEmpty() || d.remove != null ||
            d.replace != null || d.before != null || d.after != null || switchRequest != null)
            return "请从当前修改候选中选择"
        return add(d, point)
    }

    @Synchronized fun click(value: NavigationPanel, id: String?): String? {
        if (panel !== value) return null
        val input = capture()
        if (input.visible !== value) return "问题已过期，请重新确认"
        val text = when (id) {
            null -> if (switchRequest == null) "取消修改" else "继续修改"
            value.confirm -> if (switchRequest == null) "确认修改" else "放弃修改"
            else -> {
                val index = value.options.indexOfFirst { it.first == id }
                if (index < 0) return "该选项已失效，请重新选择"
                "第${index + 1}个"
            }
        }
        return accept(input, text, null)
    }

    private fun show(d: Draft, msg: String, options: List<Pair<String,String>> = emptyList(),
                     step: Step = Step.DETAILS, switch: (() -> String)? = null, listingRoute: Boolean = false): String {
        switchRequest = switch
        d.listingRoute = listingRoute
        visible = null
        pausedList = null
        val identity = TaskKey(d.id, d.id, (++version).toInt())
        panel = NavigationPanel(identity, "edit-$version", msg, options,
            if (switch != null) "放弃修改" else if (step == Step.CONFIRM_TRIP) "确认修改" else null,
            step, null, false, cancelLabel = if (switch == null) "取消草稿" else "保留修改")
        publish(panel)
        return msg
    }

    private fun plan(d: Draft): String {
        val trip = d.route()
        if (trip == d.original) {
            clear()
            return if (d.external) "修改已撤销，未重新发起路线" else "修改已撤销，继续原路线"
        }
        val order = (trip.waypoints + trip.destination).joinToString("，再到") { it.name }
        val pending = show(d, if (d.external) "正在核对待发送的站点" else "拟先到$order，正在预览路线", step = Step.PLANNING)
        val expected = version
        preview(d.key, trip) { summary ->
            synchronized(this) {
                if (expected == version && active() == d.key && now() < expires) {
                    when {
                        summary == null -> show(d, "无法核对新路线，原导航保持不变。可说重新预览")
                        d.external -> {
                            // The external map reports neither current progress nor arrival. Never
                            // infer that the user still intends to visit every previously sent stop.
                            val via = if (trip.waypoints.isEmpty()) "不经过其他站点" else
                                "请核对剩余途经点，" + trip.waypoints.joinToString("，再到") { it.name } + "。已过的站点请先删除"
                            show(d, "$via。终点是${trip.destination.name}。确认重新发起高德路线吗？", step = Step.CONFIRM_TRIP)
                        }
                        else -> show(d, "先到$order。$summary，确认修改吗？", step = Step.CONFIRM_TRIP)
                    }
                }
            }
        }
        return panel?.prompt ?: pending
    }

    private fun select(d: Draft, item: Candidate): String {
        if (item.search != null && item.search != along()) return searchFailed(d)
        return add(d, item.target, item.proof)
    }

    private fun add(d: Draft, point: NavigationTarget, evidence: EditEvidence? = null): String {
        if ((d.route().waypoints + d.original.destination).any {
                it.latitude == point.latitude && it.longitude == point.longitude
            }) return "该地点已在行程中"
        draft = d
        expires = now() + 300_000
        val id = UUID.randomUUID().toString()
        val before = d.editor.revision
        val stop = EditStop(id, point.name)
        val feedback = d.remove?.let { d.editor.removeThenAdd(it, stop) } ?: d.editor.add(stop, d.replace, d.after, d.before)
        if (before == d.editor.revision) {
            d.resetQuestion()
            return show(d, feedback)
        }
        d.points[id] = point
        d.alternatives[id] = d.choices.filter { it.target != point }
        if (evidence != null) d.evidence[id] = evidence
        d.resetQuestion()
        return plan(d)
    }

    private fun askRoute(d: Draft, question: RouteQuestion): String {
        d.resetQuestion()
        d.question = question
        val options = d.editor.stops.map { it.id to it.name }
        val labels = options.mapIndexed { i, p -> "第${i + 1}个${p.second}" }.joinToString("，")
        return show(d, "$labels，${question.prompt}", options)
    }

    private fun choose(d: Draft, index: Int): String {
        expires = now() + 300_000
        val command = when (val q = d.question) {
            null -> return select(d, d.choices[index])
            RouteQuestion.Delete -> "删除第${index + 1}个"
            is RouteQuestion.Move -> q.move.answers[index]
            is RouteQuestion.Place -> {
                val id = d.editor.stops[index].id
                d.resetQuestion()
                when (q.placement) {
                    Placement.REPLACE -> d.replace = id
                    Placement.BEFORE -> d.before = id
                    Placement.AFTER -> d.after = id
                    Placement.REMOVE_THEN_ADD -> d.remove = id
                }
                return resolvePlace(d, q.choices, q.category)
            }
        }
        d.editor.moveQuestion(command)?.let { return askRoute(d, RouteQuestion.Move(it)) }
        val before = d.editor.revision
        val result = d.editor.edit(command)
        if (before == d.editor.revision) return show(d, result ?: "请重新选择", d.editor.stops.map { it.id to it.name })
        d.resetQuestion()
        return plan(d)
    }

    private fun answerList(d: Draft, text: String, shown: NavigationPanel?): String? {
        val options = when {
            d.question != null -> d.editor.stops.map { it.id to it.name }
            d.choices.isNotEmpty() -> d.choices.map { it.id to it.target.name }
            else -> return null
        }
        val resume = Regex("刚才(?:那个|的)?(.+?)[，,]?(?:选|选择)第([一二三四五12345])(?:个|家|站)?").matchEntire(text)
        if (text in setOf("好", "好的", "确认", "确认修改", "嗯", "就这样", "换一家", "继续修改")) return null
        val name = text.removePrefix("选择").removePrefix("选")
        if (name.length < 2 && options.none { it.second == name }) return null
        val matches = options.indices.filter { name.isNotBlank() && options[it].second.contains(name) }
        if (resume == null && (shown == null || matches.isEmpty())) return null
        val index = if (resume == null) matches.singleOrNull() else {
            val anchor = resume.groupValues[1]
            val i = "一二三四五12345".indexOf(resume.groupValues[2]) % 5
            i.takeIf { options.getOrNull(it)?.second?.contains(anchor) == true }
        }
        val question = shown ?: pausedList?.takeIf { now() < visibleUntil && panel == null }
        // A repeated shared name asks for clarification on the existing list.
        // Keep its original identity, order, evidence and listening deadline.
        if (index == null && shown != null && shown.options == options) return shown.prompt
        if (index == null || question?.options != options) {
            val labels = options.mapIndexed { i, option -> "第${i + 1}个${option.second}" }.joinToString("，")
            return show(d, "$labels，请重新选择", options)
        }
        return choose(d, index)
    }

    @Synchronized fun accept(input: Input, raw: String, offer: Trip?): String? {
        val utterance = raw.trim().replace("途径点", "途经点").trimEnd('。','！','？')
            .removePrefix("请").removePrefix("帮我")
        val displayed = input.visible?.takeIf { it === panel && it.options.isNotEmpty() &&
            input.version == version && input.active == active() && now() < visibleUntil && now() < expires }
        val text = if (displayed != null) DialogActResolver.normalizeCandidateAnswer(utterance) else utterance
        if (displayed != null) DialogActResolver.reminder(displayed.prompt, text)?.let { return it }
        if (text.isBlank() || Regex("翻译|怎么说|他说|她说|[“”「」《》]|不要删|别删|不要加|别加").containsMatchIn(text)) return null
        val intent = TripEditPolicy.classify(text) ?: return null
        val namedChange = intent.namedChange
        val adding = intent.adding
        val compound = intent.placement == Placement.REMOVE_THEN_ADD
        val replacing = intent.placement == Placement.REPLACE && namedChange == null
        if (Regex("别走高速|不走高速|不要走高速|避开高速|高速优先|躲避拥堵|少收费|不要收费").containsMatchIn(text) &&
            (draft != null || adding || replacing || compound || text.contains("途经点"))) {
            return "本次修改无法同时验证新路线要求，请单独规划行程"
        }
        val passed = if (external()) TripEditPolicy.passedStation(text) else null
        val explicit = isEditRequest(text) || text == "现在还有哪几站" || adding || compound || passed != null
        if (input.version != version || input.active != active()) return if (explicit || input.visible != null) "行程已变化，请重新确认" else null
        if (draft != null && (now() >= expires || draft?.key != active())) {
            clear()
            return "行程或草稿已过期，请重新说明"
        }
        if (draft == null && !explicit) return null
        val previousChoice = text in setOf("上一个", "上一站", "选上一个")
        val last = TripEditPolicy.lastChoice(text)
        val ordinal = TripEditPolicy.ordinal(if (draft?.question != null) text.removeSuffix("途经点") else text)
        if (draft != null && !explicit && panel == null && (last || ordinal != null))
            return "请先说继续修改，再选择途经点"
        if (TripEditPolicy.otherBusiness(text)) {
            pause()
            return null
        }
        if (input.active == null && !text.contains("途经点") && !adding) return null
        val key = input.active ?: return "当前无法确认应用内导航，请在地图中操作"
        switchRequest?.let { submit ->
            if (text in setOf("确认", "确认放弃", "放弃修改", "好的", "好")) {
                if (input.visible == null || input.visible !== panel || now() >= visibleUntil)
                    return "请重新说明新行程，原修改仍保留"
                clear()
                return submit()
            }
            if (text in setOf("取消", "算了", "不放弃", "保留修改", "继续修改", "不要")) {
                pause()
                return accept(capture(), "继续修改", null)
            }
            if (!explicit) {
                pause()
                return null
            }
        }
        if (panel == null && text in setOf("好", "好的", "确认", "嗯", "就这样", "取消", "算了")) return null
        if (draft != null && text in setOf("取消","取消修改","算了","按原来的走","还是按原来的走","不用导航了","取消添加","取消导航")) {
            val wasExternal = draft?.external == true
            clear()
            return if (wasExternal) "已取消修改，未重新发起路线" else "已取消修改，继续原路线"
        }
        if (draft != null && !explicit && text !in setOf("确认","好","好的","嗯","确认修改","就这样") &&
            Regex("天气|空调|车窗|播放|下一首|音量").containsMatchIn(text)) {
            pause()
            return null
        }
        val route = remaining() ?: return if (explicit || draft != null) "暂时无法核实剩余行程，请在地图中确认" else null
        val d = draft ?: newDraft(key, route)
        if (d.awaitingProgress) return "请等待核对剩余行程后重新预览"
        val shown = input.visible != null && input.visible === panel && now() < visibleUntil
        if (draft != null && !explicit && !last && !previousChoice && ordinal == null) {
            answerList(d, text, if (shown) input.visible else null)?.let { return it }
        }
        if (d.asking && !explicit && !last && ordinal == null && offer != null &&
            (!shown || input.visible?.step != Step.NEED_STOP || text.startsWith("导航"))) {
            if (text.startsWith("导航")) return null
            // A cloud lookup during a follow-up cannot replace or hide a displayed choice.
            if (displayed != null && d.choices.isNotEmpty()) return displayed.prompt
            pause()
            return "请重新说明要添加的地点"
        }
        if (text in setOf("继续修改","继续修改行程","继续修改导航") && draft != null) {
            expires = now() + 300_000
            if (d.searching) return "正在搜索沿途地点"
            if (d.choices.isNotEmpty()) return show(d, "请选择途经点", d.choices.map { it.id to it.target.name })
            if (d.asking) return show(d, "请说要途经的地点", step = Step.NEED_STOP)
            d.question?.let { return askRoute(d, it) }
            return plan(d)
        }
        if (draft != null && (text in setOf("确认","确认修改","好的","好","就这样","嗯") ||
                d.external && text in setOf("确认重新发起", "确认重新规划", "确认重新发起高德路线"))) {
            val question = input.visible
            if (!shown || question?.step != Step.CONFIRM_TRIP) return "请先查看最新路线并确认"
            val snapshot = TripEditPolicy.Snapshot(d.key, input.version, question.expectationId, minOf(expires, visibleUntil))
            val displayedPreview = TripEditPolicy.Current(active(), version, panel?.expectationId, now())
            if (route != d.original || TripEditPolicy.authorize(snapshot, displayedPreview, question.expectationId) !=
                TripEditPolicy.EditDecision.ALLOW) return "行程已变化，请重新确认"
            val trip = d.route()
            val added = trip.waypoints.filterNot { it in route.waypoints }.singleOrNull()
            val refs = d.editor.stops.mapNotNull { d.evidence[it.id] }
            clear()
            if (added != null) recent = Recent(key, trip, added, now() + 120_000)
            val ticket = version
            d.editor.submitted()
            // Clearing consumes the displayed version. Only this submission may survive the lookup.
            val grant = snapshot.copy(version = ticket)
            val attempt = Submitted(question, grant, d)
            submitted = attempt
            commit(key, trip, refs, question.identity, Ticket(
                pending = { owns(attempt) },
                finish = { verified, submit -> finishVerification(attempt, verified, submit) },
            ))
            return if (d.external) "正在核对站点，准备重新发起高德路线" else "正在核对修改后的路线"
        }
        val number = if (previousChoice && draft != null) {
            val index = d.editor.stops.indexOfFirst { it.id == d.editor.focused?.id }
            if (!shown || d.question == null || index <= 0) return "请说列表中的序号或地点名称"
            index - 1
        } else if (last) {
            input.visible?.options?.takeIf { shown && it.isNotEmpty() }?.lastIndex ?: return "请明确要修改的途经点"
        } else ordinal
        if (number != null && adding && d.choices.isEmpty()) {
            val search = input.search
            if (search == null || search != along()) return "请先搜索沿途地点"
            val identity = search.identity
            if (key != "${identity.tripId}:${identity.revision}:${identity.pathId}") return "沿途地点已过期"
            val point = search.results?.getOrNull(number)?.target ?: return "没有这个沿途地点"
            return addMapPoint(d, point)
        }
        if (number != null) {
            val id = input.visible?.options?.getOrNull(number)?.first
            val expected = if (d.question != null) d.editor.stops.getOrNull(number)?.id
                else d.choices.getOrNull(number)?.id
            if (!shown || id == null || id != expected) return "请明确要修改的途经点"
            return choose(d, number)
        }
        val before = d.editor.revision
        var deletion = TripEditPolicy.askDelete(text)
        val previous = recent?.takeIf { it.until > now() && it.trip == route && it.key != key &&
            it.key.substringBefore(':') == key.substringBefore(':') }
        val editText = when {
            // Only skip the named stop in this draft. An external handoff has no passage callback.
            passed != null -> "删除$passed"
            switchRequest == null && (d.question == RouteQuestion.Delete || d.listingRoute) && shown && TripEditPolicy.clearAnswer(text) ->
                "清空途经点"
            draft == null && previous != null && text in setOf("刚才那个不要了", "刚才加的那个不要了", "刚加的那个删了", "删除刚才加的途经点") ->
                "删除第${route.waypoints.indexOf(previous.added) + 1}个"
            else -> text
        }
        val edit = if (deletion || adding || replacing || compound) null else d.editor.edit(editText) { deletion = true }
        val list = text in setOf("有哪些途经点","现在还有哪些途经点","现在还有哪几站","查看途经点")
        val retry = text == "重新预览" && draft != null
        val change = namedChange != null || (text == "换一家" && draft != null)
        if (!explicit && !list && !retry && !change && edit == null && !(d.asking && offer != null)) {
            if (offer == null) pause()
            return null
        }
        draft = d
        expires = now() + 300_000
        if (deletion || list) {
            d.resetQuestion()
            val options = d.editor.stops.map { it.id to it.name }
            if (options.isEmpty()) return show(d, if (d.external) "记录中没有途经点，终点是${route.destination.name}" else "没有剩余途经点")
            if (deletion) return askRoute(d, RouteQuestion.Delete)
            val names = options.mapIndexed { i, p -> "第"+(i+1)+"个"+p.second }.joinToString("，")
            val prefix = if (d.external) "无法读取高德实时进度，当前记录为" else ""
            return show(d, prefix + names + "，终点是" + route.destination.name, listingRoute = true)
        }
        if (retry) {
            d.resetQuestion()
            return plan(d)
        }
        if (edit != null) {
            d.resetQuestion()
            if (before == d.editor.revision) {
                d.editor.moveQuestion(editText)?.let { return askRoute(d, RouteQuestion.Move(it)) }
                return show(d, edit)
            }
            return plan(d)
        }
        if (!adding && !change && !replacing && !compound && !d.asking) return show(d,"请说明要修改哪个途经点")
        if (TripEditPolicy.askAdd(text)) {
            d.resetQuestion()
            return askPlace(d, emptyList())
        }
        val stop = offer?.stops?.singleOrNull()
        val ref = offer?.queryRef
        val choices = if (stop == null || ref == null || offer.requirements.isNotEmpty() || offer.preferences.isNotEmpty()) emptyList()
            else stop.choices.filter { it.evidenceRef != null && it.point.crs == Crs.GCJ02 }.map {
                Candidate(it.id, NavigationTarget(it.name, it.point.lat, it.point.lon), EditEvidence(ref, stop.id, it))
            }
        if (!adding && !change && !replacing && !compound) return askPlace(d, choices)
        d.resetQuestion()
        val reference = intent.reference
        val query = intent.query
        val addedPlace = intent.addedPlace
        val category = categoryFor(query ?: addedPlace)
        if (reference != null && d.editor.ambiguous(reference)) {
            val placement = requireNotNull(intent.placement)
            return askRoute(d, RouteQuestion.Place(placement, choices, category))
        }
        if (reference != null || change) {
            val target = if (reference == null) d.editor.focused else d.editor.resolve(reference)
            if (target == null) return show(d, "请说明要修改哪一站")
            when (intent.placement) {
                Placement.BEFORE -> d.before = target.id
                Placement.AFTER -> d.after = target.id
                Placement.REMOVE_THEN_ADD -> d.remove = target.id
                else -> d.replace = target.id
            }
            if (change && namedChange == null) {
                val alternatives = d.alternatives[target.id].orEmpty()
                if (alternatives.isNotEmpty()) return askPlace(d, alternatives)
                val inferred = MapAlongCategory.entries.singleOrNull { target.name.contains(it.label) }
                return resolvePlace(d, choices, inferred)
            }
        }
        if (d.external && choices.isEmpty() && (!query.isNullOrBlank() || !addedPlace.isNullOrBlank())) {
            d.asking = true
            d.choices = emptyList()
            return show(d, "没有查到可确认的地点，请补充城市和地点全名，原路线保持不变", step = Step.NEED_STOP)
        }
        return resolvePlace(d, choices, category)
    }

    private fun categoryFor(query: String?): MapAlongCategory? {
        val name = query?.removePrefix("一")?.removePrefix("个")?.removePrefix("家")?.removeSuffix("吧")
        if (name == "厕所" || name == "卫生间") return MapAlongCategory.TOILET
        return MapAlongCategory.entries.firstOrNull { it.label == name }
    }

    private fun resolvePlace(d: Draft, choices: List<Candidate>, category: MapAlongCategory?): String {
        if (d.external || category == null || searchAlong == null) return askPlace(d, choices)
        val previous = along()?.operationId
        val pending = show(d, "正在搜索沿途${category.label}")
        val ticket = version
        d.startingSearch = true
        fun valid() = synchronized(this) {
            version == ticket && draft === d && d.startingSearch && active() == d.key && now() < expires
        }
        searchAlong.invoke(category, ::valid) { result ->
            synchronized(this) {
                if (!valid()) return@synchronized
                d.startingSearch = false
                val search = result?.takeIf {
                    it.operationId != previous && it.identity.key() == d.key && it == along()
                }
                d.searchId = search?.operationId
                consumeSearch(d, search)
            }
        }
        return panel?.prompt ?: pending
    }

    private fun searchFailed(d: Draft): String {
        d.searchId = null
        d.choices = emptyList()
        d.asking = true
        return show(d, "未找到可用的沿途地点，原草稿未变。请说要途经的地点", step = Step.NEED_STOP)
    }

    private fun consumeSearch(d: Draft, search: MapSearch?): String? {
        if (search == null || search.operationId != d.searchId || search.identity.key() != d.key) return searchFailed(d)
        val results = search.results ?: return null
        d.searchId = null
        if (results.isEmpty()) return searchFailed(d)
        return askPlace(d, results.mapIndexed { index, result ->
            Candidate("${search.operationId}:$index", result.target, search = search)
        })
    }

    private fun askPlace(d: Draft, choices: List<Candidate>): String {
        d.asking = true
        val existing = d.route().waypoints + d.original.destination
        d.choices = choices.filterNot { candidate ->
            existing.any { it.latitude == candidate.target.latitude && it.longitude == candidate.target.longitude }
        }
        if (choices.isNotEmpty() && d.choices.isEmpty()) return show(d, "该地点已在行程中，请换一个地点", step = Step.NEED_STOP)
        if (d.choices.isEmpty()) return show(d,"请说要途经的地点", step = Step.NEED_STOP)
        if (d.choices.size == 1) return select(d, d.choices.single())
        val names = d.choices.mapIndexed { i, choice -> "第"+(i+1)+"个"+choice.target.name }
        val prefix = if (d.external) "以下候选未核实是否沿途。" else ""
        return show(d, prefix + names.joinToString("，")+"，请选择", d.choices.map { it.id to it.target.name })
    }
}
