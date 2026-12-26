package app.qingyi

import android.graphics.Color
import android.graphics.Rect
import org.junit.Assert.*
import org.junit.Test

class OnScreenTranslation104RegressionTest {
    private val style = Style(Color.WHITE, Color.BLACK, false)

    // Android's local test stubs leave Rect constructor/setter bodies empty.
    private fun rect(l: Int, t: Int, r: Int, b: Int) = Rect().apply {
        left = l
        top = t
        right = r
        bottom = b
    }

    private fun item(
        key: String,
        text: String,
        box: Rect = rect(10, 10, 190, 70)
    ) = Analyzer.Item(
        key, text, box, intArrayOf(), style, 24f, 0,
        windowEpoch = 1L, layerId = 2, focusId = 3,
        clickability = InheritancePolicy.Clickability.CONFIRMED_NON_CLICKABLE
    )

    private fun decide(
        old: Analyzer.Item,
        new: List<Analyzer.Item>,
        translated: Set<String> = emptySet(),
        windowEpoch: Long = 1L
    ) = RetainPolicy.pendingReplacement(old, new, windowEpoch, 2, 3, lag = 0) {
        it.key in translated
    }

    @Test
    fun translatedOldBlockStaysUntilOverlappingReplacementHasTranslation() {
        val old = item("old", "The number reached 836 million users.")
        val incoming = item("new", "The number reached 836 million users")

        val pending = decide(old, listOf(incoming))
        assertEquals(listOf("new"), pending.pendingKeys)
        assertNull(pending.exitReason)
        assertEquals("translated", decide(old, listOf(incoming), setOf("new")).exitReason)
        assertEquals("content_changed",
            decide(old, listOf(item("changed", "The number reached 83 million users."))).exitReason)
        assertEquals("window", decide(old, listOf(incoming), windowEpoch = 2L).exitReason)
    }

    @Test
    fun waitsForAllOverlappingTranslationsAndRejectsUnverifiedReplacement() {
        val old = item("old", "An example sentence to translate")
        val first = item("new1", "An example sentence to translate", rect(10, 10, 100, 70))
        val second = item("new2", "An example sentence to translate", rect(90, 10, 190, 70))
        val adjacent = item("adjacent", "An unrelated block", rect(190, 10, 210, 70))
        val candidates = listOf(first, second, adjacent)
        assertEquals(listOf("new1", "new2"), decide(old, candidates, setOf("new1")).pendingKeys)
        assertEquals("translated", decide(old, candidates, setOf("new1", "new2")).exitReason)

        first.trackState = ShiftTrack.TrackState.PREDICTED
        assertEquals("new_predicted", decide(old, listOf(first, second)).exitReason)
        first.trackState = ShiftTrack.TrackState.VERIFIED
        old.clickability = InheritancePolicy.Clickability.UNKNOWN
        assertEquals("unknown_clickable", decide(old, listOf(first, second)).exitReason)
    }

    @Test
    fun busyScanCannotExtendOldTranslationPastRetentionDeadline() {
        val start = 10_000L
        assertFalse(RetainPolicy.expired(start, start + 1500))
        assertEquals(RetainPolicy.TimerAction.RETRY_BUSY,
            RetainPolicy.timerAction(false, true, true, start, start + 1500))
        assertTrue(RetainPolicy.expired(start, start + 1501))
        assertEquals(RetainPolicy.TimerAction.FORCE_EXIT,
            RetainPolicy.timerAction(false, true, true, start, start + 1501))
    }

    @Test
    fun predictedLabelUsesOpaquePaperAndCoversBothLinesAndTheirGap() {
        val box = rect(10, 10, 190, 70)
        val sampledPaper = Style(0x407A8B9C, Color.BLACK, false)
        val label = Label(
            box, "已翻译", sampledPaper, 24f, box.right,
            alpha = 140,
            lineBoxes = listOf(LineBox(20, 14, 160, 32), LineBox(20, 48, 140, 64))
        )

        assertEquals(0xFF7A8B9C.toInt(), label.maskColor)
        assertEquals(
            listOf(LineBox(18, 10, 162, 40), LineBox(18, 40, 142, 70)),
            label.maskRects()
        )
    }
}
