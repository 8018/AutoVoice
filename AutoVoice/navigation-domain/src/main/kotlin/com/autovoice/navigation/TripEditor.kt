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

    fun resolve(text: String, stops: List<EditStop>, focused: EditStop? = null): EditStop? {
        val key = text.trim().removePrefix("途经点").removeSuffix("途经点").removeSuffix("的")
        if (key.isBlank() || key in setOf("终点", "目的地", "起点")) return null
        position(key, stops.size)?.let { return stops.getOrNull(it) }
        if (key in setOf("刚才那个", "刚才的那个", "刚加", "刚才加", "刚加的那个", "刚才加的那个", "这个", "那个", "它")) {
            return stops.singleOrNull { it.id == focused?.id }
        }
        return stops.singleOrNull { it.name.contains(key, ignoreCase = true) }
    }
}

/** Draft only. The destination is owned by the caller and never enters the editable list. */
class TripEditor(initial: List<EditStop>) {
    private val original = initial.toList()
    init { require(original.size <= 4 && original.distinctBy { it.id }.size == original.size) }

    private data class Snapshot(val stops: List<EditStop>, val focus: EditStop? = null)
    private sealed interface Operation {
        data object Delete : Operation
        data class Move(val position: String, val side: String) : Operation
        data class Replace(val stop: EditStop) : Operation
    }
    private data class Change(val before: Snapshot, val operation: Operation?, val target: EditStop?)

    private val history = ArrayDeque<Change>()
    private var current = Snapshot(original)
    val stops: List<EditStop> get() = current.stops.toList()
    val focused: EditStop? get() = current.focus
    var revision = 0L
        private set
    var lastAction: String? = null
        private set

    private fun update(next: Snapshot, message: String): String {
        current = next
        revision++
        lastAction = message
        return message
    }

    private fun commit(
        change: Change, next: List<EditStop>, focus: EditStop?, message: String,
    ): String {
        if (next == current.stops) return "途经点没有变化"
        if (next.size > 4) return "最多支持四个途经点，请先删除一个"
        if (next.distinctBy { it.id }.size != next.size) return "已经有这个途经点了"
        // A correction replaces the previous change, so undo returns to its original snapshot.
        if (change.before !== current) history.removeLast()
        history.addLast(change)
        if (history.size > 10) history.removeFirst()
        return update(Snapshot(next, focus), message)
    }

    fun add(stop: EditStop, replaceId: String? = null, afterId: String? = null): String {
        if (replaceId == null) {
            val index = if (afterId == null) 0 else current.stops.indexOfFirst { it.id == afterId } + 1
            if (afterId != null && index == 0) return "参照途经点已变化，请重新选择"
            val next = current.stops.toMutableList().apply { add(index, stop) }
            return commit(Change(current, null, null), next, stop, "已添加${stop.name}")
        }
        val target = current.stops.find { it.id == replaceId } ?: return "原途经点已变化，请重新选择"
        return execute(current, Operation.Replace(stop), target)
    }

    private fun execute(before: Snapshot, operation: Operation, target: EditStop): String {
        val change = Change(before, operation, target)
        val next = before.stops.toMutableList()
        val index = next.indexOf(target)
        next.removeAt(index)
        return when (operation) {
            Operation.Delete -> commit(change, next, null, "已删除${target.name}")
            is Operation.Replace -> {
                next.add(index, operation.stop)
                commit(change, next, operation.stop, "已将${target.name}换成${operation.stop.name}")
            }
            is Operation.Move -> {
                val to = if (operation.side.isEmpty()) {
                    NavigationReferenceResolver.position(operation.position, before.stops.size)
                        ?: return "请说要移到第几个途经点"
                } else {
                    val anchor = NavigationReferenceResolver.resolve(operation.position, before.stops, before.focus)
                        ?: return CLARIFY
                    if (anchor == target) return "请选择另一个参照点"
                    next.indexOf(anchor) + if (operation.side.contains("后")) 1 else 0
                }
                if (to !in 0..next.size) return "没有这个位置，请重新选择"
                next.add(to, target)
                commit(change, next, target, "已把${target.name}移到第${to + 1}个")
            }
        }
    }

    fun edit(text: String): String? {
        val input = text.replace(Regex("""[，,。！？!?\s]"""), "").removePrefix("请").removePrefix("帮我")
        when (input) {
            "撤销", "撤销上一步", "撤回上一步", "撤销刚才的操作", "恢复上一步" -> {
                val previous = history.removeLastOrNull() ?: return "没有可以撤销的操作"
                return update(previous.before, "已撤销上一步")
            }
            "恢复原来的路线", "恢复原路线", "恢复原来的行程", "恢复原来的途经点", "还原路线" ->
                return commit(Change(current, null, null), original, null, "已恢复原来的途经点")
            "把刚才删的加回来", "刚才删的加回来", "恢复刚才删的", "把刚才删掉的加回来" -> {
                val last = history.lastOrNull()
                if (last?.operation != Operation.Delete) return "上一步没有删除途经点"
                return commit(Change(current, null, null), last.before.stops, last.target, "已恢复${last.target?.name}")
            }
        }
        val command = input.removePrefix("再把").removePrefix("把")
        if (clear.matches(command)) return commit(Change(current, null, null), emptyList(), null, "已清空途经点")
        correction.matchEntire(command)?.let {
            val last = history.lastOrNull()
            val op = last?.operation ?: return "请重新说明要修改哪个途经点"
            return applyReference(last.before, op, it.groupValues[1])
        }
        move.matchEntire(command)?.let {
            val (target, position, side) = it.destructured
            return applyReference(current, Operation.Move(position, side), target)
        }
        val target = deletePrefix.matchEntire(command)?.groupValues?.get(1)
            ?: deleteSuffix.matchEntire(command)?.groupValues?.get(1)
            ?: return null
        return applyReference(current, Operation.Delete, target)
    }

    private fun applyReference(before: Snapshot, operation: Operation, reference: String): String {
        val target = NavigationReferenceResolver.resolve(reference, before.stops, before.focus) ?: return CLARIFY
        return execute(before, operation, target)
    }

    private companion object {
        const val CLARIFY = "请说清楚是哪一个途经点，可以说第几个"
        const val DELETE = "(?:删除|删掉|移除|去掉|删)"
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
