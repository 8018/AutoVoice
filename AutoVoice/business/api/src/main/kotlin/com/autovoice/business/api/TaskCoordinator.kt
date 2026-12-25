package com.autovoice.business.api

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Owns the one active multi-turn/streaming task of a DM instance. Every mutation is serialized;
 * observers and other callbacks render after the lock is released and in commit order.
 *
 * The task key is the only cross-module optimistic-concurrency token: a replacement starts at
 * `ver = 1`, and every accepted state/expectation/timer transition advances `ver` by one. The
 * private observation in TaskStamp only distinguishes stale snapshots of an empty slot.
 */
class TaskCoordinator<T : Any>(
    private val onChanged: (DialogueTask<T>?, TaskEnd?) -> Unit = { _, _ -> },
) {
    private val lock = Any()
    private val effects = ArrayDeque<() -> Unit>()
    private var draining = false
    private var observation = 0L
    private val observers = CopyOnWriteArrayList<(DialogueTask<T>?, TaskEnd?) -> Unit>()

    @Volatile
    var active: DialogueTask<T>? = null
        private set

    /** Additional projections (for example a domain presenter) share the same serialized state. */
    fun observe(listener: (DialogueTask<T>?, TaskEnd?) -> Unit): AutoCloseable {
        observers.add(listener)
        return AutoCloseable { observers.remove(listener) }
    }

    fun stamp(recordId: String): TaskStamp = synchronized(lock) {
        require(recordId.isNotBlank())
        TaskStamp(active?.key, recordId, observation)
    }

    /**
     * Compare the frozen slot then commit a decision. A follow-up record may advance the same task
     * because the active origin stays inside [TaskKey].
     */
    fun commit(
        expected: TaskStamp,
        sessionId: String,
        domain: String,
        recordId: String,
        decide: (DialogueTask<T>?) -> TaskUpdate<T>?,
    ): CommitResult = mutate {
        require(sessionId.isNotBlank() && domain.isNotBlank() && recordId.isNotBlank())
        if (expected.recordId != recordId || expected.key != active?.key ||
            expected.observation != observation
        ) {
            return@mutate CommitResult.STALE
        }
        val previous = active
        val update = decide(previous) ?: return@mutate CommitResult.REJECTED
        val end = update.end
        if (end != null) {
            if (previous == null) return@mutate CommitResult.REJECTED
            active = null
            observation++
            effects.add { publish(null, TaskEnd(previous.key, end)) }
            return@mutate CommitResult.ACCEPTED
        }
        val keep = previous?.takeUnless { update.replace }
        if (keep != null && (keep.domain != domain || keep.key.sessionId != sessionId)) {
            return@mutate CommitResult.REJECTED
        }
        val nextKey = keep?.key?.copy(ver = keep.key.ver + 1)
            ?: TaskKey(sessionId, recordId, 1)
        val status = if (update.expectation == null) TaskStatus.EXECUTING else TaskStatus.WAITING_INPUT
        val next = DialogueTask(nextKey, domain, status, update.expectation, update.context)
        active = next
        observation++
        if (previous != null && keep == null) {
            effects.add { publish(null, TaskEnd(previous.key, TaskEndReason.REPLACED)) }
        }
        effects.add { publish(next, null) }
        effects.add { update.afterCommit(next) }
        CommitResult.ACCEPTED
    }

    fun advance(expected: TaskKey, update: (T) -> T): DialogueTask<T>? = mutate {
        val current = active?.takeIf { it.key == expected } ?: return@mutate null
        val next = current.copy(key = expected.copy(ver = expected.ver + 1), context = update(current.context))
        active = next
        observation++
        effects.add { publish(next, null) }
        next
    }

    fun offer(
        sessionId: String,
        originRecordId: String,
        domain: String,
        expectation: InputExpectation,
        context: T,
    ): DialogueTask<T> = mutate {
        require(sessionId.isNotBlank() && originRecordId.isNotBlank() && domain.isNotBlank())
        val previous = active
        val next = DialogueTask(
            key = TaskKey(sessionId, originRecordId, 1),
            domain = domain,
            status = TaskStatus.WAITING_INPUT,
            expectation = expectation,
            context = context,
        )
        active = next
        observation++
        previous?.let { effects.add { publish(null, TaskEnd(it.key, TaskEndReason.REPLACED)) } }
        effects.add { publish(next, null) }
        next
    }

    /** Starts a task that never waits for a user choice; one EXECUTING publish, no transient WAITING_INPUT. */
    fun startExecuting(
        sessionId: String,
        originRecordId: String,
        domain: String,
        context: T,
    ): DialogueTask<T> = mutate {
        require(sessionId.isNotBlank() && originRecordId.isNotBlank() && domain.isNotBlank())
        val previous = active
        val next = DialogueTask(
            key = TaskKey(sessionId, originRecordId, 1),
            domain = domain,
            status = TaskStatus.EXECUTING,
            expectation = null,
            context = context,
        )
        active = next
        observation++
        previous?.let { effects.add { publish(null, TaskEnd(it.key, TaskEndReason.REPLACED)) } }
        effects.add { publish(next, null) }
        next
    }

    /** First valid claimant wins; a second voice or click sees EXECUTING and is rejected. */
    fun claim(
        key: TaskKey,
        accepts: (T) -> Boolean = { true },
        update: (T) -> T = { it },
    ): DialogueTask<T>? = mutate {
        val current = active?.takeIf {
            it.key == key && it.status == TaskStatus.WAITING_INPUT && accepts(it.context)
        } ?: return@mutate null
        val next = current.copy(
            key = key.copy(ver = key.ver + 1),
            status = TaskStatus.EXECUTING,
            expectation = null,
            context = update(current.context),
        )
        active = next
        observation++
        effects.add { publish(next, null) }
        next
    }

    fun finish(key: TaskKey, reason: TaskEndReason): Boolean = mutate {
        val current = active?.takeIf { it.key == key } ?: return@mutate false
        active = null
        observation++
        effects.add { publish(null, TaskEnd(current.key, reason)) }
        true
    }

    fun finishWaiting(key: TaskKey, reason: TaskEndReason): Boolean = mutate {
        val current = active?.takeIf { it.key == key && it.status == TaskStatus.WAITING_INPUT }
            ?: return@mutate false
        active = null
        observation++
        effects.add { publish(null, TaskEnd(current.key, reason)) }
        true
    }

    fun abortActive(reason: TaskEndReason = TaskEndReason.ABORTED): Boolean = mutate {
        val current = active ?: return@mutate false
        active = null
        observation++
        effects.add { publish(null, TaskEnd(current.key, reason)) }
        true
    }

    fun waiting(domain: String? = null): DialogueTask<T>? = synchronized(lock) {
        active?.takeIf {
            it.status == TaskStatus.WAITING_INPUT && (domain == null || it.domain == domain)
        }
    }

    private fun publish(task: DialogueTask<T>?, end: TaskEnd?) {
        var failure: Throwable? = null
        try {
            onChanged(task, end)
        } catch (error: Throwable) {
            failure = error
        }
        for (observer in observers) {
            try {
                observer(task, end)
            } catch (error: Throwable) {
                if (failure == null) failure = error
            }
        }
        failure?.let { throw it }
    }

    private fun <R> mutate(block: () -> R): R {
        var startDrain = false
        val result = synchronized(lock) {
            block().also {
                if (!draining && effects.isNotEmpty()) {
                    draining = true
                    startDrain = true
                }
            }
        }
        if (startDrain) {
            var failure: Throwable? = null
            while (true) {
                val effect = synchronized(lock) {
                    if (effects.isEmpty()) {
                        draining = false
                        null
                    } else {
                        effects.removeFirst()
                    }
                } ?: break
                try {
                    effect()
                } catch (error: Throwable) {
                    if (failure == null) failure = error
                }
            }
            failure?.let { throw it }
        }
        return result
    }
}
