package com.autovoice.app
import com.autovoice.app.navigation.NavigationInputController
import com.autovoice.voicebusiness.navigation.NavigationPanel
import com.autovoice.business.api.AdoptedTurn
import com.autovoice.common.observeConnectionLoss
import com.autovoice.gatewayclient.GatewayConnectionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ConnectionLossObserverTest {
    @Test fun `idle connection loss closes list without a pending reply and ready does not replay it`() = runTest {
        val states = MutableStateFlow(GatewayConnectionState.DISCONNECTED)
        var panel: NavigationPanel? = null
        val input = NavigationInputController({ panel = it }, { error("disconnected choice must not launch") })
        var losses = 0
        val observer = observeConnectionLoss(backgroundScope, states) { losses++; input.connectionLost() }
        states.value = GatewayConnectionState.CONNECTING; runCurrent()
        assertEquals(0, losses)
        states.value = GatewayConnectionState.READY; runCurrent()
        input.capture("offer")
        input.adopt(airportOffer())
        input.presented(requireNotNull(panel))
        input.capture("answer")
        states.value = GatewayConnectionState.DISCONNECTED; runCurrent()
        assertNull(panel)
        assertNull(input.current)
        assertEquals(1, losses)
        states.value = GatewayConnectionState.CONNECTING; runCurrent()
        states.value = GatewayConnectionState.DISCONNECTED; runCurrent()
        assertEquals(1, losses)
        states.value = GatewayConnectionState.READY; runCurrent()
        input.adopt(AdoptedTurn("answer", "第二个"))
        assertNull(panel)
        assertNull(input.current)
        observer.cancel()
    }
}
