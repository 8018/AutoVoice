package com.autovoice.voicebusiness.navigation

import com.autovoice.business.BusinessCommand
import com.autovoice.business.BusinessHandler
import com.autovoice.business.BusinessResult
import java.util.UUID
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.SlotValue
import com.autovoice.voicebusiness.dialog.TaskEndReason

/** Application-level task coordination. Recognition, arbitration and transport remain outside. */
class AppDialogueManager(
    interactionIdProvider: (String) -> String?,
    private val onNavigation: (NavigationSnapshot) -> Unit,
    launchNavigation: (String) -> Boolean,
    private val onReplyText: (String) -> Unit = {},
    embeddedStart: (NavigationTrip) -> Boolean = { false },
    embeddedStop: () -> String = { "没有应用内导航" },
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

    val navigationSession = NavigationSession({ turnId -> interactionIdProvider(turnId) ?: "interaction:$turnId" }) { snapshot ->
        onNavigation(snapshot)
        val next = snapshot.contextRef()
        if (next != null && next != publishedContext) {
            publishedContext = next
            sendContext(next)
        } else if (next == null) {
            publishedContext?.let { sendContext(it.copy(active = false)) }
            publishedContext = null
        }
    }
    val navigationExecutor = NavigationExecutor(session = navigationSession, opener = launchNavigation,
        embeddedStart = embeddedStart, embeddedStop = embeddedStop)

    fun bindNavigationContextSender(sender: (NavigationTaskContextRef) -> Unit) {
        sendContext = sender
        publishedContext?.let(sender)
    }

    fun onInteractionChanged(activeInteractionId: String?) = navigationSession.onInteractionChanged(activeInteractionId)

    fun navigationContext(): NavigationTaskContextRef? = navigationSession.snapshot.contextRef()

    private fun NavigationSnapshot.contextRef(): NavigationTaskContextRef? {
        if (taskId == null || interactionId == null || selectionId.isNullOrBlank()) return null
        return NavigationTaskContextRef(taskId, candidateVersion, interactionId, selectionId)
    }

    fun onContextMissing(ref: NavigationTaskContextRef) {
        if (navigationSession.contextMissing(ref)) onReplyText("地点选择已失效，请重新搜索")
    }

    fun onTransportDisconnected() { navigationSession.abortSelection() }
    fun onTransportReady() { navigationSession.abortSelection() }
    fun onBackground() { navigationSession.abortSelection() }
    fun onDialogueReset() { navigationSession.abortSelection() }
    fun onModeChanged() { navigationSession.cancelSelection() }

    fun onInteractionExpired(interactionId: String) {
        val identity = navigationSession.activeIdentity() ?: return
        if (identity.interactionId == interactionId) navigationSession.abortSelection(expected = identity)
    }

    private var uiBusiness: BusinessHandler? = null
    private var endFollowUp: (String, String) -> Unit = { _, _ -> }

    fun bindUiActions(handler: BusinessHandler, endFollowUp: (String, String) -> Unit) {
        uiBusiness = handler
        this.endFollowUp = endFollowUp
    }

    fun selectCandidate(displayed: NavigationSnapshot, candidate: NavigationExecutor.NavigationCandidate) {
        selectionCommand(displayed, candidate)?.let { uiBusiness?.handle(it) }
    }

    fun dismissCandidates(displayed: NavigationSnapshot) {
        val interactionId = displayed.interactionId ?: return
        val originTurnId = displayed.originTurnId ?: return
        val command = dismissalCommand(displayed) ?: return
        if (uiBusiness?.handle(command)?.status == BusinessResult.Status.APPLIED &&
            navigationSession.snapshot.let { it.taskId == null && it.candidateVersion == displayed.candidateVersion }
        ) endFollowUp(interactionId, originTurnId)
    }

    fun close() {
        setChatMode(false)
        navigationSession.abortSelection(TaskEndReason.ABORTED)
    }

    internal fun selectionCommand(snapshot: NavigationSnapshot, candidate: NavigationExecutor.NavigationCandidate): BusinessCommand? {
        if (snapshot.selectionId == null || candidate !in snapshot.candidates) return null
        return candidateCommand(snapshot, NavigationExecutor.INTENT_NAVIGATE, "select", mapOf(
            "candidateId" to SlotValue.StringValue(candidate.candidateId),
            NavigationExecutor.SLOT_POINAME to SlotValue.StringValue(candidate.poiname),
            NavigationExecutor.SLOT_LAT to SlotValue.Number(candidate.lat),
            NavigationExecutor.SLOT_LON to SlotValue.Number(candidate.lon),
        ))
    }

    internal fun dismissalCommand(displayed: NavigationSnapshot): BusinessCommand? = candidateCommand(
        displayed, NavigationExecutor.INTENT_CANCEL_NAVIGATION, "cancel", emptyMap(),
    )

    private fun candidateCommand(
        snapshot: NavigationSnapshot,
        intentName: String,
        operation: String,
        candidateSlots: Map<String, SlotValue>,
    ): BusinessCommand? {
        if (snapshot !== navigationSession.snapshot || snapshot.candidates.isEmpty()) return null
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
