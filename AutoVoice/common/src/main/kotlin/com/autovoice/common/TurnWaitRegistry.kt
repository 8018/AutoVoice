package com.autovoice.common

import com.autovoice.common.api.TurnRetired
import com.autovoice.common.api.TurnWaitOwner
import com.autovoice.gatewayclient.GatewayClient
import com.autovoice.voicecore.Reply
import com.autovoice.voicecore.session.CloudRequestFailedException
import com.google.gson.JsonObject
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

internal fun JsonObject.id(name: String): String? =
    get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.takeIf { it.isNotBlank() }

internal fun terminalReason(body: JsonObject): String? {
    if (body.id("utteranceId") == null || body.id("segmentId") == null ||
        (body.has("requestId") && body.id("requestId") == null) ||
        body.keySet().any { it !in setOf("utteranceId", "segmentId", "requestId", "reason") }) return null
    return body.id("reason")?.takeIf { it in setOf("SUPERSEDED", "CANCELLED", "TIMED_OUT", "DISCARDED") }
}

internal class TurnWaitRegistry(
    private val client: GatewayClient,
    private val scope: CoroutineScope,
    private val clockNanos: () -> Long = System::nanoTime,
) {
    // A wait stays indexed through stream handoff. Only finish removes the exact object.
    private val entries = ConcurrentHashMap<String, Wait>()
    @Volatile private var closed = false

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion { close() }
    }

    fun open(segment: String, turn: String, request: String? = null, owner: TurnWaitOwner? = null,
             capture: Boolean = false, legacyReply: Boolean = false, lease: GatewayConnectionOwner.Lease? = null): Wait {
        val wait = Wait(segment, turn, request, legacyReply, lease)
        check(entries.putIfAbsent(segment, wait) == null)
        if (closed) wait.fail(TurnRetired("closed"))
        wait.deferred.invokeOnCompletion { error ->
            if (error != null) wait.fail(error)
        }
        // Keep the caller's context and TurnWaitOwner. The lease revokes the exact wait
        // synchronously, including a stream that outlives the initial reply.
        lease?.let { wait.bindLease(it) }
        owner?.let(wait::attach)
        if (!capture) wait.startDeadline(owner)
        return wait
    }

    // Progress can omit requestId. Expose only the turn, never a settlement handle.
    fun progressTurn(body: JsonObject, epoch: Long, asr: Boolean, lease: GatewayConnectionOwner.Lease? = null): String? {
        if (body.has("inReplyToEventId") || body.has("chatId") ||
            body.get("chat")?.let { !it.isJsonPrimitive || it.asBoolean } == true) return null
        val wait = entries[body.id("segmentId") ?: return null] ?: return null
        if (wait.lease !== lease || wait.epoch != epoch || epoch != client.connectionEpoch) return null
        if (asr && wait.requestId != null) return null
        if (body.has("utteranceId") && body.id("utteranceId") != wait.utteranceId) return null
        if (body.has("requestId") && (body.id("requestId") ?: return null) != wait.requestId) return null
        return wait.utteranceId.takeIf { wait.awaitingReply() }
    }

    // Decision frames carry the utterance ID without a segment ID.
    fun ownsDecision(lease: GatewayConnectionOwner.Lease, body: JsonObject, epoch: Long): Boolean {
        val turn = body.id("utteranceId") ?: return false
        if (epoch != client.connectionEpoch) return false
        return entries.values.any { it.lease === lease && it.epoch == epoch && it.utteranceId == turn &&
            (!body.has("segmentId") || body.id("segmentId") == it.segmentId) }
    }

    fun find(body: JsonObject, epoch: Long, legacy: Boolean = false): Wait? {
        if (body.has("inReplyToEventId")) return null
        val wait = if (body.has("segmentId")) entries[body.id("segmentId") ?: return null]
            else if (legacy) entries.values.singleOrNull { it.epoch == epoch && it.pending } else null
        if (wait == null || wait.epoch != epoch || epoch != client.connectionEpoch) return null
        if (!body.has("segmentId") && !wait.legacyReply) return null
        if (wait.requestId != null && body.id("requestId") != wait.requestId) return null
        if (body.has("utteranceId") && body.id("utteranceId") != wait.utteranceId) return null
        if (body.has("requestId")) {
            val request = body.id("requestId") ?: return null
            val legacyEcho = legacy && wait.legacyReply && request == wait.segmentId && request == wait.utteranceId
            if (request != wait.requestId && !legacyEcho) return null
        }
        return wait
    }

    fun failEpoch(epoch: Long, error: Throwable) {
        entries.values.forEach { if (it.epoch == epoch) it.fail(error) }
    }

    fun terminal(body: JsonObject, epoch: Long) {
        if (!client.supportsCapability(GatewayClient.TURN_TERMINAL_CAPABILITY)) return
        val reason = terminalReason(body) ?: return
        val wait = find(body, epoch) ?: return
        if (wait.requestId != body.id("requestId")) return
        wait.remoteTerminal(if (reason == "TIMED_OUT") timeout() else TurnRetired(reason))
    }

    private fun timeout() = CloudRequestFailedException("turn timed out")
    fun snapshot() = entries.values.partition { it.pending }.let { it.first.size to it.second.size }
    fun bySegment(segment: String) = entries[segment]
    fun clear(reply: CompletableDeferred<Reply>) {
        entries.values.firstOrNull { it.deferred === reply && it.pending }?.fail(TurnRetired("cleared"))
    }

    fun close() {
        closed = true
        entries.values.forEach { it.fail(TurnRetired("closed")) }
    }

    inner class Wait(val segmentId: String, val utteranceId: String, val requestId: String?, val legacyReply: Boolean,
                     val lease: GatewayConnectionOwner.Lease?) {
        val deferred = CompletableDeferred<Reply>()
        @Volatile var epoch: Long? = null
            private set
        @Volatile var pending = true
            private set
        // A peer settlement can stop a capture worker too. Never echo it as a local cancel.
        @Volatile var remoteSettled = false
            private set
        private var done = false
        private var budget: TurnWaitOwner? = null
        private var lastContent: Long? = null
        private var hard: Job? = null
        private var idle: Job? = null
        private var stream: ((Throwable?) -> Unit)? = null
        private val hooks = mutableListOf<AutoCloseable>()

        private fun track(hook: AutoCloseable) {
            synchronized(this) {
                if (!done) {
                    hooks.add(hook)
                    return
                }
            }
            hook.close()
        }

        fun bindLease(lease: GatewayConnectionOwner.Lease) =
            track(lease.onClose { fail(TurnRetired("recognition lease closed")) })

        fun attach(owner: TurnWaitOwner) = track(owner.onRetired { fail(TurnRetired("SUPERSEDED")) })

        private fun now() = (budget?.clockNanos ?: clockNanos)()

        private fun expired(at: Long): Boolean =
            (pending && budget?.let { it.remainingNanos(at) <= 0 } == true) ||
                lastContent?.let { at - it >= 20_000_000_000L } == true

        // Check at the transition, even if the timer dispatcher has not run yet.
        // Complete outside the monitor: hooks can re-enter the upload and stream maps.
        private inline fun <T> beforeDeadline(block: (Long) -> T): T? {
            synchronized(this) {
                if (done) return null
                val at = now()
                if (!expired(at)) return block(at)
            }
            fail(timeout())
            return null
        }

        fun bind(): Long {
            val id = client.requireEpoch()
            beforeDeadline {
                check(epoch == null)
                epoch = id
            } ?: throw TurnRetired("inactive")
            track(client.onEpochClosed(id) { _, error -> fail(error) })
            return activeEpoch()
        }

        fun awaitingReply() = beforeDeadline { pending } == true

        fun activeEpoch(): Long = beforeDeadline {
            if (!pending) throw TurnRetired("inactive")
            checkNotNull(epoch)
        } ?: throw TurnRetired("inactive")

        fun startDeadline(owner: TurnWaitOwner? = null) {
            synchronized(this) {
                if (budget != null || done || !pending) return
                val deadline = owner ?: TurnWaitOwner(clockNanos)
                budget = deadline
                val remaining = deadline.remainingNanos()
                if (remaining > 0) {
                    hard = alarm((remaining + 999_999) / 1_000_000, false)
                    return
                }
            }
            fail(timeout())
        }

        private fun alarm(ms: Long, content: Boolean) = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var sleepMs = ms
            while (true) {
                delay(sleepMs)
                val remaining = synchronized(this@Wait) {
                    if (done || coroutineContext.job !== (if (content) idle else hard)) return@launch
                    if (content) 20_000_000_000L - (now() - requireNotNull(lastContent))
                    else requireNotNull(budget).remainingNanos()
                }
                if (remaining <= 0) break
                sleepMs = (remaining + 999_999) / 1_000_000
            }
            finish(null, timeout(), coroutineContext.job, content)
        }

        fun beginStream(head: Reply?, close: (Throwable?) -> Unit): Boolean {
            beforeDeadline { at ->
                if (stream != null) return false
                stream = close
                if (head != null) {
                    remoteSettled = true
                    pending = false
                    hard?.cancel()
                    hard = null
                }
                renewIdle(at)
            } ?: return false
            if (head != null) deferred.complete(head)
            return true
        }

        fun progress(): Boolean = beforeDeadline { at ->
            if (stream == null) return false
            renewIdle(at)
            true
        } ?: false

        private fun renewIdle(at: Long) {
            lastContent = at
            idle?.cancel()
            idle = alarm(20_000, true)
        }

        fun succeed(reply: Reply) = finish(reply, null)
        fun end(held: Reply?) = finish(held, null)
        fun fail(error: Throwable) = finish(null, error)
        fun remoteTerminal(error: Throwable) = finish(null, error, terminal = true)

        private fun finish(reply: Reply?, error: Throwable?, timer: Job? = null,
                           content: Boolean = false, terminal: Boolean = false): Boolean {
            val deliver: Boolean
            val failure: Throwable?
            synchronized(this) {
                if (done || (timer != null && timer !== (if (content) idle else hard))) return false
                if (error == null && pending && reply == null) return false
                failure = if (expired(now())) timeout() else error
                if (terminal || error == null || error is GatewayRemoteException) remoteSettled = true
                done = true
                deliver = pending
                pending = false
                entries.remove(segmentId, this)
            }
            hard?.cancel()
            idle?.cancel()
            hooks.forEach { it.close() }
            stream?.invoke(failure)
            if (deliver) {
                if (failure != null) deferred.completeExceptionally(failure)
                else deferred.complete(requireNotNull(reply))
            }
            return failure === error
        }

        /** A terminal can win while readiness, the wire mutex or upload input is suspended. */
        suspend fun execute(send: suspend () -> Unit): Reply = coroutineScope {
            val worker = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    if (awaitingReply()) send()
                } catch (failure: Throwable) {
                    fail(failure)
                }
            }
            try {
                deferred.await()
            } finally {
                worker.cancel()
            }
        }
    }
}
