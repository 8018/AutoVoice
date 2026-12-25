package com.autovoice.app

import com.autovoice.common.GatewayBridge
import com.autovoice.common.GatewaySpeechCommunication
import com.autovoice.gatewayclient.GatewayClient
import com.autovoice.voicecore.StreamingAudioReply
import com.autovoice.voiceengine.api.arbiter.DecisionSink
import com.autovoice.voiceengine.cloud.CloudAsrEngine
import com.autovoice.voiceengine.cloud.CloudNluEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel

/** Test composition mirrors VoiceEngineFactory without making GatewayBridge own ASR/NLU. */
internal fun speechBridgeFixture(
    client: GatewayClient,
    sink: DecisionSink,
    scope: CoroutineScope,
    pendingSignals: SendChannel<Unit> = Channel(Channel.BUFFERED),
    onPendingReceived: (String) -> Unit = {},
    onAsrResult: (String, Boolean, String) -> Unit = { _, _, _ -> },
    onAsrTurnEstablished: (String) -> Unit = {},
    onReplyText: (String, Boolean, String) -> Unit = { _, _, _ -> },
    onChatReply: (StreamingAudioReply) -> Unit = {},
    onChatSpeechStarted: () -> Unit = {},
    onChatFailure: () -> Unit = {},
): GatewayBridge {
    val bridge = GatewayBridge(client, scope, onChatReply, onChatSpeechStarted, onChatFailure)
    val communication = GatewaySpeechCommunication(bridge, { _, _ -> error("No text request in bridge fixture") }) { _, _ -> error("No audio request in bridge fixture") }
    CloudAsrEngine(communication, onAsrResult, onAsrTurnEstablished).register()
    CloudNluEngine(
        communication, sink, pendingSignals, onPendingReceived, onReplyText,
    ).register()
    return bridge
}
