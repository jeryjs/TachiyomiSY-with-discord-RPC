package eu.kanade.tachiyomi.translation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

sealed interface SumiInfoResult {
    data class Success(val info: SumiInfo, val latencyMs: Long) : SumiInfoResult

    data class Failure(
        val code: String,
        val message: String,
        val retryable: Boolean = false,
        val httpStatus: Int? = null,
    ) : SumiInfoResult
}

/**
 * Minimal Sumi protocol client for P3b: `GET /v1/info` with a Bearer token and timeouts.
 *
 * Jobs, blobs and SSE are intentionally not implemented yet.
 */
class SumiClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val json: Json = SumiProtocol.json,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    suspend fun info(endpoint: String, token: String): SumiInfoResult {
        val baseUrl = endpoint.trim().trimEnd('/').toHttpUrlOrNull()
            ?: return SumiInfoResult.Failure(
                code = "invalid_endpoint",
                message = "Server URL must be a valid http:// or https:// address",
            )
        val url = baseUrl.newBuilder().addPathSegments("v1/info").build()
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json")
            .apply {
                if (token.isNotBlank()) {
                    header("Authorization", "Bearer ${token.trim()}")
                }
            }
            .build()

        return withContext(Dispatchers.IO) {
            val callClient = if (isLocalOrPrivateHost(url.host)) {
                // A device-wide HTTP proxy cannot reach its own LAN address reliably.
                httpClient.newBuilder().proxy(Proxy.NO_PROXY).build()
            } else {
                httpClient
            }
            val started = nanoTime()
            try {
                val response = callClient.newCall(request).await()
                response.use { resp ->
                    val body = resp.body.string()
                    val latencyMs = ((nanoTime() - started) / 1_000_000L).coerceAtLeast(0)
                    if (!resp.isSuccessful) {
                        mapHttpFailure(resp.code, body)
                    } else {
                        val info = try {
                            json.decodeFromString<SumiInfo>(body)
                        } catch (_: Exception) {
                            null
                        }
                        if (info == null) {
                            SumiInfoResult.Failure(
                                code = "invalid_response",
                                message = "Server returned an unexpected response",
                            )
                        } else {
                            SumiInfoResult.Success(info, latencyMs)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: SocketTimeoutException) {
                SumiInfoResult.Failure(
                    code = "timeout",
                    message = "Connection timed out",
                    retryable = true,
                )
            } catch (e: IOException) {
                SumiInfoResult.Failure(
                    code = "unreachable",
                    message = e.message?.takeIf { it.isNotBlank() } ?: "Could not reach the server",
                    retryable = true,
                )
            }
        }
    }

    private fun mapHttpFailure(status: Int, body: String): SumiInfoResult.Failure {
        val error = try {
            json.decodeFromString<SumiError>(body)
        } catch (_: Exception) {
            null
        }
        if (error != null && error.code.isNotBlank()) {
            return SumiInfoResult.Failure(
                code = error.code,
                message = error.message.ifBlank { error.code.replace('_', ' ') },
                retryable = error.retryable,
                httpStatus = status,
            )
        }
        val code = if (status == 401) "unauthorized" else "http_$status"
        val message = if (status == 401) {
            "Unauthorized: check the token"
        } else {
            "Server returned HTTP $status"
        }
        return SumiInfoResult.Failure(
            code = code,
            message = message,
            retryable = status >= 500 || status == 429,
            httpStatus = status,
        )
    }

    companion object {
        const val CONNECT_TIMEOUT_SECONDS = 5L
        const val READ_TIMEOUT_SECONDS = 10L
        const val WRITE_TIMEOUT_SECONDS = 10L
        const val CALL_TIMEOUT_SECONDS = 15L

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }
}

internal fun isLocalOrPrivateHost(host: String): Boolean {
    val h = host.lowercase().trimEnd('.')
    if (h == "localhost" || h.endsWith(".local")) return true
    if (h == "::1" || h == "[::1]" || h == "0:0:0:0:0:0:0:1") return true
    if (h.contains(':')) {
        return h.startsWith("fe80:") || h.startsWith("fc") || h.startsWith("fd")
    }
    val parts = h.split('.').mapNotNull { it.toIntOrNull() }
    if (parts.size != 4 || parts.any { it !in 0..255 }) return false
    val (a, b) = parts
    return a == 10 || a == 127 ||
        (a == 192 && b == 168) ||
        (a == 172 && b in 16..31) ||
        (a == 169 && b == 254)
}

private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(
        object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) {
                    continuation.resumeWithException(e)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                if (continuation.isActive) {
                    continuation.resume(response)
                } else {
                    response.close()
                }
            }
        },
    )
}
