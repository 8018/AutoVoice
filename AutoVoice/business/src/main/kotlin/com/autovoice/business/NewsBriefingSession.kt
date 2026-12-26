package com.autovoice.business

import com.autovoice.common.api.ContentOperation
import com.autovoice.business.api.*

class NewsBriefingSession(
    private val segmentFor: (String) -> String?,
    private val start: (String, String) -> Unit,
    private val stop: (String) -> Unit,
) : NewsOutput {
    private class Task(val id: String, val segment: String, val emit: (String,String?) -> Unit) {
        var next = 0
        val body = StringBuilder()
    }
    private var active: Task? = null

    @Synchronized override fun begin(turn: String, publish: (String,String?) -> Unit) {
        if (active?.id == turn) return
        active?.let { cancel(it.id) }
        val segment = segmentFor(turn)
        if (segment.isNullOrBlank()) return publish("新闻连接不可用","")
        active = Task(turn, segment, publish)
        try { start(segment,turn) } catch (_: Exception) { lost() }
    }

    @Synchronized override fun cancel(turn: String): String? {
        val task = active?.takeIf { it.id == turn } ?: return null
        active = null
        runCatching { stop(task.segment) }
        return task.body.toString()
    }

    @Synchronized fun lost() {
        val task = active ?: return
        active = null
        task.emit(if (task.body.isEmpty()) "新闻暂不可用" else task.body.toString() + "\n\n内容未完整生成","")
    }

    @Synchronized fun frame(turn: String, segment: String, seq: Int, operation: ContentOperation, text: String, speech: String?) {
        val task = active?.takeIf { it.id == turn && it.segment == segment } ?: return
        if (seq in 0 until task.next) return
        if (seq != task.next++ || (seq == 0) != (operation == ContentOperation.START)) return lost()
        when (operation) {
            ContentOperation.START -> if (text.isNotEmpty()) lost()
            ContentOperation.DELTA -> {
                if (text.isEmpty() || text.length > 4096 - task.body.length) return lost()
                task.emit(task.body.append(text).toString(),null)
            }
            ContentOperation.COMPLETE -> {
                if (text.isBlank() || text != task.body.toString() || speech.isNullOrBlank()) return lost()
                active = null
                task.emit(text,speech)
            }
            ContentOperation.ERROR -> {
                if (text != com.autovoice.safety.ContentRules.REFUSAL) return lost()
                active = null
                task.emit(text, text)
            }
            ContentOperation.INVALID -> lost()
        }
    }
}
