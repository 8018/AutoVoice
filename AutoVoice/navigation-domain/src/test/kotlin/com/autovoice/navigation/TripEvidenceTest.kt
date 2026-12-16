package com.autovoice.navigation

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class TripEvidenceTest {
    private val place = Place("c", "候选", Point(30.0, 120.0, Crs.GCJ02), "e")
    private fun stop(id: String) = Stop(id, "站", listOf(place), "c")
    private val trip = Trip(Purpose.NAVIGATE, listOf(stop("s1"), stop("s2")), queryRef = "query")
    private val requested = TripEvidence(trip, "in-flight-v1", "p1", "r1")

    @Test fun revalidationRetainsOrderedPairsForRepeatedStopsAndNeverRefreshesAuthority() {
        assertEquals(listOf("s1", "s2"), requested.selections.map { it.stopId })
        assertEquals(listOf("e", "e"), requested.selections.map { it.evidenceRef })
        assertTrue(requested.matches(requested, "VALID", listOf("e", "e")))
        for (status in listOf("UNAVAILABLE","EXPIRED","CHANGED","valid","")) {
            assertFalse(requested.matches(requested, status, listOf("e","e")))
        }
        assertFalse(requested.matches(requested, "VALID", listOf("e")))
        assertFalse(requested.matches(requested, "VALID", listOf("e","other")))
        for (changed in listOf(requested.copy(activeTrip = "in-flight-v2"), requested.copy(pathId = "r2"),
            requested.copy(trip = trip.copy(stops = trip.stops.reversed())),
            requested.copy(trip = trip.copy(requirements = setOf(Routing.AVOID_HIGHWAYS))),
            requested.copy(trip = trip.copy(queryRef = "different")))) {
            assertFalse(requested.matches(changed, "VALID", listOf("e","e")))
        }
    }

    @Test fun savedAddressesNeverBecomeRevalidationCoordinates() {
        val home = Place("home", "家庭地址", Point(31.0, 121.0, Crs.WGS84), savedVersion = "v1")
        val local = Stop("saved", "家", listOf(home), home.id)
        val proof = requested.copy(trip = trip.copy(stops = listOf(local, stop("s2"))))
        assertEquals(listOf(SelectionRef("s2","c","e")), proof.selections)
        assertFalse(proof.toString().contains("121.0"))
        assertFalse(proof.toString().contains("家庭地址"))
        assertFalse(proof.matches(null, "VALID", listOf("e")))
    }
}
