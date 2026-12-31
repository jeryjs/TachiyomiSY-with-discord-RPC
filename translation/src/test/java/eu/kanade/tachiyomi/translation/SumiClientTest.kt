package eu.kanade.tachiyomi.translation

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException

class SumiClientTest {

    private val infoSample = """
        {
          "protocol": 1,
          "server": "sumi 0.7.0",
          "device": "cuda",
          "languages": { "source": ["ja"], "target": ["en"] },
          "formats": ["webp"],
          "stages": ["ocr", "translate"],
          "defaults": { "target_lang": "en", "format": "webp", "quality": 95 },
          "server_fetch": true,
          "context": { "default_depth": 3, "max_depth": 8 },
          "models": { "ocr": ["charspot-v2-base*"] },
          "max_upload_bytes": 52428800
        }
    """.trimIndent()

    private class FakeServer(
        private val respond: (Request) -> Response,
    ) {
        val requests = mutableListOf<Request>()
        private val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                requests += request
                respond(request)
            }
            .build()

        fun sumiClient(nanoTime: () -> Long = { 0L }): SumiClient =
            SumiClient(httpClient = client, nanoTime = nanoTime)
    }

    private fun jsonResponse(
        request: Request,
        code: Int,
        body: String,
        contentType: String = "application/json",
    ): Response = Response.Builder()
        .request(request)
        .protocol(okhttp3.Protocol.HTTP_1_1)
        .code(code)
        .message(if (code in 200..299) "OK" else "Error")
        .body(body.toResponseBody(contentType.toMediaType()))
        .build()

    @Test
    fun `info success parses body sends bearer token and reports latency`() = runBlocking {
        val server = FakeServer { request -> jsonResponse(request, 200, infoSample) }
        val times = longArrayOf(1_000_000_000L, 1_042_000_000L)
        var tick = 0
        val client = server.sumiClient(nanoTime = { times[tick++] })

        val result = client.info("http://example.test:8080", "secret-token")

        assertTrue(result is SumiInfoResult.Success)
        result as SumiInfoResult.Success
        assertEquals("sumi 0.7.0", result.info.server)
        assertEquals("cuda", result.info.device)
        assertEquals(42L, result.latencyMs)

        assertEquals(1, server.requests.size)
        val request = server.requests.single()
        assertEquals("GET", request.method)
        assertEquals("http", request.url.scheme)
        assertEquals("example.test", request.url.host)
        assertEquals(8080, request.url.port)
        assertEquals("/v1/info", request.url.encodedPath)
        assertEquals("Bearer secret-token", request.header("Authorization"))
        assertEquals("application/json", request.header("Accept"))
    }

    @Test
    fun `endpoint trailing slash and subpath are handled`() = runBlocking {
        val server = FakeServer { request -> jsonResponse(request, 200, infoSample) }
        val client = server.sumiClient()

        client.info("http://example.test:8080/sumi/", "token")

        assertEquals("/sumi/v1/info", server.requests.single().url.encodedPath)
    }

    @Test
    fun `blank token sends no authorization header`() = runBlocking {
        val server = FakeServer { request -> jsonResponse(request, 200, infoSample) }
        val client = server.sumiClient()

        client.info("http://example.test:8080", "  ")

        assertNull(server.requests.single().header("Authorization"))
    }

    @Test
    fun `invalid endpoint fails without a request`() = runBlocking {
        val server = FakeServer { request -> jsonResponse(request, 200, infoSample) }
        val client = server.sumiClient()

        val result = client.info("not a url", "token")

        assertEquals(
            SumiInfoResult.Failure(
                code = "invalid_endpoint",
                message = "Server URL must be a valid http:// or https:// address",
            ),
            result,
        )
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun `unauthorized error object is mapped`() = runBlocking {
        val server = FakeServer { request ->
            jsonResponse(
                request,
                401,
                """{"code": "unauthorized", "message": "Bad token", "stage": "auth", "retryable": false, "request_id": "r1"}""",
            )
        }

        val result = server.sumiClient().info("http://example.test:8080", "wrong")

        assertEquals(
            SumiInfoResult.Failure(
                code = "unauthorized",
                message = "Bad token",
                retryable = false,
                httpStatus = 401,
            ),
            result,
        )
    }

    @Test
    fun `retryable server error object is mapped`() = runBlocking {
        val server = FakeServer { request ->
            jsonResponse(
                request,
                503,
                """{"code": "internal", "message": "boom", "stage": "infer", "retryable": true, "request_id": "r2"}""",
            )
        }

        val result = server.sumiClient().info("http://example.test:8080", "token")

        assertEquals(
            SumiInfoResult.Failure(
                code = "internal",
                message = "boom",
                retryable = true,
                httpStatus = 503,
            ),
            result,
        )
    }

    @Test
    fun `http error without error body falls back to status code`() = runBlocking {
        val server = FakeServer { request ->
            jsonResponse(request, 500, "<html>oops</html>", contentType = "text/html")
        }

        val result = server.sumiClient().info("http://example.test:8080", "token")

        assertEquals(
            SumiInfoResult.Failure(
                code = "http_500",
                message = "Server returned HTTP 500",
                retryable = true,
                httpStatus = 500,
            ),
            result,
        )
    }

    @Test
    fun `http 404 without body is not retryable`() = runBlocking {
        val server = FakeServer { request -> jsonResponse(request, 404, "") }

        val result = server.sumiClient().info("http://example.test:8080", "token")

        assertEquals(
            SumiInfoResult.Failure(
                code = "http_404",
                message = "Server returned HTTP 404",
                retryable = false,
                httpStatus = 404,
            ),
            result,
        )
    }

    @Test
    fun `http 401 without body maps to unauthorized`() = runBlocking {
        val server = FakeServer { request -> jsonResponse(request, 401, "") }

        val result = server.sumiClient().info("http://example.test:8080", "token")

        assertEquals(
            SumiInfoResult.Failure(
                code = "unauthorized",
                message = "Token rejected",
                retryable = false,
                httpStatus = 401,
            ),
            result,
        )
    }

    @Test
    fun `malformed success body maps to invalid_response`() = runBlocking {
        val server = FakeServer { request -> jsonResponse(request, 200, "not json") }

        val result = server.sumiClient().info("http://example.test:8080", "token")

        assertEquals(
            SumiInfoResult.Failure(
                code = "invalid_response",
                message = "Server returned an unexpected response",
            ),
            result,
        )
    }

    @Test
    fun `refused connection maps to refused`() = runBlocking {
        val server = FakeServer { throw ConnectException("failed to connect: ECONNREFUSED (Connection refused)") }

        val result = server.sumiClient().info("http://example.test:8080", "token")

        assertEquals(
            SumiInfoResult.Failure(
                code = "refused",
                message = "Connection refused: the server is not running, or the port is wrong",
                retryable = true,
            ),
            result,
        )
    }

    @Test
    fun `unknown host is named`() = runBlocking {
        val server = FakeServer { throw java.net.UnknownHostException("nope") }

        val result = server.sumiClient().info("http://example.test:8080", "token")

        assertEquals("unknown_host", (result as SumiInfoResult.Failure).code)
    }

    @Test
    fun `timeout maps to timeout`() = runBlocking {
        val server = FakeServer { throw SocketTimeoutException("timeout") }

        val result = server.sumiClient().info("http://example.test:8080", "token")

        assertEquals(
            SumiInfoResult.Failure(
                code = "timeout",
                message = "No answer from the server: a firewall may be blocking the port, or the address is wrong",
                retryable = true,
            ),
            result,
        )
    }

    @Test
    fun `empty io failure message has a fallback`() = runBlocking {
        val server = FakeServer { throw IOException() }

        val result = server.sumiClient().info("http://example.test:8080", "token")

        assertEquals(
            SumiInfoResult.Failure(
                code = "unreachable",
                message = "Connection to the server was lost",
                retryable = true,
            ),
            result,
        )
    }

    @Test
    fun `info runs off the caller thread`() = runBlocking {
        val callerThread = Thread.currentThread().name
        var workThread = ""
        val server = FakeServer { request ->
            workThread = Thread.currentThread().name
            jsonResponse(request, 200, infoSample)
        }
        val client = server.sumiClient(
            nanoTime = {
                workThread = Thread.currentThread().name
                0L
            },
        )

        client.info("http://example.test:8080", "token")

        assertNotEquals(callerThread, workThread)
    }

    @Test
    fun `local and private hosts are detected`() {
        listOf(
            "localhost",
            "sumi.local",
            "127.0.0.1",
            "10.0.0.5",
            "172.16.0.1",
            "172.31.255.255",
            "192.168.137.1",
            "169.254.1.1",
            "::1",
            "fe80::1",
            "fd00::1",
        ).forEach { host -> assertTrue(isLocalOrPrivateHost(host), host) }
        listOf(
            "8.8.8.8",
            "172.32.0.1",
            "example.test",
            "not-an-ip",
        ).forEach { host -> assertFalse(isLocalOrPrivateHost(host), host) }
    }

    @Test
    fun `default client configures timeouts`() {
        val client = SumiClient.defaultHttpClient()

        assertEquals(3_000, client.connectTimeoutMillis)
        assertEquals(10_000, client.readTimeoutMillis)
        assertEquals(10_000, client.writeTimeoutMillis)
        assertEquals(15_000, client.callTimeoutMillis)
    }
}
