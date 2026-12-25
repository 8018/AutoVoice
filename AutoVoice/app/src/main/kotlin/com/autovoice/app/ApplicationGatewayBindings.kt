package com.autovoice.app

import com.autovoice.business.BusinessGatewayBindings
import com.autovoice.business.TravelGuideSnapshot
import com.autovoice.common.GatewayConnectionOwner
import com.autovoice.common.asTtsGatewayPort
import com.autovoice.common.openContentStreamPort
import com.autovoice.tts.GatewayTtsSynthesizer

/** Application composition for the business and playback consumers of the shared connection. */
internal class ApplicationGatewayBindings(
    owner: GatewayConnectionOwner,
    onGuideChanged: (TravelGuideSnapshot) -> Unit = {},
    onLost: () -> Unit = {},
) : AutoCloseable {
    private val business = BusinessGatewayBindings(owner.openContentStreamPort(), onGuideChanged, onLost)
    private val synthesisLease = owner.acquire()
    val ttsSynthesizer = GatewayTtsSynthesizer(synthesisLease.asTtsGatewayPort())
    val news get() = business.news
    val travelGuide get() = business.travelGuide
    fun startTravelGuide(turnId: String) = business.startTravelGuide(turnId)

    override fun close() {
        synthesisLease.close()
        business.close()
    }
}
