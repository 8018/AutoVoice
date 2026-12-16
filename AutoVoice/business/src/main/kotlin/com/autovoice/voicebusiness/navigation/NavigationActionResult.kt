package com.autovoice.voicebusiness.navigation

enum class NavigationActionStatus {
    UNSUPPORTED, PENDING, ACCEPTED, SUCCEEDED, FAILED,
    HANDED_OFF, STARTED, UNKNOWN,
}

enum class NavigationActionError { UNSUPPORTED, INVALID_REQUEST, STALE_TASK, MAP_OPEN_FAILED, COORDINATE_CONVERSION_FAILED }

data class NavigationActionResult(
    val operationId: String,
    val status: NavigationActionStatus,
    val message: String,
    val error: NavigationActionError? = null,
) {
    /** A late or duplicate task result must not overwrite the current turn's feedback. */
    val accepted: Boolean get() = status != NavigationActionStatus.UNSUPPORTED &&
        status != NavigationActionStatus.FAILED && status != NavigationActionStatus.UNKNOWN

    val userFeedback: String?
        get() = message.takeIf { it.isNotBlank() && error != NavigationActionError.STALE_TASK }
}
