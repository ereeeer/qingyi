package app.qingyi

import org.junit.Assert.*
import org.junit.Test

class Rework4BehaviorTest {
    data class Job(val k: String, val len: Int, val gen: Long)

    @Test fun cancelGenDirectionOldSentencesDropped() {
        val evicted = ArrayList<String>()
        val q = GlobalSentenceQueue<Job>({ it.k }, { it.len }, { it.gen }) { evicted.add(it.k) }
        q.offer(Job("old1", 10, 1), 0L); q.offer(Job("old2", 10, 1), 0L)
        // context/sensitive change: cancel outgoing gen1, advance to gen2
        assertEquals(2, q.cancelGen(1L).size)
        assertEquals(0, q.size())
        q.offer(Job("new", 10, 2), 0L)
        assertEquals("new", q.pollBatch(4, 0L)[0].item.k)
        // same key under new gen replaces stale slot and evicts old job
        q.offer(Job("s", 10, 2), 0L)
        val replaced = q.offer(Job("s", 10, 3), 0L)
        assertEquals(3L, replaced.item.gen)
        assertEquals(listOf("s"), evicted)
        assertEquals(1, q.size())
    }

    @Test fun dispatchGuardBlocksStaleGenSigSensitive() {
        assertTrue(SentenceDispatchGuard.shouldSend(2, 2, "sig", "sig", false, false))
        assertFalse(SentenceDispatchGuard.shouldSend(1, 2, "sig", "sig", false, false)) // old gen
        assertFalse(SentenceDispatchGuard.shouldSend(2, 2, "old", "sig", false, false)) // context
        assertFalse(SentenceDispatchGuard.shouldSend(2, 2, "sig", "sig", false, true)) // sensitive flip
        assertFalse(SentenceDispatchGuard.shouldSend(2, 2, "sig", "sig", true, false))
    }

    @Test fun shrinkBeforeEllipsisEvenWhenHeightFits() {
        // ellipsized layout fits height but truncates: must shrink to 60% first
        assertTrue(MaskGeometry.needsShrink(40, 40, true, 20f, 12f))
        assertTrue(MaskGeometry.needsShrink(60, 40, false, 20f, 12f))
        assertFalse(MaskGeometry.needsShrink(40, 40, true, 12f, 12f)) // at 60% floor
        assertFalse(MaskGeometry.needsShrink(40, 40, false, 20f, 12f))
    }

    @Test fun middleEllipsisKeepsTailAndNegation() {
        val numeric = "这是一段很长的译文内容需要截断显示以免溢出原框范围最后共1500元"
        assertTrue(MaskGeometry.ellipsizeMiddle(numeric, 8).endsWith("共1500元"))
        val plain = "这是一段很长的译文内容需要截断显示以免溢出原框范围最后是结尾文字"
        val cut = MaskGeometry.ellipsizeMiddle(plain, 8)
        assertTrue(cut.endsWith("结尾文字")) // non-numeric tail not END-truncated
        assertTrue(cut.contains("…"))
        // negation in omitted middle must survive (meaning must not flip)
        val neg = "这个功能在所有情况下都不能被任何用户以任何方式开启使用请注意"
        val kept = MaskGeometry.ellipsizeMiddle(neg, 4, 8)
        assertTrue(kept, kept.contains("不能"))
    }

    @Test fun lineBoxesTranslateWithEveryMove() {
        // simulate main-track / late-OCR moves: box and lines shift identically
        var box = LineBox(10, 200, 110, 290)
        var lines = listOf(LineBox(10, 200, 110, 240), LineBox(10, 250, 90, 290))
        repeat(3) {
            val dx = 5; val dy = -60
            box = LineBox(box.left + dx, box.top + dy, box.right + dx, box.bottom + dy)
            lines = lines.map { LineBox(it.left + dx, it.top + dy, it.right + dx, it.bottom + dy) }
        }
        val rects = MaskGeometry.lineMaskRects(box, lines)
        assertEquals(box.top, rects.first().top)
        assertEquals(box.bottom, rects.last().bottom)
        assertTrue(rects.all { it.left >= box.left && it.right <= box.right })
    }

    @Test fun globalInFlightCapFourAcrossDispatchers() {
        val q = GlobalSentenceQueue<Job>({ it.k }, { it.len }, { it.gen })
        repeat(8) { q.offer(Job("p$it", 10, 1), 0L) } // same parent, 8 sentences
        assertEquals(4, q.pollBatch(4, 0L).size)
        assertEquals(0, q.pollBatch(4, 0L).size) // second dispatcher gets none: cap is global
        q.completeBatch(4)
        assertEquals(4, q.pollBatch(4, 0L).size)
        // timeout cleanup: pending job removed, never dispatched later
        val q2 = GlobalSentenceQueue<Job>({ it.k }, { it.len }, { it.gen })
        val stale = q2.offer(Job("stale", 10, 1), 0L).item
        assertNotNull(q2.cancelPending(stale))
        assertEquals(0, q2.pollBatch(4, 0L).size)
    }

    @Test fun timeoutCannotCancelAnotherGeneration() {
        val q = GlobalSentenceQueue<Job>({ it.k }, { it.len }, { it.gen })
        val old = q.offer(Job("same", 10, 1), 0L).item
        q.pollBatch(4, 0L)
        val fresh = q.offer(Job("same", 10, 2), 1L).item
        assertNull(q.cancelPending(old))
        assertSame(fresh, q.pollBatch(4, 2L).single().item)
    }

    @Test fun overlappingLinesKeepBothOuterEdges() {
        val box = LineBox(0, 0, 120, 70)
        val lines = listOf(LineBox(0, 0, 90, 40), LineBox(30, 30, 120, 70))
        val masks = MaskGeometry.lineMaskRects(box, lines)
        assertEquals(LineBox(0, 0, 92, 40), masks.first())
        assertEquals(LineBox(28, 30, 120, 70), masks.last())
    }

    @Test fun dispatchGuardAgreeDeadVisible() {
        assertFalse(SentenceDispatchGuard.shouldSend(1,1,"s","s",false,false,agreeOk=false))
        assertFalse(SentenceDispatchGuard.shouldSend(1,1,"s","s",false,false,dead=true))
        assertFalse(SentenceDispatchGuard.shouldSend(1,1,"s","s",false,false,parentVisible=false))
        assertFalse(SentenceDispatchGuard.shouldSend(1,1,"s","s",false,false,alreadyDone=true))
        assertTrue(SentenceDispatchGuard.shouldSend(1,1,"s","s",true,true))
    }

    @Test fun ellipsisKeepsMiddleNumbers() {
        val text = "这是一段很长的译文中间有1500元和20%的内容需要截断最后是结尾"
        val cut = MaskGeometry.ellipsizeMiddle(text, 6, 6)
        assertTrue(cut, cut.contains("1500"))
        assertTrue(cut, cut.endsWith("结尾"))
    }

    @Test fun repeatedTokenContextPerOccurrenceAndRangePercent() {
        fun ok(src: String, zh: String) = assertTrue("$src=>$zh",
            NumberSafety.checkTranslationConsistency(src, zh).ok)
        fun bad(src: String, zh: String) = assertFalse("$src=>$zh",
            NumberSafety.checkTranslationConsistency(src, zh).ok)
        // first 5B retained (model), second is quantity (users) must translate
        bad("5B model and 5B users", "5B模型和5B用户")
        ok("5B model and 5B users", "5B模型和50亿用户")
        bad("5B users and 5B model", "5B用户和5B模型")
        // range percent both ends, repeated value elsewhere not mis-marked
        ok("10-20% growth", "增长10%到20%")
        ok("10-20% growth", "增长10到20%")
        bad("10-20% growth", "增长10到20")
        ok("20 items, 10-20% growth", "20件，增长10%到20%")
    }
}
