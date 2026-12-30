package eu.kanade.tachiyomi.translation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Attached waiters never hang on a dead owner; a restarted server's forgotten job is resubmitted. */
class PageTranslatorRecoveryTest {

    private val key = PageKey(1, 2, 0, path = null, sourceId = 3, mangaUrl = "/m", chapterUrl = "/c", chapterNumber = 1.0, sourceLang = "ja")
    private val stall = PageTranslator.OWNER_STALL_MS

    @AfterEach
    fun restore() {
        PageTranslator.OWNER_STALL_MS = stall
    }

    private fun resp(r: okhttp3.Request, code: Int, type: String, body: String) =
        Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(code).message("x")
            .body(body.toResponseBody(type.toMediaType())).build()

    private fun translator(i: Interceptor) = PageTranslator(
        TranslationPreferences(InMemoryPreferenceStore()).also {
            it.endpoint.set("http://example.test:1")
            it.token.set("t")
        },
        TranslationCache({ null }, { null }),
        encoder = { _, _, _ -> null },
        clientFactory = { e, tok -> SumiJobClient(e, tok, OkHttpClient.Builder().addInterceptor(i).build()) },
        bounds = { 10 to 10 },
    )

    @Test
    fun `stream falls back to its own job when the owner stalls before submitting`() = runBlocking {
        PageTranslator.OWNER_STALL_MS = 300
        val log = Collections.synchronizedList(mutableListOf<String>())
        val t = translator { chain ->
            val r = chain.request()
            val path = r.url.encodedPath
            log += r.method + " " + path
            when {
                r.method == "PUT" -> resp(r, 201, "application/json", "")
                r.method == "POST" -> resp(r, 201, "application/json", """{"id":"j","state":"queued","result":null}""")
                path == "/v1/jobs/j/events" -> resp(r, 200, "text/event-stream", "event: done\ndata: {\"result\":\"rr\"}\n\n")
                path == "/v1/blobs/rr" -> resp(r, 200, "image/webp", "RESULT")
                else -> resp(r, 500, "application/json", "")
            }
        }
        // the prefetch owner is stuck reading its bytes (never submits)
        val stuck = CountDownLatch(1)
        val reading = CountDownLatch(1)
        val prefetch = async(Dispatchers.IO) {
            t.translate(key, visibleNow = false) {
                reading.countDown()
                stuck.await(20, TimeUnit.SECONDS)
                ByteArray(8) { 1 }
            }
        }
        assertTrue(reading.await(10, TimeUnit.SECONDS))

        val updates = withTimeout(10_000) { t.stream(key) { ByteArray(8) { 2 } }.toList() }

        assertTrue(updates.last() is StreamUpdate.Done, "stream ends done: $updates")
        assertEquals(1, log.count { it == "POST /v1/jobs" }, "own job submitted once: $log")
        stuck.countDown()
        prefetch.await()
        Unit
    }

    @Test
    fun `stream resubmits when a restarted server forgot the job`() = runBlocking {
        val log = Collections.synchronizedList(mutableListOf<String>())
        val posts = AtomicInteger()
        val t = translator { chain ->
            val r = chain.request()
            val path = r.url.encodedPath
            log += r.method + " " + path
            when {
                r.method == "PUT" -> resp(r, 201, "application/json", "")
                r.method == "POST" -> {
                    val id = if (posts.incrementAndGet() == 1) "old" else "new"
                    resp(r, 201, "application/json", """{"id":"$id","state":"queued","result":null}""")
                }
                // server killed mid-stream, then back without the job
                path == "/v1/jobs/old/events" && log.count { it.endsWith("/old/events") } == 1 -> throw IOException("connection reset")
                path == "/v1/jobs/old/events" -> resp(r, 404, "application/json", """{"code":"not_found","message":"unknown job old","retryable":false}""")
                path == "/v1/jobs/new/events" -> resp(r, 200, "text/event-stream", "event: done\ndata: {\"result\":\"rr\"}\n\n")
                path == "/v1/blobs/rr" -> resp(r, 200, "image/webp", "RESULT")
                else -> resp(r, 500, "application/json", "")
            }
        }

        val updates = withTimeout(15_000) { t.stream(key) { ByteArray(8) { 1 } }.toList() }

        assertTrue(updates.last() is StreamUpdate.Done, "recovered: $updates")
        assertEquals(2, posts.get(), "one resubmit: $log")
        assertTrue(log.none { it == "DELETE /v1/jobs/new" }, "finished job not cancelled: $log")
    }
}
