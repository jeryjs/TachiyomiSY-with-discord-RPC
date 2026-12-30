package eu.kanade.tachiyomi.translation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A visible stream must follow a page already in flight as a prefetch (one job, one upload, one download). */
class PageTranslatorDedupeTest {

    private val key = PageKey(1, 2, 0, path = null, sourceId = 3, mangaUrl = "/m", chapterUrl = "/c", chapterNumber = 1.0, sourceLang = "ja")

    @Test
    fun `stream attaches to an in-flight prefetch instead of submitting again`() = runBlocking {
        val log = Collections.synchronizedList(mutableListOf<String>())
        val posted = CountDownLatch(1)
        val sseOpened = CountDownLatch(1)
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            val path = r.url.encodedPath
            log += r.method + " " + path
            val (code, type, body) = when {
                r.method == "PUT" -> Triple(201, "application/json", "")
                r.method == "POST" -> {
                    posted.countDown()
                    Triple(201, "application/json", """{"id":"j","state":"queued","result":null}""")
                }
                path == "/v1/jobs/j/events" -> {
                    sseOpened.countDown()
                    Triple(200, "text/event-stream", "event: stage\ndata: {\"stage\":\"ocr\",\"queue_position\":0}\n\nevent: done\ndata: {\"result\":\"rr\"}\n\n")
                }
                // the prefetch's long-poll ends only after the stream attached
                path == "/v1/jobs/j" -> {
                    sseOpened.await(10, TimeUnit.SECONDS)
                    Triple(200, "application/json", """{"id":"j","state":"done","result":"rr"}""")
                }
                path == "/v1/blobs/rr" -> Triple(200, "image/webp", "RESULT")
                else -> Triple(500, "application/json", "")
            }
            Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(code).message("x")
                .body(body.toResponseBody(type.toMediaType())).build()
        }.build()
        val prefs = TranslationPreferences(InMemoryPreferenceStore()).also {
            it.endpoint.set("http://example.test:1")
            it.token.set("t")
        }
        val t = PageTranslator(
            prefs,
            TranslationCache({ null }, { null }),
            encoder = { _, _, _ -> null },
            clientFactory = { e, tok -> SumiJobClient(e, tok, http) },
            bounds = { 10 to 10 },
        )
        val bytes = { ByteArray(8) { 1 } }
        val prefetch = async(Dispatchers.IO) { t.translate(key, visibleNow = false, bytes = bytes) }
        assertTrue(posted.await(10, TimeUnit.SECONDS))

        val updates = withTimeout(20_000) { t.stream(key) { bytes() }.toList() }

        assertTrue(updates.any { it is StreamUpdate.Stage }, "live events forwarded: $updates")
        assertTrue(updates.last() is StreamUpdate.Done, "stream ends done: $updates")
        assertTrue(prefetch.await() is PageTranslation.Done)
        assertEquals(1, log.count { it == "POST /v1/jobs" }, "one job: $log")
        assertEquals(1, log.count { it.startsWith("PUT /v1/blobs/") }, "one upload: $log")
        assertEquals(1, log.count { it == "GET /v1/blobs/rr" }, "one download: $log")
    }
}
