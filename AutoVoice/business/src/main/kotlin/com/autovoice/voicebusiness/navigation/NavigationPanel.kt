package com.autovoice.voicebusiness.navigation

import com.autovoice.business.api.TaskKey
import com.autovoice.navigation.Step

/** The UI only receives labels, opaque target IDs and the identity of this exact question. */
class NavigationPanel(
    val identity: TaskKey,
    val expectationId: String,
    val prompt: String,
    val options: List<Pair<String, String>>,
    val confirm: String?,
    val step: Step,
    val target: String?,
    val startOffered: Boolean,
    val cancelLabel: String = "取消草稿",
) {
    fun choices() = if (options.isEmpty() || target == null) null
        else PresentedChoices(identity, expectationId, target, options.map { it.first }, startOffered)
}
