package com.autovoice.navigation

data class EditStop(val id: String, val name: String) {
    init { require(id.isNotBlank() && name.isNotBlank()) }
}

/** Resolve within one ordered snapshot only. Never choose the first of multiple matches. */
object NavigationReferenceResolver {
    private val ordinal = Regex("""(?:第|倒数第?)([一二两三四五六七八九十]|\d+)(?:个|站)?""")

    internal fun position(text: String, size: Int): Int? {
        if (text in setOf("最后", "最后一个", "最后一站", "末尾", "最后面")) return size - 1
        if (text in setOf("最前", "最前面", "开头", "首位", "首个")) return 0
        val token = ordinal.matchEntire(text)?.groupValues?.get(1) ?: return null
        val number = token.toIntOrNull() ?: "零一二三四五六七八九十".indexOf(token.replace("两", "二"))
        return if (text.startsWith("倒数")) size - number else number - 1
    }

    fun resolve(text: String, stops: List<EditStop>, focused: EditStop? = null): EditStop? =
        resolve(text, stops, focused, focused)

    internal fun resolve(text: String, stops: List<EditStop>, focused: EditStop?, added: EditStop?): EditStop? =
        matches(text, stops, focused, added).singleOrNull()

    internal fun matches(text: String, stops: List<EditStop>, focused: EditStop?, added: EditStop?): List<EditStop> {
        val key = text.trim().removePrefix("途经点").removeSuffix("途经点").removeSuffix("的")
        if (key.isBlank() || key in setOf("终点", "目的地", "起点")) return emptyList()
        // A bare number is an ordinal only with an explicit waypoint label.
        val reference = if (text.trim().startsWith("途经点") && key.matches(Regex("[一二两三四五六七八九十]|[0-9]+"))) "第$key" else key
        position(reference, stops.size)?.let { return listOfNotNull(stops.getOrNull(it)) }
        if (key in setOf("刚加", "刚才加", "刚加的那个", "刚才加的那个")) {
            return stops.filter { it.id == added?.id }
        }
        if (key in setOf("刚才那个", "刚才的那个", "这个", "那个", "它")) {
            return stops.filter { it.id == focused?.id }
        }
        return stops.filter { it.name.contains(key, ignoreCase = true) }
    }
}

/** Draft only. The destination is owned by the caller and never enters the editable list. */
class TripEditor @JvmOverloads constructor(
    initial: List<EditStop>,
    private val samePlace: (EditStop, EditStop) -> Boolean = { a, b -> a.id == b.id },
) {
    private var original = initial.toList()
    init { require(original.size <= 4 && original.distinctBy { it.id }.size == original.size) }

    // Keep deleted stops in order so adjacent deletions can be restored in either order.
    private data class Snapshot(
        val stops: List<EditStop>, val focus: EditStop? = null, val order: List<EditStop> = stops,
        val added: EditStop? = null,
    ) {
        fun resolve(text: String) = NavigationReferenceResolver.resolve(text, stops, focus, added)

        fun inserting(stop: EditStop, index: Int): List<EditStop> {
            val ordered = order.filterNot { it.id == stop.id }.toMutableList()
            val visible = stops.filterNot { it.id == stop.id }
            val anchor = visible.getOrNull(index)
            ordered.add(if (index == 0) 0 else if (anchor == null) ordered.size else ordered.indexOf(anchor), stop)
            return ordered
        }
    }
    private sealed interface Operation {
        data object Delete : Operation
        data class Move(val position: String, val side: String, val anchorId: String? = null) : Operation
        data class Replace(val stop: EditStop) : Operation
        data class RemoveThenAdd(val stop: EditStop) : Operation
    }
    enum class EditType { ADD_WAYPOINT, REMOVE_WAYPOINT, MOVE_WAYPOINT, REPLACE_WAYPOINT,
        REMOVE_THEN_ADD, RESTORE_WAYPOINT, CLEAR_WAYPOINTS, RESTORE_ROUTE }
    enum class CommitStatus { DRAFT, SUBMITTED, FAILED }
    data class EditRecord(
        val operationId: String, val type: EditType, val targetStopId: String?,
        val before: List<EditStop>, val after: List<EditStop>, val timestampMs: Long, val commitStatus: CommitStatus,
    )
    private data class Change(
        val before: Snapshot, val operation: Operation?, val target: EditStop?, val type: EditType,
        val id: String = java.util.UUID.randomUUID().toString(), val timestampMs: Long = System.currentTimeMillis(),
    )

    private val history = ArrayDeque<Change>()
    private var current = Snapshot(original)
    private var status = CommitStatus.DRAFT

    // All edits travel in one submission. A verified success retires the entire draft.
    fun submitted() { status = CommitStatus.SUBMITTED }
    fun submissionFailed() { if (status == CommitStatus.SUBMITTED) status = CommitStatus.FAILED }

    /** The next before-image is also the previous after-image, including after correction/undo. */
    fun records(): List<EditRecord> = history.mapIndexed { index, entry ->
        val after = history.getOrNull(index + 1)?.before ?: current
        EditRecord(entry.id, entry.type, entry.target?.id, entry.before.stops.toList(),
            after.stops.toList(), entry.timestampMs, status)
    }

    val stops: List<EditStop> get() = current.stops.toList()
    val focused: EditStop? get() = current.focus
    /** Only carry forward history that never touched the verified passed prefix. */
    fun passPrefix(ids: List<String>): Boolean {
        if (ids.isEmpty() || original.take(ids.size).map { it.id } != ids) return false
        val prefix = original.take(ids.size)
        fun Snapshot.untouched() = stops.take(ids.size) == prefix && order.take(ids.size) == prefix
        fun Snapshot.remaining() = copy(stops = stops.drop(ids.size), order = order.drop(ids.size),
            focus = focus?.takeUnless { it in prefix }, added = added?.takeUnless { it in prefix })
        if (!current.untouched() || history.any { !it.before.untouched() || it.target in prefix }) return false
        original = original.drop(ids.size)
        for (index in history.indices) {
            val entry = history[index]
            history[index] = entry.copy(before = entry.before.remaining())
        }
        update(current.remaining(), "已更新剩余途经点")
        return true
    }

    fun resolve(text: String): EditStop? = current.resolve(text)
    fun ambiguous(text: String): Boolean =
        NavigationReferenceResolver.matches(text, current.stops, current.focus, current.added).size > 1

    class MoveQuestion internal constructor(
        internal val revision: Long, internal val source: EditStop?,
        internal val position: String, internal val side: String,
    ) {
        val prompt = if (source == null) "要移动哪个途经点？" else "要移到哪个途经点$side？"
    }

    /** Resolve the source before the anchor. Both choices refer to the same pre-move order. */
    fun moveQuestion(text: String): MoveQuestion? {
        val (target, position, side) = move.matchEntire(command(text))?.destructured ?: return null
        if (ambiguous(target)) return MoveQuestion(revision, null, position, side)
        val source = resolve(target) ?: return null
        return if (side.isNotEmpty() && ambiguous(position)) MoveQuestion(revision, source, position, side) else null
    }

    fun answerMove(question: MoveQuestion, id: String, ask: (MoveQuestion) -> String): String {
        if (question.revision != revision) return CLARIFY
        val selected = current.stops.find { it.id == id } ?: return CLARIFY
        val source = question.source ?: selected
        if (source !in current.stops) return CLARIFY
        if (question.source == null && question.side.isNotEmpty() && ambiguous(question.position))
            return ask(MoveQuestion(revision, source, question.position, question.side))
        val anchorId = id.takeIf { question.source != null }
        return execute(current, Operation.Move(question.position, question.side, anchorId), source)
    }

    fun delete(id: String): String {
        val stop = current.stops.find { it.id == id } ?: return CLARIFY
        return execute(current, Operation.Delete, stop)
    }

    var revision = 0L
        private set
    var lastAction: String? = null
        private set

    private fun update(next: Snapshot, message: String): String {
        status = CommitStatus.DRAFT
        current = next
        revision++
        lastAction = message
        return message
    }

    private fun commit(
        change: Change, next: List<EditStop>, focus: EditStop?, message: String,
        order: List<EditStop> = next,
        added: EditStop? = change.before.added,
    ): String {
        if (next == current.stops) return "途经点没有变化"
        if (next.size > 4) return "最多支持四个途经点，请先删除一个"
        if (next.distinctBy { it.id }.size != next.size) return "已经有这个途经点了"
        // A correction replaces the previous change, so undo returns to its original snapshot.
        if (change.before !== current) history.removeLast()
        history.addLast(change)
        if (history.size > 10) history.removeFirst()
        return update(Snapshot(next, focus, order, added?.takeIf { it in next }), message)
    }

    private fun restore(target: EditStop): String {
        if (current.stops.any { samePlace(it, target) }) return "该地点已在行程中"
        val next = current.order.filter { it == target || it in current.stops }
        return commit(Change(current, null, target, EditType.RESTORE_WAYPOINT), next, target, "已恢复${target.name}", current.order, target)
    }

    fun add(stop: EditStop, replaceId: String? = null, afterId: String? = null, beforeId: String? = null): String {
        if (listOfNotNull(replaceId, afterId, beforeId).size > 1) return "请只指定一个插入位置"
        if (replaceId == null) {
            val anchor = beforeId ?: afterId
            val position = if (anchor == null) 0 else current.stops.indexOfFirst { it.id == anchor }
            if (position < 0) return "参照途经点已变化，请重新选择"
            val index = if (afterId == null) position else position + 1
            val next = current.stops.toMutableList().apply { add(index, stop) }
            return commit(Change(current, null, stop, EditType.ADD_WAYPOINT), next, stop, "已添加${stop.name}", current.inserting(stop, index), stop)
        }
        val target = current.stops.find { it.id == replaceId } ?: return "原途经点已变化，请重新选择"
        return execute(current, Operation.Replace(stop), target)
    }

    /** Both actions share one revision, before-image and undo entry. */
    fun removeThenAdd(removeId: String, stop: EditStop): String {
        val target = current.stops.find { it.id == removeId } ?: return "原途经点已变化，请重新选择"
        if (stop.id == target.id) return "请选择另一个地点"
        return execute(current, Operation.RemoveThenAdd(stop), target)
    }

    private fun execute(before: Snapshot, operation: Operation, target: EditStop): String {
        val change = Change(before, operation, target, when (operation) {
            Operation.Delete -> EditType.REMOVE_WAYPOINT
            is Operation.Move -> EditType.MOVE_WAYPOINT
            is Operation.Replace -> EditType.REPLACE_WAYPOINT
            is Operation.RemoveThenAdd -> EditType.REMOVE_THEN_ADD
        })
        val next = before.stops.toMutableList()
        val index = next.indexOf(target)
        next.removeAt(index)
        return when (operation) {
            Operation.Delete -> commit(change, next, null, "已删除${target.name}", before.order)
            is Operation.RemoveThenAdd -> {
                next.add(0, operation.stop)
                commit(change, next, operation.stop, "已删除${target.name}，下一站去${operation.stop.name}",
                    before.inserting(operation.stop, 0), operation.stop)
            }
            is Operation.Replace -> {
                next.add(index, operation.stop)
                val order = before.order.filterNot { it.id == operation.stop.id && it != target }
                    .map { if (it == target) operation.stop else it }
                commit(change, next, operation.stop, "已将${target.name}换成${operation.stop.name}", order, operation.stop)
            }
            is Operation.Move -> {
                val to = if (operation.side.isEmpty()) {
                    NavigationReferenceResolver.position(operation.position, before.stops.size)
                        ?: return "请说要移到第几个途经点"
                } else {
                    val anchor = if (operation.anchorId == null) before.resolve(operation.position)
                        else before.stops.find { it.id == operation.anchorId }
                    if (anchor == null) return CLARIFY
                    if (anchor == target) return "请选择另一个参照点"
                    next.indexOf(anchor) + if (operation.side.contains("后")) 1 else 0
                }
                if (to !in 0..next.size) return "没有这个位置，请重新选择"
                next.add(to, target)
                commit(change, next, target, "已把${target.name}移到第${to + 1}个", before.inserting(target, to))
            }
        }
    }

    private fun command(text: String): String {
        val input = text.replace(Regex("""[，,。！？!?\s]"""), "").removePrefix("请").removePrefix("帮我")
        return input.removePrefix("还是").removePrefix("再把").removePrefix("把").removeSuffix("吧")
    }

    fun edit(text: String, onAmbiguousDelete: () -> Unit = {}): String? {
        val command = command(text)
        when (command) {
            "撤销", "撤销上一步", "撤回上一步", "撤销刚才的操作", "恢复上一步" -> {
                val previous = history.removeLastOrNull() ?: return "没有可以撤销的操作"
                return update(previous.before, "已撤销上一步")
            }
            "恢复原来的路线", "恢复原路线", "恢复原来的行程", "恢复原来的途经点", "还原路线" ->
                return commit(Change(current, null, null, EditType.RESTORE_ROUTE), original, null, "已恢复原来的途经点")
        }
        if (restoreLatest.matches(command) && (command.endsWith("加回来") || command.contains("恢复") || command.contains("还原"))) {
            val target = history.lastOrNull {
                (it.operation == Operation.Delete || it.operation is Operation.RemoveThenAdd) &&
                    it.target in current.order && it.target !in current.stops
            }?.target ?: return "没有可恢复的已删除途经点"
            return restore(target)
        }
        if (clear.matches(command)) return commit(Change(current, null, null, EditType.CLEAR_WAYPOINTS), emptyList(), null, "已清空途经点", current.order)
        val name = restorePrefix.matchEntire(command)?.groupValues?.get(1)
            ?: restoreSuffix.matchEntire(command)?.groupValues?.get(1)
        if (name != null) {
            val key = name.removePrefix("途经点").removeSuffix("途经点")
            if (key.isBlank() || NavigationReferenceResolver.position(key, current.order.size) != null) return CLARIFY
            val target = current.order.singleOrNull { it !in current.stops && it.name.contains(key, ignoreCase = true) }
                ?: return "请说清楚要恢复哪个已删除的途经点"
            return restore(target)
        }
        correction.matchEntire(command)?.let {
            val last = history.lastOrNull()
            val op = last?.operation ?: return "请重新说明要修改哪个途经点"
            val corrected = it.groupValues[1]
            val reference = if (op == Operation.Delete) {
                deletePrefix.matchEntire(corrected)?.groupValues?.get(1) ?: corrected
            } else corrected
            return applyReference(last.before, op, reference)
        }
        move.matchEntire(command)?.let {
            val (target, position, side) = it.destructured
            return applyReference(current, Operation.Move(position, side), target)
        }
        val target = deletePrefix.matchEntire(command)?.groupValues?.get(1)
            ?: deleteSuffix.matchEntire(command)?.groupValues?.get(1)
            ?: return null
        val candidates = NavigationReferenceResolver.matches(target, current.stops, current.focus, current.added)
        if (candidates.size > 1) onAmbiguousDelete()
        return execute(current, Operation.Delete, candidates.singleOrNull() ?: return CLARIFY)
    }

    private fun applyReference(before: Snapshot, operation: Operation, reference: String): String {
        val target = before.resolve(reference) ?: return CLARIFY
        return execute(before, operation, target)
    }

    private companion object {
        const val CLARIFY = "请说清楚是哪一个途经点，可以说第几个"
        const val DELETE = "(?:删除|删掉|删了|移除|去掉|删)"
        val restoreLatest = Regex("(?:算了)?(?:恢复|还原)?刚才?删掉?的(?:那个)?(?:途经点)?(?:再?加回来)?")
        val restorePrefix = Regex("(?:算了)?(?:恢复|还原)(.+)")
        val restoreSuffix = Regex("(.+?)(?:再)?加回来")
        val clear = Regex(
            "清空(?:全部|所有)?途经点|途经点清空|$DELETE(?:全部|所有)途经点|" +
                "(?:(?:全部|所有)途经点(?:全都|全部|都)?|途经点(?:全都|全部|都))(?:清空|$DELETE|不要了)"
        )
        val correction = Regex("(?:不对|不是|说错了)(?:我是说|应该是|是)?(.+)")
        val move = Regex("(.+?)(?:移动到|移到|放到|挪到|排到|放在|排在)(最前面|最后面|.+?)(前面|后面|之前|之后)?")
        val deletePrefix = Regex("(?:再|也)?$DELETE(.+)")
        val deleteSuffix = Regex("(.+?)(?:也|再)?(?:$DELETE|不要了|不去了|不用去了)")
    }
}
