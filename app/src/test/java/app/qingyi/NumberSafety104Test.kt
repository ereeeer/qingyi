package app.qingyi

import org.junit.Assert.*
import org.junit.Test

class NumberSafety104Test {
    private fun ok(src: String, zh: String) =
        assertTrue("$src => $zh 应放行: ${NumberSafety.checkTranslationConsistency(src, zh).reason}",
            NumberSafety.checkTranslationConsistency(src, zh).ok)
    private fun bad(src: String, zh: String) =
        assertFalse("$src => $zh 应拒绝", NumberSafety.checkTranslationConsistency(src, zh).ok)

    @Test fun fullWidthPercentKeepsUnitAndSign() {
        ok("50% off", "50％折扣")
        ok("-5％ growth", "负5%增长")
        bad("50% off", "51％折扣")
        bad("50％ off", "50折扣")
        bad("-5% growth", "5％增长")
    }

    @Test(timeout = 2000) fun repeatedNumbersAndAmbiguousRounding() {
        val repeated = "100 ".repeat(14)
        bad(repeated + "200", repeated + "300")
        ok(repeated + "200", repeated + "200")
        // Only the first value can use 33.1%, so it must relinquish 33%.
        ok("33.1% and 33.2%", "33%和33.1%")
    }

    @Test fun singleLetterContext() {
        ok("8859 B", "8859 B")
        ok("AS2 B grade", "AS2 B 级")
        ok("100 m", "100 米")
        ok("5K users", "5000用户")
        bad("5K users", "5用户")
        ok("2M users", "200万用户")
        bad("2M users", "2万用户")
    }

    @Test fun correctRounding() {
        ok("1.13 billion users", "11亿用户")
        ok("1.13 billion users", "11.3亿用户")
        ok("1.05 billion users", "11亿用户")
        bad("1.16 billion users", "11亿用户")
        ok("1.15 billion users", "12亿用户")
        bad("1.49 billion users", "11亿用户")
        ok("8.36 million users", "836万用户")
        bad("8.36 million users", "836,000万用户")
    }

    @Test fun currency() {
        bad("1.1 billion online video users", "11亿美元在线视频用户")
        ok("\$19.99", "19.99美元")
        bad("\$19.99", "20美元")
        bad("\$19.99", "19.99")
        ok("\$10-20", "10到20美元")
        bad("\$100", "100元")
        ok("100 yuan", "100元")
        ok("¥100", "¥100")
        bad("¥100", "100日元")
        ok("JPY 100", "100日元")
        bad("100 dollars", "100日元")
    }

    @Test fun percentSignYearPlain() {
        bad("50% off", "50折扣")
        ok("50% off", "50%折扣")
        ok("-5% growth", "-5%增长")
        ok("-5% growth", "负5%增长")
        bad("-5% growth", "5%增长")
        ok("1,000.50 points", "1000.50分")
        bad("1,000.50 points", "1001分")
        ok("in 2026", "在2026年")
        bad("in 2026", "在2027年")
    }

    @Test fun chineseNumeralsAndExtraAndBorrow() {
        bad("500 million users", "五万用户")
        ok("500 million users", "五亿用户")
        ok("1.1 billion users", "十一亿用户")
        bad("100 users", "100用户和200访客")
        bad("100 and 100 users", "100用户")
        ok("100 and 100 users", "100和100用户")
    }

    @Test fun chineseDedup() {
        assertEquals(
            "不仅成为办公室和家庭等日常环境的一部分",
            DuplicateSentenceGuard.dedupConsecutive("不仅成为办公室和家庭等日常环境的一部分，而且成为办公室和家庭的一部分")
        )
    }

    @Test fun sentenceSplit() {
        val long = "Dr. Smith said the number reached 1.13 billion users in the U.S. market last year. " +
            "It grew fast through AI integration while internet access expanded to more homes and offices everywhere. " +
            "Analysts expect another strong year ahead for the whole industry and its partners."
        val parts = SentenceSplitter.split(long)
        assertTrue(parts.size >= 3)
        assertTrue(parts.all { it.length <= 120 })
        assertTrue(parts[0].contains("1.13 billion"))
        assertTrue(parts[0].startsWith("Dr. Smith"))
    }

    @Test fun inlineSplitMidSentence() {
        val res = InlineSplit.splitLineByElements(
            elements = listOf(
                InlineSplit.ElemBox("momentum", 10, 100, 150, 130),
                InlineSplit.ElemBox("through", 220, 100, 330, 130) // gap=70 > 1.8*30 但句中
            ),
            fallbackText = "momentum through",
            fallbackBox = LineBox(10, 100, 330, 130)
        )
        assertEquals(0, res.splitCount)
        val res2 = InlineSplit.splitLineByElements(
            elements = listOf(
                InlineSplit.ElemBox("end.", 10, 100, 80, 130),
                InlineSplit.ElemBox("Next", 150, 100, 230, 130)
            ),
            fallbackText = "end. Next",
            fallbackBox = LineBox(10, 100, 230, 130)
        )
        assertEquals(1, res2.splitCount)
    }

    @Test fun whyNotSettled() {
        val c = StabilizePolicy.StillBackoffController()
        assertTrue(c.whyNotSettled(hasUntranslated = true).contains("未译"))
        repeat(4) { c.onFrameMotion(false, false, false, false) }
        assertTrue(c.whyNotSettled(hasUntranslated = false).contains("103口径"))
    }

    @Test fun reworkFalseRejects() {
        ok("10-20% growth", "10%到20%增长")
        bad("10-20% growth", "10到20增长")
        ok("50% off", "百分之五十折扣")
        ok("50% off", "百分之50折扣")
        bad("50% off", "百分之四十折扣")
        ok("on New Year Day 2026", "2026年元旦")
        ok("100 elements", "100个元素")
        ok("1.13 billion users", "十一亿用户")
        bad("1.49 billion users", "十一亿用户")
        ok("weight 5 pounds", "重量5磅")
        ok("5 pounds sterling", "5英镑")
        ok("\$1.13 billion", "11亿美元")
        bad("\$1.49 billion", "11亿美元")
        bad("\$19.99", "20美元")
        ok("4K video", "4K画质视频")
        ok("3M tape", "3M胶带")
        ok("5B model", "5B模型")
        ok("5B users", "50亿用户")
        bad("5B users", "5亿用户")
        ok("if anything happens", "万一发生什么")
        ok("never do that", "千万不要那样做")
        ok("10000 users", "一万用户")
        bad("500 million users", "五万用户")
    }

    @Test fun reworkSentenceQueueSplit() {
        val parts = SentenceSplitter.split("Short one. Another sentence here! Third?")
        assertEquals(3, parts.size)
        assertEquals(listOf("Only one"), SentenceSplitter.split("Only one"))
    }

    @Test fun reworkSettledDualCaliber() {
        val c = StabilizePolicy.StillBackoffController()
        c.onScanFinished(hadCommittedChange = true, hasUntranslated = false, committedTranslated = 0)
        assertFalse(c.settled103)
        assertFalse(c.settledByScan) // just-changed scan never scan-settles
        assertFalse(c.settled) // actual settled = 103 caliber only
        c.onScanFinished(false, false, 0); c.onScanFinished(false, false, 0)
        assertTrue(c.settledByScan)
        assertTrue(c.whyNotSettled(false).contains("扫描确认"))
    }
}
