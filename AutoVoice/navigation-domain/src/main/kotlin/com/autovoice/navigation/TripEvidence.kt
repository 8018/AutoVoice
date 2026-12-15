package com.autovoice.navigation

data class SelectionRef(val stopId: String, val candidateId: String, val evidenceRef: String)

/** Only selections are sent. All route, address and in-flight comparisons remain on the device. */
data class TripEvidence(
    val trip: Trip, val activeTrip: String?, val planId: String?, val pathId: String?,
) {
    init { require(trip.ready) }

    val selections = trip.stops.mapNotNull { stop ->
        val place = requireNotNull(stop.selected)
        place.evidenceRef?.let { SelectionRef(stop.id, place.id, it) }
    }

    fun matches(current: TripEvidence?, status: String, verified: List<String>): Boolean =
        !trip.queryRef.isNullOrBlank() && selections.isNotEmpty() && this == current &&
            status == "VALID" && verified == selections.map { it.evidenceRef }

    override fun toString() = "TripEvidence(stops=${trip.stops.size})"
}
