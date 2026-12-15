package com.autovoice.app

import com.autovoice.business.BusinessGatewayBindings
import com.autovoice.business.TravelGuideSnapshot
import com.autovoice.common.GatewayConnectionOwner
import com.autovoice.tts.GatewayTtsSynthesizer
import com.autovoice.voicebusiness.navigation.NavigationTaskContextRef

/** Application composition for the business and playback consumers of the shared connection. */
internal class ApplicationGatewayBindings(
    owner: GatewayConnectionOwner,
    onGuideChanged: (TravelGuideSnapshot) -> Unit = {},
    onNavigationContextMissing: (NavigationTaskContextRef) -> Unit = {},
    onSessionRecovery: (String, Boolean) -> Unit = { _, _ -> },
    onLost: () -> Unit = {},
) : AutoCloseable {
    private val business = BusinessGatewayBindings(owner, onGuideChanged, onNavigationContextMissing, onSessionRecovery, onLost)
    private val synthesisLease = owner.acquire()
    val ttsSynthesizer = GatewayTtsSynthesizer(synthesisLease.bridge, synthesisLease.protocol, synthesisLease::ensureReady)
    val news get() = business.news
    val travelGuide get() = business.travelGuide
    fun startTravelGuide(turnId: String) = business.startTravelGuide(turnId)
    fun sendNavigationSelectionStart(context: NavigationTaskContextRef) = business.sendNavigationSelectionStart(context)

    override fun close() {
        synthesisLease.close()
        business.close()
    }
}
