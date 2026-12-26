package app.qingyi

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class ShiftTrackBudgetTest {
    private val w = 720
    private val h = 1584
    private fun noise(seed: Int) =
        ShiftTrack.Grid(w, h, Random(seed).let { r -> IntArray(w * h) { r.nextInt(256) } })

    @Test fun lateOcrRadius600AndManyBlocksShareBudget() {
        val a = noise(71); val b = noise(72)
        val budget = ShiftTrack.SearchBudget(maxSamples = 60_000)
        val t = System.nanoTime()
        for (i in 0 until 42) {
            val y = 100 + i * 60
            val p = ShiftTrack.extract(a, 100, y, 1300, y + 50)
            val m = ShiftTrack.track(b, p, 100, y, 1300, y + 50, null, 0, 0, 600, w*2, h*2, budget)
            assertFalse("unrelated late OCR block $i", m.ok)
        }
        val ms = (System.nanoTime() - t) / 1e6
        println("42 failed late OCR blocks: ${ms}ms, ${budget.usedSamples} exploratory samples")
        assertTrue(budget.usedSamples <= 60_000)
        assertTrue(budget.exhausted)
        assertTrue("whole stale batch took $ms ms", ms < 180)
    }

    @Test fun exhaustedBudgetStillChecksConfirmedMotionHints() {
        val a = noise(77)
        val dx = 44; val dy = -30
        val b = ShiftTrack.Grid(w, h, IntArray(w*h) { i ->
            val x = i % w - dx/2; val y = i/w - dy/2
            if (x in 0 until w && y in 0 until h) a.v[y*w+x] else 255
        })
        val p = ShiftTrack.extract(a, 200, 500, 1200, 750)
        val budget = ShiftTrack.SearchBudget(maxSamples = 0)
        val m = ShiftTrack.track(b, p, 200, 500, 1200, 750, null, dx, dy, 96, w*2, h*2, budget)
        assertTrue(m.ok); assertEquals(dx, m.dx); assertEquals(dy, m.dy)
        assertEquals(0, budget.usedSamples)
    }

    @Test fun deadlineStopsExplorationWithoutBlockingStationaryBlock() {
        val a = noise(91); val b = noise(92)
        val p = ShiftTrack.extract(a, 200, 600, 1200, 700)
        val budget = ShiftTrack.SearchBudget(deadlineNs = 10L, now = { 11L })
        val m = ShiftTrack.track(b, p, 200, 600, 1200, 700, null, 0, 0, 600, w*2, h*2, budget)
        assertFalse(m.ok); assertTrue(budget.exhausted); assertEquals(0, budget.usedSamples)
        val stationary = ShiftTrack.track(a, p, 200, 600, 1200, 700, null, 0, 0, 96, w*2, h*2, budget)
        assertTrue(stationary.ok); assertEquals(0, stationary.dx); assertEquals(0, stationary.dy)
    }

    private fun moved(a: ShiftTrack.Grid, dx: Int, dy: Int): ShiftTrack.Grid =
        ShiftTrack.Grid(w, h, IntArray(w*h) { i ->
            val x = i % w - dx/2; val y = i/w - dy/2
            if (x in 0 until w && y in 0 until h) a.v[y*w+x] else 255
        })

    @Test fun largeHorizontalMovementWithoutGlobalHintCanStillRelocate() {
        val a = noise(123)
        val b = moved(a, 274, 0)
        val p = ShiftTrack.extract(a, 200, 500, 900, 580)
        val budget = ShiftTrack.SearchBudget()
        val m = ShiftTrack.track(b, p, 200, 500, 900, 580, null, 0, 0, 600, w*2, h*2, budget)
        assertTrue("large horizontal movement not recovered", m.ok)
        assertEquals(274, m.dx); assertEquals(0, m.dy)
    }

    @Test fun boundedTwoDimensionalSearchRecoversLocalDiagonal() {
        val a = noise(913)
        val b = moved(a, 32, -24)
        val p = ShiftTrack.extract(a, 200, 500, 900, 580)
        val m = ShiftTrack.track(b, p, 200, 500, 900, 580, null, 0, 0, 96, w*2, h*2)
        assertTrue("local diagonal movement not recovered", m.ok)
        assertEquals(32, m.dx); assertEquals(-24, m.dy)
    }

    @Test fun earlyStrongLocalMatchDoesNotGetStarvedByLongSearch() {
        val a = noise(955)
        val b = moved(a, 20, 0)
        val p = ShiftTrack.extract(a, 200, 500, 900, 580)
        val budget = ShiftTrack.SearchBudget(maxSamples = 12_000)
        val m = ShiftTrack.track(b, p, 200, 500, 900, 580, null, 0, 0, 600, w*2, h*2, budget)
        assertTrue("early perfect candidate was lost when exploration exhausted budget", m.ok)
        assertEquals(20, m.dx); assertEquals(0, m.dy)
        assertTrue(budget.usedSamples <= 12_000)
    }

    @Test fun failureSearchAtRealDeviceResolutionHasBoundedCost() {
        val a = ShiftTrack.Grid(w, h, Random(17).let { r -> IntArray(w * h) { r.nextInt(256) } })
        val b = ShiftTrack.Grid(w, h, Random(29).let { r -> IntArray(w * h) { r.nextInt(256) } })
        val p = ShiftTrack.extract(a, 160, 600, 1280, 760)
        val t = System.nanoTime()
        val match = ShiftTrack.track(b, p, 160, 600, 1280, 760, null, 0, 0, 96, w*2, h*2)
        val ms = (System.nanoTime() - t) / 1e6
        println("failure path radius 96: ${ms}ms")
        assertFalse("unrelated pixels must not match", match.ok)
        assertTrue("failure-path search monopolized capture thread: $ms ms", ms < 80)
    }
}
