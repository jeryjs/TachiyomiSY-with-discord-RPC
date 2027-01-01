package eu.kanade.tachiyomi.translation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SumiProtocolTest {

    private val infoSample = """
        {
          "protocol": 1,
          "server": "sumi 0.7.0",
          "device": "cuda",
          "languages": { "source": ["ja", "zh", "ko", "en"], "target": ["en", "..."] },
          "formats": ["webp", "jpeg", "png"],
          "stages": ["detect", "ocr", "inpaint", "translate", "letter", "sfx"],
          "defaults": { "target_lang": "en", "format": "webp", "quality": 95 },
          "server_fetch": true,
          "context": { "default_depth": 3, "max_depth": 8 },
          "models": { "ocr": ["charspot-v2-base*", "hayai-v2.7"], "inpaint": ["lama-ogkalu*", "lama-liiesl-int8"] },
          "max_upload_bytes": 52428800
        }
    """.trimIndent()

    @Test
    fun `info sample from PROTOCOL md parses`() {
        val info = SumiProtocol.json.decodeFromString<SumiInfo>(infoSample)

        assertEquals(1, info.protocol)
        assertEquals("sumi 0.7.0", info.server)
        assertEquals("cuda", info.device)
        assertEquals(listOf("ja", "zh", "ko", "en"), info.languages.source)
        assertEquals(listOf("en", "..."), info.languages.target)
        assertEquals(listOf("webp", "jpeg", "png"), info.formats)
        assertEquals(listOf("detect", "ocr", "inpaint", "translate", "letter", "sfx"), info.stages)
        assertEquals(SumiDefaults(targetLang = "en", format = "webp", quality = 95), info.defaults)
        assertTrue(info.serverFetch)
        assertEquals(SumiContext(defaultDepth = 3, maxDepth = 8), info.context)
        assertEquals(listOf("charspot-v2-base*", "hayai-v2.7"), info.models["ocr"])
        assertEquals(listOf("lama-ogkalu*", "lama-liiesl-int8"), info.models["inpaint"])
        assertEquals(52428800L, info.maxUploadBytes)
    }

    @Test
    fun `missing optional fields use defaults`() {
        val info = SumiProtocol.json.decodeFromString<SumiInfo>(
            """{"protocol": 1, "server": "sumi 0.7.0", "device": "cpu"}""",
        )

        assertEquals(1, info.protocol)
        assertEquals(emptyList<String>(), info.languages.source)
        assertEquals(emptyList<String>(), info.languages.target)
        assertEquals(emptyList<String>(), info.formats)
        assertEquals(emptyList<String>(), info.stages)
        assertEquals(SumiDefaults(targetLang = "en", format = "webp", quality = 95), info.defaults)
        assertFalse(info.serverFetch)
        assertEquals(SumiContext(defaultDepth = 0, maxDepth = 0), info.context)
        assertEquals(emptyMap<String, List<String>>(), info.models)
        assertEquals(0L, info.maxUploadBytes)
    }

    @Test
    fun `unknown fields from newer servers are ignored`() {
        val info = SumiProtocol.json.decodeFromString<SumiInfo>(
            """
                {
                  "protocol": 1,
                  "server": "sumi 0.8.0",
                  "device": "cuda",
                  "future_capability": { "nested": [1, 2, 3] }
                }
            """.trimIndent(),
        )

        assertEquals("sumi 0.8.0", info.server)
    }

    @Test
    fun `star suffix marks the server default model`() {
        val info = SumiProtocol.json.decodeFromString<SumiInfo>(infoSample)

        assertEquals(
            listOf(
                SumiModel(id = "charspot-v2-base", isDefault = true),
                SumiModel(id = "hayai-v2.7", isDefault = false),
            ),
            info.modelsFor("ocr"),
        )
        assertEquals(
            listOf(
                SumiModel(id = "lama-ogkalu", isDefault = true),
                SumiModel(id = "lama-liiesl-int8", isDefault = false),
            ),
            info.modelsFor("inpaint"),
        )
        assertEquals(emptyList<SumiModel>(), info.modelsFor("unknown"))
    }

    @Test
    fun `server card fields parse and active models are picked`() {
        val info = SumiProtocol.json.decodeFromString<SumiInfo>(
            """{"protocol":1,"server":"sumi 0.9","device":"cuda","tier":"gpu-8g",
              "models":{"ocr":["a","b*"],"translate":["llama*"]},"translators":{"ja":"local","zh":"g (gemini)"}}""",
        )
        assertEquals("gpu-8g", info.tier)
        assertEquals(listOf("ocr" to "b", "translate" to "llama"), info.activeModels())
        assertEquals("g (gemini)", info.translators["zh"])
        val old = SumiProtocol.json.decodeFromString<SumiInfo>("""{"protocol":1,"server":"s","device":"d"}""")
        assertNull(old.tier)
        assertTrue(old.translators.isEmpty())
        assertTrue(old.translatorFeatures.isEmpty())
        assertFalse(old.supportsInstructions || old.supportsPageImage)
    }

    @Test
    fun `error object sample parses`() {
        val error = SumiProtocol.json.decodeFromString<SumiError>(
            """{"code": "fetch_forbidden", "message": "…", "stage": "fetch", "retryable": false, "request_id": "…"}""",
        )

        assertEquals("fetch_forbidden", error.code)
        assertEquals("…", error.message)
        assertEquals("fetch", error.stage)
        assertFalse(error.retryable)
        assertEquals("…", error.requestId)
    }

    @Test
    fun `minimal error object uses defaults`() {
        val error = SumiProtocol.json.decodeFromString<SumiError>("""{"code": "unauthorized"}""")

        assertEquals("unauthorized", error.code)
        assertEquals("", error.message)
        assertNull(error.stage)
        assertFalse(error.retryable)
        assertNull(error.requestId)
    }

    @Test
    fun `job request omits null fields`() {
        val req = SumiJobRequest(
            image = SumiImageRef("a".repeat(64)),
            options = SumiJobOptions(sourceLang = "auto", targetLang = "en"),
            context = SumiJobContext(client = "tachiyomisy"),
        )
        val json = SumiProtocol.json.encodeToString(SumiJobRequest.serializer(), req)

        assertFalse(json.contains("null"), json)
        assertTrue(json.contains("\"source_lang\":\"auto\""), json)
        assertFalse(json.contains("\"depth\""), json)
        assertFalse(json.contains("\"manga\""), json)
    }

    @Test
    fun `source lang resolves to a supported primary subtag or auto`() {
        val supported = listOf("ja", "zh", "ko", "en")
        assertEquals("ja", SumiSourceLang.resolve("ja", supported))
        assertEquals("zh", SumiSourceLang.resolve("zh-Hans", supported))
        assertEquals("ko", SumiSourceLang.resolve("KO", supported))
        assertEquals("auto", SumiSourceLang.resolve("all", supported))
        assertEquals("auto", SumiSourceLang.resolve(null, supported))
        assertEquals("auto", SumiSourceLang.resolve("ja", emptyList()))
        // L1: es/fr/pt/ru resolve once the server lists them
        val more = listOf("ja", "zh", "ko", "es", "fr", "pt", "ru", "en")
        assertEquals("pt", SumiSourceLang.resolve("pt-BR", more))
        assertEquals("ru", SumiSourceLang.resolve("ru", more))
        assertEquals("es", SumiSourceLang.resolve("es-419", more))
    }

    @Test
    fun `target lang falls back to the server default when no longer offered`() {
        assertEquals("en", SumiTargetLang.resolve("en", listOf("en"), "en"))
        assertEquals("en", SumiTargetLang.resolve("es", listOf("en"), "en"))
        assertEquals("en", SumiTargetLang.resolve("pt-BR", listOf("en"), null))
        assertEquals("es", SumiTargetLang.resolve("es", listOf("en", "es"), "en"))
        // no server info yet: keep the choice
        assertEquals("es", SumiTargetLang.resolve("es", emptyList(), null))
    }

    @Test
    fun `info cache round trips and ignores corrupt values`() {
        val info = SumiProtocol.json.decodeFromString<SumiInfo>(infoSample)

        val encoded = SumiInfoCache.encode(info)
        assertEquals(info, SumiInfoCache.decode(encoded))
        assertNull(SumiInfoCache.decode(""))
        assertNull(SumiInfoCache.decode("not json"))
    }

    @Test
    fun `translator features and defaults parse`() {
        val info = SumiInfoCache.decode(
            """{"protocol":1,"server":"s","device":"d","defaults":{"target_lang":"en","format":"webp","quality":95,
              "instructions":"Keep -san.","vision":false},
              "translator_features":{"ja":{"instructions":true,"vision":false},"zh":{"instructions":true,"vision":true}}}""",
        )!!
        assertEquals("Keep -san.", info.defaults.instructions)
        assertTrue(info.supportsInstructions)
        assertTrue(info.supportsPageImage)
        assertFalse(info.translatorFeatures.getValue("ja").vision)
    }

    @Test
    fun `instructions and vision change the cache key`() {
        val plain = TranslationCache.optionsKey("en", "webp", 95)
        assertEquals("en|webp|95", plain)
        val a = TranslationCache.optionsKey("en", "webp", 95, instructions = "Keep -san.")
        val b = TranslationCache.optionsKey("en", "webp", 95, instructions = "Keep -chan.")
        assertTrue(a != plain && a != b && a.startsWith("en|webp|95|i:"))
        assertEquals("en|webp|95|vision", TranslationCache.optionsKey("en", "webp", 95, vision = true))
    }

    @Test
    fun `unset instructions and vision are omitted from the job body`() {
        val json = kotlinx.serialization.json.Json { explicitNulls = false }
        val plain = json.encodeToString(SumiJobOptions.serializer(), SumiJobOptions(targetLang = "en"))
        assertFalse("instructions" in plain || "vision" in plain)
        val set = json.encodeToString(SumiJobOptions.serializer(), SumiJobOptions(instructions = "Keep -san.", vision = true))
        assertTrue(set.contains(""""instructions":"Keep -san."""") && set.contains(""""vision":true"""))
    }
}
