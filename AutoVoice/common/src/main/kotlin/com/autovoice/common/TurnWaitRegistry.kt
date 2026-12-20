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

internal class TurnWaitRegistry(private val client: GatewayClient, private val scope: CoroutineScope) {
    // A wait stays indexed through stream handoff. Only finish removes the exact object.
    private val entries = ConcurrentHashMap<String, Wait>()
    @Volatile private var closed = false

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion { close() }
    }

    fun open(segment: String, turn: String, request: String? = null, owner: TurnWaitOwner? = null,
             capture: Boolean = false, legacyReply: Boolean = false): Wait {
        val wait = Wait(segment, turn, request, legacyReply)
        check(entries.putIfAbsent(segment, wait) == null)
        if (closed) wait.fail(TurnRetired("closed"))
        wait.deferred.invokeOnCompletion { error ->
            if (error != null) wait.fail(error)
        }
        owner?.let(wait::attach)
        if (!capture) wait.startDeadline(owner?.startedNanos)
        return wait
    }

    fun find(body: JsonObject, epoch: Long, legacy: Boolean = false): Wait? {
        val wait = if (body.has("segmentId")) entries[body.id("segmentId") ?: return null]
            else if (legacy) entries.values.singleOrNull { it.epoch == epoch && it.pending } else null
        if (wait == null || wait.epoch != epoch || epoch != client.connectionEpoch) return null
        if (body.has("utteranceId") && body.id("utteranceId") != wait.utteranceId) return null
        if (body.has("requestId")) {
            val request = body.id("requestId") ?: return null
            val legacyEcho = legacy && wait.legacyReply && request == wait.segmentId && request == wait.utteranceId
            if (request != wait.requestId && !legacyEcho) return null
        }
        return wait
    }

    fun terminal(body: JsonObject, epoch: Long) {
        if (!client.supportsCapability(GatewayClient.TURN_TERMINAL_CAPABILITY)) return
        val reason = terminalReason(body) ?: return
        val wait = find(body, epoch) ?: return
        if (wait.requestId != body.id("requestId")) return
        wait.fail(if (reason == "TIMED_OUT") timeout() else TurnRetired(reason))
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

    inner class Wait(val segmentId: String, val utteranceId: String, val requestId: String?, val legacyReply: Boolean) {
        val deferred = CompletableDeferred<Reply>()
        @Volatile var epoch: Long? = null
            private set
        @Volatile var pending = true
            private set
        private var done = false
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

        fun attach(owner: TurnWaitOwner) = track(owner.onRetired { fail(TurnRetired("SUPERSEDED")) })

        fun bind(): Long {
            val id = client.requireEpoch()
            synchronized(this) {
                if (done) throw TurnRetired("inactive")
                check(epoch == null)
                epoch = id
            }
            track(client.onEpochClosed(id) { _, error -> fail(error) })
            return activeEpoch()
        }

        @Synchronized fun activeEpoch(): Long {
            if (done || !pending) throw TurnRetired("inactive")
            return checkNotNull(epoch)
        }

        fun startDeadline(start: Long? = null) {
            val elapsed = start?.let { (System.nanoTime() - it).coerceAtLeast(0) / 1_000_000 } ?: 0
            if (elapsed >= 60_000) {
                fail(timeout())
                return
            }
            synchronized(this) {
                if (hard != null || done || !pending) return
                hard = alarm(60_000 - elapsed, false)
            }
        }

        private fun alarm(ms: Long, content: Boolean) = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            delay(ms)
            finish(null, timeout(), coroutineContext.job, content)
        }

        fun beginStream(head: Reply?, close: (Throwable?) -> Unit): Boolean {
            synchronized(this) {
                if (done || stream != null) return false
                stream = close
                if (head != null) {
                    pending = false
                    hard?.cancel()
                    hard = null
                }
                progress()
            }
            if (head != null) deferred.complete(head)
            return true
        }

        @Synchronized fun progress() {
            if (done || stream == null) return
            idle?.cancel()
            idle = alarm(20_000, true)
        }

        fun succeed(reply: Reply) = finish(reply, null)
        fun end(held: Reply?) = finish(held, null)
        fun fail(error: Throwable) = finish(null, error)

        private fun finish(reply: Reply?, error: Throwable?, timer: Job? = null, content: Boolean = false): Boolean {
            val deliver: Boolean
            synchronized(this) {
                if (done || (timer != null && timer !== (if (content) idle else hard))) return false
                if (error == null && pending && reply == null) return false
                done = true
                deliver = pending
                pending = false
                entries.remove(segmentId, this)
            }
            hard?.cancel()
            idle?.cancel()
            hooks.forEach { it.close() }
            stream?.invoke(error)
            if (deliver) {
                if (error != null) deferred.completeExceptionally(error)
                else deferred.complete(requireNotNull(reply))
            }
            return true
        }

        /** A terminal can win while readiness, the wire mutex or upload input is suspended. */
        suspend fun execute(send: suspend () -> Unit): Reply = coroutineScope {
            val worker = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    if (pending) send()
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
