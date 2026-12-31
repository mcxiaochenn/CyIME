package com.kingzcheung.xime.speech

import com.kingzcheung.xime.model.BuiltinModelCatalog
import com.kingzcheung.xime.settings.InputLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** TinyASR 的目录、选型与文本拼接（真机识别效果不在单测范围）。 */
class TinyAsrCatalogTest {
    private val c = SpeechModelCatalog

    @Test fun gzipEntriesCarryBothDigests() {
        val gzip = BuiltinModelCatalog.models.flatMap { model -> model.versions.flatMap { it.files } }.filter { it.gzip }
        assertTrue("TinyASR 条目应该走 gzip 下载", gzip.isNotEmpty())
        for (file in gzip) {
            assertEquals(file.name, 64L, file.sha256.length.toLong())
            assertTrue(file.name, file.sizeBytes > 0)
            // 压缩包没摘要就没人校验（verifyModelDigest 遇到空摘要直接返回），下载器会拒绝下载。
            assertEquals(file.name, 64L, file.gzipSha256.length.toLong())
            assertTrue(file.name, file.gzipSizeBytes > 0)
            assertTrue(file.name, file.downloadUrl.endsWith(".gz"))
            assertTrue(file.name, file.mirrors.all { it.endsWith(".gz") })
        }
    }

    @Test fun packsAndSharedAreRegisteredOnce() {
        val ids = c.models.map { it.id }
        for (id in c.tinyAsrPacks + c.TINYASR_SHARED) assertEquals(id, 1L, ids.count { it == id }.toLong())
        assertTrue(c.isTinyAsrEntry(c.TINYASR_SHARED))
        assertFalse(c.isTinyAsrEntry(c.TINYASR))
        assertNull(c.tinyAsrLangOf(c.TINYASR_SHARED))
        assertEquals("zh", c.tinyAsrLangOf(c.TINYASR_ZH))
        assertEquals("en", c.tinyAsrLangOf(c.TINYASR_EN))
        assertEquals("ja", c.tinyAsrLangOf(c.TINYASR_JA))
        assertEquals("ko", c.tinyAsrLangOf(c.TINYASR_KO))
        assertEquals("en-es-it-pt.tzf", c.tinyAsrFileOf(c.TINYASR_EN))
        assertEquals(c.TINYASR_KO, c.tinyAsrPackOf("ko"))
    }

    @Test fun pseudoModeSupportsEverySpeechLanguageAndPacksNeverBecomeModes() {
        for (language in InputLanguage.speech) {
            assertTrue(language.displayName, SpeechLanguages.supports(c.TINYASR, language))
        }
        for (id in c.tinyAsrPacks + c.TINYASR_SHARED) {
            for (language in InputLanguage.speech) assertFalse(id, SpeechLanguages.supports(id, language))
        }
    }

    @Test fun tinyAsrIsACompleteChoiceWithoutASecondPass() {
        assertTrue(c.TINYASR in SpeechModelSelection.primaryIds)
        assertFalse(SpeechModelSelection.supportsCorrection(c.TINYASR))
        listOf(false, true).forEach { assertEquals(c.TINYASR, SpeechModelSelection.withCorrection(c.TINYASR, it)) }
        assertFalse(SpeechModelSelection.hasCorrection(c.TINYASR))
        assertFalse(SpeechModelSelection.wholeSentenceApplies(c.TINYASR, chinese = true))
        val pipeline = SpeechModelSelection.pipeline(c.TINYASR, chinese = true, wholeSentenceOn = false, xasrReady = false)
        assertEquals(c.TINYASR, pipeline.preview)
        assertEquals(c.TINYASR, pipeline.finalizer)
        assertEquals("TinyASR · 多语言", SpeechModelSelection.displayName(c.TINYASR))
        // 调度表不认识它：自动方案里不出现（v1 只能手动选）。
        assertNull(SpeechPlanner.policyId(c.TINYASR))
    }

    @Test fun planIdRoundTrips() {
        val (draft, steps) = SpeechPlanner.parseId("tinyasr:")
        assertEquals("tinyasr", draft)
        assertTrue(steps.isEmpty())
        assertEquals("tinyasr:", SpeechPlanner.idOf(draft, steps))
        assertEquals("TinyASR", SpeechPlanner.label("tinyasr:"))
        // 表里没测过：设置页不编数字。
        assertTrue(SpeechPlanner.evaluate(SpeechPolicy.parse("""{"models":{},"pairs":{},"draftOrder":{},"scenarios":{}}"""),
            "zh", "tinyasr:", canFuse = false).expectedCer.isNaN())
    }

    @Test fun commitAppendsAndPartialReplacesWithinOneSegment() {
        val s = TinyAsrSegment()
        s.consume("""[{"type":"partial","open":[{"text":"hel"},{"text":"lo","join":true}],"tail":[]}]""")
        assertEquals("hello", s.text)
        // partial 整体替换上一次 partial，不是追加。
        s.consume("""[{"type":"partial","open":[{"text":"hello"},{"text":"world"}],"tail":[]}]""")
        assertEquals("hello world", s.text)
        // commit 追加；跟着的 partial 替换未定稿部分，累计只增不减。
        s.consume("""[{"type":"commit","words":[{"text":"hello"},{"text":"world"}]},{"type":"partial","open":[],"tail":[]}]""")
        assertEquals("hello world", s.text)
        s.consume("""[{"type":"partial","open":[{"text":"again"}],"tail":[{"text":"now"}]}]""")
        assertEquals("hello world again now", s.text)
        // 诊断事件不出字，坏 JSON 不崩也不清空。
        s.consume("""[{"type":"eou","at":1.2,"p":0.9}]""")
        s.consume("not json")
        s.consume("[]")
        assertEquals("hello world again now", s.text)
        assertTrue(s.hasText)
        s.clear()
        assertEquals("", s.text)
        assertFalse(s.hasText)
    }

    @Test fun joinDecidesSpacesAndChineseJapaneseWordsStayTight() {
        val en = TinyAsrSegment()
        en.consume("""[{"type":"commit","words":[{"text":"hello"},{"text":"world"}]},{"type":"partial","open":[{"text":"next"}],"tail":[]}]""")
        assertEquals("hello world next", en.text)

        // 中文：上游按 join 规则会在词间补空格，这两门语言不用空格写。
        val zh = TinyAsrSegment { true }
        zh.consume("""[{"type":"commit","words":[{"text":"你"},{"text":"好","join":true},{"text":"世"},{"text":"界","join":true}]},{"type":"partial","open":[{"text":"明"},{"text":"天","join":true}],"tail":[]}]""")
        assertEquals("你好世界明天", zh.text)
        // 数字与汉字之间也不加空格（与 cleanSenseVoiceText 同一规则）。
        val mixed = TinyAsrSegment { true }
        mixed.consume("""[{"type":"commit","words":[{"text":"还剩"},{"text":"50"},{"text":"个"}]}]""")
        assertEquals("还剩50个", mixed.text)
        // 韩语照旧留空格。
        val ko = TinyAsrSegment { false }
        ko.consume("""[{"type":"commit","words":[{"text":"안녕"},{"text":"하세요"}]}]""")
        assertEquals("안녕 하세요", ko.text)
    }

    @Test fun languageCodesMapToPacks() {
        assertEquals("zh", tinyAsrPackLangOf("zh-Hans"))
        assertEquals("zh", tinyAsrPackLangOf("zh-Hant"))
        assertEquals("en", tinyAsrPackLangOf("en"))
        // es / it / pt 与英文在同一个包里。
        assertEquals("en", tinyAsrPackLangOf("es"))
        assertEquals("ja", tinyAsrPackLangOf("ja-Kana"))
        assertEquals("ko", tinyAsrPackLangOf("ko"))
        assertNull(tinyAsrPackLangOf(""))
        assertNull(tinyAsrPackLangOf("ru"))
        assertEquals("zh-Hans,zh-Hant", tinyAsrCodesOf("zh"))
        assertEquals("en,es,it,pt", tinyAsrCodesOf("en"))
    }
}
