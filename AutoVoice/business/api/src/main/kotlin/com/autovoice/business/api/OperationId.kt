package com.autovoice.business.api

import com.autovoice.voicecore.Intent

/** Stable business identifiers. The wire ID is independent of enum ordering and turn identity. */
enum class OperationId(val id: String) {
    // BEGIN generated operations
    CLIMATE_APPLY("climate.apply"),
    CLIMATE_POWER_ON("climate.power_on"),
    CLIMATE_POWER_OFF("climate.power_off"),
    CLIMATE_SET_TEMPERATURE("climate.set_temperature"),
    WINDOW_POWER_ON("window.power_on"),
    WINDOW_POWER_OFF("window.power_off"),
    CONVERSATION_ENTER_CHAT("conversation.enter_chat"),
    CONVERSATION_EXIT_CHAT("conversation.exit_chat"),
    CONVERSATION_EXIT_DIALOGUE("conversation.exit_dialogue"),
    NEWS_READ_BRIEFING("news.read_briefing"),
    TRAVEL_PLAN_GUIDE("travel.plan_guide");
    // END generated operations

    companion object {
        private val canonical = entries.associateBy { it.id }

        fun from(intent: Intent): OperationId? = canonical["${intent.domain}.${intent.intent}"]
    }
}
