package com.autovoice.common.telemetry

import com.google.gson.Gson
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.Part

/** Only the telemetry HTTP contract lives here; Gateway WebSocket traffic is separate. */
interface TelemetryTransport {
    companion object {
        fun create(
            okHttp: OkHttpClient,
            baseUrl: String,
            sign: (suspend (String, String) -> Map<String, String>)? = null,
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
    suspend fun postRound(@HeaderMap headers: Map<String, String>, @Body body: TelemetryRoundPayload): Response<Unit>

    @POST("api/telemetry/events")
    suspend fun postEvents(@HeaderMap headers: Map<String, String>, @Body body: TelemetryEventBatch): Response<Unit>

    @Multipart
    @POST("api/telemetry/audio")
    suspend fun postAudio(
        @HeaderMap headers: Map<String, String>,
        @Part("utteranceId") utteranceId: RequestBody,
        @Part("deviceId") deviceId: RequestBody?,
        @Part file: MultipartBody.Part,
    ): Response<Unit>
}

/** Retrofit owns REST declarations and JSON conversion; OkHttp owns transport policy. */
private class RetrofitTelemetryTransport(
    client: OkHttpClient,
    baseUrl: String,
    private val sign: (suspend (String, String) -> Map<String, String>)?,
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
            if (!permitted(request.url.encodedPath.endsWith("/audio"))) throw java.io.IOException("consent")
            chain.proceed(request.newBuilder().post(singleUse).build())
        }
        .build()

    private suspend fun headers(path: String): Map<String, String> {
        val audio = path.endsWith("/audio")
        check(permitted(audio))
        val headers = sign?.invoke("POST", base + path) ?: emptyMap()
        currentCoroutineContext().ensureActive()
        check(permitted(audio))
        if (sign != null) check(!headers["DPoP"].isNullOrBlank() && !headers["Authorization"].isNullOrBlank())
        return headers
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
        api.postRound(headers("api/telemetry/round"), round).code()

    override suspend fun postEvents(batch: TelemetryEventBatch): Int =
        api.postEvents(headers("api/telemetry/events"), batch).code()

    override suspend fun postAudio(utteranceId: String, deviceId: String?, pcm: ByteArray): Int {
        val file = MultipartBody.Part.createFormData(
            "file",
            "$utteranceId.pcm",
            pcm.toRequestBody(OCTET_STREAM),
        )
        return api.postAudio(
            headers("api/telemetry/audio"),
            utteranceId.toRequestBody(),
            deviceId?.takeIf { it.isNotBlank() }?.toRequestBody(),
            file,
        ).code()
    }

    override suspend fun postEnvelope(envelope: TelemetryEnvelopeV2, gzip: Boolean): Int {
        val json = gson.toJson(envelope).toByteArray(Charsets.UTF_8)
        val bytes = if (gzip) gzip(json) else json
        val request = Request.Builder()
            .url(base + TelemetryTransport.V2_INGEST_PATH)
            .post(bytes.toRequestBody(JSON))
            .apply { headers(TelemetryTransport.V2_INGEST_PATH).forEach { (key, value) -> header(key, value) } }
            .apply { if (gzip) header("Content-Encoding", "gzip") }
            .build()
        return suspendCancellableCoroutine { continuation ->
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
