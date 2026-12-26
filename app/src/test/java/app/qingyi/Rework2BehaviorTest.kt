package app.qingyi

import org.junit.Assert.*
import org.junit.Test

class Rework2BehaviorTest {
    private fun ok(src: String, zh: String) =
        assertTrue("$src => $zh 应放行: ${NumberSafety.checkTranslationConsistency(src, zh).reason}",
            NumberSafety.checkTranslationConsistency(src, zh).ok)
    private fun bad(src: String, zh: String) =
        assertFalse("$src => $zh 应拒绝", NumberSafety.checkTranslationConsistency(src, zh).ok)

    @Test fun numberRework2() {
        bad("5K users", "5K用户") // retained-token bypass closed
        ok("5K users", "5000用户")
        ok("4K video", "4K画质视频")
        ok("150% growth", "百分之150增长")
        bad("150% growth", "百分之50增长")
        ok("50.5% growth", "百分之50.5增长")
        ok("in year 2026", "2026元年")
        ok("100 components", "100个元件")
        ok("15000 users", "一万五用户")
        bad("10005 users", "一万五用户")
        ok("10005 users", "一万零五用户")
        ok("11000 users", "一万一千用户")
        ok("10000000 users must not be late", "一千万用户不要迟到")
        ok("never be late", "千万不要迟到")
        ok("5B and 15B models", "5B和15B模型")
        bad("5B and 15B models", "15B模型")
        ok("15B model", "15B模型")
    }

    @Test fun sentenceKeyAndScheduler() {
        assertNotEquals(SentenceKeys.of("p1", 0, "Hello."), SentenceKeys.of("p2", 0, "Hello."))
        assertNotEquals(SentenceKeys.of("p1", 0, "Hello."), SentenceKeys.of("p1", 1, "Hello."))
        val items = listOf("long" to 100, "short" to 5)
        val ordered = SentenceScheduler.order(items, { it.second }, { 0L }, 0L)
        assertEquals("short", ordered[0].first)
        // aging: long waiting 10s beats fresh short
        val aged = SentenceScheduler.order(items, { it.second }, { if (it.first == "long") 0L else 10_000L }, 10_000L)
        assertEquals("long", aged[0].first)
        assertEquals(4, SentenceScheduler.MAX_IN_FLIGHT)
        assertEquals("你好 Hello 世界", SentenceScheduler.assemble(listOf("你好", "Hello", "世界")))
        assertEquals("你好世界", SentenceScheduler.assemble(listOf("你好", "世界")))
    }

    @Test fun giveUpTrackerMixedAndUncalled() {
        val t = SentenceGiveUpTracker()
        t.registerParent("p", listOf("s0"))
        // NUMBER_REJECT then uncalled MISSING rounds must not reset/overwrite
        repeat(3) { t.record("s0", SentenceGiveUpTracker.Kind.NUMBER_REJECT, true, 1000L) }
        assertTrue(t.isGiveUp("p", 2000L)) // single-sentence parent sees sentence give-up
        repeat(5) { t.record("s0", SentenceGiveUpTracker.Kind.MISSING, false, 500_000L) }
        assertTrue(t.isGiveUp("s0", 500_000L)) // still in 600s NUMBER_REJECT cooldown
        assertFalse(t.isGiveUp("s0", 1000L + 600_001L)) // expires
        // mixed called failures reach give-up and expire
        t.record("s1", SentenceGiveUpTracker.Kind.NETWORK, true, 0L)
        t.record("s1", SentenceGiveUpTracker.Kind.MISSING, true, 0L)
        assertNotNull(t.record("s1", SentenceGiveUpTracker.Kind.NETWORK, true, 0L))
        assertTrue(t.isGiveUp("s1", 1000L))
        assertFalse(t.isGiveUp("s1", 61_000L))
    }

    @Test fun sentenceCacheContextCapacityTtl() {
        val c = SentenceCacheStore(capacity = 2, ttlMs = 1000L)
        c.put("a", "甲", "sig1", false, 0L)
        assertEquals("甲", c.get("a", "sig1", false, 10L))
        assertNull(c.get("a", "sig2", false, 10L)) // engine/context change invalidates
        c.put("a", "甲", "sig1", false, 0L)
        assertNull(c.get("a", "sig1", true, 10L)) // sensitive change invalidates
        c.put("a", "甲", "sig1", false, 0L)
        assertNull(c.get("a", "sig1", false, 2000L)) // TTL
        c.put("a", "甲", "s", false, 0L); c.put("b", "乙", "s", false, 0L); c.put("c", "丙", "s", false, 0L)
        assertEquals(2, c.size()); assertNull(c.get("a", "s", false, 0L))
    }

    @Test fun retainPolicyAndMask() {
        assertFalse(RetainPolicy.clickabilityAllows(InheritancePolicy.Clickability.UNKNOWN))
        assertFalse(RetainPolicy.clickabilityAllows(InheritancePolicy.Clickability.CLICKABLE))
        assertTrue(RetainPolicy.clickabilityAllows(InheritancePolicy.Clickability.CONFIRMED_NON_CLICKABLE))
        assertTrue(RetainPolicy.expired(0L, 1501L)); assertFalse(RetainPolicy.expired(0L, 1500L))
        val box = LineBox(0, 0, 200, 100)
        val rects = MaskGeometry.lineMaskRects(box, listOf(LineBox(0, 0, 120, 40), LineBox(0, 60, 80, 100)))
        assertEquals(2, rects.size)
        assertEquals(122, rects[0].right) // per-line, not full box width
        assertEquals(0, rects[0].top); assertEquals(100, rects[1].bottom)
        assertEquals(50, rects[0].bottom); assertEquals(50, rects[1].top) // gap bridged
        assertEquals(2, MaskGeometry.maxLines(100, 40))
    }

    @Test fun settledActual103AndScanStreak() {
        val c = StabilizePolicy.StillBackoffController()
        c.onScanFinished(hadCommittedChange = true, hasUntranslated = false, committedTranslated = 0)
        assertFalse(c.settled); assertFalse(c.settledByScan) // just changed
        c.onScanFinished(false, false, 0)
        assertFalse(c.settledByScan) // one clean scan not enough
        c.onScanFinished(false, false, 0, deferredCount = 1)
        assertFalse(c.settledByScan) // deferred resets streak
        c.onScanFinished(false, false, 0); c.onScanFinished(false, false, 0, hasPartial = true)
        assertFalse(c.settledByScan) // partial resets
        c.onScanFinished(false, false, 0); c.onScanFinished(false, false, 0)
        assertTrue(c.settledByScan)
        assertFalse(c.settled) // actual settled stays 103 caliber, not OR
        repeat(4) { c.onFrameMotion(false, false, false, false) }
        assertTrue(c.settled)
    }
}
