package app.qingyi

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.*
import android.hardware.display.*
import android.media.ImageReader
import android.media.projection.*
import android.os.*

class CaptureService : Service() {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    @Volatile private var frames = 0
    private var visible = true
    private val thread = HandlerThread("capture").apply { start() }
    private val io by lazy { Handler(thread.looper) }
    private val buffers = arrayOfNulls<Bitmap>(5)
    private val analyzer by lazy { Analyzer(this, io) { f -> OverlayService.instance?.let { s -> Frames.offer(f); s.main.post { Frames.take()?.let { s.submit(it) } } } } }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
        if (intent == null || projection != null) return START_NOT_STICKY
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("c", "测试中", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, Notification.Builder(this, "c").setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("轻译验证版运行中").build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        val data = intent.getParcelableExtra("data", Intent::class.java) ?: return START_NOT_STICKY
        val p = getSystemService(MediaProjectionManager::class.java).getMediaProjection(intent.getIntExtra("code", 0), data) ?: return START_NOT_STICKY
        projection = p
        L.i("采集", "开始")
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { L.i("采集", "系统停止了共享"); stopSelf() }
            override fun onCapturedContentResize(w: Int, h: Int) {
                val old = reader
                L.i("采集", "尺寸 ${w}x$h")
                val r = newReader(w, h)
                display?.resize(w, h, resources.displayMetrics.densityDpi)
                display?.surface = r.surface
                old?.close()
            }
            override fun onCapturedContentVisibilityChanged(v: Boolean) {
                L.i("采集", "目标可见=$v")
                visible = v
                if (!v) analyzer.stop()
                OverlayService.instance?.let { s -> s.main.post { s.capturedVisible = v; s.refresh() } }
            }
        }, io)
        val m = resources.displayMetrics
        val full = getSystemService(android.view.WindowManager::class.java).maximumWindowMetrics.bounds
        val r = newReader(full.width(), full.height())
        display = p.createVirtualDisplay("qingyi", full.width(), full.height(), m.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, io)
        OverlayService.instance?.show { stopSelf() }
        watch(3)
        return START_NOT_STICKY
    }

    /** 2 秒仍无画面就重建采集缓冲，最多 3 次。 */
    private fun watch(left: Int) {
        io.postDelayed({
            if (frames == 0 && left > 0) {
                val old = reader
                if (visible && old != null) {
                    L.i("采集", "2 秒无画面，重建缓冲，剩余尝试 ${left - 1}")
                    display?.surface = newReader(old.width, old.height).surface
                    old.close()
                }
                watch(if (visible) left - 1 else left)
            }
        }, 2000)
    }

    private fun newReader(w: Int, h: Int): ImageReader {
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        var lastAt = 0L
        val grab = Runnable {
            if (reader !== r) return@Runnable
            val img = r.acquireLatestImage() ?: return@Runnable
            lastAt = SystemClock.uptimeMillis()
            if (frames++ == 0) L.i("采集", "收到首帧")
            img.use {
                val plane = it.planes[0]
                val full = plane.rowStride / plane.pixelStride
                val slot = Frames.free(buffers)
                var bmp = buffers[slot]
                if (bmp == null || bmp.width != full || bmp.height != it.height) {
                    bmp = Bitmap.createBitmap(full, it.height, Bitmap.Config.ARGB_8888); buffers[slot] = bmp
                }
                bmp!!.copyPixelsFromBuffer(plane.buffer)
                Frames.written(bmp!!)
                if (!getSharedPreferences("s", 0).getBoolean("testEntire", false) && OverlayService.instance?.sawItself(bmp!!, it.width) == true) {
                    Handler(Looper.getMainLooper()).post {
                        OverlayService.instance?.hide()
                        android.widget.Toast.makeText(this, "录到了自己：请重新开始并选“单个应用”", android.widget.Toast.LENGTH_LONG).show()
                        L.i("采集", "录到自己，停止"); stopSelf()
                    }
                    return@use
                }
                analyzer.onFrame(bmp!!, it.width, it.timestamp)
            }
        }
        r.setOnImageAvailableListener({
            io.removeCallbacks(grab)
            val wait = lastAt + 16 - SystemClock.uptimeMillis()
            if (wait > 0) io.postDelayed(grab, wait) else grab.run()
        }, io)
        reader = r
        return r
    }

    override fun onDestroy() {
        io.post { analyzer.close(); buffers.fill(null); thread.quitSafely() }
        L.i("采集", "结束")
        display?.release(); projection?.stop(); reader?.close()
        OverlayService.instance?.hide()
    }
}
