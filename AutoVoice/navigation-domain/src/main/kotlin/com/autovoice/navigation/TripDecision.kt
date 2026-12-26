package com.autovoice.navigation

/** Shared by the presented question and by adoption of the user's choice. */
val TripState.canOfferStart: Boolean
    get() = step == Step.CHOOSE_STOP && trip.purpose == Purpose.NAVIGATE &&
        trip.stops.size == 1 && replacing == null

/** Only a user event can request preparation. Map callbacks cannot create that permission. */
fun decide(state: TripState, event: TripEvent): Transition {
    val unchanged = Transition(state)
    if (state.step == Step.STARTING || state.step == Step.CLOSED) return unchanged
    val trip = state.trip
    return when (event) {
        is TripEvent.Offer -> Transition(offer(event.trip, event.replacing))
        is TripEvent.SavedShortcut -> {
            val saved = event.trip.stops.singleOrNull()?.choices?.singleOrNull()
            if (event.trip.purpose != Purpose.NAVIGATE || saved?.savedVersion == null) return unchanged
            val next = offer(event.trip, event.replacing, local = true)
            if (next.replacing == null && next.trip.preferences.isEmpty() && next.trip.requirements.isEmpty()) {
                next.prepare(event.userTurn)
            } else Transition(next)
        }
        is TripEvent.Choose -> {
            if (state.step != Step.CHOOSE_STOP || state.expectedStopId != event.stopId) return unchanged
            val stop = trip.stops.single { it.id == event.stopId }
            if (stop.choices.none { it.id == event.candidateId }) return unchanged
            val next = state.replace(stop.copy(selectedId = event.candidateId))
            if (event.startOffered && state.canOfferStart && next.step == Step.CONFIRM_TRIP) {
                next.prepare(event.userTurn)
            } else Transition(next)
        }
        is TripEvent.Refine -> {
            if (event.query.isBlank() || event.operationId.isBlank() ||
                trip.stops.none { it.id == event.stopId }) return unchanged
            val next = state.replace(Stop(event.stopId, event.query, emptyList())).copy(expectedStopId = event.stopId)
            next.pending(Step.RESOLVING, TripEffect.ResolveStop(event.operationId, event.stopId, event.query))
        }
        is TripEvent.ResolvedStop -> {
            if (state.step != Step.RESOLVING || event.operationId != state.pendingOperation ||
                event.stop.id != state.expectedStopId) return unchanged
            if (trip.queryRef != null && event.queryRef.isNullOrBlank()) return unchanged
            val revised = state.copy(trip = trip.copy(queryRef = event.queryRef ?: trip.queryRef))
            Transition(revised.replace(event.stop.offered(trip.stops.size > 1)))
        }
        is TripEvent.OperationFailed -> {
            if (event.operationId != state.pendingOperation) return unchanged
            Transition(state.copy(step = Step.BLOCKED, plan = null, pendingOperation = null, pathId = null))
        }
        is TripEvent.Reorder -> {
            val index = trip.stops.associateBy { it.id }
            if (event.stopIds.size != index.size || event.stopIds.toSet() != index.keys) return unchanged
            val reordered = trip.copy(stops = event.stopIds.map(index::getValue))
            Transition(readyOrAsk(reordered, state.replacing))
        }
        is TripEvent.Confirm -> when (state.step) {
            Step.CONFIRM_PREVIEW -> state.pending(Step.PLANNING, TripEffect.Preview(event.userTurn))
            Step.CONFIRM_TRIP -> state.prepare(event.userTurn)
            else -> unchanged
        }
        is TripEvent.Planned -> {
            if (state.step != Step.PLANNING || state.pendingOperation != event.operationId) return unchanged
            Transition(state.copy(step = Step.ROUTES, plan = event.plan.copy(paths = event.plan.paths.toList()),
                pathId = null, pendingOperation = null))
        }
        is TripEvent.ChooseRoute -> {
            val plan = state.plan ?: return unchanged
            if (state.step != Step.ROUTES || event.planId != plan.id ||
                event.pathId !in plan.paths || event.nowMs >= plan.expiresAtMs) return unchanged
            Transition(state.copy(pathId = event.pathId))
        }
        is TripEvent.Navigate -> {
            if (state.step !in setOf(Step.DETAILS, Step.ROUTES)) return unchanged
            val plan = state.plan
            if (plan != null && (state.pathId == null || event.nowMs >= plan.expiresAtMs)) return unchanged
            val navigation = trip.copy(purpose = Purpose.NAVIGATE)
            if (plan?.executable == false) {
                readyOrAsk(navigation, state.replacing).pending(Step.PLANNING, TripEffect.Replan(event.userTurn))
            } else if (state.replacing != null || trip.stops.size > 1) {
                Transition(state.copy(trip = navigation, step = Step.CONFIRM_TRIP))
            } else state.copy(trip = navigation).prepare(event.userTurn)
        }
        is TripEvent.Prepared -> {
            if (state.step != Step.PREPARING || state.pendingOperation != event.operationId) return unchanged
            val blocked = Transition(state.copy(step = Step.BLOCKED, pendingOperation = null, plan = null, pathId = null))
            if (!event.valid || (event.initialPlan != null && state.plan != null)) return blocked
            val first = event.initialPlan?.let { it.copy(paths = it.paths.toList()) }
            val plan = state.plan ?: first
            if (plan != null && (!plan.executable || event.nowMs == null || event.nowMs >= plan.expiresAtMs)) return blocked
            if (first != null && first.paths.size > 1) {
                return Transition(state.copy(step = Step.ROUTES, plan = first, pathId = null, pendingOperation = null))
            }
            val pathId = first?.paths?.single() ?: state.pathId
            if (plan != null && pathId !in plan.paths) return blocked
            if (!event.verifiedRequirements.containsAll(trip.requirements)) return blocked
            state.copy(plan = plan, pathId = pathId).pending(Step.STARTING, TripEffect.Start(event.operationId))
        }
        TripEvent.Cancel -> Transition(TripState(step = Step.CLOSED))
    }
}

private fun Stop.offered(prefill: Boolean) = copy(
    choices = choices.toList(),
    selectedId = if (prefill) choices.singleOrNull()?.id else null,
)

private fun offer(trip: Trip, replacing: String?, local: Boolean = false): TripState {
    val snapshot = trip.copy(
        stops = trip.stops.map { it.offered(local || trip.stops.size > 1) },
        requirements = trip.requirements.toSet(),
        preferences = trip.preferences.toSet(),
    )
    return readyOrAsk(snapshot, replacing)
}

private fun readyOrAsk(trip: Trip, replacing: String?): TripState {
    val stop = trip.stops.firstOrNull { it.selected == null }
    val step = when {
        trip.stops.isEmpty() || stop?.choices?.isEmpty() == true -> Step.NEED_STOP
        stop != null -> Step.CHOOSE_STOP
        trip.purpose == Purpose.SEARCH -> Step.DETAILS
        trip.purpose == Purpose.PREVIEW -> Step.CONFIRM_PREVIEW
        else -> Step.CONFIRM_TRIP
    }
    return TripState(trip, step, expectedStopId = stop?.id, replacing = replacing)
}

private fun TripState.replace(stop: Stop): TripState =
    readyOrAsk(trip.copy(stops = trip.stops.map { if (it.id == stop.id) stop else it }), replacing)

private fun TripState.prepare(turnId: String): Transition {
    if (!trip.ready || trip.purpose != Purpose.NAVIGATE) return Transition(this)
    return pending(Step.PREPARING, TripEffect.Prepare(turnId))
}

private fun TripState.pending(step: Step, effect: TripEffect): Transition {
    require(effect.operationId.isNotBlank())
    return Transition(copy(step = step, pendingOperation = effect.operationId), listOf(effect))
}
