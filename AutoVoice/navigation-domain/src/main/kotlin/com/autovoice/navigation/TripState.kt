package com.autovoice.navigation

enum class Purpose { SEARCH, PREVIEW, NAVIGATE }
enum class Crs { GCJ02, WGS84 }
enum class Routing { FASTEST, LESS_TOLLS, AVOID_HIGHWAYS, PREFER_HIGHWAYS, AVOID_CONGESTION }

data class Point(val lat: Double, val lon: Double, val crs: Crs) {
    init { require(lat in -90.0..90.0 && lon in -180.0..180.0) }
}

data class Place(
    val id: String,
    val name: String,
    val point: Point,
    val evidenceRef: String? = null,
    val savedVersion: String? = null,
) {
    init {
        require(id.isNotBlank() && name.isNotBlank())
        require((evidenceRef == null) xor (savedVersion == null))
        require(!(evidenceRef ?: savedVersion).isNullOrBlank())
    }
}

data class Stop(
    val id: String,
    val query: String,
    val choices: List<Place>,
    val selectedId: String? = null,
) {
    init {
        require(id.isNotBlank() && query.isNotBlank())
        require(choices.size <= 3 && choices.map { it.id }.distinct().size == choices.size)
        require(selectedId == null || choices.any { it.id == selectedId })
    }

    val selected: Place? get() = choices.singleOrNull { it.id == selectedId }
}

data class Trip(
    val purpose: Purpose,
    val stops: List<Stop>,
    val preferences: Set<Routing> = emptySet(),
    val requirements: Set<Routing> = emptySet(),
    val queryRef: String? = null,
) {
    init {
        require(stops.size <= 5 && stops.distinctBy { it.id }.size == stops.size)
        require(preferences.intersect(requirements).isEmpty())
    }

    val ready: Boolean get() = stops.isNotEmpty() && stops.all { it.selected != null }
}

data class RoutePlan(
    val id: String,
    val paths: List<String>,
    val executable: Boolean,
    val expiresAtMs: Long,
) {
    init {
        require(id.isNotBlank() && paths.isNotEmpty() && paths.none { it.isBlank() })
        require(paths.distinct().size == paths.size && expiresAtMs > 0)
    }
}

enum class Step {
    IDLE, NEED_STOP, CHOOSE_STOP, RESOLVING, DETAILS, CONFIRM_TRIP, CONFIRM_PREVIEW,
    PLANNING, ROUTES, PREPARING, STARTING, BLOCKED, CLOSED,
}

/** The task identity and revision are held by the caller, never duplicated in this value. */
data class TripState internal constructor(
    val trip: Trip = Trip(Purpose.SEARCH, emptyList()),
    val step: Step = Step.IDLE,
    val expectedStopId: String? = null,
    val replacing: String? = null,
    val plan: RoutePlan? = null,
    val pathId: String? = null,
    val pendingOperation: String? = null,
) {
    companion object {
        fun empty() = TripState()
    }
}

sealed interface TripEvent {
    data class Offer(val trip: Trip, val replacing: String? = null) : TripEvent
    data class SavedShortcut(val trip: Trip, val userTurn: String, val replacing: String? = null) : TripEvent
    data class Choose(
        val stopId: String, val candidateId: String, val userTurn: String,
        val startOffered: Boolean = false,
    ) : TripEvent
    data class Refine(val stopId: String, val query: String, val operationId: String) : TripEvent
    data class ResolvedStop(val operationId: String, val stop: Stop, val queryRef: String? = null) : TripEvent
    data class OperationFailed(val operationId: String) : TripEvent
    data class Reorder(val stopIds: List<String>) : TripEvent
    data class Confirm(val userTurn: String) : TripEvent
    data class Planned(val operationId: String, val plan: RoutePlan) : TripEvent
    data class ChooseRoute(val planId: String, val pathId: String, val nowMs: Long) : TripEvent
    data class Navigate(val userTurn: String, val nowMs: Long) : TripEvent
    data class Prepared(
        val operationId: String,
        val valid: Boolean,
        val verifiedRequirements: Set<Routing> = emptySet(),
        val nowMs: Long? = null,
        val initialPlan: RoutePlan? = null,
    ) : TripEvent
    data object Cancel : TripEvent
}

sealed interface TripEffect {
    val operationId: String
    data class ResolveStop(override val operationId: String, val stopId: String, val query: String) : TripEffect
    data class Prepare(override val operationId: String) : TripEffect
    data class Preview(override val operationId: String) : TripEffect
    data class Replan(override val operationId: String) : TripEffect
    data class Start(override val operationId: String) : TripEffect
}

data class Transition(val next: TripState, val effects: List<TripEffect> = emptyList())
