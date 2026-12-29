package eu.kanade.tachiyomi.translation

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class SumiJobClientTest {

    // ---- position hashing (D19) ----
    @Test
    fun `series and chapter key are sha256 of the spec inputs`() {
        // sha256("abc") known vector
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            SumiPositionKeys.sha256Hex("abc".toByteArray()),
        )
        assertEquals(SumiPositionKeys.sha256Hex("123\n/manga/1".toByteArray()), SumiPositionKeys.series(123L, "/manga/1"))
        assertEquals(SumiPositionKeys.sha256Hex("/ch/9".toByteArray()), SumiPositionKeys.chapterKey("/ch/9"))
        val p = SumiPositionKeys.position(123L, "/manga/1", "/ch/9", 101.5, 3)
        assertEquals(101.5, p.chapter)
        assertEquals(3, p.page)
    }

    @Test
    fun `unknown chapter number becomes -1`() {
        assertEquals(-1.0, SumiPositionKeys.position(1, "m", "c", -1.0, 0).chapter)
        assertEquals(-1.0, SumiPositionKeys.position(1, "m", "c", Double.NaN, 0).chapter)
    }

    // ---- upload rule (D9) ----
    @Test
    fun `original is sent unless the re-encode is smaller`() {
        val orig = ByteArray(100) { 1 }
        val bigger = UploadRule.choose(orig, "webp", 95) { _, _, _ -> ByteArray(150) }
        assertFalse(bigger.reencoded)
        assertArrayEquals(orig, bigger.bytes)
        val equal = UploadRule.choose(orig, "webp", 95) { _, _, _ -> ByteArray(100) }
        assertFalse(equal.reencoded)
        val smaller = UploadRule.choose(orig, "webp", 95) { _, _, _ -> ByteArray(40) }
        assertTrue(smaller.reencoded)
        assertEquals(40, smaller.bytes.size)
        val undecodable = UploadRule.choose(orig, "webp", 95) { _, _, _ -> null }
        assertFalse(undecodable.reencoded)
        val throwing = UploadRule.choose(orig, "webp", 95) { _, _, _ -> error("boom") }
        assertFalse(throwing.reencoded)
    }

    @Test
    fun `encoder receives the shared format and quality`() {
        var seen = ""
        UploadRule.choose(ByteArray(10), "jpeg", 90) { _, f, q ->
            seen = "$f/$q"
            null
        }
        assertEquals("jpeg/90", seen)
    }

    // ---- cache keys (D10) ----
    @Test
    fun `cache keys`() {
        assertEquals("3.webp", TranslationCache.fileName(3, "webp"))
        assertEquals("en|webp|95", TranslationCache.optionsKey("en", "webp", 95))
        assertTrue(TranslationCache.optionsKey("en", "webp", 95) != TranslationCache.optionsKey("en", "webp", 90))
    }

    // ---- error mapping ----
    @Test
    fun `error table mapping`() {
        val forbidden = SumiErrorMapper.fromError(SumiError("fetch_forbidden", "no", "fetch", false, "r"))
        assertTrue(forbidden.blacklistsSource)
        assertFalse(forbidden.retryable)
        assertTrue(SumiErrorMapper.fromError(SumiError("fetch_bad_image")).blacklistsSource)
        val timeout = SumiErrorMapper.fromError(SumiError("fetch_timeout"))
        assertFalse(timeout.blacklistsSource)
        assertTrue(timeout.retryable)
        assertTrue(SumiErrorMapper.fromError(SumiError("cancelled")).retryable)
        assertEquals("busy", SumiErrorMapper.fromHttp(503, null, "x", 2).code)
        assertEquals(2L, SumiErrorMapper.fromHttp(503, null, "x", 2).retryAfterSeconds)
        assertEquals("blob_missing", SumiErrorMapper.fromHttp(409, null, null, null).code)
        assertEquals("too_large", SumiErrorMapper.fromHttp(413, null, null, null).code)
        assertEquals("unsupported_image", SumiErrorMapper.fromHttp(415, null, null, null).code)
        assertFalse(SumiErrorMapper.fromHttp(401, null, null, null).retryable)
        assertEquals("rid", SumiErrorMapper.fromHttp(500, SumiError("internal"), "rid", null).requestId)
    }

    // ---- job client over a fake server ----
    private class Fake(val handler: (Request, String) -> Pair<Int, String>) {
        val log = mutableListOf<String>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            val body = r.body?.let { b -> Buffer().also { b.writeTo(it) }.readUtf8() } ?: ""
            log += "${r.method} ${r.url.encodedPath}${r.url.query?.let { "?$it" } ?: ""}"
            val (code, out) = handler(r, body)
            Response.Builder().request(r).protocol(okhttp3.Protocol.HTTP_1_1).code(code).message("x")
                .header("X-Request-Id", "req-1")
                .body(out.toResponseBody("application/json".toMediaType())).build()
        }.build()
        fun client() = SumiJobClient("http://example.test:1", "tok", http)
    }

    private val req = SumiJobRequest(SumiImageRef("aa"))

    @Test
    fun `optimistic post hit uploads nothing`() = runBlocking {
        val f = Fake { _, _ -> 200 to """{"id":"j","state":"done","result":"rr"}""" }
        val st = f.client().submit("aa", { error("no upload") }, req, confidentPut = false)
        assertEquals("rr", st.result)
        assertEquals(listOf("POST /v1/jobs"), f.log)
    }

    @Test
    fun `optimistic post on blob_missing puts then reposts`() = runBlocking {
        var posts = 0
        val f = Fake { r, _ ->
            when (r.method) {
                "POST" -> if (posts++ == 0) {
                    409 to """{"code":"blob_missing","message":"m","stage":null,"retryable":true,"request_id":"q"}"""
                } else {
                    201 to """{"id":"j","state":"queued","result":null}"""
                }
                "PUT" -> 201 to ""
                else -> 500 to ""
            }
        }
        f.client().submit("aa", { byteArrayOf(1) }, req, confidentPut = false)
        assertEquals(listOf("POST /v1/jobs", "PUT /v1/blobs/aa", "POST /v1/jobs"), f.log)
    }

    @Test
    fun `confident put never heads`() = runBlocking {
        val f = Fake { r, _ -> if (r.method == "PUT") 201 to "" else 201 to """{"id":"j","state":"queued"}""" }
        f.client().submit("aa", { byteArrayOf(1) }, req, confidentPut = true)
        assertEquals(listOf("PUT /v1/blobs/aa", "POST /v1/jobs"), f.log)
    }

    @Test
    fun `post body carries position and priority and auth`() = runBlocking {
        var body = ""
        var auth: String? = null
        val f = Fake { r, b ->
            body = b
            auth = r.header("Authorization")
            201 to """{"id":"j","state":"queued"}"""
        }
        val pos = SumiPositionKeys.position(1, "m", "c", 2.0, 4)
        f.client().createJob(req.copy(context = SumiJobContext(position = pos), priority = "stream"))
        assertEquals("Bearer tok", auth)
        assertTrue(body.contains("\"chapter_key\":\"${pos.chapterKey}\""), body)
        assertTrue(body.contains("\"priority\":\"stream\""), body)
    }

    @Test
    fun `long poll sends wait and http errors map`() = runBlocking {
        val f = Fake { r, _ ->
            if (r.url.encodedPath.endsWith("/bad")) {
                503 to """{"code":"busy","message":"full","stage":null,"retryable":true,"request_id":"z"}"""
            } else {
                200 to """{"id":"j","state":"failed","error":{"code":"fetch_forbidden","message":"x","stage":"fetch","retryable":false,"request_id":"z"}}"""
            }
        }
        val st = f.client().jobState("j", 30)
        assertEquals("GET /v1/jobs/j?wait=30", f.log.last())
        assertTrue(st.isTerminal)
        assertTrue(SumiErrorMapper.fromError(st.error!!).blacklistsSource)
        val e = assertThrows<SumiException> { runBlocking { f.client().jobState("bad", 0) } }
        assertEquals("busy", e.failure.code)
        assertEquals(503, e.failure.httpStatus)
    }

    @Test
    fun `lossy sources pass through at high quality without encoding`() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()) + ByteArray(97)
        val webp = "RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1) + ByteArray(84)
        val lossless = "RIFF\u0000\u0000\u0000\u0000WEBPVP8L".toByteArray(Charsets.ISO_8859_1) + ByteArray(84)
        val never = UploadRule.Encoder { _, _, _ -> error("must not encode") }
        assertFalse(UploadRule.choose(jpeg, "webp", 95, never).reencoded)
        assertFalse(UploadRule.choose(webp, "webp", 90, never).reencoded)
        assertTrue(UploadRule.choose(jpeg, "webp", 80) { _, _, _ -> ByteArray(10) }.reencoded)
        assertTrue(UploadRule.choose(lossless, "webp", 95) { _, _, _ -> ByteArray(10) }.reencoded)
    }
}
