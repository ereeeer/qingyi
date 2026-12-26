package app.qingyi

import org.junit.Assert.*
import org.junit.Test

class Rework3BehaviorTest {
    private fun ok(src: String, zh: String) =
        assertTrue("$src => $zh 应放行: ${NumberSafety.checkTranslationConsistency(src, zh).reason}",
            NumberSafety.checkTranslationConsistency(src, zh).ok)
    private fun bad(src: String, zh: String) =
        assertFalse("$src => $zh 应拒绝", NumberSafety.checkTranslationConsistency(src, zh).ok)

    @Test fun numberRework3() {
        ok("5K video", "5K视频") // resolution retained
        bad("5K videos", "5K视频") // plural = quantity, must translate
        ok("5K videos", "5000个视频")
        ok("in the first month of 2026", "2026年元月") // 元月 is not currency
        ok("1500 users", "一千五用户")
        bad("1005 users", "一千五用户")
        ok("1005 users", "一千零五用户")
        ok("150 users", "一百五用户")
        // repeated retained 5B matched by count
        ok("5B and 5B models", "5B和5B模型")
        bad("5B and 5B models", "5B模型") // one retained cannot cover two
    }

    @Test fun globalQueueShortJumpsAndAgingCleanup() {
        data class Job(val k: String, val len: Int, val gen: Long)
        val q = GlobalSentenceQueue<Job>({ it.k }, { it.len }, { it.gen })
        q.offer(Job("long1", 100, 1), 0L)
        q.offer(Job("long2", 90, 1), 0L)
        q.offer(Job("short-later", 5, 1), 1000L) // later batch short jumps pending longs
        val batch = q.pollBatch(2, 1000L)
        assertEquals("short-later", batch[0].item.k)
        // aging: long waiting 10s beats fresh short
        val q2 = GlobalSentenceQueue<Job>({ it.k }, { it.len }, { it.gen })
        q2.offer(Job("long", 100, 1), 0L)
        q2.offer(Job("short", 5, 1), 10_000L)
        assertEquals("long", q2.pollBatch(1, 10_000L)[0].item.k)
        // same key reuses one slot; expiry and gen-cancel clean up
        val q3 = GlobalSentenceQueue<Job>({ it.k }, { it.len }, { it.gen })
        q3.offer(Job("a", 10, 1), 0L); q3.offer(Job("a", 10, 1), 500L)
        assertEquals(1, q3.size())
        assertEquals(1, q3.purgeExpired(31_000L, 30_000L).size)
        assertEquals(0, q3.size())
        q3.offer(Job("b", 10, 1), 0L); q3.offer(Job("c", 10, 2), 0L)
        // cancelGen cancels OF that gen (outgoing), keeps the new gen
        assertEquals(1, q3.cancelGen(1L).size)
        assertEquals(1, q3.size())
        assertEquals("c", q3.pollBatch(1, 0L)[0].item.k)
    }

    @Test fun trackerCapacityAndNetworkGiveUp() {
        val t = SentenceGiveUpTracker()
        repeat(600) { t.registerParent("p$it", listOf("s$it")) }
        assertTrue(t.parentCount() <= 500)
        // call exception = NETWORK called failures reach give-up
        repeat(3) { t.record("net", SentenceGiveUpTracker.Kind.NETWORK, true, 0L) }
        assertTrue(t.isGiveUp("net", 1000L))
        assertFalse(t.isGiveUp("net", 61_000L))
    }

    @Test fun ellipsisPreservesNumericTail() {
        val text = "这是一段很长的译文内容需要截断显示以免溢出原框范围最后共1500元"
        val shortened = MaskGeometry.ellipsizePreservingTail(text, 8)
        assertTrue(shortened.endsWith("共1500元"))
        assertTrue(shortened.contains("…"))
        assertTrue(MaskGeometry.tailHasNumber(text))
        assertFalse(MaskGeometry.tailHasNumber("没有数字的结尾文字啊"))
    }

    @Test fun b3TimerHardExitEvenBusy() {
        // not yet expired + busy -> retry; expired + busy -> force exit (never abandon cap)
        assertEquals(RetainPolicy.TimerAction.RETRY_BUSY,
            RetainPolicy.timerAction(false, true, true, 0L, 1000L))
        assertEquals(RetainPolicy.TimerAction.FORCE_EXIT,
            RetainPolicy.timerAction(false, true, true, 0L, 1600L))
        assertEquals(RetainPolicy.TimerAction.FORCE_EXIT,
            RetainPolicy.timerAction(false, true, false, 0L, 1600L))
        assertEquals(RetainPolicy.TimerAction.SCAN,
            RetainPolicy.timerAction(false, true, false, 0L, 1000L))
        assertEquals(RetainPolicy.TimerAction.STOP,
            RetainPolicy.timerAction(true, true, false, 0L, 9999L))
    }

    @Test fun b1ChunkExceptionKeepsSuccessAndRecordsNetwork() {
        // Simulate dispatcher chunks: chunk1 succeeds, chunk2 throws.
        val cache = SentenceCacheStore()
        val tracker = SentenceGiveUpTracker()
        cache.put("s0", "成功句", "sig", false, 0L)
        tracker.record("s0", null, true, 0L)
        repeat(3) { tracker.record("s1", SentenceGiveUpTracker.Kind.NETWORK, true, it.toLong()) }
        assertEquals("成功句", cache.get("s0", "sig", false, 10L)) // success retained
        assertTrue(tracker.isGiveUp("s1", 1000L)) // call exception counted as NETWORK
        assertFalse(tracker.isGiveUp("s0", 1000L))
    }

    @Test fun lineBoxesShiftWithBox() {
        val lines = listOf(LineBox(10, 100, 110, 140), LineBox(10, 150, 90, 190))
        val shifted = lines.map { LineBox(it.left, it.top - 50, it.right, it.bottom - 50) }
        val rects = MaskGeometry.lineMaskRects(LineBox(10, 50, 110, 140), shifted)
        assertEquals(50, rects[0].top)
        assertEquals(140, rects[1].bottom)
    }
}
