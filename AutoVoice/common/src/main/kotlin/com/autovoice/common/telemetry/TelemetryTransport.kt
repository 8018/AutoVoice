package com.autovoice.common.telemetry

import com.autovoice.common.invite.InviteException
import com.autovoice.common.invite.UploadHeaders
import com.google.gson.Gson
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.HeaderMap
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.Part
import retrofit2.http.Tag

/** Only the telemetry HTTP contract lives here; Gateway WebSocket traffic is separate. */
interface TelemetryTransport {
    companion object {
        fun create(
            okHttp: OkHttpClient,
            baseUrl: String,
            sign: (suspend (String, String) -> UploadHeaders)? = null,
            permitted: (Boolean) -> Boolean = { true },
        ): TelemetryTransport = RetrofitTelemetryTransport(okHttp, baseUrl, sign, permitted)

        const val V2_INGEST_PATH = "api/v2/telemetry/ingest"
        const val TELEMETRY_TOKEN_HEADER = "X-Telemetry-Token"
    }

    suspend fun postRound(round: TelemetryRoundPayload): Int
    suspend fun postEvents(batch: TelemetryEventBatch): Int
    suspend fun postAudio(utteranceId: String, deviceId: String?, pcm: ByteArray): Int

    /**
     * Telemetry 2.0 batch endpoint (`POST /api/v2/telemetry/ingest`), gzip-compressed by default.
     * The default implementation returns 404 so older test doubles remain source-compatible.
     */
    suspend fun postEnvelope(envelope: TelemetryEnvelopeV2, gzip: Boolean = true): Int = 404
}

private interface TelemetryApi {
    @POST("api/telemetry/round")
    suspend fun postRound(
        @Tag auth: UploadHeaders, @HeaderMap headers: Map<String, String>, @Body body: TelemetryRoundPayload,
    ): Response<Unit>

    @POST("api/telemetry/events")
    suspend fun postEvents(
        @Tag auth: UploadHeaders, @HeaderMap headers: Map<String, String>, @Body body: TelemetryEventBatch,
    ): Response<Unit>

    @Multipart
    @POST("api/telemetry/audio")
    suspend fun postAudio(
        @Tag auth: UploadHeaders,
        @HeaderMap headers: Map<String, String>,
        @Part("utteranceId") utteranceId: RequestBody,
        @Part("deviceId") deviceId: RequestBody?,
        @Part file: MultipartBody.Part,
    ): Response<Unit>
}

internal class UploadRejected : IOException()
private class InvalidUploadToken : IOException()

// Only the server's bounded, unambiguous JSON denial can trigger an authenticated replay.
private fun okhttp3.Response.invalidToken(): Boolean = try {
    val json = peekBody(4097).use { if (it.contentLength() > 4096) null else it.string() }
    json != null && JsonReader(json.reader()).use { reader ->
        reader.strictness = Strictness.STRICT
        reader.beginObject()
        val rejected = reader.nextName() == "error" && reader.peek() == JsonToken.STRING &&
            reader.nextString() == "invalid_token"
        reader.endObject()
        rejected && reader.peek() == JsonToken.END_DOCUMENT
    }
} catch (_: Exception) {
    false
}

/** Retrofit owns REST declarations and JSON conversion; OkHttp owns transport policy. */
private class RetrofitTelemetryTransport(
    client: OkHttpClient,
    baseUrl: String,
    private val sign: (suspend (String, String) -> UploadHeaders)?,
    private val permitted: (Boolean) -> Boolean,
) : TelemetryTransport {
    private val okHttp = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .addInterceptor { chain ->
            val request = chain.request()
            val body = requireNotNull(request.body)
            // OkHttp may otherwise repeat a 503 with Retry-After: 0.
            val singleUse = object : RequestBody() {
                override fun contentType() = body.contentType()
                override fun contentLength() = body.contentLength()
                override fun isOneShot() = true
                override fun writeTo(sink: okio.BufferedSink) = body.writeTo(sink)
            }
            val auth = request.tag(UploadHeaders::class.java)
            if (!permitted(request.url.encodedPath.endsWith("/audio")) || auth?.current?.invoke() != true)
                throw UploadRejected()
            val response = chain.proceed(request.newBuilder().post(singleUse).build())
            if (sign != null && response.code == 401 && response.invalidToken()) {
                response.close()
                auth.invalidate()
                throw InvalidUploadToken()
            }
            response
        }
        .build()

    private suspend fun upload(path: String, send: suspend (UploadHeaders) -> Int): Int {
        val audio = path.endsWith("/audio")
        suspend fun checkAccess(auth: UploadHeaders? = null) {
            currentCoroutineContext().ensureActive()
            if (!permitted(audio) || auth?.current?.invoke() == false) throw UploadRejected()
        }
        suspend fun attempt(auth: UploadHeaders): Int {
            checkAccess(auth)
            if (auth.values["DPoP"].isNullOrBlank() || auth.values["Authorization"].isNullOrBlank())
                throw UploadRejected()
            return send(auth)
        }
        checkAccess()
        val auth = try {
            sign?.invoke("POST", base + path)
        } catch (e: InviteException) {
            if (e.code == "network_error" || e.code == "service_unavailable" || e.code == "rate_limited") throw e
            throw UploadRejected()
        } ?: return send(UploadHeaders(emptyMap()))
        try {
            return attempt(auth)
        } catch (_: InvalidUploadToken) {
            // Do not requeue a failed recovery on v2's ordinary network backoff.
            val refresh = auth.refresh ?: return 401
            checkAccess(auth)
            try {
                val code = attempt(refresh { permitted(audio) })
                if (code !in 200..299) throw UploadRejected()
                return code
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                throw UploadRejected()
            }
        }
    }

    private val base = baseUrl.trimEnd('/') + "/"
    private val gson = Gson()
    private val api = Retrofit.Builder()
        .baseUrl(base)
        .client(okHttp)
        .addConverterFactory(GsonConverterFactory.create())
        .build()
        .create(TelemetryApi::class.java)

    override suspend fun postRound(round: TelemetryRoundPayload): Int =
        upload("api/telemetry/round") { api.postRound(it, it.values, round).code() }

    override suspend fun postEvents(batch: TelemetryEventBatch): Int =
        upload("api/telemetry/events") { api.postEvents(it, it.values, batch).code() }

    override suspend fun postAudio(utteranceId: String, deviceId: String?, pcm: ByteArray): Int {
        val file = MultipartBody.Part.createFormData(
            "file",
            "$utteranceId.pcm",
            pcm.toRequestBody(OCTET_STREAM),
        )
        return upload("api/telemetry/audio") {
            api.postAudio(
                it, it.values, utteranceId.toRequestBody(),
                deviceId?.takeIf { id -> id.isNotBlank() }?.toRequestBody(), file,
            ).code()
        }
    }

    override suspend fun postEnvelope(envelope: TelemetryEnvelopeV2, gzip: Boolean): Int {
        val json = gson.toJson(envelope).toByteArray(Charsets.UTF_8)
        val bytes = if (gzip) gzip(json) else json
        return upload(TelemetryTransport.V2_INGEST_PATH) { headers ->
            val request = Request.Builder()
                .url(base + TelemetryTransport.V2_INGEST_PATH)
                .post(bytes.toRequestBody(JSON))
                .tag(UploadHeaders::class.java, headers)
                .apply { headers.values.forEach { (key, value) -> header(key, value) } }
                .apply { if (gzip) header("Content-Encoding", "gzip") }
                .build()
            execute(request)
        }
    }

    private suspend fun execute(request: Request): Int =
        suspendCancellableCoroutine { continuation ->
            val call = okHttp.newCall(request)
            continuation.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    response.use { if (continuation.isActive) continuation.resume(it.code) }
                }
            })
        }

    private fun gzip(input: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { it.write(input) }
        return output.toByteArray()
    }

    private companion object {
        val OCTET_STREAM = "application/octet-stream".toMediaType()
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
