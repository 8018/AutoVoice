package com.autovoice.common.invite

import com.google.gson.JsonParser
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64
import java.util.UUID

class InviteClientTest {
    private class Store : InstallationStore {
        override var installationId = UUID.randomUUID().toString()
        override var deviceId: String? = null
        var pair: KeyPair? = null
        override fun keys() = pair
        override fun generate() = KeyPairGenerator.getInstance("EC").apply { initialize(256) }
            .generateKeyPair().also { pair = it }
        override fun bind(deviceId: String) { this.deviceId = deviceId }
        override fun clear() {
            installationId = UUID.randomUUID().toString()
            pair = null
            deviceId = null
        }
    }

    private val store = Store()
    private val origin = "https://example.invalid"
    private val upload = "$origin/api/telemetry/events"
    private var now = 0L
    private var nonce = 0
    private val seen = mutableSetOf<String>()
    private var tickets = 0
    private var tokens = 0
    private var status = 200
    private var error = "device_revoked"
    private var restart = false
    private var tokenFailure = false

    private fun verify(url: String, headers: Headers, scope: String?) {
        val (head, body, signature) = headers["DPoP"]!!.split(".")
        val decoder = Base64.getUrlDecoder()
        fun json(part: String) = JsonParser.parseString(String(decoder.decode(part))).asJsonObject
        val header = json(head)
        assertEquals("dpop+jwt", header["typ"].asString)
        assertEquals("ES256", header["alg"].asString)
        assertEquals(setOf("kty", "crv", "x", "y"), header["jwk"].asJsonObject.keySet())
        val verifier = Signature.getInstance("SHA256withECDSAinP1363Format")
        verifier.initVerify(store.pair!!.public)
        verifier.update("$head.$body".toByteArray())
        assertTrue(verifier.verify(decoder.decode(signature)))
        val claims = json(body)
        assertTrue(seen.add(claims["jti"].asString))
        assertEquals("POST", claims["htm"].asString)
        assertEquals(url, claims["htu"].asString)
        assertEquals("n$nonce", claims["nonce"].asString)
        assertEquals(1234567890L, claims["iat"].asLong)
        if (scope == null) {
            assertNull(headers["Authorization"])
            assertFalse(claims.has("ath"))
        } else {
            assertEquals("DPoP $scope", headers["Authorization"])
            val hash = MessageDigest.getInstance("SHA-256").digest(scope.toByteArray())
            assertArrayEquals(hash, decoder.decode(claims["ath"].asString))
        }
    }

    private fun respond(request: Request): Response {
        val route = request.url.pathSegments.last()
        fun response(body: String, code: Int = 200) = Response.Builder()
            .request(request).protocol(Protocol.HTTP_1_1).code(code).message("mock")
            .header("Location", "https://other.invalid").body(body.toResponseBody()).build()
        if (status != 200) return response("""{"error":"$error"}""", status)
        if (route == "challenge") {
            assertNull(request.header("DPoP"))
            return response("""{"nonce":"n${++nonce}","serverTimeMs":1234567890123,"expiresIn":60}""")
        }
        verify(request.url.toString(), request.headers, if (route == "ticket") "voice:connect" else null)
        val body = JsonParser.parseString(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).asJsonObject
        return when (route) {
            "activate" -> {
                assertEquals(store.installationId, body["installationId"].asString)
                response("""{"deviceId":"test"}""")
            }
            "token" -> {
                tokens++
                if (tokenFailure) return response("""{"error":"service_unavailable"}""", 503)
                val scope = body["scope"].asString
                response("""{"scope":"$scope","accessToken":"$scope","tokenType":"DPoP","expiresIn":600}""")
            }
            "ticket" -> if (restart) {
                restart = false
                response("""{"error":"invalid_token"}""", 401)
            } else response("""{"ticket":"t${++tickets}","deviceId":"test","expiresIn":30}""")
            else -> error(route)
        }
    }

    private fun client() = HttpInviteClient(origin, store,
        OkHttpClient.Builder().addInterceptor { respond(it.request()) }.build()) { now }

    @Test fun restartConcurrentRefreshAndScopedProof() = runBlocking {
        client().activate("synthetic")
        val client = client()
        assertEquals("test", client.deviceId)
        repeat(2) {
            val batch = List(8) { async { client.ticket().ticket } }.awaitAll()
            assertEquals(8, batch.distinct().size)
            assertEquals(it + 1, tokens)
            now += 600
        }
        repeat(2) {
            val headers = Headers.Builder()
            client.uploadHeaders("POST", upload).values.forEach { (name, value) -> headers.add(name, value) }
            verify(upload, headers.build(), "telemetry:write")
        }
        assertEquals(3, tokens)
        restart = true
        client.ticket()
        assertEquals(5, tokens)
    }

    @Test fun refreshOncePerRejectedTokenEvenOnFailureAndIgnoreLateRejections() = runBlocking {
        val client = client()
        client.activate("synthetic")
        client.ticket()
        suspend fun issue() = client.uploadHeaders("POST", upload)
        suspend fun renew(auth: UploadHeaders): UploadHeaders {
            auth.invalidate()
            return requireNotNull(auth.refresh).invoke { true }
        }
        val batch = List(9) { issue() }
        val refreshed = batch.take(8).map { async { renew(it) } }.awaitAll()
        assertEquals(8, refreshed.map { it.values["DPoP"] }.distinct().size)
        assertTrue(refreshed.all { it.refresh == null })
        assertEquals(3, tokens)
        renew(batch.last())
        client.ticket()
        assertEquals(3, tokens)
        restart = true
        client.ticket()
        issue()
        assertEquals(4, tokens, "voice renewal leaves telemetry intact")
        refreshed.first().invalidate()
        issue()
        assertEquals(5, tokens, "second 401 only retires the replacement")
        val rejected = List(8) { issue() }
        tokenFailure = true
        val failed = rejected.map { async { runCatching { renew(it) }.isFailure } }.awaitAll()
        assertTrue(failed.all { it })
        assertEquals(6, tokens)
    }

    @Test fun clearAndReactivationFencePendingUploadEvenWithSameDeviceId() = runBlocking {
        val client = client()
        client.activate("synthetic")
        val initial = client.uploadHeaders("POST", upload)
        client.clear()
        assertFalse(initial.current())
        client.activate("synthetic")
        assertFalse(initial.current())
        assertTrue(runCatching { requireNotNull(initial.refresh).invoke { true } }.isFailure)
        assertEquals(1, tokens)
    }

    @Test fun refuseUnsafeDestinationsAndRedirects() {
        assertThrows<IllegalArgumentException> { inviteOrigin("http://example.invalid") }
        val client = client()
        for (url in listOf("$origin/admin", "$upload?x=2", "$origin.evil/api/telemetry/events")) {
            assertThrows<IllegalArgumentException> { runBlocking { client.uploadHeaders("POST", url) } }
        }
        status = 307
        assertEquals("redirect_rejected", assertThrows<InviteException> {
            runBlocking { client.activate("test") }
        }.code)
    }

    @Test fun lostKeyAndRevocationClearButThrottlingPreservesBinding() {
        val client = client()
        fun failure() = assertThrows<InviteException> { runBlocking { client.ticket() } }.code
        runBlocking { client.activate("synthetic") }
        store.pair = null
        assertEquals("key_lost", failure())
        assertNull(client.deviceId)
        runBlocking { client.activate("synthetic") }
        for (code in listOf("rate_limited", "quota_exceeded", "access_unavailable", "service_unavailable")) {
            status = if (code.endsWith("_unavailable")) 503 else 429
            error = code
            assertEquals(error, failure())
            assertEquals("test", client.deviceId)
        }
        status = 403
        error = "device_revoked"
        assertEquals(error, failure())
        assertNull(store.pair)
        assertNull(client.deviceId)
    }
}
