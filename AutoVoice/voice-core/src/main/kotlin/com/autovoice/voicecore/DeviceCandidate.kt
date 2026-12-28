package com.autovoice.voicecore

/** Device producer subset of shared/contracts/nlu-result.schema.json. */
class DeviceCandidate private constructor(val turnId: String, val result: Result) {
    val version = "1.0"
    val origin = "device_command"

    sealed class Result(val kind: String)
    class Action(val intent: Intent) : Result("action")
    data object Miss : Result("miss")
    class Error(val code: String) : Result("error")

    companion object {
        fun from(turnId: String, intent: Intent): DeviceCandidate {
            require(turnId.isNotBlank())
            return DeviceCandidate(turnId, classify(intent))
        }

        fun classify(intent: Intent): Result = when {
            intent.schemaVersion != "1.0" || intent.confidence !in 0.0..1.0 ->
                Error("invalid_result")
            intent.isUnknown() -> Miss
            !intent.isImmediateLocalCommand() -> Error("unsupported")
            intent.slots.isNotEmpty() -> Error("invalid_result")
            else -> Action(intent.copy(slots = emptyMap()))
        }
    }
}
