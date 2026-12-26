package app.qingyi

import org.junit.Assert.*
import org.junit.Test

class OverlayContinuityTest {
    @Test fun cacheHitAloneDoesNotMakeAReplacementDrawable() {
        assertFalse(OverlayContinuity.drawable("已翻译", false, 120, 70))
        assertFalse(OverlayContinuity.drawable("已翻译", true, 0, 70))
        assertFalse(OverlayContinuity.drawable("  ", true, 120, 70))
        assertTrue(OverlayContinuity.drawable("已翻译", true, 120, 70))
    }

    @Test fun regroupedSourceCanConfirmOldTextButChangedNumbersCannot() {
        assertTrue(OverlayContinuity.coversSource("Price 5 today", "Special offer Price 5 today Ends Monday"))
        assertFalse(OverlayContinuity.coversSource("Price 5", "Price 50"))
        assertFalse(OverlayContinuity.coversSource("Do not allow access", "Do allow access"))
    }

    @Test fun movingMaskCoversBothOverlappingLinesAtViewportEdge() {
        val box = LineBox(0, -30, 120, 40)
        val lines = listOf(LineBox(0, -30, 120, 10), LineBox(0, 0, 60, 40))
        val (wide, narrow) = MaskGeometry.lineMaskRects(box, lines)
        assertEquals(LineBox(0, -30, 120, 10), wide)
        assertEquals(LineBox(0, 0, 62, 40), narrow)
        assertEquals(2, MaskGeometry.edgePad(predicted = true))
        assertEquals(1, MaskGeometry.edgePad(predicted = false))
    }

    private fun textGrid(top: Int, brightness: Int = 0, changed: Boolean = false): ShiftTrack.Grid {
        val w = 40
        val h = 220
        val pixels = IntArray(w * h) { 200 + brightness }
        for (y in 0 until 12) for (x in 0 until 20) {
            if ((x * 3 + y * 7) % 11 < 4) pixels[(top + y) * w + 8 + x] = 28 + brightness
        }
        if (changed) pixels[(top + 5) * w + 9] = 100 + brightness
        return ShiftTrack.Grid(w, h, pixels)
    }

    @Test fun consecutivePatchMissesCanBeReverifiedWithoutRenewingPrediction() {
        val original = textGrid(90)
        val patch = ShiftTrack.extract(original, 16, 180, 56, 204)
        var previous = textGrid(90, brightness = 25)
        var top = 180
        repeat(InheritancePolicy.MAX_GRACE_MISSES + 2) {
            val current = textGrid(top / 2 - 3, brightness = 25)
            assertTrue(ShiftTrack.score(current, patch, 16, top, 0, -6) > ShiftTrack.GOOD)
            assertTrue(ShiftTrack.confirmsMotion(previous, current, patch, 16, top, 0, -6))
            previous = current
            top -= 6
        }
        val changed = textGrid(top / 2 - 3, brightness = 25, changed = true)
        assertFalse(ShiftTrack.confirmsMotion(previous, changed, patch, 16, top, 0, -6))
    }

    @Test fun expiryRequiresCurrentPixelsEvenWithoutAnotherFrame() {
        val original = textGrid(90)
        val patch = ShiftTrack.extract(original, 16, 180, 56, 204)
        assertEquals(RetainPolicy.TimerAction.FORCE_EXIT, RetainPolicy.timerAction(false, true, true, 100L, 1650L))
        assertTrue(ShiftTrack.confirmsMotion(null, original, patch, 16, 180, 0, 0))
        assertFalse(ShiftTrack.confirmsMotion(null, textGrid(90, changed = true), patch, 16, 180, 0, 0))
        assertFalse(ShiftTrack.confirmsMotion(null, textGrid(94), patch, 16, 180, 0, 0))
    }

    @Test fun agreedVerticalMotionBeyondSearchRadiusUsesNoSearchBudget() {
        val original = textGrid(90)
        val patch = ShiftTrack.extract(original, 16, 180, 56, 204)
        val current = textGrid(26)
        val budget = ShiftTrack.SearchBudget(maxSamples = 0)
        val match = ShiftTrack.track(current, patch, 16, 180, 56, 204, -128, 0, -128, 96,
            80, 440, budget, allow2D = false, rowError = 0f)
        assertEquals(ShiftTrack.MatchStatus.VERIFIED, match.status)
        assertEquals(-128, match.dy)
        assertEquals(0, budget.usedSamples)
    }
}
