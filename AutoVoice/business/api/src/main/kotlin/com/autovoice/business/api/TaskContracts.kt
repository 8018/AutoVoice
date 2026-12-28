package com.autovoice.business.api

/**
 * Identity of the single active dialogue task.
 *
 * [ver] is local to the task and starts at 1. Every state, expectation or timer change advances
 * it; it never leaks into ASR, NLU or TTS identity.
 */
data class TaskKey(
    val sessionId: String,
    val originRecordId: String,
    val ver: Int,
) {
    init {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        require(originRecordId.isNotBlank()) { "originRecordId must not be blank" }
        require(ver > 0) { "ver starts at 1" }
    }
}

enum class TaskStatus { WAITING_INPUT, EXECUTING }

data class InputExpectation(
    val kind: String,
    val listenWindowMs: Long,
) {
    init {
        require(kind.isNotBlank() && listenWindowMs > 0)
    }
}

enum class TaskEndReason { COMPLETED, FAILED, CANCELLED, EXPIRED, REPLACED, ABORTED }

data class TaskEnd(val key: TaskKey, val reason: TaskEndReason)

data class DialogueTask<T : Any>(
    val key: TaskKey,
    val domain: String,
    val status: TaskStatus,
    val expectation: InputExpectation?,
    val context: T,
) {
    init {
        require(domain.isNotBlank())
        require((status == TaskStatus.WAITING_INPUT) == (expectation != null))
    }
}

enum class GuardRejectionReason {
    STALE_SESSION,
    STALE_RECORD,
    STALE_TASK_VER,
    INVALID_TASK_STATE,
}

data class GuardRejection(
    val reason: GuardRejectionReason,
    val sessionId: String?,
    val recordId: String?,
    val ver: Int? = null,
)

/**
 * Captures the expected task slot while input is frozen. [recordId] is the record that produced
 * the input (a follow-up record can own the same task as its origin record).
 */
data class TaskStamp(
    val key: TaskKey?,
    val recordId: String,
    /** Opaque snapshot token used only to reject an old empty-slot observation. */
    val observation: Long = 0,
    /** Opaque proof issued and checked by the binding owner. */
    val permit: Any? = null,
) {
    init {
        require(recordId.isNotBlank())
    }
}

enum class CommitResult { ACCEPTED, STALE, REJECTED }

/**
 * A coordinator transition. [afterCommit] is retained only for the phase-1 migration; new code
 * should return immutable effects from [BoundTaskPort] instead of running side effects here.
 */
data class TaskUpdate<T : Any>(
    val context: T,
    val expectation: InputExpectation?,
    val replace: Boolean = false,
    val end: TaskEndReason? = null,
    val afterCommit: (DialogueTask<T>) -> Unit = {},
)

interface TaskReader<T : Any> {
    val active: DialogueTask<T>?
    fun observe(listener: (DialogueTask<T>?, TaskEnd?) -> Unit): AutoCloseable
}

/** A revocable view over the owner's slot. Closing retires only this binding's task. */
interface BoundTaskPort<T : Any> : TaskReader<T>, AutoCloseable {
    fun stamp(recordId: String): TaskStamp
    fun commit(
        expected: TaskStamp,
        recordId: String,
        decide: (DialogueTask<T>?) -> TaskUpdate<T>?,
    ): CommitResult
    fun advance(expected: TaskKey, update: (T) -> T): DialogueTask<T>?
    fun finishWaiting(key: TaskKey, reason: TaskEndReason): Boolean
    fun finish(key: TaskKey, reason: TaskEndReason): Boolean
}

fun interface TaskPortFactory<T : Any> {
    fun open(): BoundTaskPort<T>
}
