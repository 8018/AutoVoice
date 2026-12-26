package com.autovoice.business.navigation

import com.autovoice.navigation.*
import com.autovoice.navigation.TripEditPolicy.Placement
import java.util.UUID

internal data class Candidate(
    val id: String, val target: NavigationTarget, val proof: EditEvidence? = null, val search: MapSearch? = null,
)
internal sealed class RouteQuestion(val prompt: String) {
    data object Delete : RouteQuestion("要删除哪个途经点？")
    class Move(val move: TripEditor.MoveQuestion) : RouteQuestion(move.prompt)
    class Place(val placement: Placement, val choices: List<Candidate>, val category: MapAlongCategory?) :
        RouteQuestion(when (placement) {
            Placement.REPLACE -> "要替换哪个途经点？"
            Placement.BEFORE -> "要加在哪个途经点前面？"
            Placement.AFTER -> "要加在哪个途经点后面？"
            Placement.REMOVE_THEN_ADD -> "要先删除哪个途经点？"
        })
}

internal class Draft(
    var key: String, var original: NavigationTrip, var base: MapActiveTrip?, val external: Boolean,
) {
    val id = UUID.randomUUID().toString()
    val points = original.waypoints.mapIndexed { i, p -> (base?.remainingWaypoints?.getOrNull(i)?.stopId ?: "via$i") to p }.toMap().toMutableMap()
    val editor = TripEditor(points.map { EditStop(it.key, it.value.name) }) { a, b ->
        val first = points.getValue(a.id)
        val second = points.getValue(b.id)
        first.latitude == second.latitude && first.longitude == second.longitude
    }
    val evidence = mutableMapOf<String, EditEvidence>()
    var replace: String? = null
    var asking = false
    var question: RouteQuestion? = null
    var listingRoute = false
    var choices = emptyList<Candidate>()
    val alternatives = mutableMapOf<String, List<Candidate>>()
    var remove: String? = null
    var startingSearch = false
    var searchId: String? = null
    val searching get() = startingSearch || searchId != null
    var awaitingProgress = false
    var before: String? = null
    var after: String? = null
    fun suspendSearch() {
        if (!searching) return
        startingSearch = false
        searchId = null
        asking = true
    }
    fun resetQuestion() {
        question = null
        listingRoute = false
        asking = false
        choices = emptyList()
        replace = null
        remove = null
        startingSearch = false
        searchId = null
        before = null
        after = null
    }
    fun route() = original.copy(waypoints = editor.stops.map { points.getValue(it.id) })

    /** A failed mutation leaves the route and its evidence intact. */
    fun insert(point: NavigationTarget, proof: EditEvidence?): String? {
        val id = UUID.randomUUID().toString()
        val revision = editor.revision
        val stop = EditStop(id, point.name)
        val feedback = remove?.let { editor.removeThenAdd(it, stop) } ?: editor.add(stop, replace, after, before)
        if (revision == editor.revision) {
            resetQuestion()
            return feedback
        }
        points[id] = point
        alternatives[id] = choices.filter { it.target != point }
        if (proof != null) evidence[id] = proof
        resetQuestion()
        return null
    }
}
