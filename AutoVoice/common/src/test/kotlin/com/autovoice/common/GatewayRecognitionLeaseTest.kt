package com.autovoice.common

import com.autovoice.common.api.*
import com.autovoice.voicecore.CloudConfig
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class GatewayRecognitionLeaseTest {
    @Test fun rejectionLossRecoveryAndLateJoinShareOneSocket() = runBlocking {
        val server = MockWebServer();val socket = AtomicReference<WebSocket>()
        val recoveryHello = CompletableDeferred<WebSocket>()
        fun rejectedResponse() = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onClosing(ws: WebSocket,code: Int,reason: String) { ws.close(code,reason) }
            override fun onMessage(ws: WebSocket,text: String) {
                ws.send("""{"type":"error","payload":{"code":"BAD_AUTH","message":"secret-url-token"}}""")
            }
        })
        server.enqueue(rejectedResponse())
        fun readyResponse(holdReady: Boolean = false) = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onClosing(ws: WebSocket,code: Int,reason: String) { ws.close(code,reason) }
            override fun onOpen(ws: WebSocket,response: Response) { socket.set(ws) }
            override fun onMessage(ws: WebSocket,text: String) {
                if (holdReady) recoveryHello.complete(ws)
                else ws.send("""{"type":"ready","payload":{"sessionId":"test-session"}}""")
            }
        })
        server.enqueue(readyResponse());server.enqueue(rejectedResponse());server.enqueue(readyResponse(holdReady = true));server.start()
        val scope = CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val cfg = CloudConfig(enabled = true, gatewayUrl = "ws://localhost:${server.port}/", waitMs = 10)
        val owner = GatewayConnectionOwner(cfg, scope)
        val sessions = CopyOnWriteArrayList<String>()
        val factory = owner.recognitionLeases { sessions.add(it) }
        val first = factory.acquire()
        val diagnostics = CopyOnWriteArrayList<CloudConnectionDiagnostic>()
        val lost = CompletableDeferred<Unit>()
        first.observe(object : RecognitionLeaseListener {
            override fun onDiagnostic(event: CloudConnectionDiagnostic) { diagnostics.add(event) }
            override fun onLost() { lost.complete(Unit) }
        })
        try {
            assertTrue(runCatching { first.ensureReady() }.isFailure)
            assertFalse(lost.isCompleted)
            first.ensureReady()
            assertEquals(2, server.requestCount)
            socket.get().close(1001, "controlled loss")
            withTimeout(5000) { lost.await() }
            assertTrue(runCatching { first.ensureReady() }.isFailure)
            val reconnect = async { first.ensureReady() }
            val ws = withTimeout(5000) { recoveryHello.await() }
            assertFalse(reconnect.isCompleted)
            ws.send("""{"type":"ready","payload":{"sessionId":"recovered"}}""")
            reconnect.await()
            assertEquals(listOf(1L,2L,3L,4L), diagnostics.filter { it.outcome == CloudConnectionOutcome.STARTED }.map { it.attempt })
            assertEquals(listOf(CloudConnectionOutcome.FAILED, CloudConnectionOutcome.READY,
                CloudConnectionOutcome.LOST, CloudConnectionOutcome.FAILED, CloudConnectionOutcome.READY),
                diagnostics.map { it.outcome }.filterNot { it == CloudConnectionOutcome.STARTED })
            first.close()
            assertThrows(GatewayTransportException::class.java) { runBlocking { first.ensureReady() } }
            val states = mutableListOf<CloudConnectionOutcome>()
            factory.acquire().use { late ->
                late.observe(object : RecognitionLeaseListener {
                    override fun onDiagnostic(event: CloudConnectionDiagnostic) { states += event.outcome }
                })
                repeat(2) { late.ensureReady() }
            }
            assertEquals(listOf(CloudConnectionOutcome.STARTED, CloudConnectionOutcome.READY), states)
            assertEquals(listOf("test-session", "recovered", "recovered"), sessions)
            assertEquals(4, server.requestCount)
            owner.acquire().use { assertTrue(it.ready) }
        } finally { first.close(); owner.close(); scope.cancel(); server.shutdown() }
    }

    @Test fun throwingDiagnosticObserverCannotBreakHandshake() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onClosing(ws: WebSocket,code: Int,reason: String) { ws.close(code,reason) }
            override fun onMessage(ws: WebSocket,text: String) { ws.send("""{"type":"ready","payload":{"sessionId":"ok"}}""") }
        }));server.start()
        val scope = CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val cfg = CloudConfig(enabled = true, gatewayUrl = "ws://localhost:${server.port}/", waitMs = 10)
        val owner = GatewayConnectionOwner(cfg, scope)
        val lease = owner.recognitionLeases {}.acquire()
        val ready = CompletableDeferred<Unit>()
        lease.observe(object : RecognitionLeaseListener {
            override fun onDiagnostic(event: CloudConnectionDiagnostic) { error("broken observer") }
            override fun onReady(sessionId: String) { ready.complete(Unit) }
        })
        try {
            lease.ensureReady()
            withTimeout(5000) { ready.await() }
            assertEquals(1, server.requestCount)
        } finally { lease.close(); owner.close(); scope.cancel(); server.shutdown() }
    }
}
