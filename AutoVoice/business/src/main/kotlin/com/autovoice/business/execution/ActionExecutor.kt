package com.autovoice.business.execution

/** One claim per turn, shared by all installed domain adapters. */
fun interface ActionExecutor {
    fun execute(recordId: String, action: () -> Boolean): ActionOutcome
}

enum class ActionOutcome { APPLIED, FAILED, DUPLICATE, INVALID_TURN }
