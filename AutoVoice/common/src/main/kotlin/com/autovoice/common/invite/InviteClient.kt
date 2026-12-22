package com.autovoice.common.invite

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.nimbusds.jose.*
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.util.Base64URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyPair
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.util.UUID
import java.util.concurrent.TimeUnit

interface InviteClient {
    val deviceId: String?
    suspend fun activate(code: String, alias: String = ""): String
    suspend fun ticket(): VoiceTicket

    /** Send only on the exact request, with automatic redirects and retries disabled. */
    suspend fun uploadHeaders(method: String, url: String): UploadHeaders

    /** May wait for an in-flight exchange and access storage. Call off the main thread. */
    fun clear()
}

/** Never include credentials in generated toString, logs or error messages. */
class UploadHeaders(
    val values: Map<String, String>,
    val current: () -> Boolean = { true },
    val invalidate: () -> Unit = {},
    val refresh: (suspend (() -> Boolean) -> UploadHeaders)? = null,
)

class VoiceTicket(val deviceId: String, val ticket: String)
class InviteException(val code: String) : IOException(code)

interface InstallationStore {
    val deviceId: String?
    val installationId: String
    fun keys(): KeyPair?
    fun generate(): KeyPair
    fun bind(deviceId: String)
    fun clear()
}

fun inviteOrigin(value: String): String {
    val url = value.toHttpUrl()
    require(url.isHttps && url.encodedPath == "/" && url.query == null && url.fragment == null &&
        url.username.isEmpty() && url.password.isEmpty())
    return url.toString().removeSuffix("/")
}

class HttpInviteClient internal constructor(
    origin: String,
    private val store: InstallationStore,
    client: OkHttpClient,
    private val seconds: () -> Long,
) : InviteClient {
    constructor(origin: String, store: InstallationStore) :
        this(origin, store, OkHttpClient(), { System.nanoTime() / 1_000_000_000 })

    private val origin = inviteOrigin(origin)
    private val base = "${this.origin}/api/invite/v1"
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(15, TimeUnit.SECONDS).build()
    private class Token(val value: String, val refreshAt: Long) {
        @Volatile var rejected = false
    }
    @Volatile private var generation = 0L
    private val tokens = mutableMapOf<String, Token>()

    override val deviceId get() = store.deviceId

    @Synchronized
    override fun clear() {
        generation++
        tokens.clear()
        store.clear()
    }

    // Serialize activation, refresh and clear so a late response cannot resurrect a cleared identity.
    private suspend fun <T> exchange(action: () -> T): T = withContext(Dispatchers.IO) {
        synchronized(this@HttpInviteClient) {
            try {
                action()
            } catch (e: InviteException) {
                if (e.code == "key_lost" || e.code == "device_revoked") clear()
                throw e
            } catch (_: GeneralSecurityException) {
                throw InviteException("key_unavailable")
            } catch (_: IOException) {
                throw InviteException("network_error")
            } catch (_: RuntimeException) {
                throw InviteException("invalid_response")
            }
        }
    }

    override suspend fun activate(code: String, alias: String): String = exchange {
        if (store.keys() == null) {
            if (deviceId != null) clear()
            store.generate()
        }
        val payload = JsonObject().apply {
            addProperty("code", code)
            addProperty("installationId", store.installationId)
            addProperty("alias", alias)
        }
        val url = "$base/activate"
        val id = post(url, payload, proof(url)).field("deviceId")
        generation++
        tokens.clear()
        store.bind(id)
        id
    }

    override suspend fun ticket(): VoiceTicket = exchange {
        val url = "$base/ticket"
        fun issue() = post(url, JsonObject(), proof(url, token("voice:connect").value))
        val result = try {
            issue()
        } catch (e: InviteException) {
            // A server restart can invalidate a token before its advertised expiry.
            if (e.code != "invalid_token") throw e
            tokens.remove("voice:connect")
            issue()
        }
        val id = result.field("deviceId")
        if (id != deviceId) throw InviteException("invalid_response")
        VoiceTicket(id, result.field("ticket"))
    }

    override suspend fun uploadHeaders(method: String, url: String): UploadHeaders {
        val target = url.toHttpUrl()
        require(method == "POST" && target.toString() == url && url.startsWith("$origin/") &&
            target.query == null && target.fragment == null &&
            target.encodedPath in setOf(
                "/api/telemetry/round", "/api/telemetry/events",
                "/api/telemetry/audio", "/api/v2/telemetry/ingest",
            ))
        return exchange {
            val version = generation
            val id = deviceId ?: throw InviteException("not_activated")
            val scope = "telemetry:write"
            val initial = token(scope)
            val current = { generation == version && deviceId == id }
            UploadHeaders(proof(url, initial.value), current, invalidate = { initial.rejected = true }) { permitted ->
                val context = currentCoroutineContext()
                exchange {
                    context.ensureActive()
                    check(current() && permitted())
                    // Only one request may replace this exact token. A failed exchange leaves
                    // no entry, so late denials cannot start another exchange for the same batch.
                    val cached = tokens[scope] ?: throw InviteException("invalid_token")
                    val fresh = if (cached === initial) {
                        tokens.remove(scope)
                        token(scope)
                    } else {
                        check(!cached.rejected && seconds() < cached.refreshAt)
                        cached
                    }
                    context.ensureActive()
                    check(current() && permitted())
                    UploadHeaders(proof(url, fresh.value), current, invalidate = { fresh.rejected = true })
                }
            }
        }
    }

    private fun token(scope: String): Token {
        val id = deviceId ?: throw InviteException("not_activated")
        val now = seconds()
        return tokens[scope]?.takeIf { !it.rejected && now < it.refreshAt } ?: run {
            val endpoint = "$base/token"
            val body = JsonObject().apply {
                addProperty("deviceId", id)
                addProperty("scope", scope)
            }
            val result = post(endpoint, body, proof(endpoint))
            if (result.field("scope") != scope || result.field("tokenType") != "DPoP")
                throw InviteException("invalid_response")
            val ttl = result.get("expiresIn").asLong.coerceIn(1, 600)
            Token(result.field("accessToken"), now + ttl - 30).also { tokens[scope] = it }
        }
    }

    private fun proof(url: String, token: String? = null): Map<String, String> {
        val keys = store.keys() ?: throw InviteException("key_lost")
        val challenge = post("$base/challenge", JsonObject(), emptyMap())
        val jwk = ECKey.Builder(Curve.P_256, keys.public as ECPublicKey).build()
        val header = JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType("dpop+jwt")).jwk(jwk).build()
        val claims = JsonObject().apply {
            addProperty("jti", UUID.randomUUID().toString())
            addProperty("htm", "POST")
            addProperty("htu", url)
            addProperty("iat", challenge.get("serverTimeMs").asLong / 1000)
            addProperty("nonce", challenge.field("nonce"))
            if (token != null) {
                val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
                addProperty("ath", Base64URL.encode(digest).toString())
            }
        }
        val jwt = JWSObject(header, Payload(claims.toString()))
        try {
            jwt.sign(ECDSASigner(keys.private, Curve.P_256))
        } catch (e: JOSEException) {
            // Provider failures may be transient. Only discard an unusable key.
            if (e.cause is InvalidKeyException) throw InviteException("key_lost")
            throw InviteException("key_unavailable")
        }
        return buildMap {
            put("DPoP", jwt.serialize())
            if (token != null) put("Authorization", "DPoP $token")
        }
    }

    private fun post(url: String, payload: JsonObject, headers: Map<String, String>): JsonObject {
        val request = Request.Builder().url(url)
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
        headers.forEach { (key, value) -> request.header(key, value) }
        return http.newCall(request.build()).execute().use {
            if (it.isRedirect) throw InviteException("redirect_rejected")
            val source = it.body!!.source()
            if (source.request(16_385)) throw InviteException("invalid_response")
            val json = JsonParser.parseString(source.readUtf8()).asJsonObject
            if (it.code != 200) {
                val code = json.field("error")
                throw InviteException(if (code in setOf(
                    "invite_invalid", "invalid_proof", "invalid_token", "invalid_ticket",
                    "device_revoked", "rate_limited", "quota_exceeded", "access_unavailable", "service_unavailable",
                )) code else "service_error")
            }
            json
        }
    }

    private fun JsonObject.field(key: String): String =
        get(key)?.asString?.takeIf { it.isNotBlank() } ?: throw InviteException("invalid_response")
}
