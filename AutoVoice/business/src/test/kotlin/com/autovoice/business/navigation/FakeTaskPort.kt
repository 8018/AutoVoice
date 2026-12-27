package com.autovoice.business.navigation

import com.autovoice.business.api.*

/** Synchronous, single-listener stub for navigation policy tests. */
internal class FakeTaskPort : BoundTaskPort<Any> {
    @Volatile override var active: DialogueTask<Any>? = null
        private set
    private var revision = 0L
    private var closed = false
    private var listener: (DialogueTask<Any>?, TaskEnd?) -> Unit = { _, _ -> }

    override fun observe(listener: (DialogueTask<Any>?, TaskEnd?) -> Unit): AutoCloseable {
        this.listener = listener
        return AutoCloseable { this.listener = { _, _ -> } }
    }

    @Synchronized override fun stamp(recordId: String) = TaskStamp(active?.key, recordId, revision)

    @Synchronized override fun commit(
        expected: TaskStamp, recordId: String, decide: (DialogueTask<Any>?) -> TaskUpdate<Any>?,
    ): CommitResult {
        if (closed || expected != stamp(recordId)) return CommitResult.STALE
        val previous = active
        val update = decide(previous) ?: return CommitResult.REJECTED
        if (update.end != null) {
            if (previous == null) return CommitResult.REJECTED
            finish(previous.key, requireNotNull(update.end))
        } else {
            val key = previous?.key?.takeUnless { update.replace }?.let { it.copy(ver = it.ver + 1) }
                ?: TaskKey("test", recordId, 1)
            val state = if (update.expectation == null) TaskStatus.EXECUTING else TaskStatus.WAITING_INPUT
            val next = DialogueTask(key, "navigation", state, update.expectation, update.context)
            active = next
            revision++
            listener(next, null)
            update.afterCommit(next)
        }
        return CommitResult.ACCEPTED
    }

    @Synchronized override fun advance(expected: TaskKey, update: (Any) -> Any): DialogueTask<Any>? {
        if (active?.key != expected) return null
        commit(stamp("refresh"), "refresh") { TaskUpdate(update(it!!.context), it.expectation) }
        return active
    }

    @Synchronized override fun finishWaiting(key: TaskKey, reason: TaskEndReason) =
        active?.status == TaskStatus.WAITING_INPUT && finish(key, reason)

    @Synchronized override fun finish(key: TaskKey, reason: TaskEndReason): Boolean {
        if (active?.key != key) return false
        active = null
        revision++
        listener(null, TaskEnd(key, reason))
        return true
    }

    @Synchronized override fun close() {
        active = null
        closed = true
    }
}
