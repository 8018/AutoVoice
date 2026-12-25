package com.autovoice.business.api

import com.autovoice.voicecore.Intent

/**
 * Contract of one business plugin. Adapters normalize and claim their own intents and execute
 * only after the DM has accepted the semantic result. The registry has no domain switch.
 */
interface DomainAdapter {
    val domain: String

    /** Reject intents outside this plugin; the default gates on [domain]. */
    fun claim(intent: Intent): Boolean = intent.domain == domain

    /** Normalize without reading or changing dialogue/task state. */
    fun normalize(intent: Intent): Intent = intent

    fun execute(command: BusinessCommand): BusinessResult
}

/**
 * Single composition-root registry for business plugins. Exactly one adapter owns a domain;
 * duplicate plugins fail fast rather than silently shadowing each other.
 */
class DomainAdapterRegistry(
    adapters: List<DomainAdapter>,
    private val fallback: BusinessHandler = BusinessHandler { BusinessResult.rejected() },
) : BusinessHandler {
    private val adapters = adapters.toList()
    private val byDomain = this.adapters.associateBy { it.domain }

    init {
        require(byDomain.size == this.adapters.size) { "Duplicate domain adapter" }
        require(this.adapters.all { it.domain.isNotBlank() }) { "Domain adapter name must not be blank" }
    }

    override fun handle(command: BusinessCommand): BusinessResult {
        val adapter = byDomain[command.intent.domain] ?: return fallback.handle(command)
        val normalized = command.copy(intent = adapter.normalize(command.intent))
        if (!adapter.claim(normalized.intent)) return fallback.handle(command)
        return adapter.execute(normalized)
    }
}
