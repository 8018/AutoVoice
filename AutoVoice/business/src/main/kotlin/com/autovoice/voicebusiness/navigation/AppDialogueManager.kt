package com.autovoice.voicebusiness.navigation

import com.autovoice.business.BusinessCommand
import java.util.UUID
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.SlotValue
import com.autovoice.voicebusiness.dialog.TaskEndReason

/** Application-level task coordination. Recognition, arbitration and transport remain outside. */
class AppDialogueManager(
    interactionIdProvider: (String) -> String,
    private val onNavigation: (NavigationSnapshot) -> Unit,
    launchNavigation: (String) -> Boolean,
    private val applyChatMode: (Boolean) -> Boolean = { true },
) {
    private var sendContext: (NavigationTaskContextRef) -> Unit = {}
    private var publishedContext: NavigationTaskContextRef? = null
    /** Business-mode ownership; capture and transport keep their own physical readiness state. */
    @Volatile private var chatMode = false

    val isChatMode: Boolean get() = chatMode

    /** Enter/exit the chat domain once; do not publish a mode the capture layer rejected. */
    @Synchronized
    fun setChatMode(enabled: Boolean): Boolean {
        if (chatMode == enabled) return false
        if (!applyChatMode(enabled)) return false
        chatMode = enabled
        return true
    }

    val navigationSession = NavigationSession(interactionIdProvider) { snapshot ->
        onNavigation(snapshot)
        val next = if (snapshot.taskId != null && snapshot.interactionId != null &&
            !snapshot.selectionId.isNullOrBlank()
        ) {
            NavigationTaskContextRef(snapshot.taskId, snapshot.candidateVersion,
                snapshot.interactionId, snapshot.selectionId)
        } else null
        if (next != null && next != publishedContext) {
            publishedContext = next
            sendContext(next)
        } else if (next == null) {
            publishedContext?.let { sendContext(it.copy(active = false)) }
            publishedContext = null
        }
    }
    val navigationExecutor = NavigationExecutor(session = navigationSession, opener = launchNavigation)

    fun bindNavigationContextSender(sender: (NavigationTaskContextRef) -> Unit) {
        sendContext = sender
        publishedContext?.let(sender)
    }

    fun onInteractionChanged(activeInteractionId: String?) = navigationSession.onInteractionChanged(activeInteractionId)

    fun dismissSelection() = navigationSession.cancelSelection()

    fun abortPendingTask() = navigationExecutor.abortPendingTask()

    fun close() {
        setChatMode(false)
        navigationSession.abortSelection(TaskEndReason.ABORTED)
    }

    fun selectionCommand(candidate: NavigationExecutor.NavigationCandidate): BusinessCommand? {
        val snapshot = navigationSession.snapshot
        if (snapshot.selectionId == null || candidate !in snapshot.candidates) return null
        return candidateCommand(snapshot, NavigationExecutor.INTENT_NAVIGATE, "select", mapOf(
            "candidateId" to SlotValue.StringValue(candidate.candidateId),
            NavigationExecutor.SLOT_POINAME to SlotValue.StringValue(candidate.poiname),
            NavigationExecutor.SLOT_LAT to SlotValue.Number(candidate.lat),
            NavigationExecutor.SLOT_LON to SlotValue.Number(candidate.lon),
        ))
    }

    fun dismissalCommand(): BusinessCommand? = candidateCommand(
        navigationSession.snapshot, NavigationExecutor.INTENT_CANCEL_NAVIGATION, "cancel", emptyMap(),
    )

    private fun candidateCommand(
        snapshot: NavigationSnapshot,
        intentName: String,
        operation: String,
        candidateSlots: Map<String, SlotValue>,
    ): BusinessCommand? {
        val slots = mutableMapOf<String, SlotValue>(
            "navigationOperation" to SlotValue.StringValue(operation),
            "taskId" to SlotValue.StringValue(snapshot.taskId ?: return null),
            "taskRevision" to SlotValue.Number(snapshot.candidateVersion.toDouble()),
            "interactionId" to SlotValue.StringValue(snapshot.interactionId ?: return null),
        )
        snapshot.selectionId?.let { slots["selectionId"] = SlotValue.StringValue(it) }
        slots.putAll(candidateSlots)
        return BusinessCommand(
            turnId = UUID.randomUUID().toString(),
            intent = Intent(
                schemaVersion = "1.0",
                domain = NavigationExecutor.DOMAIN_NAVIGATION,
                intent = intentName,
                slots = slots,
                confidence = 1.0,
                source = "ui.navigation_candidate",
            ),
        )
    }
}
