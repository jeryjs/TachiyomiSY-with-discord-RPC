package eu.kanade.tachiyomi.translation

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** A CPU server too busy to write SSE (read timeout) is followed by long-polling instead of failing the page. */
class SumiJobClientPollFallbackTest {

    private fun resp(r: Request, code: Int, type: String, body: String) =
        Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(code).message("x")
            .body(body.toResponseBody(type.toMediaType())).build()

    private fun client(i: Interceptor) = SumiJobClient("http://example.test:1", "t", OkHttpClient.Builder().addInterceptor(i).build())

    @Test
    fun `sse read timeout falls back to long-poll until done`() = runBlocking {
        val log = Collections.synchronizedList(mutableListOf<String>())
        val polls = AtomicInteger()
        val c = client { chain ->
            val r = chain.request()
            log += r.method + " " + r.url.encodedPath + (r.url.query?.let { "?$it" } ?: "")
            when (r.url.encodedPath) {
                "/v1/jobs/j/events" -> throw SocketTimeoutException("timeout")
                "/v1/jobs/j" -> {
                    val body = when (polls.incrementAndGet()) {
                        1 -> """{"id":"j","state":"running","stage":"detect"}"""
                        2 -> """{"id":"j","state":"running","stage":"detect"}"""
                        3 -> """{"id":"j","state":"running","stage":"inpaint"}"""
                        else -> """{"id":"j","state":"done","result":"rr","partial":true}"""
                    }
                    resp(r, 200, "application/json", body)
                }
                else -> resp(r, 500, "application/json", "")
            }
        }
        val events = withTimeout(10_000) { c.events("j", 0).toList() }
        assertEquals(
            listOf(
                SumiStreamEvent.Stage("detect", null),
                SumiStreamEvent.Stage("inpaint", null),
                SumiStreamEvent.Done("rr", partial = true),
            ),
            events,
        )
        assertEquals(1, log.count { it.endsWith("/events") }, "no SSE retry after a read timeout: $log")
        assertTrue(log.filter { it.startsWith("GET /v1/jobs/j?") }.all { it.contains("wait=") }, "long-poll: $log")
    }

    @Test
    fun `poll fallback reports a failed job and resubmits a forgotten one once`() = runBlocking {
        val c = client { chain ->
            val r = chain.request()
            when (r.url.encodedPath) {
                "/v1/jobs/old/events" -> throw SocketTimeoutException("timeout")
                "/v1/jobs/old" -> resp(r, 404, "application/json", """{"code":"not_found","message":"unknown job","retryable":false}""")
                "/v1/jobs/new" -> resp(
                    r,
                    200,
                    "application/json",
                    """{"id":"new","state":"failed","error":{"code":"detect_failed","message":"boom","retryable":true}}""",
                )
                else -> resp(r, 500, "application/json", "")
            }
        }
        var resubmits = 0
        val events = withTimeout(10_000) {
            c.events(
                "old",
                0,
                resubmit = {
                    resubmits++
                    "new"
                },
            ).toList()
        }
        assertEquals(1, resubmits)
        val last = events.last()
        assertTrue(last is SumiStreamEvent.Failed && last.error.code == "detect_failed", "failed: $events")
    }

    @Test
    fun `other stream drops still reconnect over SSE`() = runBlocking {
        val sse = AtomicInteger()
        val c = client { chain ->
            val r = chain.request()
            when (r.url.encodedPath) {
                "/v1/jobs/j/events" -> if (sse.incrementAndGet() == 1) {
                    throw java.io.IOException("connection reset")
                } else {
                    resp(r, 200, "text/event-stream", "event: done\ndata: {\"result\":\"rr\"}\n\n")
                }
                else -> resp(r, 500, "application/json", "")
            }
        }
        val events = withTimeout(10_000) { c.events("j", 0).toList() }
        assertEquals(listOf(SumiStreamEvent.Done("rr")), events)
        assertEquals(2, sse.get())
    }
}
