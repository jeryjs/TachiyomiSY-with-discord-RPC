package eu.kanade.tachiyomi.translation

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class SumiEventParserTest {

    @Test
    fun `snapshot keeps inline data, ignores unknown fields`() {
        val e = SumiEventParser.parse(
            "snapshot",
            """{"state":"running","stage":"inpaint","queue_position":0,"size":[1110,1600],"future":1,
               "blocks":[{"id":0,"kind":"dialogue","rect":[10,20,30,40],"polygon":[[1,2]]}],
               "patches":[{"seq":1,"rect":[1,2,3,4],"layer":"text","blob":"b1"},
                          {"seq":0,"rect":[5,6,7,8],"layer":"plate","blob":"b0","data":"AAE="}]}""",
        )
        e.shouldBeInstanceOf<SumiStreamEvent.Snapshot>()
        val s = e.snapshot
        s.size shouldBe listOf(1110, 1600)
        s.queuePosition shouldBe 0
        s.blocks.single().rect shouldBe listOf(10, 20, 30, 40)
        s.patches.map { it.seq } shouldBe listOf(1, 0)
        s.patches[1].data shouldBe "AAE="
        s.patches[0].data shouldBe null
    }

    @Test
    fun `queued snapshot has no size`() {
        val e = SumiEventParser.parse(
            "snapshot",
            """{"state":"queued","stage":null,"queue_position":2,"size":null,"blocks":[],"patches":[]}""",
        )
        e.shouldBeInstanceOf<SumiStreamEvent.Snapshot>()
        e.snapshot.size shouldBe null
        e.snapshot.queuePosition shouldBe 2
    }

    @Test
    fun `incremental events`() {
        SumiEventParser.parse("stage", """{"stage":"ocr","queue_position":0}""") shouldBe
            SumiStreamEvent.Stage("ocr", 0)
        val b = SumiEventParser.parse("blocks", """{"blocks":[{"id":3,"kind":"sfx","rect":[0,0,9,9],"source":"x"}]}""")
        b.shouldBeInstanceOf<SumiStreamEvent.Blocks>()
        b.blocks.single().kind shouldBe "sfx"
        val p = SumiEventParser.parse("patch", """{"seq":4,"rect":[1,2,3,4],"layer":"sfx","blob":"ab"}""")
        p shouldBe SumiStreamEvent.Patch(SumiPatch(4, listOf(1, 2, 3, 4), "sfx", "ab"))
        SumiEventParser.parse("done", """{"result":"cafe"}""") shouldBe SumiStreamEvent.Done("cafe")
        SumiEventParser.parse("done", """{"result":"cafe","partial":true}""") shouldBe
            SumiStreamEvent.Done("cafe", partial = true)
    }

    @Test
    fun `failed carries the error, cancelled included`() {
        val f = SumiEventParser.parse("failed", """{"error":{"code":"cancelled","message":"x","retryable":true}}""")
        f.shouldBeInstanceOf<SumiStreamEvent.Failed>()
        f.error.code shouldBe "cancelled"
        val g = SumiEventParser.parse("failed", """{"error":null}""")
        g.shouldBeInstanceOf<SumiStreamEvent.Failed>()
        g.error.code shouldBe "internal"
    }

    @Test
    fun `unknown events are ignored, malformed known events fail`() {
        SumiEventParser.parse("progress", """{"anything":1}""") shouldBe null
        SumiEventParser.parse(null, "x") shouldBe null
        assertThrows<SumiException> { SumiEventParser.parse("patch", """{"seq":1}""") }
            .failure.code shouldBe "invalid_response"
        assertThrows<SumiException> { SumiEventParser.parse("done", """{"result":null}""") }
            .failure.code shouldBe "invalid_response"
        assertThrows<SumiException> { SumiEventParser.parse("snapshot", "not json") }
            .failure.code shouldBe "invalid_response"
    }

    @Test
    fun `rects are x y w h with a positive size`() {
        SumiEventParser.rect(listOf(1, 2, 3, 4))!!.toList() shouldBe listOf(1, 2, 3, 4)
        SumiEventParser.rect(listOf(1, 2, 0, 4)) shouldBe null
        SumiEventParser.rect(listOf(1, 2, 3)) shouldBe null
    }

    @Test
    fun `mark is indeterminate until detect, then advances per stage below full`() {
        listOf(null, "fetch", "queued").forEach { TranslationMarkView.fraction(it) shouldBe -1f }
        val p = listOf("detect", "ocr", "translate", "inpaint", "letter").map(TranslationMarkView::fraction)
        p shouldBe p.sorted()
        p.distinct().size shouldBe 5
        (p.first() > 0f && p.last() < 1f) shouldBe true
        TranslationMarkView.fraction("sfx") shouldBe p.last()
    }

    @Test
    fun `transfer progress is throttled, completes, and unknown totals report once`() {
        val got = mutableListOf<Float>()
        val t = ProgressThrottle({ got += it })
        (0L..1000L step 1).forEach { t.report(it, 1000) }
        got.first() shouldBe 0f
        got.last() shouldBe 1f
        (got.size <= 52) shouldBe true
        got.zipWithNext().all { (a, b) -> b - a >= 0.0199f || b == 1f } shouldBe true
        got.clear()
        repeat(5) { t2 -> ProgressThrottle({ got += it }).also { p -> repeat(3) { p.report(it.toLong() * t2, -1) } } }
        got shouldBe List(5) { -1f }
    }

    @Test
    fun `mark redraws only on real change`() {
        TranslationMarkView.changed(0.10f, 0.11f) shouldBe false
        TranslationMarkView.changed(0.10f, 0.12f) shouldBe true
        TranslationMarkView.changed(0.99f, 1f) shouldBe true
        TranslationMarkView.changed(1f, 1f) shouldBe false
        TranslationMarkView.changed(-1f, -1f) shouldBe false
        TranslationMarkView.changed(-1f, 0f) shouldBe true
    }

    @Test
    fun `debug boxes get their own cache key, default key unchanged`() {
        TranslationCache.optionsKey("en", "webp", 95) shouldBe "en|webp|95"
        TranslationCache.optionsKey("en", "webp", 95, debugBoxes = true) shouldBe "en|webp|95|boxes"
    }
}
