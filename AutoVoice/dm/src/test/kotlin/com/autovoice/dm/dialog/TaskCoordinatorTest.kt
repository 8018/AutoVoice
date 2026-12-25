package com.autovoice.dm.dialog

import com.autovoice.business.api.CommitResult
import com.autovoice.business.api.GuardRejectionReason
import com.autovoice.business.api.InputExpectation
import com.autovoice.business.api.TaskEndReason
import com.autovoice.business.api.TaskEnd
import com.autovoice.business.api.TaskKey
import com.autovoice.business.api.TaskStatus
import com.autovoice.business.api.TaskUpdate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TaskCoordinatorTest {
    private val expectation = InputExpectation("choice", 30_000)

    @Test fun `advance keeps session and origin while ver increases from one`() {
        val coordinator = TaskCoordinator<String>()
        val first = coordinator.offer("session", "record-1", "navigation", expectation, "a")
        assertEquals(TaskKey("session", "record-1", 1), first.key)

        val next = coordinator.advance(first.key) { "b" }!!
        assertEquals("session", next.key.sessionId)
        assertEquals("record-1", next.key.originRecordId)
        assertEquals(2, next.key.ver)
        assertEquals("b", next.context)

        assertNull(coordinator.advance(first.key) { error("stale version was evaluated") })
        assertEquals(next, coordinator.active)
    }

    @Test fun `startExecuting publishes one executing state without a transient waiting input`() {
        val events = mutableListOf<Pair<TaskStatus?, TaskEnd?>>()
        val coordinator = TaskCoordinator<String>(onChanged = { task, end -> events += task?.status to end })
        val first = coordinator.startExecuting("session", "record-1", "stream", "context")

        assertEquals(TaskStatus.EXECUTING, first.status)
        assertEquals(1, first.key.ver)
        assertNull(first.expectation)
        assertEquals(listOf<TaskStatus?>(TaskStatus.EXECUTING), events.map { it.first })

        val second = coordinator.startExecuting("session", "record-2", "stream", "next")
        assertEquals(TaskEndReason.REPLACED, events[1].second?.reason)
        assertEquals(TaskStatus.EXECUTING to null, events[2])
        assertTrue(coordinator.finish(second.key, TaskEndReason.COMPLETED))
        assertEquals(first.key, events[1].second?.key)
    }

    @Test fun `follow up record advances the same origin task`() {
        val coordinator = TaskCoordinator<String>()
        val stamp = coordinator.stamp("record-1")
        assertEquals(CommitResult.ACCEPTED, coordinator.commit(stamp, "session", "navigation", "record-1") {
            TaskUpdate("question", expectation)
        })

        val followUp = coordinator.stamp("record-2")
        assertEquals(CommitResult.ACCEPTED, coordinator.commit(followUp, "session", "navigation", "record-2") {
            TaskUpdate(it!!.context + "-answer", expectation)
        })
        val active = coordinator.active!!
        assertEquals(TaskKey("session", "record-1", 2), active.key)
        assertEquals("question-answer", active.context)
        assertEquals(CommitResult.STALE,
            coordinator.commit(stamp, "session", "navigation", "record-1") { TaskUpdate("old", expectation) })
    }

    @Test fun `replacement ends the old key once and starts at ver one`() {
        val ended = mutableListOf<com.autovoice.business.api.TaskEnd>()
        val coordinator = TaskCoordinator<String>(onChanged = { _, end -> end?.let(ended::add) })
        val first = coordinator.offer("session", "record-1", "domain-a", expectation, "old")
        val second = coordinator.offer("session", "record-2", "domain-a", expectation, "new")

        assertEquals(TaskEndReason.REPLACED, ended.single().reason)
        assertEquals(first.key, ended.single().key)
        assertEquals(1, second.key.ver)
        assertNull(coordinator.claim(first.key))
        assertFalse(coordinator.finishWaiting(first.key, TaskEndReason.EXPIRED))
        assertEquals(second, coordinator.active)
    }

    @Test fun `AC-RACE-4 click and voice claim a waiting key exactly once under real contention`() {
        val coordinator = TaskCoordinator<String>()
        val task = coordinator.offer("session", "record", "domain", expectation, "candidate")
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val success = AtomicInteger()
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(2) {
                pool.submit {
                    ready.countDown()
                    check(start.await(5, TimeUnit.SECONDS))
                    if (coordinator.claim(task.key) != null) success.incrementAndGet()
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            pool.shutdown()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, success.get())
        assertEquals(TaskStatus.EXECUTING, coordinator.active?.status)
        assertEquals(2, coordinator.active?.key?.ver)
        assertNull(coordinator.waiting("domain"))
    }

    @Test fun `AC-RACE-5 stale timer cannot expire a replacement and end is emitted once`() {
        val ended = mutableListOf<com.autovoice.business.api.TaskEnd>()
        val coordinator = TaskCoordinator<String>(onChanged = { _, end -> end?.let(ended::add) })
        val old = coordinator.offer("session", "old-record", "domain", expectation, "old")
        assertTrue(coordinator.finishWaiting(old.key, TaskEndReason.EXPIRED))
        val current = coordinator.offer("session", "new-record", "domain", expectation, "new")
        assertFalse(coordinator.finishWaiting(old.key, TaskEndReason.EXPIRED))
        assertFalse(coordinator.finishWaiting(old.key, TaskEndReason.EXPIRED))
        assertEquals(TaskEndReason.EXPIRED, ended.single().reason)
        assertTrue(coordinator.finish(current.key, TaskEndReason.COMPLETED))
        assertFalse(coordinator.finish(current.key, TaskEndReason.COMPLETED))
        assertEquals(listOf(TaskEndReason.EXPIRED, TaskEndReason.COMPLETED), ended.map { it.reason })
    }

    @Test fun `AC-RACE-3 stale candidate click is rejected after ver advances`() {
        val guard = IdentityGuard()
        val coordinator = TaskCoordinator<String>()
        val task = coordinator.offer("session", "record", "navigation", expectation, "candidate")
        val claimed = coordinator.claim(task.key)!!
        val rejection = guard.checkTask(
            "session", "record", task.key.ver, "session", claimed, setOf(TaskStatus.WAITING_INPUT),
        )!!
        assertEquals(GuardRejectionReason.STALE_TASK_VER, rejection.reason)
        assertNull(coordinator.claim(task.key))
        assertEquals(TaskStatus.EXECUTING, coordinator.active?.status)
        assertEquals(2, coordinator.active?.key?.ver)
    }

    @Test fun `stamp taken before a completed task cannot create a task after the slot empties`() {
        val coordinator = TaskCoordinator<String>()
        val stale = coordinator.stamp("old-record")
        val task = coordinator.offer("session", "first-record", "domain", expectation, "context")
        assertTrue(coordinator.finish(task.key, TaskEndReason.COMPLETED))

        assertEquals(CommitResult.STALE,
            coordinator.commit(stale, "session", "domain", "old-record") {
                TaskUpdate("must not start", expectation)
            })
        assertNull(coordinator.active)
    }
}
