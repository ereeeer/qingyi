package app.qingyi

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OnScreenTranslation104RegressionTest {
    private val style = Style(Color.WHITE, Color.BLACK, false)

    private fun item(
        key: String,
        text: String,
        box: Rect = Rect(10, 10, 190, 70)
    ) = Analyzer.Item(
        key, text, box, intArrayOf(), style, 24f, 0,
        windowEpoch = 1L, layerId = 2, focusId = 3,
        clickability = InheritancePolicy.Clickability.CONFIRMED_NON_CLICKABLE
    )

    private fun decide(
        old: Analyzer.Item,
        new: List<Analyzer.Item>,
        translated: Set<String> = emptySet(),
        windowEpoch: Long = 1L,
        lag: Int = 0
    ) = RetainPolicy.pendingReplacement(old, new, windowEpoch, 2, 3, lag) {
        it.key in translated
    }

    @Test
    fun translatedOldBlockStaysUntilOverlappingReplacementHasTranslation() {
        val old = item("old", "The number reached 836 million users.")
        val incoming = item("new", "The number reached 836 million users")

        assertEquals(listOf("new"), decide(old, listOf(incoming)).pendingKeys)
        assertNull(decide(old, listOf(incoming)).exitReason)
        assertEquals("translated", decide(old, listOf(incoming), setOf("new")).exitReason)
        assertEquals("content_changed",
            decide(old, listOf(item("changed", "The number reached 83 million users."))).exitReason)
        assertEquals("window", decide(old, listOf(incoming), windowEpoch = 2L).exitReason)
    }

    @Test
    fun partialOverlapAndPredictedReplacementNeverOverdrawRetainedTranslation() {
        val old = item("old", "An example sentence to translate")
        val first = item("new1", "An example sentence to translate", Rect(10, 10, 100, 70))
        val second = item("new2", "An example sentence to translate", Rect(90, 10, 190, 70))
        assertEquals(listOf("new1", "new2"), decide(old, listOf(first, second), setOf("new1")).pendingKeys)
        assertEquals("translated", decide(old, listOf(first, second), setOf("new1", "new2")).exitReason)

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
    fun predictedFrameMasksOriginalAtFullOpacityAndBridgesLineGap() {
        val bitmap = Bitmap.createBitmap(220, 90, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.RED)
            val box = Rect(10, 10, 190, 70)
            val label = Label(
                box, "已翻译", style, 24f, box.right,
                alpha = 140,
                lineBoxes = listOf(LineBox(20, 14, 160, 32), LineBox(20, 48, 140, 64))
            )
            label.drawMask(Canvas(bitmap))

            assertEquals(Color.WHITE, bitmap.getPixel(30, 20))
            assertEquals(Color.WHITE, bitmap.getPixel(30, 40))
            assertEquals(Color.WHITE, bitmap.getPixel(30, 60))
            assertEquals(Color.RED, bitmap.getPixel(5, 20))
            assertEquals(Color.RED, bitmap.getPixel(200, 40))
        } finally {
            bitmap.recycle()
        }
    }
}
