package com.autovoice.business.navigation

/** All ages use monotonic elapsed time. Handler execution may be delayed by deep sleep. */
object NavigationTiming {
    // Standalone JVM clients. Android supplies the dispatcher clock, which includes deep sleep.
    private val origin = kotlin.time.TimeSource.Monotonic.markNow()
    fun monotonicMs(): Long = origin.elapsedNow().inWholeMilliseconds

    const val PLAN_TIMEOUT_MS = 12_000L
    const val EXTERNAL_MEMORY_MS = 4 * 60 * 60 * 1000L
    internal const val SEARCH_RESPONSE_MS = 12_000L
    internal const val SEARCH_RESULTS_MS = 30_000L
    internal const val PROGRESS_MAX_AGE_MS = 30_000L
}

fun MapProgress.isFresh(now: Long) = now - observedAtMs in 0..NavigationTiming.PROGRESS_MAX_AGE_MS

fun MapProgress.expiryDelay(now: Long) =
    (NavigationTiming.PROGRESS_MAX_AGE_MS + 1 - (now - observedAtMs)).coerceAtLeast(0)

private val MapSearch.lifetimeMs: Long
    get() = if (results == null) NavigationTiming.SEARCH_RESPONSE_MS else NavigationTiming.SEARCH_RESULTS_MS

fun MapSearch.isFresh(now: Long) = now - observedAtMs in 0 until lifetimeMs

fun MapSearch.expiryDelay(now: Long) = (lifetimeMs - (now - observedAtMs)).coerceAtLeast(0)

fun MapSearch.pending(id: String, trip: MapTripIdentity) = operationId == id && identity == trip && results == null

fun NavigationRouteSnapshot.currentSearch(now: Long): MapSearch? =
    search?.takeIf { stopping == null && active?.identity == it.identity && it.isFresh(now) }
