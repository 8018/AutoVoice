package com.autovoice.app.navigation

import com.autovoice.navigation.*
import com.autovoice.business.navigation.*
import com.autovoice.business.navigation.NavigationOperation as TripOperation
import com.google.gson.JsonObject

/** Bind typed departure queries to the current wire context. */
internal class NavigationDispatch(
    input: NavigationInputController,
    saved: (String) -> Place?,
    active: () -> String?,
    embedded: () -> Boolean,
    convertGps: (NavigationTarget) -> NavigationTarget?,
    plan: suspend (MapPlanRequest) -> List<MapRoute>?,
    query: suspend (Map<String, Any?>) -> JsonObject?,
    effects: NavigationEffects,
    feedback: (String) -> Unit,
    now: () -> Long = NavigationTiming::monotonicMs,
    audit: NavigationOperationTracker? = null,
) {
    private val evidence = NavigationEvidenceAdapter(query)
    private val adapter = NavigationWireAdapter(saved)
    private val dispatcher = TripDispatcher(
        input, saved, active, embedded, convertGps, plan,
        refineStop = { op, queryRef, effect ->
            input.contextFor(op)?.let { evidence.refine(it, queryRef, effect, adapter) }
        },
        verifyStops = { op, queryRef, selections ->
            input.contextFor(op)?.let { evidence.verify(it, queryRef, selections) }
        },
        effects, feedback, now, audit,
    )

    suspend fun dispatch(operation: TripOperation) = dispatcher.dispatch(operation)
}
