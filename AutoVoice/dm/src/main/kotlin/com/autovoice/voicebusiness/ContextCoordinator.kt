package com.autovoice.voicebusiness

import com.autovoice.business.*

/** Shared by local adoption and transport capture. Neither may rebind a turn to later options. */
class ContextCoordinator(private val providers: List<BusinessContextProvider>) {
    private class Turn(val frozen: Map<String, Any>, var user: String = "", var closed: Boolean = false)
    private val turns = linkedMapOf<String, Turn>()
    private val history = ArrayDeque<Map<String, String>>()

    @Synchronized fun freeze(turnId: String): Map<String, Any> {
        turns[turnId]?.let { return it.frozen }
        val states = providers.mapNotNull { it.snapshot() }.take(6)
        val focus = states.singleOrNull { it.focused }?.domain
        val snapshot = buildMap<String, Any> {
            put("turnId", turnId)
            if (focus != null) put("focus", focus)
            put("domains", states.associate { state ->
                state.domain to state.facts.entries.take(8).associate { it.key to it.value.take(64) }
            })
            put("history", history.takeLast(3))
        }
        turns[turnId] = Turn(snapshot)
        if (turns.size > 64) turns.remove(turns.keys.first())
        return snapshot
    }

    @Synchronized fun capture(turnId: String, text: String?) {
        freeze(turnId)
        transcript(turnId, text.orEmpty())
    }

    @Synchronized fun transcript(turnId: String, text: String) {
        if (text.isNotBlank()) turns[turnId]?.user = text.take(120)
    }

    @Synchronized fun reply(turnId: String, text: String) {
        val turn = turns[turnId] ?: return
        if (turn.closed || turn.user.isBlank() || text.isBlank()) return
        turn.closed = true
        history.addLast(mapOf("user" to turn.user, "assistant" to text.take(160)))
        if (history.size > 10) history.removeFirst()
    }

    @Synchronized fun reset() {
        turns.clear()
        history.clear()
    }
}

class ContextualInput(
    private val delegate: AdoptedInputHandler,
    private val context: ContextCoordinator,
) : AdoptedInputHandler {
    override fun capture(turnId: String, text: String?) {
        delegate.capture(turnId, text)
        context.capture(turnId, text)
    }
    override fun transcript(turnId: String, text: String) {
        delegate.transcript(turnId, text)
        context.transcript(turnId, text)
    }
    override fun adopt(turn: AdoptedTurn): String? {
        if (!turn.cloud) context.transcript(turn.turnId, turn.text)
        return delegate.adopt(turn)
    }
    override fun reply(turnId: String, text: String) = context.reply(turnId, text)
    override fun resetMemory() = context.reset()
}
