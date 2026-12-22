package app.qingyi

import android.content.ContentValues
import android.content.Context
import android.graphics.Rect
import android.media.MediaRecorder
import android.provider.MediaStore

/** 把合成后的画面（原画面 + 译文）写成无声 MP4，保存到 Movies/Qingyi。 */
class Recorder(private val c: Context, srcW: Int, srcH: Int) {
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
    private var last = 0L
    // media.surface 每次返回新对象，锁定和提交必须用同一个
    private lateinit var surface: android.view.Surface
    private var written = 0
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
            L.i("录屏", "开始 ${w}x$h")
        } catch (e: Exception) { media.release(); file.close(); c.contentResolver.delete(uri, null, null); throw e }
    }

    fun add(f: Frame) {
        if (broken || System.nanoTime() - last < 32_000_000) return
        last = System.nanoTime()
        try {
            val canvas = surface.lockHardwareCanvas()
            try {
                canvas.scale(w.toFloat() / f.width, h.toFloat() / f.bitmap.height)
                val r = Rect(0, 0, f.width, f.bitmap.height)
                canvas.drawBitmap(f.bitmap, r, r, null)
                f.labels.forEach { it.draw(canvas) }
            } finally { surface.unlockCanvasAndPost(canvas) }
            written++
        } catch (e: Exception) { broken = true; L.e("录屏写帧", e) }
    }

    fun stop(): String {
        val ok = runCatching { media.stop() }.isSuccess
        media.release(); file.close()
        L.i("录屏", "写入 $written 帧")
        if (!ok) c.contentResolver.delete(uri, null, null)
        L.i("录屏", if (ok) "已保存 $name" else "录制太短或失败")
        return if (ok) "已保存到 Movies/Qingyi" else "录制失败"
    }
}
