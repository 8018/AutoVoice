package com.autovoice.business.navigation

import com.autovoice.navigation.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class NavigationTaskUseCaseTest {
    private val operations = mutableListOf<NavigationOperation>()
    private val tasks = NavigationTaskUseCase(3, tasks = FakeTaskPort(), dispatch = { operations.add(it) })
    private val trip = Trip(Purpose.NAVIGATE, listOf("a", "b").map {
        Stop(it, it, listOf(Place(it, it, Point(31.1, 121.1, Crs.GCJ02), evidenceRef = "ev-$it")))
    })

    @Test fun eachNewTaskStartsAtOneAndOldOperationCannotCompleteOnAnEqualRevision() {
        fun begin(prefix: String): NavigationOperation {
            tasks.submit(tasks.capture("$prefix-offer", 3), TripEvent.Offer(trip))
            assertEquals(1, tasks.current!!.key.ver)
            tasks.submit(tasks.capture("$prefix-confirm", 3), TripEvent.Confirm("$prefix-confirm"))
            return operations.last()
        }
        val old = begin("old")
        val next = begin("new")
        assertNotEquals(old.identity.originRecordId, next.identity.originRecordId)
        assertEquals(2, next.identity.ver)
        val prepared = TripEvent.Prepared("new-confirm", true)
        assertEquals(Admission.STALE, tasks.complete(old, prepared))
        assertEquals(Admission.ACCEPTED, tasks.complete(next, prepared))
        assertEquals(1, operations.count { it.effect is TripEffect.Start })
    }

    @Test fun lateFirstTurnAndOldConnectionNeverReplaceANewerTask() {
        val old = tasks.capture("older", 3)
        val first = tasks.capture("first", 3)
        assertEquals(Admission.ACCEPTED, tasks.submit(first, TripEvent.Offer(trip)))
        assertEquals(Admission.STALE, tasks.submit(first, TripEvent.Offer(trip)))
        assertEquals(Admission.STALE, tasks.submit(tasks.capture("other", 1), TripEvent.Cancel))
        assertEquals(Admission.ACCEPTED, tasks.submit(tasks.capture("stop", 3), TripEvent.Cancel))
        assertNull(tasks.current)
        assertEquals(Admission.STALE, tasks.submit(old, TripEvent.Offer(trip)))
        assertTrue(operations.isEmpty())
    }

    @Test fun exactlyOneOfTwoConfirmationsCanPrepareAndCallbacksCannotSurviveAnEdit() {
        tasks.submit(tasks.capture("first", 3), TripEvent.Offer(trip))
        val inputs = listOf(tasks.capture("voice", 3), tasks.capture("click", 3))
        val pool = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val results = inputs.map { snapshot ->
                pool.submit<Admission> {
                    start.await()
                    tasks.submit(snapshot, TripEvent.Confirm(snapshot.turnId))
                }
            }
            start.countDown()
            assertEquals(setOf(Admission.STALE, Admission.ACCEPTED), results.map { it.get(3, TimeUnit.SECONDS) }.toSet())
        } finally { pool.shutdownNow() }
        val operation = operations.single()
        val id = operation.effect.operationId
        assertEquals(Admission.REJECTED, tasks.submit(tasks.capture("fake", 3), TripEvent.Prepared(id, true)))
        assertEquals(Admission.REJECTED, tasks.complete(operation.copy(trip = trip), TripEvent.Prepared(id, true)))
        tasks.submit(tasks.capture("edit", 3), TripEvent.Reorder(listOf("b", "a")))
        assertEquals(Admission.STALE, tasks.complete(operation, TripEvent.Prepared(id, true)))
        assertEquals(1, operations.size)
    }

    @Test fun noEffectIsDispatchedBeforeTheStateIsVisibleAndAnOperationIsOneShot() {
        lateinit var owner: NavigationTaskUseCase
        owner = NavigationTaskUseCase(7, tasks = FakeTaskPort(), dispatch = { op ->
            assertEquals(op.identity, owner.current!!.key)
            operations.add(op)
            if (op.effect is TripEffect.Prepare) {
                val result = TripEvent.Prepared(op.effect.operationId, true)
                assertEquals(Admission.ACCEPTED, owner.complete(op, result))
                assertEquals(Admission.STALE, owner.complete(op, result))
            }
        })
        owner.submit(owner.capture("offer", 7), TripEvent.Offer(trip))
        owner.submit(owner.capture("confirm", 7), TripEvent.Confirm("confirm"))
        assertEquals(listOf(TripEffect.Prepare("confirm"), TripEffect.Start("confirm")), operations.map { it.effect })
        val starting = owner.current!!
        assertEquals(Admission.REJECTED, owner.submit(owner.capture("replace", 7), TripEvent.Offer(trip)))
        assertEquals(starting, owner.current)
    }

    @Test fun invalidLocalShortcutMustNotCreateAnIdleTaskOrReplaceAnActiveOne() {
        val bad = TripEvent.SavedShortcut(trip, "bad")
        assertEquals(Admission.REJECTED, tasks.submit(tasks.capture("bad", 3), bad))
        assertNull(tasks.current)
        tasks.submit(tasks.capture("first", 3), TripEvent.Offer(trip))
        val current = tasks.current
        assertEquals(Admission.REJECTED, tasks.submit(tasks.capture("bad", 3), bad))
        assertEquals(current, tasks.current)
    }

    @Test fun aChoiceCannotGrantItselfStartOrSelectAnUnpresentedRoute() {
        tasks.submit(tasks.capture("first", 3), TripEvent.Offer(trip.copy(stops = trip.stops.take(1))))
        val shown = PresentedChoices(tasks.current!!.key, "e1", "a", listOf("a"), startOffered = false)
        val answer = tasks.capture("answer", 3, shown)
        assertEquals(Admission.ACCEPTED, tasks.submit(answer, TripEvent.Choose("a", "a", "answer", true)))
        assertEquals(Step.CONFIRM_TRIP, tasks.current!!.context.step)
        assertTrue(operations.isEmpty())
    }

    @Test fun planCommittedBeforeDisplayDoesNotAcceptAnOldOrdinalAndEffectsKeepThePath() {
        val query = trip.copy(purpose = Purpose.PREVIEW, stops = trip.stops.take(1))
        tasks.submit(tasks.capture("first", 3), TripEvent.Offer(query, replacing = "active"))
        val places = PresentedChoices(tasks.current!!.key, "e1", "a", listOf("a"))
        tasks.submit(tasks.capture("tap", 3, places), TripEvent.Choose("a", "a", "tap"))
        tasks.submit(tasks.capture("preview", 3), TripEvent.Confirm("preview"))
        val plan = RoutePlan("p", listOf("r1", "r2"), true, 1000)
        tasks.complete(operations.single(), TripEvent.Planned("preview", plan))
        val pick = TripEvent.ChooseRoute("p", "r2", 100)
        assertEquals(Admission.STALE, tasks.submit(tasks.capture("lag", 3, places), pick))
        val routes = PresentedChoices(tasks.current!!.key, "e2", "p", listOf("r1"))
        assertEquals(Admission.REJECTED, tasks.submit(tasks.capture("hidden", 3, routes), pick))
        val ids = mutableListOf("r1", "r2")
        val input = tasks.capture("pick", 3, routes.copy(orderedIds = ids))
        ids.clear()
        assertEquals(Admission.ACCEPTED, tasks.submit(input, pick))
        tasks.submit(tasks.capture("go", 3), TripEvent.Navigate("go", 120))
        tasks.submit(tasks.capture("yes", 3), TripEvent.Confirm("yes"))
        val op = operations.last()
        val ready = TripEvent.Prepared("yes", true, nowMs = 150)
        assertEquals(Admission.REJECTED, tasks.complete(op.copy(pathId = "r1"), ready))
        assertEquals(Admission.REJECTED, tasks.complete(op.copy(replacing = null), ready))
        assertEquals(Admission.ACCEPTED, tasks.complete(op, ready))
        for (action in operations.takeLast(2)) {
            assertEquals(plan, action.plan)
            assertEquals("r2", action.pathId)
            assertEquals("active", action.replacing)
        }
        assertTrue(operations.last().effect is TripEffect.Start)
    }

    @Test fun oldPlaceChoiceCannotSelectARouteAndDuplicateEventsHaveNoEffect() {
        val query = trip.copy(purpose = Purpose.PREVIEW, stops = trip.stops.take(1))
        tasks.submit(tasks.capture("first", 3), TripEvent.Offer(query))
        val shown = PresentedChoices(tasks.current!!.key, "e1", "a", listOf("a"))
        val voice = tasks.capture("ordinal", 3, shown)
        tasks.submit(tasks.capture("tap", 3, shown), TripEvent.Choose("a", "a", "tap"))
        tasks.submit(tasks.capture("preview", 3), TripEvent.Confirm("preview"))
        val plan = RoutePlan("p", listOf("road1", "road2"), true, 900)
        tasks.complete(operations.single(), TripEvent.Planned("preview", plan))
        val before = tasks.current
        assertEquals(Step.ROUTES, before!!.context.step)
        assertEquals(Admission.STALE, tasks.submit(voice, TripEvent.ChooseRoute("p", "road2", 800)))
        assertEquals(before, tasks.current)
        assertEquals(1, operations.size)
    }

    @Test fun identicalOperationFromPreviousBindingCannotPrepareReplacement() {
        fun start(owner: NavigationTaskUseCase, epoch: Long): NavigationOperation {
            owner.submit(owner.capture("offer", epoch), TripEvent.Offer(trip))
            owner.submit(owner.capture("confirm", epoch), TripEvent.Confirm("confirm"))
            return operations.last()
        }
        val old = start(tasks, 3)
        tasks.close()
        val next = NavigationTaskUseCase(4, dispatch = operations::add, tasks = FakeTaskPort())
        val current = start(next, 4)
        assertEquals(old.identity, current.identity)
        assertFalse(next.owns(old))
        assertEquals(Admission.STALE, next.complete(old, TripEvent.Prepared("confirm", true)))
        assertEquals(Admission.ACCEPTED, next.complete(current, TripEvent.Prepared("confirm", true)))
        assertEquals(1, operations.count { it.effect is TripEffect.Start })
    }
}
