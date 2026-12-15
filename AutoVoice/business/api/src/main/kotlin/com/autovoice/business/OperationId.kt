package com.autovoice.business

import com.autovoice.voicecore.Intent

/** Stable business identifiers. The wire ID is independent of enum ordering and turn identity. */
enum class OperationId(val id: String) {
    CLIMATE_APPLY("climate.apply"),
    CLIMATE_POWER_ON("climate.power_on"),
    CLIMATE_POWER_OFF("climate.power_off"),
    CLIMATE_SET_TEMPERATURE("climate.set_temperature"),
    WINDOW_POWER_ON("window.power_on"),
    WINDOW_POWER_OFF("window.power_off"),
    NAVIGATION_NAVIGATE("navigation.navigate"),
    NAVIGATION_DRAFT("navigation.draft_trip"),
    NAVIGATION_PREVIEW("navigation.preview_routes"),
    NAVIGATION_PLAN_ROUTE("navigation.plan_route"),
    NAVIGATION_SELECT("navigation.select"),
    NAVIGATION_CHOOSE_DESTINATION("navigation.choose_destination"),
    NAVIGATION_STOP("navigation.stop_navigation"),
    NAVIGATION_CANCEL("navigation.cancel_navigation"),
    CONVERSATION_ENTER_CHAT("conversation.enter_chat"),
    CONVERSATION_EXIT_CHAT("conversation.exit_chat"),
    CONVERSATION_EXIT_DIALOGUE("conversation.exit_dialogue"),
    NEWS_READ_BRIEFING("news.read_briefing"),
    TRAVEL_PLAN_GUIDE("travel.plan_guide");

    companion object {
        // select and plan_route are local operations carried by the canonical navigate intent.
        private val canonical = entries.filterNot { it == NAVIGATION_SELECT || it == NAVIGATION_PLAN_ROUTE }
            .associateBy { it.id }

        fun from(intent: Intent): OperationId? {
            val operation = canonical["${intent.domain}.${intent.intent}"] ?: return null
            if (operation != NAVIGATION_NAVIGATE) return operation
            return when {
                intent.slots["navigationOperation"]?.value == "select" ||
                    intent.slots.containsKey("candidateId") -> NAVIGATION_SELECT
                !(intent.slots["waypoints"]?.value as? String).isNullOrBlank() -> NAVIGATION_PLAN_ROUTE
                else -> NAVIGATION_NAVIGATE
            }
        }
    }
}
