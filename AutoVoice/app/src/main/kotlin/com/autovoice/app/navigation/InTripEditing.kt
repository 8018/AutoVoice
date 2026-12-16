package com.autovoice.app.navigation

import com.autovoice.navigation.*
import com.autovoice.voicebusiness.dialog.TaskIdentity
import com.autovoice.voicebusiness.navigation.*
import java.util.UUID

internal data class EditEvidence(val query: String, val stop: String, val place: Place)

/** One draft bound to one physical route. Only the rendered, unexpired preview can authorize a change. */
internal class InTripEditing(
    private val active: () -> String?,
    private val remaining: () -> NavigationTrip?,
    private val publish: (NavigationPanel?) -> Unit,
    private val preview: (String, NavigationTrip, (String?) -> Unit) -> Unit,
    private val commit: (String, NavigationTrip, List<EditEvidence>, TaskIdentity, () -> Boolean) -> Unit,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val along: () -> MapSearch? = { null },
) {
    companion object {
        private val addCommand = Regex("^(?:再|中途|沿途|顺路|路上|帮我|给我)*(?:添加|加一个|加个|加一站|加上|增加|新增|插入|顺路去|顺便去|中途去|途经(?!点)|先去一下|去趟)|加为途经点|加进去")
        fun isEditRequest(text: String) = addCommand.containsMatchIn(text) ||
            Regex("途[径经]点|删|移除|去掉|不去了|不要了|移到|移动到|放到|放在|挪到|排到|排在|换成|改成|改为").containsMatchIn(text)
        private val askDelete = Regex("(?:再)?(?:删除|删掉|删|移除|去掉)(?:一个|个|哪个)?途经点吧?")
        private val clearAnswer = Regex("(?:全部|全都|都)(?:删掉|删除|删了|移除|不要了|清空)吧?")
        private val lastChoice = Regex("(?:选择|选|就)?最后一[个家站]吧?")
        private val ordinalChoice = Regex("(?:把|选择|选|就)?第?([一二三四五12345])(?:个|家|站)?(?:加为途经点|加进去|吧)?")
    }

    data class Input(val active: String?, val version: Long, val visible: NavigationPanel?, val search: MapSearch?)
    private sealed class RouteQuestion(val prompt: String) {
        data object Delete : RouteQuestion("要删除哪个途经点？")
        class Move(val move: TripEditor.MoveQuestion) : RouteQuestion(move.prompt)
        class Place(val replace: Boolean, val choices: List<EditEvidence>) :
            RouteQuestion(if (replace) "要替换哪个途经点？" else "要加在哪个途经点后面？")
    }

    private class Draft(val key: String, val original: NavigationTrip) {
        val id = UUID.randomUUID().toString()
        val points = original.waypoints.mapIndexed { i, p -> "via$i" to p }.toMap().toMutableMap()
        val editor = TripEditor(points.map { EditStop(it.key, it.value.name) }) { a, b ->
            val first = points.getValue(a.id)
            val second = points.getValue(b.id)
            first.latitude == second.latitude && first.longitude == second.longitude
        }
        val evidence = mutableMapOf<String, EditEvidence>()
        var replace: String? = null
        var asking = false
        var question: RouteQuestion? = null
        var choices = emptyList<EditEvidence>()
        var alternatives = emptyList<EditEvidence>()
        var after: String? = null
        fun resetQuestion() {
            question = null
            asking = false
            choices = emptyList()
            replace = null
            after = null
        }
        fun route() = original.copy(waypoints = editor.stops.map { points.getValue(it.id) })
    }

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
        return show(d, "还有未提交的途经点修改，放弃修改并查看前往${destination.ifBlank { "新地点" }}的行程吗？", switch = submit)
    }

    private data class Submitted(val identity: TaskIdentity, val version: Long, val draft: Draft)
    private var submitted: Submitted? = null
    private var version = 0L
    private var expires = 0L
    private var visibleUntil = 0L
    private var panel: NavigationPanel? = null
    private var visible: NavigationPanel? = null
    // A paused question can identify an explicitly named list, never an authorization.
    private var pausedList: NavigationPanel? = null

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
            if (switchRequest == null && d.asking) put("pendingEdit", if (d.replace == null) "ADD" else "REPLACE")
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
        identity: TaskIdentity,
        message: String = "地图改线失败，已保留修改。可说重新预览",
    ) {
        val failed = submitted?.takeIf { it.identity == identity } ?: return
        submitted = null
        if (failed.version != version || draft != null || now() >= expires || failed.draft.key != active()) return
        recent = null
        draft = failed.draft
        show(failed.draft, message)
    }

    @Synchronized fun pause() {
        if (draft == null || panel == null) return
        switchRequest = null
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
        val d = draft ?: Draft(input.active, route)
        draft = d
        expires = now() + 300_000
        d.resetQuestion()
        return add(d, point)
    }

    @Synchronized fun click(value: NavigationPanel, id: String?): String? {
        if (panel !== value) return null
        val input = capture()
        if (input.visible !== value) return "问题已过期，请重新确认"
        val text = when (id) {
            null -> if (switchRequest == null) "取消修改" else "继续修改"
            value.confirm -> if (switchRequest == null) "确认修改" else "放弃修改"
            else -> "第" + (value.options.indexOfFirst { it.first == id } + 1) + "个"
        }
        return accept(input, text, null)
    }

    private fun show(d: Draft, msg: String, options: List<Pair<String,String>> = emptyList(),
                     step: Step = Step.DETAILS, switch: (() -> String)? = null): String {
        switchRequest = switch
        visible = null
        pausedList = null
        val identity = TaskIdentity(d.id, d.id, ++version)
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
            return "修改已撤销，继续原路线"
        }
        val order = (trip.waypoints + trip.destination).joinToString("，再到") { it.name }
        val pending = show(d, "拟先到$order，正在预览路线", step = Step.PLANNING)
        val expected = version
        preview(d.key, trip) { summary ->
            synchronized(this) {
                if (expected == version && active() == d.key && now() < expires) {
                    if (summary == null) show(d, "无法核对新路线，原导航保持不变。可说重新预览")
                    else show(d, "先到$order。$summary，确认修改吗？", step = Step.CONFIRM_TRIP)
                }
            }
        }
        return panel?.prompt ?: pending
    }

    private fun select(d: Draft, item: EditEvidence): String {
        val place = item.place
        val point = place.point
        if (point.crs != Crs.GCJ02) return "地点坐标需要重新核实"
        return add(d, NavigationTarget(place.name, point.lat, point.lon), item)
    }

    private fun add(d: Draft, point: NavigationTarget, evidence: EditEvidence? = null): String {
        if ((d.route().waypoints + d.original.destination).any {
                it.latitude == point.latitude && it.longitude == point.longitude
            }) return "该地点已在行程中"
        val id = UUID.randomUUID().toString()
        val before = d.editor.revision
        val feedback = d.editor.add(EditStop(id, point.name), d.replace, d.after)
        if (before == d.editor.revision) return feedback
        d.points[id] = point
        d.alternatives = d.choices.filter { it != evidence }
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
                if (q.replace) d.replace = id else d.after = id
                return askPlace(d, q.choices)
            }
        }
        d.editor.moveQuestion(command)?.let { return askRoute(d, RouteQuestion.Move(it)) }
        val before = d.editor.revision
        val result = d.editor.edit(command)
        if (before == d.editor.revision) return show(d, result ?: "请重新选择", d.editor.stops.map { it.id to it.name })
        d.resetQuestion()
        d.alternatives = emptyList()
        return plan(d)
    }

    private fun answerList(d: Draft, text: String, shown: NavigationPanel?): String? {
        val options = when {
            d.question != null -> d.editor.stops.map { it.id to it.name }
            d.choices.isNotEmpty() -> d.choices.map { it.place.id to it.place.name }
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
        if (index == null || question?.options != options) {
            val labels = options.mapIndexed { i, option -> "第${i + 1}个${option.second}" }.joinToString("，")
            return show(d, "$labels，请重新选择", options)
        }
        return choose(d, index)
    }

    @Synchronized fun accept(input: Input, raw: String, offer: Trip?): String? {
        val text = raw.trim().replace("途径点", "途经点").trimEnd('。','！','？')
            .removePrefix("请").removePrefix("帮我")
        if (text.isBlank() || Regex("翻译|怎么说|他说|她说|[“”「」《》]|不要删|别删|不要加|别加").containsMatchIn(text)) return null
        val insertion = Regex("^(?:在)?([^，,。！？]+?)(?:之后|后面|后)[，,]?再?(?:加|去)(.+)$").matchEntire(text)
        if (insertion != null && Regex("(?:早饭|早餐|午饭|午餐|晚饭|晚餐|下班|开会|散会)$")
                .containsMatchIn(insertion.groupValues[1])) return null
        val compound = Regex("^(?:把)?(.+?)(?:不要了|不去了|删掉)[，,]?再(?:帮我)?(?:找|加|去)(.+)$").matchEntire(text)
        val adding = addCommand.containsMatchIn(text) || insertion != null
        val replacing = Regex("^(?:把)?(.+?)(?:换成|改成|改为)(.+)$").matchEntire(text)
        if (Regex("别走高速|不走高速|不要走高速|避开高速|高速优先|躲避拥堵|少收费|不要收费").containsMatchIn(text) &&
            (draft != null || adding || replacing != null || text.contains("途经点"))) {
            return "本次修改无法同时验证新路线要求，请单独规划行程"
        }
        val explicit = isEditRequest(text) || text == "现在还有哪几站" || adding || compound != null
        if (input.version != version || input.active != active()) return if (explicit || input.visible != null) "行程已变化，请重新确认" else null
        if (draft != null && (now() >= expires || draft?.key != active())) {
            clear()
            return "行程或草稿已过期，请重新说明"
        }
        if (draft == null && !explicit) return null
        val previousChoice = text in setOf("上一个", "上一站", "选上一个")
        val last = lastChoice.matches(text)
        val ordinal = ordinalChoice.matchEntire(text)
        if (draft != null && !explicit && panel == null && (last || ordinal != null))
            return "请先说继续修改，再选择途经点"
        if (draft == null && !text.contains("途经点") &&
            Regex("闹钟|日程|联系人|歌词|播放列表|车窗|空调|音乐|备忘录|消息").containsMatchIn(text)) return null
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
            clear()
            return "已取消修改，继续原路线"
        }
        if (draft != null && !explicit && text !in setOf("确认","好","好的","嗯","确认修改","就这样") &&
            Regex("天气|空调|车窗|播放|下一首|音量").containsMatchIn(text)) {
            pause()
            return null
        }
        val route = remaining() ?: return if (explicit || draft != null) "暂时无法核实剩余行程，请在地图中确认" else null
        val d = draft ?: Draft(key, route)
        val shown = input.visible != null && input.visible === panel && now() < visibleUntil
        if (draft != null && !explicit && !last && !previousChoice && ordinal == null) {
            answerList(d, text, if (shown) input.visible else null)?.let { return it }
        }
        if (d.asking && !explicit && !last && ordinal == null && offer != null &&
            (!shown || input.visible?.step != Step.NEED_STOP || text.startsWith("导航"))) {
            if (text.startsWith("导航")) return null
            pause()
            return "请重新说明要添加的地点"
        }
        if (text in setOf("继续修改","继续修改行程","继续修改导航") && draft != null) {
            expires = now() + 300_000
            if (d.choices.isNotEmpty()) return show(d, "请选择途经点", d.choices.map { it.place.id to it.place.name })
            if (d.asking) return show(d, "请说要途经的地点", step = Step.NEED_STOP)
            d.question?.let { return askRoute(d, it) }
            return plan(d)
        }
        if (draft != null && text in setOf("确认","确认修改","好的","好","就这样","嗯")) {
            val question = input.visible
            if (!shown || question?.step != Step.CONFIRM_TRIP) return "请先查看最新路线并确认"
            val trip = d.route()
            val added = trip.waypoints.filterNot { it in route.waypoints }.singleOrNull()
            val refs = d.editor.stops.mapNotNull { d.evidence[it.id] }
            clear()
            if (added != null) recent = Recent(key, trip, added, now() + 120_000)
            val ticket = version
            submitted = Submitted(question.identity, ticket, d)
            commit(key, trip, refs, question.identity) {
                synchronized(this) { version == ticket && active() == key && now() < visibleUntil }
            }
            return "正在核对修改后的路线"
        }
        val number = if (previousChoice && draft != null) {
            val index = d.editor.stops.indexOfFirst { it.id == d.editor.focused?.id }
            if (!shown || d.question == null || index <= 0) return "请说列表中的序号或地点名称"
            index - 1
        } else if (last) {
            input.visible?.options?.takeIf { shown && it.isNotEmpty() }?.lastIndex ?: return "请明确要修改的途经点"
        } else ordinal?.groupValues?.get(1)?.let { "一二三四五12345".indexOf(it) % 5 }
        if (number != null && adding && d.choices.isEmpty()) {
            val search = input.search
            if (search == null || search != along()) return "请先搜索沿途地点"
            val identity = search.identity
            if (key != "${identity.tripId}:${identity.revision}:${identity.pathId}") return "沿途地点已过期"
            val point = search.results?.getOrNull(number)?.target ?: return "没有这个沿途地点"
            draft = d
            expires = now() + 300_000
            return add(d, point)
        }
        if (number != null) {
            val id = input.visible?.options?.getOrNull(number)?.first
            val expected = if (d.question != null) d.editor.stops.getOrNull(number)?.id
                else d.choices.getOrNull(number)?.place?.id
            if (!shown || id == null || id != expected) return "请明确要修改的途经点"
            return choose(d, number)
        }
        val before = d.editor.revision
        var deletion = askDelete.matches(text)
        val previous = recent?.takeIf { it.until > now() && it.trip == route && it.key != key &&
            it.key.substringBefore(':') == key.substringBefore(':') }
        val editText = when {
            d.question == RouteQuestion.Delete && shown && input.visible?.options?.isNotEmpty() == true && clearAnswer.matches(text) ->
                "清空途经点"
            draft == null && previous != null && text in setOf("刚才那个不要了", "刚才加的那个不要了", "刚加的那个删了", "删除刚才加的途经点") ->
                "删除第${route.waypoints.indexOf(previous.added) + 1}个"
            else -> text
        }
        val edit = if (deletion || adding || replacing != null || compound != null) null else d.editor.edit(editText) { deletion = true }
        val list = text in setOf("有哪些途经点","现在还有哪些途经点","现在还有哪几站","查看途经点")
        val retry = text == "重新预览" && draft != null
        val change = text == "换一家" && draft != null
        if (!explicit && !list && !retry && !change && edit == null && !(d.asking && offer != null)) {
            if (offer == null) pause()
            return null
        }
        draft = d
        expires = now() + 300_000
        if (deletion || list) {
            d.resetQuestion()
            val options = d.editor.stops.map { it.id to it.name }
            if (options.isEmpty()) return show(d, "没有剩余途经点")
            if (deletion) return askRoute(d, RouteQuestion.Delete)
            val names = options.mapIndexed { i, p -> "第"+(i+1)+"个"+p.second }.joinToString("，")
            return show(d, names + "，终点是"+route.destination.name)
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
            d.alternatives = emptyList()
            return plan(d)
        }
        if (!adding && !change && replacing == null && compound == null && !d.asking) return show(d,"请说明要修改哪个途经点")
        val stop = offer?.stops?.singleOrNull()
        val ref = offer?.queryRef
        val choices = if (stop == null || ref == null || offer.requirements.isNotEmpty() || offer.preferences.isNotEmpty()) emptyList()
            else stop.choices.filter { it.evidenceRef != null }.map { EditEvidence(ref, stop.id, it) }
        if (adding || change || replacing != null || compound != null) {
            d.resetQuestion()
            val reference = (replacing ?: compound ?: insertion)?.groupValues?.get(1)
            if (reference != null && d.editor.ambiguous(reference)) {
                return askRoute(d, RouteQuestion.Place(insertion == null, choices))
            }
            d.after = insertion?.let {
                d.editor.resolve(it.groupValues[1])?.id
                    ?: return show(d, "请说清楚要加在哪一站后面")
            }
            d.replace = when {
                replacing != null || compound != null -> d.editor.resolve((replacing ?: requireNotNull(compound)).groupValues[1])?.id
                    ?: return show(d, "请说清楚要替换哪一站")
                change -> d.editor.focused?.id ?: return show(d, "请说明要换哪一站")
                else -> null
            }
        }
        return askPlace(d, if (change && d.alternatives.isNotEmpty()) d.alternatives else choices)
    }

    private fun askPlace(d: Draft, choices: List<EditEvidence>): String {
        d.asking = true
        d.choices = choices
        if (d.choices.isEmpty()) return show(d,"请说要途经的地点", step = Step.NEED_STOP)
        if (d.choices.size == 1) return select(d, d.choices.single())
        val names = d.choices.mapIndexed { i, choice -> "第"+(i+1)+"个"+choice.place.name }
        return show(d, names.joinToString("，")+"，请选择", d.choices.map { it.place.id to it.place.name })
    }
}
