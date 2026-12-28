package com.autovoice.dm.dialog

import com.autovoice.business.api.*
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Owns the one active multi-turn/streaming task of a DM instance. Every mutation is serialized;
 * observers and other callbacks render after the lock is released and in commit order.
 *
 * Replacements start at version one. Stamps additionally bind a frozen slot (even when empty)
 * to the issuing port, session and input record.
 */
internal class TaskCoordinator<T : Any>(
    private val onChanged: (DialogueTask<T>?, TaskEnd?) -> Unit = { _, _ -> },
) {
    private var binding: Binding? = null
    private var closed = false
    private var transitions = 0
    private val writable get() = !closed && transitions == 0
    private val lock = Any()
    private val effects = ArrayDeque<() -> Unit>()
    private var draining = false
    private var observation = 0L
    private val observers = CopyOnWriteArrayList<(DialogueTask<T>?, TaskEnd?, Any) -> Unit>()
    // Stable across advances, fresh even when a replacement reuses the exact same TaskKey.
    private var taskGeneration = Any()

    @Volatile
    var active: DialogueTask<T>? = null
        private set

    /** Additional projections (for example a domain presenter) share the same serialized state. */
    fun observe(listener: (DialogueTask<T>?, TaskEnd?) -> Unit): AutoCloseable =
        observeGeneration { task, end, _ -> listener(task, end) }

    private fun observeGeneration(listener: (DialogueTask<T>?, TaskEnd?, Any) -> Unit): AutoCloseable {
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
    ): CommitResult = mutate { commitLocked(expected, sessionId, domain, recordId, decide) }

    private fun commitLocked(
        expected: TaskStamp,
        sessionId: String,
        domain: String,
        recordId: String,
        decide: (DialogueTask<T>?) -> TaskUpdate<T>?,
        owner: Binding? = null,
    ): CommitResult {
        require(sessionId.isNotBlank() && domain.isNotBlank() && recordId.isNotBlank())
        if (!writable || expected.recordId != recordId || expected.key != active?.key ||
            expected.observation != observation
        ) {
            return CommitResult.STALE
        }
        val previous = active
        if (previous != null && (previous.domain != domain || previous.key.sessionId != sessionId)) {
            return CommitResult.REJECTED
        }
        val update = decide(previous) ?: return CommitResult.REJECTED
        if (expected.observation != observation) return CommitResult.STALE
        val end = update.end
        if (end != null) {
            if (previous == null) return CommitResult.REJECTED
            endLocked(previous.key, end)
            return CommitResult.ACCEPTED
        }
        val keep = previous?.takeUnless { update.replace }
        val nextKey = keep?.key?.copy(ver = keep.key.ver + 1)
            ?: TaskKey(sessionId, recordId, 1)
        val status = if (update.expectation == null) TaskStatus.EXECUTING else TaskStatus.WAITING_INPUT
        val next = DialogueTask(nextKey, domain, status, update.expectation, update.context)
        active = next
        observation++
        if (previous != null && keep == null) {
            enqueue(null, TaskEnd(previous.key, TaskEndReason.REPLACED))
        }
        if (keep == null) taskGeneration = Any()
        enqueue(next, null)
        effects.add {
            if (owner == null || owner.active === next) update.afterCommit(next)
        }
        return CommitResult.ACCEPTED
    }

    fun advance(expected: TaskKey, update: (T) -> T): DialogueTask<T>? = mutate {
        advanceLocked(expected, update)
    }

    private fun advanceLocked(expected: TaskKey, update: (T) -> T): DialogueTask<T>? {
        val current = active?.takeIf { it.key == expected } ?: return null
        val next = current.copy(key = expected.copy(ver = expected.ver + 1), context = update(current.context))
        if (active !== current) return null
        active = next
        observation++
        enqueue(next, null)
        return next
    }

    fun offer(
        sessionId: String,
        originRecordId: String,
        domain: String,
        expectation: InputExpectation,
        context: T,
    ): DialogueTask<T>? = mutate {
        if (!writable) return@mutate null
        startLocked(sessionId, originRecordId, domain, expectation, context)
    }

    /** Check ownership under the same lock as replacement. No transient WAITING_INPUT publish. */
    fun startExecuting(
        sessionId: String,
        originRecordId: String,
        domain: String,
        context: T,
        isCurrent: (String, String) -> Boolean,
    ): DialogueTask<T>? {
        val started = mutate {
            if (!writable || !isCurrent(sessionId, originRecordId)) return@mutate null
            startLocked(sessionId, originRecordId, domain, null, context)
        } ?: return null
        // Publishing can synchronously switch records. Never orphan a task without a stream,
        // and never end a replacement that happens to have the same key.
        return mutate {
            if (active !== started) return@mutate null
            if (isCurrent(sessionId, originRecordId)) return@mutate started
            endLocked(started.key, TaskEndReason.ABORTED)
            null
        }
    }

    private fun startLocked(
        sessionId: String,
        originRecordId: String,
        domain: String,
        expectation: InputExpectation?,
        context: T,
    ): DialogueTask<T> {
        val previous = active
        val next = DialogueTask(
            key = TaskKey(sessionId, originRecordId, 1),
            domain = domain,
            status = if (expectation == null) TaskStatus.EXECUTING else TaskStatus.WAITING_INPUT,
            expectation = expectation,
            context = context,
        )
        active = next
        observation++
        previous?.let { enqueue(null, TaskEnd(it.key, TaskEndReason.REPLACED)) }
        taskGeneration = Any()
        enqueue(next, null)
        return next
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
        enqueue(next, null)
        next
    }

    fun finish(key: TaskKey, reason: TaskEndReason): Boolean = mutate {
        active?.key == key && endLocked(key, reason)
    }

    fun finishWaiting(key: TaskKey, reason: TaskEndReason): Boolean = mutate {
        active?.key == key && active?.status == TaskStatus.WAITING_INPUT && endLocked(key, reason)
    }

    /** Fence both sides of callbacks that can synchronously re-enter the bound port. */
    fun switchSession(reason: TaskEndReason, change: () -> Unit) {
        check(!Thread.holdsLock(lock))
        try {
            mutate {
                transitions++
                val current = active
                if (current == null) observation++ else endLocked(current.key, reason)
            }
            change()
        } finally {
            synchronized(lock) {
                observation++
                transitions--
            }
        }
    }

    fun abortActive(reason: TaskEndReason = TaskEndReason.ABORTED): Boolean = mutate {
        val current = active ?: return@mutate false
        endLocked(current.key, reason)
    }

    private fun endLocked(key: TaskKey, reason: TaskEndReason): Boolean {
        active = null
        observation++
        enqueue(null, TaskEnd(key, reason))
        return true
    }

    fun waiting(domain: String? = null): DialogueTask<T>? = synchronized(lock) {
        active?.takeIf {
            it.status == TaskStatus.WAITING_INPUT && (domain == null || it.domain == domain)
        }
    }

    fun factory(
        domain: String,
        session: () -> String,
        acceptsInput: (String) -> Boolean,
        admittedText: (String, String) -> Boolean = { _, _ -> false },
    ) = TaskPortFactory<T> {
        synchronized(lock) {
            require(domain.isNotBlank())
            check(!closed)
            check(binding == null) { "Retire the previous task binding before opening another" }
            Binding(domain, session, acceptsInput, admittedText).also { binding = it }
        }
    }

    private class Permit(val generation: Any, val session: String, val record: String, val revision: Long)

    private inner class Binding(
        private val domain: String,
        private val session: () -> String,
        private val acceptsInput: (String) -> Boolean,
        private val admittedText: (String, String) -> Boolean,
    ) : BoundTaskPort<T> {
        private val generation = Any()
        private val registrations = mutableListOf<AutoCloseable>()
        private val slot get() = this@TaskCoordinator.active

        override val active: DialogueTask<T>?
            get() = synchronized(lock) {
                slot?.takeIf { writable && binding === this && it.domain == domain && it.key.sessionId == session() }
            }

        override fun observe(listener: (DialogueTask<T>?, TaskEnd?) -> Unit): AutoCloseable = synchronized(lock) {
            check(binding === this)
            var shown = active?.let { taskGeneration }
            observeGeneration { task, end, eventGeneration ->
                if (task != null && task === active) {
                    shown = eventGeneration
                    listener(task, null)
                } else if (end != null && shown === eventGeneration && synchronized(lock) { binding === this }) {
                    shown = null
                    listener(null, end)
                }
            }.also { registrations.add(it) }
        }

        override fun stamp(recordId: String) = synchronized(lock) {
            TaskStamp(active?.key, recordId, observation, Permit(generation, session(), recordId, observation))
        }

        override fun commit(
            expected: TaskStamp,
            recordId: String,
            decide: (DialogueTask<T>?) -> TaskUpdate<T>?,
        ): CommitResult = mutate {
            val proof = expected.permit as? Permit ?: return@mutate CommitResult.STALE
            val current = session()
            if (!writable || binding !== this || proof.generation !== generation || proof.record != recordId ||
                proof.revision != observation ||
                (proof.session != current && !(slot == null && admittedText(recordId, current)))
            ) return@mutate CommitResult.STALE
            if (slot != null && active == null) return@mutate CommitResult.REJECTED
            commitLocked(expected, current, domain, recordId, { previous ->
                val update = decide(previous) ?: return@commitLocked null
                if (binding !== this || session() != current) return@commitLocked null
                if (previous != null && update.replace && !acceptsInput(recordId)) return@commitLocked null
                if (update.replace && previous?.key?.originRecordId == recordId) return@commitLocked null
                update
            }, this)
        }

        override fun advance(expected: TaskKey, update: (T) -> T) = mutate {
            val task = active
            if (task?.key != expected || task.status != TaskStatus.WAITING_INPUT) null
            else advanceLocked(expected, update)
        }

        override fun finishWaiting(key: TaskKey, reason: TaskEndReason) = end(key, reason, TaskStatus.WAITING_INPUT)

        override fun finish(key: TaskKey, reason: TaskEndReason) = end(key, reason, TaskStatus.EXECUTING)

        private fun end(key: TaskKey, reason: TaskEndReason, status: TaskStatus) = mutate {
            val task = active
            task?.key == key && task.status == status && endLocked(key, reason)
        }

        override fun close() = mutate {
            if (binding !== this) return@mutate
            active?.let { endLocked(it.key, TaskEndReason.CANCELLED) }
            retire()
        }

        fun retire() {
            binding = null
            registrations.forEach { it.close() }
            registrations.clear()
        }
    }

    fun close() = mutate {
        closed = true
        binding?.retire()
        active?.let { endLocked(it.key, TaskEndReason.CANCELLED) }
        Unit
    }

    private fun enqueue(task: DialogueTask<T>?, end: TaskEnd?) {
        val generation = taskGeneration
        effects.add { publish(task, end, generation) }
    }

    private fun publish(task: DialogueTask<T>?, end: TaskEnd?, generation: Any) {
        var failure: Throwable? = null
        try {
            onChanged(task, end)
        } catch (error: Throwable) {
            failure = error
        }
        for (observer in observers) {
            try {
                observer(task, end, generation)
            } catch (error: Throwable) {
                if (failure == null) failure = error
            }
        }
        failure?.let { throw it }
    }

    private fun <R> mutate(block: () -> R): R {
        // A reducer may read the slot but must not mutate it or drain callbacks under this lock.
        check(!Thread.holdsLock(lock)) { "Task decisions must be side-effect free" }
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

/** A disconnected UI gets the same DM state machine, with a fresh session per attachment. */
fun localTaskPorts(domain: String, acceptsInput: (String) -> Boolean): TaskPortFactory<Any> {
    val owner = TaskCoordinator<Any>()
    return TaskPortFactory {
        val session = java.util.UUID.randomUUID().toString()
        owner.factory(domain, { session }, acceptsInput).open()
    }
}
