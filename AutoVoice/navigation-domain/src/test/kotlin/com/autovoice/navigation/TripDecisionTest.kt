package com.autovoice.navigation

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class TripDecisionTest {
    private fun place(id: String) = Place(id, "地点$id", Point(31.21, 121.42, Crs.GCJ02), evidenceRef = "ev-$id")
    private fun stop(id: String) = Stop(id, id, listOf(place(id)))
    private val user = "user-1"
    private val one = listOf(stop("a"))
    private fun offer(purpose: Purpose, stops: List<Stop> = one, replacing: String? = null) =
        decide(TripState(), TripEvent.Offer(Trip(purpose, stops), replacing))

    @Test fun sameCandidateRequiresTheRightPurposeAndAnExplicitChoice() {
        for (purpose in Purpose.entries) {
            val initial = offer(purpose)
            assertEquals(Step.CHOOSE_STOP, initial.next.step)
            assertTrue(initial.effects.isEmpty())
            val choice = decide(initial.next, TripEvent.Choose("a", "a", user, startOffered = true))
            assertFalse(choice.effects.any { it is TripEffect.Start })
            when (purpose) {
                Purpose.SEARCH -> assertEquals(Step.DETAILS, choice.next.step)
                Purpose.PREVIEW -> assertEquals(Step.CONFIRM_PREVIEW, choice.next.step)
                Purpose.NAVIGATE -> assertEquals(listOf(TripEffect.Prepare(user)), choice.effects)
            }
        }
    }

    @Test fun aCloudCandidateCanNeverCarryALocalAddressVersion() {
        for (version in listOf("", " ", "v1")) {
            assertThrows(IllegalArgumentException::class.java) { place("remote").copy(savedVersion = version) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            place("remote").copy(evidenceRef = " ", savedVersion = "v1")
        }
    }

    @Test fun onlyAnExplicitLocalShortcutCanSkipThePrompt() {
        val home = place("home").copy(evidenceRef = null, savedVersion = "home-v1")
        val trip = Trip(Purpose.NAVIGATE, listOf(Stop("home", "家", listOf(home))))
        val remote = decide(TripState(), TripEvent.Offer(trip))
        assertEquals(Step.CHOOSE_STOP, remote.next.step)
        val local = decide(TripState(), TripEvent.SavedShortcut(trip, user))
        assertEquals(listOf(TripEffect.Prepare(user)), local.effects)
        assertTrue(decide(TripState(), TripEvent.SavedShortcut(Trip(Purpose.NAVIGATE, one), user)).effects.isEmpty())
        assertEquals(Step.CONFIRM_TRIP,
            decide(TripState(), TripEvent.SavedShortcut(trip, user, "active")).next.step)
    }

    @Test fun partialTripsKeepOrderAndOnlyAskForTheMissingStop() {
        assertEquals(Step.NEED_STOP, offer(Purpose.NAVIGATE, emptyList()).next.step)
        val ordered = listOf(stop("a"), Stop("b", "静安寺", emptyList()), stop("c"))
        val partial = offer(Purpose.NAVIGATE, ordered).next
        assertEquals("b", partial.expectedStopId)
        assertEquals(Step.NEED_STOP, partial.step)
        assertTrue(decide(partial, TripEvent.Confirm(user)).effects.isEmpty())
        val refine = decide(partial, TripEvent.Refine("b", "静安寺地铁站", "op-2"))
        assertEquals(listOf(TripEffect.ResolveStop("op-2", "b", "静安寺地铁站")), refine.effects)
        val fixed = decide(refine.next, TripEvent.ResolvedStop("op-2", stop("b"))).next
        assertEquals(listOf("a", "b", "c"), fixed.trip.stops.map { it.id })
        assertEquals(Step.CONFIRM_TRIP, fixed.step)
        assertEquals(Step.CONFIRM_TRIP, offer(Purpose.NAVIGATE, (1..5).map { stop("$it") }).next.step)
        assertThrows(IllegalArgumentException::class.java) { Trip(Purpose.NAVIGATE, (1..6).map { stop("$it") }) }
    }

    @Test fun previewAndPathChoiceNeverLaunchWithoutANewGrant() {
        val waiting = decide(offer(Purpose.PREVIEW).next, TripEvent.Choose("a", "a", user)).next
        val request = decide(waiting, TripEvent.Confirm("preview"))
        assertEquals(listOf(TripEffect.Preview("preview")), request.effects)
        val plan = RoutePlan("plan", listOf("p1", "p2"), true, 1234)
        val preview = decide(request.next, TripEvent.Planned("preview", plan))
        val chosen = decide(preview.next, TripEvent.ChooseRoute("plan", "p2", 100))
        assertTrue(chosen.effects.isEmpty())
        assertTrue(decide(chosen.next, TripEvent.Confirm("yes")).effects.isEmpty())
        val go = decide(chosen.next, TripEvent.Navigate("go", 101))
        assertEquals(listOf(TripEffect.Prepare("go")), go.effects)
        assertEquals("p2", go.next.pathId)
        assertTrue(decide(chosen.next, TripEvent.Navigate("stale", 1500)).effects.isEmpty())
    }

    @Test fun onlyOneProvenSdkPathCanInheritAnUnqualifiedGrant() {
        val step = decide(offer(Purpose.NAVIGATE).next, TripEvent.Choose("a", "a", user, true)).next
        val plan = RoutePlan("sdk", listOf("r"), true, 20)
        fun ready(first: RoutePlan) = decide(step, TripEvent.Prepared(user, true, nowMs = 10, initialPlan = first))
        val start = ready(plan)
        assertEquals(listOf(TripEffect.Start(user)), start.effects)
        assertEquals("r", start.next.pathId)
        assertEquals(plan, start.next.plan)
        val multiple = ready(plan.copy(paths = listOf("r", "r2")))
        assertEquals(Step.ROUTES, multiple.next.step)
        assertTrue(multiple.effects.isEmpty())
        assertNull(multiple.next.pendingOperation)
        assertEquals(Step.BLOCKED, ready(plan.copy(executable = false)).next.step)
        assertEquals(Step.BLOCKED, ready(plan.copy(expiresAtMs = 10)).next.step)
    }

    @Test fun editsAndCancellationInvalidateAnyAuthorization() {
        val trip = offer(Purpose.NAVIGATE, listOf(stop("a"), stop("b")), "active").next
        val prepared = decide(trip, TripEvent.Confirm("yes")).next
        val changed = decide(prepared, TripEvent.Reorder(listOf("b", "a"))).next
        assertEquals(listOf("b", "a"), changed.trip.stops.map { it.id })
        assertEquals(Step.CONFIRM_TRIP, changed.step)
        assertNull(changed.pendingOperation)
        assertTrue(decide(changed, TripEvent.Prepared("yes", true)).effects.isEmpty())
        val cancelled = decide(prepared, TripEvent.Cancel).next
        assertTrue(decide(cancelled, TripEvent.Prepared("yes", true)).effects.isEmpty())
        val committed = decide(prepared, TripEvent.Prepared("yes", true))
        assertEquals(listOf(TripEffect.Start("yes")), committed.effects)
        assertTrue(decide(committed.next, TripEvent.Prepared("yes", true)).effects.isEmpty())
    }

    @Test fun aBareSelectionDoesNotImplyPermissionAndWebPreviewCannotStart() {
        val offer = offer(Purpose.NAVIGATE).next
        val choice = decide(offer, TripEvent.Choose("a", "a", user, startOffered = false))
        assertEquals(Step.CONFIRM_TRIP, choice.next.step)
        assertTrue(choice.effects.isEmpty())
        val plan = RoutePlan("web", listOf("path"), false, 10)
        val viewed = TripState(choice.next.trip.copy(purpose = Purpose.PREVIEW), Step.ROUTES,
            plan = plan, pathId = "path")
        val request = decide(viewed, TripEvent.Navigate("start", 1))
        assertEquals(Step.PLANNING, request.next.step)
        assertNull(request.next.pathId)
        assertTrue(request.effects.single() is TripEffect.Replan)
    }

    @Test fun editingOnlyTheSecondUnresolvedStopCanNeverApplyItsAnswerToTheFirst() {
        val partial = offer(Purpose.NAVIGATE, listOf(Stop("a", "A", emptyList()), Stop("b", "B", emptyList())))
        val pending = decide(partial.next, TripEvent.Refine("b", "B2", "refine"))
        val patched = decide(pending.next, TripEvent.ResolvedStop("refine", stop("b"))).next
        assertEquals("a", patched.expectedStopId)
        assertEquals("b", patched.trip.stops[1].selectedId)
        assertNull(patched.trip.stops[0].selected)
    }

    @Test fun constraintsNeverDowngradeAndDuplicateOrUntrustedSelectionsAreIgnored() {
        val requested = Trip(Purpose.NAVIGATE, one, requirements = setOf(Routing.AVOID_HIGHWAYS))
        val initial = decide(TripState(), TripEvent.Offer(requested)).next
        assertEquals(initial, decide(initial, TripEvent.Choose("a", "other", user)).next)
        val chosen = decide(initial, TripEvent.Choose("a", "a", user, startOffered = true)).next
        assertEquals(Step.BLOCKED, decide(chosen, TripEvent.Prepared(user, true)).next.step)
        val valid = decide(chosen, TripEvent.Prepared(user, true, requested.requirements))
        assertEquals(listOf(TripEffect.Start(user)), valid.effects)
    }
}
