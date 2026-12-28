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
    @Test fun readingAnotherRecordCannotAdvanceNavigationVersion() {
        val tasks = TaskCoordinator<String>()
        val navigation = tasks.offer("session", "nav", "navigation", expectation, "选哪个")!!
        tasks.stamp("read-only-question")
        assertEquals(navigation, tasks.active)
        assertEquals(1, tasks.active!!.key.ver)
        assertEquals(2, tasks.advance(navigation.key) { "第二个" }!!.key.ver)
    }

    private val expectation = InputExpectation("choice", 30_000)

    @Test fun `advance keeps session and origin while ver increases from one`() {
        val coordinator = TaskCoordinator<String>()
        val first = coordinator.offer("session", "record-1", "navigation", expectation, "a")!!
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
        val first = coordinator.startExecuting("session", "record-1", "stream", "context", { _, _ -> true })!!

        assertEquals(TaskStatus.EXECUTING, first.status)
        assertEquals(1, first.key.ver)
        assertNull(first.expectation)
        assertEquals(listOf<TaskStatus?>(TaskStatus.EXECUTING), events.map { it.first })

        val second = coordinator.startExecuting("session", "record-2", "stream", "next", { _, _ -> true })!!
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
        val first = coordinator.offer("session", "record-1", "domain-a", expectation, "old")!!
        val second = coordinator.offer("session", "record-2", "domain-a", expectation, "new")!!

        assertEquals(TaskEndReason.REPLACED, ended.single().reason)
        assertEquals(first.key, ended.single().key)
        assertEquals(1, second.key.ver)
        assertNull(coordinator.claim(first.key))
        assertFalse(coordinator.finishWaiting(first.key, TaskEndReason.EXPIRED))
        assertEquals(second, coordinator.active)
    }

    @Test fun `AC-RACE-4 click and voice claim a waiting key exactly once under real contention`() {
        val coordinator = TaskCoordinator<String>()
        val task = coordinator.offer("session", "record", "domain", expectation, "candidate")!!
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
        val old = coordinator.offer("session", "old-record", "domain", expectation, "old")!!
        assertTrue(coordinator.finishWaiting(old.key, TaskEndReason.EXPIRED))
        val current = coordinator.offer("session", "new-record", "domain", expectation, "new")!!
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
        val task = coordinator.offer("session", "record", "navigation", expectation, "candidate")!!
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
        val task = coordinator.offer("session", "first-record", "domain", expectation, "context")!!
        assertTrue(coordinator.finish(task.key, TaskEndReason.COMPLETED))

        assertEquals(CommitResult.STALE,
            coordinator.commit(stale, "session", "domain", "old-record") {
                TaskUpdate("must not start", expectation)
            })
        assertNull(coordinator.active)
    }

    @Test fun boundStampCannotCrossSessionRecordGenerationOrEmptySlotCycle() {
        val owner = TaskCoordinator<String>()
        var session = "one"
        val factory = owner.factory("a", { session }, { true })
        val first = factory.open()
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) { factory.open() }
        val old = first.stamp("same")
        session = "two"
        assertEquals(CommitResult.STALE, first.commit(old, "same") { error("other session") })
        val current = first.stamp("same")
        assertEquals(CommitResult.STALE, first.commit(current.copy(recordId = "fake"), "fake") { error("forged") })
        first.close()
        val second = factory.open()
        assertEquals(CommitResult.STALE, second.commit(current, "same") { error("old binding") })
        val empty = second.stamp("same")
        val other = owner.startExecuting(session, "same", "b", "foreign", { _, _ -> true })!!
        assertNull(second.active)
        assertEquals(CommitResult.REJECTED, second.commit(second.stamp("same"), "same") {
            TaskUpdate("steal", expectation, replace = true)
        })
        assertFalse(second.finish(other.key, TaskEndReason.ABORTED))
        assertNull(second.advance(other.key) { error("foreign") })
        assertTrue(owner.finish(other.key, TaskEndReason.COMPLETED))
        assertEquals(CommitResult.STALE, second.commit(empty, "same") { error("empty ABA") })
        val next = owner.startExecuting(session, "same", "b", "foreign", { _, _ -> true })!!
        second.close()
        assertEquals(next, owner.active)
    }

    @Test fun abortedWhilePublishingAdvanceRetiresTheShownTask() = blockedAdvance(false)

    @Test fun replacementWhilePublishingAdvanceSurvivesTheOldEnd() = blockedAdvance(true)

    private fun blockedAdvance(replace: Boolean) {
        val publishing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val owner = TaskCoordinator<String> { task, _ ->
            if (task?.context == "v2") {
                publishing.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        val port = owner.factory("a", { "s" }, { true }).open()
        val events = mutableListOf<String>()
        port.observe { task, end -> events += task?.context ?: "${end!!.reason}:${end.key.ver}" }
        val first = owner.offer("s", "first", "a", expectation, "v1")!!
        val pool = Executors.newSingleThreadExecutor()
        try {
            val advance = pool.submit { check(port.advance(first.key) { "v2" } != null) }
            assertTrue(publishing.await(5, TimeUnit.SECONDS))
            if (replace) {
                owner.offer("s", "second", "a", expectation, "replacement")
            } else {
                assertTrue(owner.abortActive())
            }
            release.countDown()
            advance.get(5, TimeUnit.SECONDS)
            if (replace) {
                assertEquals(listOf("v1", "REPLACED:2", "replacement"), events)
                assertEquals("replacement", port.active?.context)
            } else {
                assertEquals(listOf("v1", "ABORTED:2"), events)
                assertNull(port.active)
            }
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun queuedEndCannotClearReboundTaskWithIdenticalKey() {
        var onEnd = {}
        val owner = TaskCoordinator<String> { _, end -> if (end != null) onEnd() }
        val factory = owner.factory("a", { "s" }, { true })
        val port = factory.open()
        val first = owner.offer("s", "same", "a", expectation, "first")!!
        val events = mutableListOf<String>()
        onEnd = {
            port.close()
            val next = factory.open()
            val replacement = owner.offer("s", "same", "a", expectation, "replacement")!!
            assertEquals(first.key, replacement.key)
            next.observe { task, end -> events += task?.context ?: end!!.reason.name }
            Unit
        }
        assertTrue(owner.abortActive())
        assertEquals(listOf("replacement"), events)
    }

    @Test fun onlyAuthorizedInputCanReplaceAndEffectsCannotSurviveRetirement() {
        val owner = TaskCoordinator<String>()
        val port = owner.factory("a", { "s" }, { it == "authorized" }).open()
        val task = owner.offer("s", "first", "a", expectation, "old")!!
        val stale = port.stamp("authorized")
        assertFalse(port.finish(task.key, TaskEndReason.COMPLETED))
        val advanced = requireNotNull(port.advance(task.key) { "updated" })
        assertEquals(CommitResult.STALE, port.commit(stale, "authorized") { error("changed") })
        assertFalse(port.finishWaiting(task.key, TaskEndReason.EXPIRED))
        assertEquals(CommitResult.REJECTED, port.commit(port.stamp("bad"), "bad") {
            TaskUpdate("denied", expectation, replace = true)
        })
        assertEquals(advanced, owner.active)
        val events = mutableListOf<String>()
        port.observe { next, end ->
            if (end != null) events += end.reason.name
            if (next != null) {
                events += next.key.originRecordId
                port.close()
            }
        }
        assertEquals(CommitResult.ACCEPTED, port.commit(port.stamp("authorized"), "authorized") {
            TaskUpdate("new", null, replace = true) { error("late effect") }
        })
        assertEquals(listOf("REPLACED", "authorized"), events)
        assertNull(owner.active)
    }

    @Test fun globalStartsRejectMismatchedIdentityTransitionAndClosedOwnerWithoutPublishing() {
        val owner = TaskCoordinator<String> { _, _ -> error("rejected task was published") }
        fun start(session: String, record: String) = owner.startExecuting(session, record, "stream", "data") { s, r ->
            s == "current" && r == "record"
        }
        assertNull(start("old", "record"))
        assertNull(start("current", "old"))
        fun rejected() {
            assertNull(start("current", "record"))
            assertNull(owner.offer("current", "record", "other", expectation, "data"))
            assertEquals(CommitResult.STALE, owner.commit(owner.stamp("record"), "current", "other", "record") {
                error("rejected input was evaluated")
            })
            assertNull(owner.active)
        }
        owner.switchSession(TaskEndReason.ABORTED) { rejected() }
        owner.close()
        rejected()
    }

    @Test fun changingRecordWhilePublishingCannotLeaveAnOrphanedStream() {
        var current = "old"
        val ended = mutableListOf<TaskEnd>()
        val owner = TaskCoordinator<String> { task, end ->
            if (task != null) current = "new"
            end?.let(ended::add)
        }
        assertNull(owner.startExecuting("session", "old", "stream", "data") { _, id -> id == current })
        assertNull(owner.active)
        assertEquals(TaskEndReason.ABORTED, ended.single().reason)
    }
}
