package com.autovoice.voicebusiness
import com.autovoice.business.api.*

import com.autovoice.business.*

/** Shared by local adoption and transport capture. Neither may rebind a turn to later options. */
class ContextCoordinator(private val providers: List<BusinessContextProvider>) {
    private class Turn(val frozen: Map<String, Any>) {
        var user = ""
        var adopted = false
        var closed = false
        var applied: String? = null
    }
    private val turns = linkedMapOf<String, Turn>()
    private val history = ArrayDeque<Map<String, String>>()

    private val identifier = Regex("[A-Za-z0-9_-]{1,128}")

    private fun String.clip(limit: Int): String =
        if (length <= limit) this else take(if (this[limit - 1].isHighSurrogate()) limit - 1 else limit)

    private fun read(provider: BusinessContextProvider, turnId: String): DomainSummary? {
        try {
            val state = provider.snapshot(turnId) ?: return null
            if (!identifier.matches(state.domain)) return null
            return state.copy(facts = buildMap {
                for ((key, value) in state.facts) {
                    if (identifier.matches(key)) put(key, value.clip(64))
                    if (size == 8) break
                }
            })
        } catch (e: RuntimeException) {
            if (e is java.util.concurrent.CancellationException) throw e
            // A failed optional summary must not interrupt recognition for other businesses.
            return null
        }
    }

    @Synchronized fun freeze(turnId: String): Map<String, Any> {
        turns[turnId]?.let { return it.frozen }
        val states = providers.mapNotNull { read(it, turnId) }.groupBy { it.domain }
            .values.mapNotNull { it.singleOrNull() }
        val questions = states.filter { it.focused }
        val focus = if (questions.isEmpty()) {
            turns.values.lastOrNull()?.applied?.takeIf { domain -> states.any { it.domain == domain } }
        } else questions.singleOrNull()?.domain
        val snapshot = buildMap<String, Any> {
            put("turnId", turnId)
            if (focus != null) put("focus", focus)
            put("domains", buildMap {
                states.sortedByDescending { it.domain == focus }.take(6).forEach { put(it.domain, it.facts) }
            })
            put("history", buildList { addAll(history.takeLast(3)) })
        }
        turns[turnId] = Turn(snapshot)
        if (turns.size > 64) turns.remove(turns.keys.first())
        return snapshot
    }

    @Synchronized fun applied(turnId: String, domain: String) {
        turns[turnId]?.applied = domain
    }

    @Synchronized fun capture(turnId: String, text: String?) {
        freeze(turnId)
        transcript(turnId, text.orEmpty())
    }

    @Synchronized fun transcript(turnId: String, text: String) {
        val turn = turns[turnId] ?: return
        if (!turn.adopted && text.isNotBlank()) turn.user = text.clip(120)
    }

    // A streaming reply may finish long after semantic adoption. Keep the winning input.
    @Synchronized fun adopt(input: AdoptedTurn) {
        val turn = turns[input.turnId] ?: return
        if (!input.cloud) transcript(input.turnId, input.text)
        turn.adopted = true
    }

    @Synchronized fun reply(turnId: String, text: String) {
        val turn = turns[turnId] ?: return
        if (!turn.adopted || turn.closed || turn.user.isBlank() || text.isBlank()) return
        turn.closed = true
        history.addLast(mapOf("user" to turn.user, "assistant" to text.clip(160)))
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
        context.adopt(turn)
        return delegate.adopt(turn)
    }
    override fun reply(turnId: String, text: String) = context.reply(turnId, text)
    override fun resetMemory() = context.reset()
    override fun endInteraction() {
        delegate.endInteraction()
        context.reset()
    }
}
