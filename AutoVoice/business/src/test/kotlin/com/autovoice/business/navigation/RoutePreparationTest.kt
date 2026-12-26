package com.autovoice.business.navigation

import com.autovoice.business.api.TaskKey
import com.autovoice.business.navigation.RouteDecision.Rejected
import com.autovoice.navigation.*
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RoutePreparationTest {
    private var now = 100L
    private val place = Place("p", "station", Point(31.0, 120.0, Crs.GCJ02), "ref")
    private val trip = Trip(Purpose.NAVIGATE, listOf(Stop("s", place.name, listOf(place), place.id)),
        requirements = setOf(Routing.AVOID_HIGHWAYS))
    private val op = NavigationOperation(TaskKey("turn", "task", 1), trip, TripEffect.Prepare("id"), null, null, null)
    private val path = MapRoute("ok", 100, 10, null, trip.requirements)

    private fun routes(vararg paths: MapRoute) = RoutePreparation(
        TripPreparation({ null }, { true }, { null }, now = { now }),
        { null }, { true }, { paths.toList() }, { now },
    )

    @Test fun filtersUnprovenPathsAndExpiresProof() = runTest {
        val policy = routes(path.copy(id = "other", provenRequirements = emptySet()), path)
        val decision = policy.prepare(op, { true }) { true } as RouteDecision.Accepted
        val event = decision.event as TripEvent.Prepared
        assertEquals(listOf("ok"), event.initialPlan?.paths)
        assertEquals(60_100L, event.initialPlan?.expiresAtMs)
        assertEquals(trip.requirements, event.verifiedRequirements)
        assertEquals(Rejected.CHANGED, policy.prepare(op, { true }) { now += 60_000; true })
    }

    @Test fun rejectsStaleDuplicateExcessOrUnverifiedRoutes() = runTest {
        assertEquals(Rejected.NO_ROUTES, routes(path, path).prepare(op, { true }) { true })
        assertEquals(Rejected.NO_ROUTES, routes(*(1..4).map { path.copy(id = "$it") }.toTypedArray())
            .prepare(op, { true }) { true })
        assertEquals(Rejected.HIGHWAYS, routes(path.copy(provenRequirements = emptySet())).prepare(op, { true }) { true })
        assertEquals(Rejected.CHANGED, routes(path).prepare(op, { false }) { true })
        assertEquals(Rejected.EVIDENCE, routes(path).prepare(op, { true }) { false })
        val conflicting = trip.copy(preferences = setOf(Routing.FASTEST, Routing.LESS_TOLLS))
        assertEquals(Rejected.PREFERENCES, routes(path).prepare(op.copy(trip = conflicting), { true }) { true })
    }
}
