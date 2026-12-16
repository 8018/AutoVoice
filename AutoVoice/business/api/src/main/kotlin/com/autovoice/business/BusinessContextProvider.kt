package com.autovoice.business

/** Only bounded, display-safe facts belong here. IDs, location and execution stay in the domain. */
fun interface BusinessContextProvider {
    fun snapshot(): DomainSummary?
}

data class DomainSummary(val domain: String, val facts: Map<String, String>, val focused: Boolean = false)
