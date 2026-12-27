package app.qingyi

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Handler
import android.util.Log
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.*
import java.util.concurrent.RejectedExecutionException

class AnalyzerScanTest {
    private val io = mock<Handler>()
    private val service = mock<OverlayService>()
    private val recognizer = mock<TextRecognizer>()
    private val image = mock<InputImage>()
    private val shot = bitmap()
    private val result = TaskCompletionSource<Text>()
    private val emitted = mutableListOf<Frame>()
    private var scheduled: Runnable? = null
    private lateinit var snapshot: (OverlayService.Snap) -> Unit
    private lateinit var analyzer: Analyzer
    private val images = mockStatic(InputImage::class.java)
    private val logs = mockStatic(Log::class.java)

    private fun bitmap(height: Int = 64) = mock<Bitmap> {
        on { width } doReturn 64
        on { this.height } doReturn height
    }

    @Before fun setUp() {
        logs.`when`<String> { Log.getStackTraceString(any()) }.thenReturn("")
        // 采集线程串行执行，延时任务和无障碍回调由测试显式触发。
        whenever(io.post(any())).thenAnswer {
            it.getArgument<Runnable>(0).run()
            true
        }
        whenever(io.postDelayed(any(), any<Long>())).thenAnswer {
            scheduled = it.getArgument(0)
            true
        }
        doAnswer {
            if (scheduled === it.getArgument<Runnable>(0)) scheduled = null
            null
        }.whenever(io).removeCallbacks(any())
        whenever(service.main).thenReturn(io)
        doAnswer {
            snapshot = it.getArgument(0)
            Unit
        }.whenever(service).snapshot(any())
        OverlayService.instance = service

        val prefs = mock<SharedPreferences>()
        whenever(prefs.getString("engine", "edge")).thenReturn("edge")
        val context = mock<Context>()
        whenever(context.getSharedPreferences("s", 0)).thenReturn(prefs)
        images.`when`<InputImage> { InputImage.fromBitmap(shot, 0) }.thenReturn(image)
        whenever(recognizer.process(image)).thenReturn(result.task)
        mockStatic(TextRecognition::class.java).use { recognition ->
            recognition.`when`<TextRecognizer> {
                TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            }.thenReturn(recognizer)
            analyzer = Analyzer(context, io) { emitted.add(it) }
        }
    }

    @After fun tearDown() {
        if (::analyzer.isInitialized) analyzer.close()
        OverlayService.instance = null
        images.close()
        logs.close()
    }

    private fun frame(height: Int = 64) {
        val source = bitmap(height)
        whenever(source.copy(Bitmap.Config.ARGB_8888, false)).thenReturn(shot)
        analyzer.onFrame(source, 64, 1L)
    }

    private fun runScheduled() {
        val scan = checkNotNull(scheduled)
        scheduled = null
        scan.run()
    }

    private fun deliverSnapshot() {
        snapshot(OverlayService.Snap(emptyList(), null, null, 0, false, 0, 0L, true))
    }

    private fun startOcr() {
        frame()
        runScheduled()
        deliverSnapshot()
        verify(recognizer).process(image)
    }

    @Test fun shadeAndWindowTransitionRetryButPasswordFocusStopsScan() {
        frame()
        whenever(service.shade).thenReturn(true)
        runScheduled()
        whenever(service.shade).thenReturn(false)
        whenever(service.unstable).thenReturn(true)
        runScheduled()
        verify(io, times(2)).postDelayed(any(), eq(300L))
        whenever(service.unstable).thenReturn(false)
        whenever(service.passwordFocused()).thenReturn(true)
        runScheduled()
        assertNull(scheduled)
        verify(service, never()).snapshot(any())
        whenever(service.passwordFocused()).thenReturn(false)
        startOcr()
    }

    @Test fun emptyResultPublishesAndReleasesShotWithoutRetry() {
        startOcr()
        result.setResult(mock<Text>())
        assertEquals(2, emitted.size)
        assertTrue(emitted.last().labels.isEmpty())
        verify(shot).recycle()
        assertNull(scheduled)
    }

    @Test fun busyScanCoalescesFramesAndDiscardsResizedResult() {
        startOcr()
        frame(80)
        runScheduled()
        verify(service).snapshot(any())
        result.setResult(mock<Text>())
        assertEquals(2, emitted.size)
        verify(shot).recycle()
        runScheduled()
        verify(service, times(2)).snapshot(any())
    }

    @Test fun asynchronousFailureReleasesShotAndAllowsNextScan() {
        startOcr()
        result.setException(IllegalStateException("OCR failed"))
        verify(shot).recycle()
        assertEquals(1, emitted.size)
        frame()
        runScheduled()
        verify(service, times(2)).snapshot(any())
    }

    @Test fun resultProcessingFailureReleasesShotAndAllowsNextScan() {
        startOcr()
        val malformed = mock<Text>()
        whenever(malformed.textBlocks).thenThrow(IllegalStateException("invalid result"))
        result.setResult(malformed)
        verify(shot).recycle()
        assertEquals(1, emitted.size)
        frame()
        runScheduled()
        verify(service, times(2)).snapshot(any())
    }

    @Test fun synchronousFailureReleasesShotAndAllowsNextScan() {
        whenever(recognizer.process(image)).thenThrow(IllegalArgumentException("invalid image"))
        startOcr()
        verify(shot).recycle()
        frame()
        runScheduled()
        verify(service, times(2)).snapshot(any())
    }

    @Test fun missingBitmapCopyDoesNotStartOrBlockScan() {
        analyzer.onFrame(bitmap(), 64, 1L)
        runScheduled()
        verify(service, never()).snapshot(any())
        startOcr()
    }

    @Test fun snapshotSubmissionFailureReleasesShotAndAllowsNextScan() {
        doThrow(RejectedExecutionException()).whenever(service).snapshot(any())
        frame()
        runScheduled()
        verify(shot).recycle()
        doNothing().whenever(service).snapshot(any())
        frame()
        runScheduled()
        verify(service, times(2)).snapshot(any())
    }

    @Test fun stopCancelsPendingScanAndCloseIgnoresLateFrames() {
        frame()
        assertNotNull(scheduled)
        analyzer.stop()
        assertNull(scheduled)
        analyzer.close()
        frame()
        assertNull(scheduled)
        assertEquals(1, emitted.size)
        verify(service, never()).snapshot(any())
    }

    @Test fun stopWhileWaitingForSnapshotPreventsOcr() {
        frame()
        runScheduled()
        analyzer.stop()
        deliverSnapshot()
        verify(recognizer, never()).process(image)
        verify(shot).recycle()
        assertNull(scheduled)
    }

    @Test fun stopThenResumeDiscardsOldResultAndSchedulesNewFrame() {
        startOcr()
        analyzer.stop()
        frame()
        runScheduled()
        val stale = mock<Text>()
        result.setResult(stale)
        verify(stale, never()).textBlocks
        assertEquals(2, emitted.size)
        verify(shot).recycle()
        runScheduled()
        verify(service, times(2)).snapshot(any())
    }

    @Test fun lateSuccessAfterCloseOnlyRecyclesShot() {
        startOcr()
        frame()
        analyzer.close()
        result.setResult(mock<Text>())
        assertEquals(2, emitted.size)
        verify(shot).recycle()
        assertNull(scheduled)
    }

    @Test fun rejectedPostAfterCaptureThreadQuitsRecyclesShot() {
        startOcr()
        analyzer.close()
        doReturn(false).whenever(io).post(any())
        result.setResult(mock<Text>())
        verify(shot).recycle()
        assertEquals(1, emitted.size)
    }
}
