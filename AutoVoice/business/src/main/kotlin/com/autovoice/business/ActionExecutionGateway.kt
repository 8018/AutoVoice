package com.autovoice.business

/**
 * Gives each record one atomic action slot.
 *
 * The gate is intentionally in-memory. A reconnect or process restart never restores unfinished
 * work; saying the same words again creates a new record and therefore a new action.
 */
class ActionExecutionGateway(private val retainedRecords: Int = 64) {
    private val claimedRecords = LinkedHashSet<String>()

    init {
        require(retainedRecords > 0)
    }

    fun execute(recordId: String, action: () -> Boolean): Result {
        if (recordId.isBlank()) return Result.INVALID_TURN
        if (!claim(recordId)) return Result.DUPLICATE
        return if (runCatching(action).getOrDefault(false)) Result.APPLIED else Result.FAILED
    }

    @Synchronized
    fun hasClaimed(recordId: String): Boolean = recordId in claimedRecords

    @Synchronized
    private fun claim(recordId: String): Boolean {
        if (!claimedRecords.add(recordId)) return false
        while (claimedRecords.size > retainedRecords) claimedRecords.remove(claimedRecords.first())
        return true
    }

    enum class Result {
        APPLIED,
        FAILED,
        DUPLICATE,
        INVALID_TURN,
    }
}
