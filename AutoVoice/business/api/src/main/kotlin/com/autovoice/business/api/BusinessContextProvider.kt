package com.autovoice.business.api

/** Only bounded, display-safe facts belong here. IDs, location and execution stay in the domain. */
fun interface BusinessContextProvider {
    /** Providers with local input evidence must read that turn, even after the UI has changed. */
    fun snapshot(turnId: String): DomainSummary?
}

data class DomainSummary(val domain: String, val facts: Map<String, String>, val focused: Boolean = false)
