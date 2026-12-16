package com.autovoice.common

import com.google.gson.JsonObject

/** Server-reported metadata from a gateway ready frame. */
data class SessionRecovery(
    val state: String,
) {
    companion object {
        const val STATE_NEW = "new"
        const val STATE_RESUMED = "resumed"
        const val STATE_RESET = "reset"

        /** 解析 ready 载荷;字段缺失按保守默认(新会话)。 */
        fun parse(payload: JsonObject): SessionRecovery {
            val state = payload.get("sessionState")
                ?.takeIf { it.isJsonPrimitive }?.asString ?: STATE_NEW
            return SessionRecovery(state)
        }
    }
}
