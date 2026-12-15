package com.autovoice.app

import androidx.test.platform.app.InstrumentationRegistry
import com.autovoice.app.navigation.NavigationDispatch
import com.autovoice.app.navigation.NavigationInputController
import com.autovoice.app.navigation.NavigationPanel
import com.autovoice.business.AdoptedTurn
import com.autovoice.common.GatewayProtocolSender
import com.autovoice.gatewayclient.GatewayClientFactory
import com.autovoice.protocol.navigation.NavigationWire
import com.autovoice.voicebusiness.navigation.*
import com.autovoice.voicecore.GatewayMessage
import com.google.gson.JsonParser
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Explicit, silent DEV probe. No Activity, audio output, saved places or physical map. */
class NavigationInputDeviceTest {
    @Before fun devOnly() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("devNavigation") == "true")
        check(BuildConfig.DEBUG && BuildConfig.NAVIGATION_PROPOSAL_TEST &&
            BuildConfig.ONLINE_CONFIG_ASSET == "demo-dev.json")
    }

    @Test fun adoptedInputsUseOneVerifiedChoice() = runBlocking {
        withContext(Dispatchers.Main) {
            for (source in listOf("transcript", "typed", "tap", "negated", "cancelled")) {
                var panel: NavigationPanel? = null
                val queue = ArrayDeque<NavigationOperation>()
                val inputs = NavigationInputController({ panel = it }, queue::addLast)
                val starts = mutableListOf<String>()
                val dispatch = NavigationDispatch(inputs, { null }, { null }, { true }, { null },
                    plan = { listOf(MapRoute("path", 100, 20, 0.0)) },
                    query = {
                        check(it["action"] == "REVALIDATE" && it["candidateIds"] == listOf("B") &&
                            it["evidenceRefs"] == listOf("eB"))
                        JsonParser.parseString("""{"status":"VALID","evidenceRefs":["eB"]}""").asJsonObject
                    }, effects = NavigationEffects({ id, route, _, path, valid ->
                        check(valid() && path == "path")
                        starts.add(route.destination.name)
                        NavigationActionResult(id, NavigationActionStatus.STARTED, "recorded")
                    }, System::currentTimeMillis), feedback = {})
                val choices = listOf("A", "B", "C").joinToString(",") {
                    """{"id":"$it","name":"地点$it","point":{"crs":"GCJ02","lat":2,"lon":3},"evidenceRef":"e$it"}"""
                }
                val reply = JsonParser.parseString("""{"segmentId":"seg","kind":"navigation","navigationProposal":{
                    "turnId":"offer","base":null,"purpose":"NAVIGATE","queryRef":"q","kind":"RESOLVED",
                    "preferences":[],"requirements":[],"stops":[{"stopId":"one","candidates":[$choices]}]}}""").asJsonObject
                inputs.capture("offer")
                inputs.adopt(AdoptedTurn("offer", "导航到地点", proposal = GatewayMessage("reply", reply)))
                val shown = requireNotNull(panel)
                inputs.presented(shown)
                when (source) {
                    "tap" -> inputs.click(shown, "B")
                    "cancelled" -> inputs.click(shown, null)
                    else -> {
                        inputs.capture("answer", if (source == "typed") "第二个" else null)
                        inputs.transcript("answer", when (source) {
                            "negated" -> "不要去第二个"
                            "typed" -> "第三个"
                            else -> "第二个"
                        })
                        inputs.adopt(AdoptedTurn("answer", "第一个"))
                    }
                }
                if (source != "negated") inputs.click(shown, "A")
                val first = queue.firstOrNull()
                while (queue.isNotEmpty()) dispatch.dispatch(queue.removeFirst())
                first?.let { dispatch.dispatch(it) }
                check(starts == if (source in setOf("negated", "cancelled")) emptyList() else listOf("地点B")) { source }
            }
        }
    }

    @Test fun devTextProposalIsReadOnly() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cloud = context.assets.open(BuildConfig.ONLINE_CONFIG_ASSET).bufferedReader().use {
            JsonParser.parseReader(it).asJsonObject.getAsJsonObject("cloud")
        }
        val channel = GatewayClientFactory.create(cloud["gatewayUrl"].asString, cloud["deviceId"].asString,
            BuildConfig.GATEWAY_AUTH_TOKEN.ifBlank { cloud["authToken"].asString }, navigationProposals = true)
        try {
            channel.connect()
            check(channel.supportsCapability(NavigationWire.CAPABILITY)) { "DEV did not negotiate navigation proposals" }
            val id = UUID.randomUUID().toString()
            val text = "导航到上海虹桥机场T2航站楼"
            var panel: NavigationPanel? = null
            val inputs = NavigationInputController({ panel = it }, { error("Unconfirmed proposal executed") })
            inputs.capture(id, text)
            val response = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(40000) {
                    channel.messages.first { it.type in setOf("reply", "audio_reply_end", "error") }
                }
            }
            GatewayProtocolSender(channel, captureNavigation = inputs::wireContext)
                .textRequest(checkNotNull(channel.currentSessionId()), id, id, id, text, "zh-CN")
            val frame = response.await()
            check(frame.payload.has("navigationProposal")) { "Missing proposal in ${frame.type}" }
            inputs.adopt(AdoptedTurn(id, text, proposal = frame))
            val offer = requireNotNull(panel)
            check(offer.options.any { it.second.contains("T2", true) || it.second.contains("2号航站楼") })
            inputs.presented(offer)
            inputs.click(offer, null)
            check(inputs.current == null)
        } finally {
            channel.disconnect()
        }
    }
}
