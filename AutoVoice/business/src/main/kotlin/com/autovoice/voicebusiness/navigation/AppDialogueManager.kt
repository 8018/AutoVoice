package com.autovoice.voicebusiness.navigation

import com.autovoice.business.BusinessCommand
import com.autovoice.business.BusinessHandler
import com.autovoice.business.BusinessResult
import java.util.UUID
import com.autovoice.voicebusiness.navigation.NavigationExecutor.Companion.PREPARING_MULTISTOP
import com.autovoice.voicecore.Intent
import com.autovoice.voicecore.SlotValue
import com.autovoice.voicebusiness.dialog.TaskEndReason

/** Application-level task coordination. Recognition, arbitration and transport remain outside. */
class AppDialogueManager(
    interactionIdProvider: (String) -> String?,
    private val onNavigation: (NavigationSnapshot) -> Unit,
    launchNavigation: (String) -> Boolean,
    private val onReplyText: (String) -> Unit = {},
    savedPlace: (SavedPlaceKind) -> SavedNavigationPlace? = { null },
    mapRequest: ((NavigationTrip, String, Boolean, RoutePreference?) -> NavigationActionResult?)? = null,
    normalizeTrip: ((NavigationNormalizationRequest) -> Unit)? = null,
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
        savedPlace = savedPlace, mapRequest = mapRequest, normalizeTrip = normalizeTrip,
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
        val preference = snapshot.routePreviewPreference
        val action = if (preference == null) NavigationExecutor.INTENT_NAVIGATE else NavigationExecutor.INTENT_PREVIEW_ROUTES
        return candidateCommand(snapshot, action, "select", mapOf(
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
        if (operation == "select") snapshot.routePreviewPreference?.let {
            slots["routePreviewPreference"] = SlotValue.StringValue(it.name)
        }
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
    fun dismissSelection() = navigationSession.cancelSelection()

    fun selectDraftStop(revision: Long, candidateId: String): String? =
        navigationSession.selectDraftStop(revision, candidateId)?.prompt()

    fun confirmDraft(revision: Long): String? = navigationExecutor.confirmDraft(revision)?.userFeedback

    fun dismissDraft(revision: Long): String? =
        "已放弃行程草稿".takeIf { navigationSession.dismissDraft(revision) }

    /** Resolves a local follow-up against the version visible when the input was adopted. */
    fun draftCommand(text: String): (() -> String?)? {
        val snapshot = navigationSession.snapshot
        val draft = snapshot.draft ?: return null
        val normalized = text.filterNot(Char::isWhitespace).trim { it in "。！？!?.，," }
        if (normalized.isBlank()) return null
        val revision = draft.revision
        return when (normalized) {
            "确认", "确认行程", "确认路线", "就走这条路线" -> {
                {
                    val current = navigationSession.snapshot
                    if (current.draft?.revision == revision && current.normalizingDraft) PREPARING_MULTISTOP
                    else confirmDraft(revision)
                }
            }
            "取消", "取消行程", "放弃行程", "放弃草稿" -> { { dismissDraft(revision) } }
            "查看行程", "查看草稿", "准备去哪几个地方", "看看准备去哪几个地方" -> {
                {
                    val current = navigationSession.snapshot
                    current.draft?.takeIf { it.revision == revision }?.let {
                        if (current.normalizingDraft) PREPARING_MULTISTOP else it.prompt()
                    }
                }
            }
            else -> {
                val ordinal = when (normalized.removePrefix("选").removePrefix("第").removeSuffix("个")) {
                    "一", "1" -> 0
                    "二", "2" -> 1
                    "三", "3" -> 2
                    else -> null
                }
                val candidate = if (ordinal != null) snapshot.candidates.getOrNull(ordinal)
                    else snapshot.candidates.singleOrNull { it.poiname == normalized || it.address == normalized }
                candidate?.let { choice -> { selectDraftStop(revision, choice.candidateId) } }
            }
        }
    }

    /** A local saved place replaces the pending search and never needs to pass through the server. */
    fun navigateToSavedPlace(
        target: NavigationTarget,
        turnId: String,
        isGpsCoordinate: Boolean = false,
    ): NavigationActionResult = navigate(
        target = target,
        turnId = turnId,
        operation = "start_new",
        slots = identitySlots(navigationSession.snapshot),
        source = "local.saved_navigation",
        isGpsCoordinate = isGpsCoordinate,
    )

    private fun navigate(
        target: NavigationTarget,
        turnId: String,
        operation: String,
        slots: Map<String, SlotValue>,
        source: String,
        isGpsCoordinate: Boolean = false,
        preference: RoutePreference? = null,
    ): NavigationActionResult = navigationExecutor.executeWithResult(
        Intent(
            schemaVersion = "1.0",
            domain = NavigationExecutor.DOMAIN_NAVIGATION,
            intent = if (preference == null) NavigationExecutor.INTENT_NAVIGATE else NavigationExecutor.INTENT_PREVIEW_ROUTES,
            slots = slots + mapOf(
                "navigationOperation" to SlotValue.StringValue(operation),
                NavigationExecutor.SLOT_POINAME to SlotValue.StringValue(target.name),
                NavigationExecutor.SLOT_LAT to SlotValue.Number(target.latitude),
                NavigationExecutor.SLOT_LON to SlotValue.Number(target.longitude),
            ) + if (preference == null) emptyMap() else mapOf("routePreviewPreference" to SlotValue.StringValue(preference.name)),
            confidence = 1.0,
            source = source,
        ),
        turnId,
        isGpsCoordinate,
    )

    private fun identitySlots(snapshot: NavigationSnapshot): Map<String, SlotValue> {
        val taskId = snapshot.taskId ?: return emptyMap()
        val interactionId = snapshot.interactionId ?: return emptyMap()
        return mapOf(
            "taskId" to SlotValue.StringValue(taskId),
            "taskRevision" to SlotValue.Number(snapshot.candidateVersion.toDouble()),
            "interactionId" to SlotValue.StringValue(interactionId),
        )
    }
}
