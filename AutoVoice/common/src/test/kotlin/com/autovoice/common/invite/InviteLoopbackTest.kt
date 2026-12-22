package com.autovoice.common.invite

import com.autovoice.common.telemetry.TelemetryEventBatch
import com.autovoice.common.telemetry.TelemetryEventPayload
import com.autovoice.common.telemetry.TelemetryTransport
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.net.ServerSocket
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.*
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Opt-in cross-build test. Uses the local app.jar and a throwaway loopback TLS identity. */
@EnabledIfEnvironmentVariable(named = "AUTOVOICE_LOCAL_INVITE_JAR", matches = ".+")
class InviteLoopbackTest {
    @TempDir lateinit var dir: Path
    private class Device : InstallationStore {
        override var deviceId: String? = null
        override val installationId = UUID.randomUUID().toString()
        private var pair: KeyPair? = null
        override fun keys() = pair
        override fun generate() = KeyPairGenerator.getInstance("EC").apply { initialize(256) }
            .generateKeyPair().also { pair = it }
        override fun bind(deviceId: String) { this.deviceId = deviceId }
        override fun clear() { pair = null; deviceId = null }
    }

    private val secret = UUID.randomUUID().toString()
    private val port = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
    private val origin = "https://127.0.0.1:$port"
    private lateinit var http: OkHttpClient

    @Test fun activateReconnectRevokeAndReplace() {
        val bin = Path.of(System.getProperty("java.home"), "bin")
        val tls = dir.resolve("test.p12")
        val password = UUID.randomUUID().toString()
        val keytool = ProcessBuilder(bin.resolve("keytool").toString(), "-genkeypair", "-alias", "test",
            "-keyalg", "EC", "-dname", "CN=localhost", "-ext", "SAN=ip:127.0.0.1", "-validity", "1",
            "-storetype", "PKCS12", "-keystore", tls.toString(), "-storepass:env", "TEMP_PASS")
        keytool.environment()["TEMP_PASS"] = password
        assertEquals(0, keytool.start().waitFor())
        val keyStore = KeyStore.getInstance("PKCS12").apply {
            tls.toFile().inputStream().use { load(it, password.toCharArray()) }
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore)
        }.trustManagers.single() as X509TrustManager
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        http = OkHttpClient.Builder().sslSocketFactory(ssl.socketFactory, trust)
            .followRedirects(false).callTimeout(10, TimeUnit.SECONDS).build()
        val server = ProcessBuilder(bin.resolve("java").toString(), "-jar", System.getenv("AUTOVOICE_LOCAL_INVITE_JAR"))
            .directory(dir.toFile()).redirectErrorStream(true).redirectOutput(dir.resolve("boot.log").toFile())
        server.environment().apply {
            keys.retainAll(setOf("SystemRoot", "TEMP", "TMP", "PATH", "HOME", "USERPROFILE", "WINDIR"))
            put("SPRING_PROFILES_ACTIVE", "production")
            put("SERVER_ADDRESS", "127.0.0.1")
            put("AUTOVOICE_PORT", port.toString())
            put("AUTOVOICE_SSL_ENABLED", "true")
            put("AUTOVOICE_SSL_KEYSTORE", tls.toUri().toString())
            put("AUTOVOICE_SSL_KEYSTORE_PASSWORD", password)
            put("AUTOVOICE_SSL_KEYSTORE_TYPE", "PKCS12")
            put("AUTOVOICE_GATEWAY_AUTH_ENABLED", "true")
            put("AUTOVOICE_TELEMETRY_ADMIN_TOKEN", UUID.randomUUID().toString())
            put("AUTOVOICE_TELEMETRY_DB", dir.resolve("telemetry.db").toString())
            put("AUTOVOICE_TELEMETRY_AUDIO_DIR", dir.resolve("audio").toString())
            put("AUTOVOICE_TELEMETRY_ENABLED", "true")
            put("AUTOVOICE_INVITE_ENABLED", "true")
            put("AUTOVOICE_INVITE_PUBLICORIGIN", origin)
            put("AUTOVOICE_INVITE_SERVICETOKEN", secret)
            put("AUTOVOICE_INVITE_DBPATH", dir.resolve("invite.db").toString())
            for (key in listOf("MEMBERVOICEMILLIS", "MEMBERMODELUNITS", "SITEVOICEMILLIS", "SITEMODELUNITS")) {
                put("AUTOVOICE_INVITE_$key", "10000")
            }
        }
        fun start(): Process {
            val child = server.start()
            try {
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(90)
                while (true) {
                    if (!child.isAlive || System.nanoTime() > end) {
                        val causes = dir.resolve("boot.log").toFile().readLines().filter { it.startsWith("Caused by:") }
                            .map { it.substringBefore(": ", "Caused by") + " " + it.substringAfter(": ").substringBefore(":") }
                        error("Local server failed startup: $causes")
                    }
                    try {
                        if (http.newCall(Request.Builder().url("$origin/health/ready").build()).execute().use { it.isSuccessful }) break
                    } catch (_: java.io.IOException) { /* still starting */ }
                    Thread.sleep(150)
                }
                return child
            } catch (failure: Throwable) {
                child.destroyForcibly().waitFor()
                throw failure
            }
        }
        var child = start()
        fun stop() {
            child.destroy()
            if (!child.waitFor(10, TimeUnit.SECONDS)) child.destroyForcibly().waitFor()
            http.connectionPool.evictAll()
        }
        try {
            runBlocking { exercise { stop(); child = start() } }
        } finally {
            stop()
            http.dispatcher.executorService.shutdownNow()
            http.connectionPool.evictAll()
        }
    }

    private fun admin(path: String, payload: String = "{}") = http.newCall(Request.Builder()
        .url("$origin/internal/invite/v1/$path").header("X-Invite-Service-Token", secret)
        .post(payload.toRequestBody("application/json".toMediaType())).build()).execute().use {
        assertEquals(200, it.code, path)
        JsonParser.parseString(it.body!!.string()).asJsonObject
    }

    private inner class Link(ticket: VoiceTicket) : WebSocketListener() {
        val events = LinkedBlockingQueue<String>()
        val closed = CountDownLatch(1)
        val socket = http.newWebSocket(Request.Builder().url("$origin/ws").build(), this).apply {
            send("""{"type":"hello","payload":{"client":"test","protocolVersion":"1.2","deviceId":"${ticket.deviceId}","authToken":"${ticket.ticket}"}}""")
        }
        override fun onMessage(webSocket: WebSocket, text: String) {
            events.add(JsonParser.parseString(text).asJsonObject["type"].asString)
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            closed.countDown()
        }
        fun first(): String? = events.poll(5, TimeUnit.SECONDS)
    }

    private suspend fun exercise(restart: () -> Unit) {
        fun client(device: Device) = HttpInviteClient(origin, device, http) { System.nanoTime() / 1_000_000_000 }
        val first = Device()
        val calls = CopyOnWriteArrayList<String>()
        val observed = http.newBuilder().addNetworkInterceptor { chain ->
            val request = chain.request()
            chain.proceed(request).also { calls.add(request.url.pathSegments.last() + "/" + it.code) }
        }.build()
        val a = HttpInviteClient(origin, first, observed) { System.nanoTime() / 1_000_000_000 }
        val b = client(Device())
        val invitation = admin("members", """{"note":"local"}""")
        val code = invitation["code"].asString
        val member = invitation["memberId"].asString
        val old = a.activate(code)
        assertEquals("invite_invalid", (runCatching { b.activate(code) }.exceptionOrNull() as InviteException).code)
        val url = "$origin/api/telemetry/events"
        fun upload(headers: Map<String, String>): Int {
            val request = Request.Builder().url(url)
                .post("""{"utteranceId":"loop","events":[{"stage":"vad","seq":1}]}"""
                    .toRequestBody("application/json".toMediaType()))
            headers.forEach { (name, value) -> request.header(name, value) }
            return http.newCall(request.build()).execute().use { it.code }
        }
        assertEquals(401, upload(emptyMap()))
        val headers = a.uploadHeaders("POST", url).values
        assertEquals(200, upload(headers))
        assertEquals(401, upload(headers))
        restart()
        calls.clear()
        val transport = TelemetryTransport.create(observed, origin, a::uploadHeaders)
        val event = TelemetryEventPayload("vad", System.currentTimeMillis(), "info", emptyMap(), seq = 1)
        assertEquals(200, transport.postEvents(TelemetryEventBatch("restart", listOf(event))))
        assertEquals(listOf("challenge/200", "events/401", "challenge/200", "token/200",
            "challenge/200", "events/200"), calls.toList())
        java.sql.DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("telemetry.db")).use { db ->
            db.createStatement().use { query ->
                query.executeQuery("SELECT count(*) FROM events WHERE ts_ms = ${event.tsMs}").use {
                    assertTrue(it.next())
                    assertEquals(1, it.getInt(1))
                }
            }
        }
        val stale = a.uploadHeaders("POST", url).values
        val ticket = client(first).ticket()
        val live = Link(ticket)
        assertEquals("ready", live.first())
        assertEquals("error", Link(ticket).first())
        val replacement = admin("members/$member/replace")["code"].asString
        assertEquals(old, a.ticket().deviceId)
        val current = b.activate(replacement)
        assertNotEquals(old, current)
        assertTrue(live.closed.await(5, TimeUnit.SECONDS))
        assertTrue(upload(stale) in setOf(401, 403))
        assertTrue(runCatching { a.ticket() }.isFailure)
        val next = Link(b.ticket())
        assertEquals("ready", next.first())
        admin("devices/$current/revoke")
        assertTrue(next.closed.await(5, TimeUnit.SECONDS))
        assertTrue(runCatching { b.ticket() }.isFailure)
    }
}
