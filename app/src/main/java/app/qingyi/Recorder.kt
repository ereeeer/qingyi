package app.qingyi

import android.content.ContentValues
import android.content.Context
import android.graphics.Rect
import android.media.MediaRecorder
import android.provider.MediaStore

/** 把合成后的画面（原画面 + 译文）写成无声 MP4，保存到 Movies/Qingyi。 */
class Recorder(private val c: Context, srcW: Int, srcH: Int, private val startSeq: Int = 0) {
    private val w = 720
    private val h = (720 * srcH / srcW) / 16 * 16
    private val name = "qingyi-${System.currentTimeMillis()}.mp4"
    private val uri = c.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
        put(MediaStore.Video.Media.DISPLAY_NAME, name)
        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
        put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Qingyi")
    })!!
    private val file = c.contentResolver.openFileDescriptor(uri, "rw")!!
    private val media = MediaRecorder(c)
    private val startedAt = android.os.SystemClock.uptimeMillis()
    private var last = 0L
    // media.surface 每次返回新对象，锁定和提交必须用同一个
    private lateinit var surface: android.view.Surface
    private var written = 0
    private var labelFrames = 0
    private var skippedThrottle = 0
    private var lastSeq = startSeq
    private var broken = false

    init {
        try {
            media.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            media.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            media.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            media.setVideoSize(w, h)
            media.setVideoFrameRate(30)
            media.setVideoEncodingBitRate(6_000_000)
            media.setOutputFile(file.fileDescriptor)
            media.prepare()
            surface = media.surface
            media.start()
            L.i("录屏", "开始 $name 尺寸=${w}x$h(源=${srcW}x$srcH) 起始帧#$startSeq")
        } catch (e: Exception) {
            if (::surface.isInitialized) runCatching { surface.release() }
            runCatching { media.release() }
            runCatching { file.close() }
            c.contentResolver.delete(uri, null, null)
            throw e
        }
    }

    fun add(f: Frame) {
        if (broken || f.bitmap.isRecycled) return
        if (System.nanoTime() - last < 32_000_000) { skippedThrottle++; return }
        last = System.nanoTime()
        lastSeq = f.seq
        try {
            val canvas = surface.lockHardwareCanvas()
            try {
                canvas.scale(w.toFloat() / f.width, h.toFloat() / f.bitmap.height)
                val r = Rect(0, 0, f.width, f.bitmap.height)
                canvas.drawBitmap(f.bitmap, r, r, null)
                // 两遍绘制：先铺全屏遮罩再画中文，避免邻块遮罩裁切译文
                for (l in f.labels) l.drawMask(canvas)
                for (l in f.labels) l.drawText(canvas)
            } finally { surface.unlockCanvasAndPost(canvas) }
            written++
            if (f.labels.any { it.hasText }) labelFrames++
        } catch (e: Exception) { broken = true; L.e("录屏写帧", "帧#${f.seq}", e) }
    }

    fun stop(endSeq: Int = lastSeq): String {
        val res = runCatching { media.stop() }
        val ok = res.isSuccess
        if (::surface.isInitialized) runCatching { surface.release() }
        runCatching { media.release() }
        runCatching { file.close() }
        val sec = (android.os.SystemClock.uptimeMillis() - startedAt) / 1000f
        val fps = if (sec > 0.05f) written / sec else 0f
        if (!ok) c.contentResolver.delete(uri, null, null)
        val durStr = "%.1f".format(java.util.Locale.US, sec)
        val fpsStr = "%.1f".format(java.util.Locale.US, fps)
        val status = if (ok) "已保存 $name" else "录制失败(${res.exceptionOrNull()?.javaClass?.simpleName}: ${res.exceptionOrNull()?.message})"
        L.i("录屏", "结束 帧区间=#$startSeq..#${maxOf(lastSeq, endSeq)} 写入 $written 帧(含译文 $labelFrames 帧，节流跳过 $skippedThrottle 帧) 时长=${durStr}s 均帧率=${fpsStr}fps $status")
        return if (ok) "已保存到 Movies/Qingyi" else "录制失败"
    }
}
