package com.autovoice.voiceengine.request

/** Routes cumulative cloud captions after DM accepts the semantic winner for their request. */
class ReplyCaptionArbiter(private val publish: (String, String) -> Unit) {
    private data class Turn(var released: Boolean = false, var text: String? = null, var final: Boolean = false)
    private val turns = LinkedHashMap<String, Turn>()
    private val delivery = Any()

    @Synchronized fun begin(id: String) {
        turns[id] = Turn()
        if (turns.size > MAX_PENDING + 1) {
            turns.entries.firstOrNull { !it.value.released }?.let { turns.remove(it.key) }
        }
    }

    fun accept(id: String, text: String, final: Boolean) = synchronized(delivery) {
        val ready = synchronized(this) {
            val turn = turns[id] ?: return
            if (turn.final) return
            turn.text = text
            turn.final = final
            if (final && turn.released) turns.remove(id)
            turn.released
        }
        if (ready) publish(id, text)
    }

    fun release(id: String) = synchronized(delivery) {
        val text = synchronized(this) {
            val turn = turns[id] ?: return
            if (turn.released) return
            turns.entries.removeAll { it.value.released }
            turn.released = true
            if (turn.final) turns.remove(id)
            turn.text
        }
        if (text != null) publish(id, text)
    }

    @Synchronized fun resetText(id: String) { if (id in turns) turns[id] = Turn() }
    @Synchronized fun discard(id: String) { turns.remove(id) }
    @Synchronized fun clear() { turns.clear() }

    private companion object { const val MAX_PENDING = 64 }
}
