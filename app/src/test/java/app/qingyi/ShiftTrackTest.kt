package app.qingyi

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class ShiftTrackTest {
    private val W = 720
    private val H = 1280

    private fun page(seed: Int = 1): IntArray {
        val px = IntArray(W * H) { 0xFFF8F8F8.toInt() }
        var rnd = seed
        fun next(): Int { rnd = rnd * 1103515245 + 12345; return (rnd ushr 16) and 0x7fff }
        var y = 20
        while (y < H - 40) {
            var x = 16 + next() % 30
            val h = 18 + next() % 14
            while (x < W - 30) {
                val cw = 6 + next() % 16
                if (next() % 5 != 0) {
                    for (yy in y until minOf(H, y + h)) for (xx in x until minOf(W, x + cw)) {
                        if ((xx - x) < 3 || (yy - y) < 3 || (yy - y) > h - 4) px[yy * W + xx] = 0xFF101010.toInt()
                    }
                }
                x += cw + 4 + next() % 6
            }
            y += h + 16 + next() % 10
        }
        return px
    }

    private fun shifted(src: IntArray, dx: Int, dy: Int, region: IntArray? = null): IntArray {
        val out = src.copyOf()
        val l = region?.get(0) ?: 0; val t = region?.get(1) ?: 0
        val r = region?.get(2) ?: W; val b = region?.get(3) ?: H
        for (y in t until b) for (x in l until r) {
            val sx = x - dx; val sy = y - dy
            out[y * W + x] = if (sx in l until r && sy in t until b) src[sy * W + sx] else 0xFFF8F8F8.toInt()
        }
        return out
    }

    private fun grid(px: IntArray) = ShiftTrack.buildGrid(px, W, H, W)

    private fun locate(prev: IntArray, now: IntArray, box: IntArray, verticalDy: Int?, hintDx: Int, hintDy: Int, maxSearch: Int = 96): ShiftTrack.Match {
        val p = ShiftTrack.extract(grid(prev), box[0], box[1], box[2], box[3])
        return ShiftTrack.track(grid(now), p, box[0], box[1], box[2], box[3], verticalDy, hintDx, hintDy, maxSearch, W, H)
    }

    private val box = intArrayOf(80, 400, 520, 440)

    @Test fun pureVerticalShift() {
        val a = page()
        for (dy in listOf(36, -48, 7)) {
            val m = locate(a, shifted(a, 0, dy), box, dy, 0, dy)
            assertTrue("vertical " + dy + " should track", m.ok)
            assertEquals("vertical " + dy + " dx", 0, m.dx)
            assertTrue("vertical " + dy + " dy=" + m.dy, abs(m.dy - dy) <= 1)
        }
    }

    @Test fun pureHorizontalShift() {
        val a = page()
        for (dx in listOf(40, -64, 5)) {
            val m = locate(a, shifted(a, dx, 0), box, 0, dx, 0)
            assertTrue("horizontal " + dx + " should track", m.ok)
            assertTrue("horizontal " + dx + " dx=" + m.dx, abs(m.dx - dx) <= 1)
            assertEquals("horizontal " + dx + " dy", 0, m.dy)
        }
    }

    @Test fun diagonalShift() {
        val a = page()
        val m = locate(a, shifted(a, 30, -22), box, null, 30, -22)
        assertTrue(m.ok)
        assertTrue("dx=" + m.dx, abs(m.dx - 30) <= 1)
        assertTrue("dy=" + m.dy, abs(m.dy + 22) <= 1)
    }

    @Test fun fixedHeaderStaysWhileBodyMovesHorizontally() {
        val a = page()
        val b = shifted(a, -50, 0, intArrayOf(0, 120, W, H))
        val header = intArrayOf(60, 30, 400, 70)
        val m = locate(a, b, header, 0, -50, 0)
        assertTrue(m.ok)
        assertEquals(0, m.dx)
        assertEquals(0, m.dy)
        val body = locate(a, b, box, 0, -50, 0)
        assertTrue(body.ok)
        assertTrue("body dx=" + body.dx, abs(body.dx + 50) <= 1)
    }

    @Test fun singleHorizontalStripMovesWhileRestStays() {
        val a = page()
        val strip = intArrayOf(0, 380, W, 470)
        val b = shifted(a, 44, 0, strip)
        val inside = locate(a, b, intArrayOf(100, 400, 500, 440), 0, 0, 0)
        assertTrue("text inside horizontal strip should follow", inside.ok)
        assertTrue("inside dx=" + inside.dx, abs(inside.dx - 44) <= 1)
        val outside = locate(a, b, intArrayOf(100, 700, 500, 740), 0, 0, 0)
        assertTrue(outside.ok)
        assertEquals(0, outside.dx)
        assertEquals(0, outside.dy)
    }

    @Test fun partialOffscreenStillTrackedAndFullOffscreenDropped() {
        val a = page()
        val edge = intArrayOf(20, 400, 300, 440)
        val b = shifted(a, -80, 0)
        val m = locate(a, b, edge, 0, -80, 0)
        val lg = grid(b); val lp = ShiftTrack.extract(grid(a), edge[0], edge[1], edge[2], edge[3])
        assertTrue("partially off left should still track", m.ok)
        assertTrue("dx=" + m.dx, abs(m.dx + 80) <= 2)
        val right = intArrayOf(440, 600, 700, 640)
        val d = shifted(a, 90, 0)
        val mr = locate(a, d, right, 0, 90, 0)
        val pg = grid(d); val pp = ShiftTrack.extract(grid(a), right[0], right[1], right[2], right[3])
        assertTrue("partially off right should still track", mr.ok)
        assertTrue("dx=" + mr.dx, abs(mr.dx - 90) <= 2)
        val c = shifted(a, -320, 0)
        val gone = locate(a, c, edge, 0, -320, 0)
        val stillVisible = edge[2] + gone.dx > 0
        assertFalse("fully off left should not match elsewhere", gone.ok && stillVisible)
    }

    @Test fun blankPatchDoesNotSnapWildly() {
        val blank = IntArray(W * H) { 0xFFFFFFFF.toInt() }
        val g = grid(blank)
        val p = ShiftTrack.extract(g, 100, 100, 400, 160)
        assertTrue(p.flat)
        val m = ShiftTrack.track(g, p, 100, 100, 400, 160, null, 80, 40, 96, W, H)
        assertEquals(0, m.dx)
        assertEquals(0, m.dy)
        val m2 = ShiftTrack.track(grid(page()), p, 100, 100, 400, 160, null, 0, 0, 96, W, H)
        assertFalse(m2.ok)
        assertEquals(0, m2.dx)
        assertEquals(0, m2.dy)
        assertEquals(0, ShiftTrack.estimateProfileShift(ShiftTrack.columnProfile(g), ShiftTrack.columnProfile(g), 600))
    }

    @Test fun globalHorizontalShiftFromColumnProfile() {
        val a = page()
        val pa = ShiftTrack.columnProfile(grid(a))
        for (dx in listOf(24, -60, 150)) {
            val pb = ShiftTrack.columnProfile(grid(shifted(a, dx, 0)))
            val est = ShiftTrack.estimateProfileShift(pa, pb, 600)
            assertTrue("fullscreen horizontal " + dx + " estimated=" + est, abs(est - dx) <= 2)
        }
        assertEquals(0, ShiftTrack.estimateProfileShift(pa, pa, 600))
    }

    @Test fun timingIsFast() {
        val a = page()
        val b = shifted(a, 36, 12)
        val ga = grid(a); val gb = grid(b)
        val boxes = ArrayList<IntArray>()
        var y = 40
        while (y < H - 60) { boxes.add(intArrayOf(40, y, 640, y + 36)); y += 48 }
        val patches = boxes.map { ShiftTrack.extract(ga, it[0], it[1], it[2], it[3]) }
        for (i in boxes.indices) ShiftTrack.track(gb, patches[i], boxes[i][0], boxes[i][1], boxes[i][2], boxes[i][3], 12, 36, 12, 96, W, H)
        val t0 = System.nanoTime()
        val reps = 5
        var ok = 0
        repeat(reps) {
            for (i in boxes.indices) {
                val m = ShiftTrack.track(gb, patches[i], boxes[i][0], boxes[i][1], boxes[i][2], boxes[i][3], 12, 36, 12, 96, W, H)
                if (m.ok && abs(m.dx - 36) <= 1 && abs(m.dy - 12) <= 1) ok++
            }
        }
        val ms = (System.nanoTime() - t0) / 1e6 / reps
        println("ShiftTrack timing: " + boxes.size + " blocks, " + ms + " ms/frame")
        assertTrue("most blocks should follow diagonal shift ok=" + ok, ok >= boxes.size * reps * 8 / 10)
        assertTrue("per-frame tracking too slow: " + ms + " ms", ms < 60)
    }
}
