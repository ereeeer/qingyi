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
    companion object { private var sessionSeq = 0; @Volatile var instance: CaptureService? = null; @Volatile var running = false }
    private var sessionId = 0
    private var startedAt = 0L
    private var lastFrameAt = 0L
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    @Volatile private var frames = 0
    @Volatile private var stopped = false
    private var resizes = 0
    private var allocs = 0
    private var nullAcquires = 0
    private var bufferDrops = 0
    private var hbLastFrames = 0
    private var prevPingAt = 0L
    @Volatile private var mainPongAt = 0L
    private var visible = true
    private val mainHandler = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("capture").apply { start() }
    private val io by lazy { Handler(thread.looper) }
    private val buffers = arrayOfNulls<Bitmap>(5)
    private val analyzer by lazy { Analyzer(this, io) { f -> OverlayService.instance?.let { s -> Frames.offer(f); s.main.post { Frames.take()?.let { s.submit(it) } } } } }

    private val heartbeat = object : Runnable {
        override fun run() {
            if (stopped) return
            val now = SystemClock.uptimeMillis()
            val uiState = if (prevPingAt > 0 && mainPongAt < prevPingAt) "主线程未响应(${now - prevPingAt}ms)" else "主线程正常"
            if (frames == hbLastFrames) {
                val idleSec = ((now - if (lastFrameAt > 0) lastFrameAt else startedAt) / 1000).coerceAtLeast(0)
                L.i("心跳", "会话#$sessionId 近10s无新帧(静默=${idleSec}s 累计帧=$frames 目标可见=$visible 缓冲=${reader?.width}x${reader?.height} $uiState)；${analyzer.statusBrief()}；${L.health()}")
            } else if (prevPingAt > 0 && mainPongAt < prevPingAt) {
                L.i("心跳告警", "会话#$sessionId $uiState 累计帧=$frames")
            }
            hbLastFrames = frames
            prevPingAt = now
            mainHandler.post { mainPongAt = SystemClock.uptimeMillis() }
            io.postDelayed(this, 10_000)
        }
    }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
        if (intent == null || projection != null) {
            L.i("采集", "忽略启动请求 intent=${intent != null} 已有会话=${projection != null}")
            return START_NOT_STICKY
        }
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("c", "测试中", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, Notification.Builder(this, "c").setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("轻译验证版运行中").build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        val data = intent.getParcelableExtra("data", Intent::class.java)
        if (data == null) { L.i("采集", "启动失败：缺少授权 data"); stopSelf(); return START_NOT_STICKY }
        val code = intent.getIntExtra("code", 0)
        val p = getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data)
        if (p == null) { L.i("采集", "启动失败：getMediaProjection 返回空 code=$code"); stopSelf(); return START_NOT_STICKY }
        projection = p; instance = this; running = true
        sessionId = ++sessionSeq
        startedAt = SystemClock.uptimeMillis()
        L.resetPeaks()
        val m = resources.displayMetrics
        val wm = getSystemService(android.view.WindowManager::class.java)
        val full = wm.maximumWindowMetrics.bounds
        val insets = wm.maximumWindowMetrics.windowInsets
        val sb = insets.getInsets(android.view.WindowInsets.Type.statusBars()).top
        val nb = insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
        L.i("采集", "会话#$sessionId 开始 屏幕=${full.width()}x${full.height()}@${m.densityDpi}dpi 状态栏=$sb 导航栏=$nb 方向=${resources.configuration.orientation}；${L.configSummary()}")
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { L.i("采集", "会话#$sessionId 系统停止了共享（已采 $frames 帧）"); stopSelf() }
            override fun onCapturedContentResize(w: Int, h: Int) {
                val old = reader
                resizes++
                L.i("采集", "会话#$sessionId 尺寸 ${w}x$h（原 ${old?.width}x${old?.height}，第 $resizes 次）")
                val r = newReader(w, h)
                display?.resize(w, h, resources.displayMetrics.densityDpi)
                display?.surface = r.surface
                old?.close()
            }
            override fun onCapturedContentVisibilityChanged(v: Boolean) {
                L.i("采集", "会话#$sessionId 目标可见=$v（已采 $frames 帧）")
                visible = v
                if (!v) analyzer.stop()
                OverlayService.instance?.let { s -> s.main.post { s.capturedVisible = v; s.refresh() } }
            }
        }, io)
        val r = newReader(full.width(), full.height())
        display = p.createVirtualDisplay("qingyi", full.width(), full.height(), m.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, io)
        OverlayService.instance?.show { stopSelf() }
        watch(3)
        prevPingAt = startedAt
        mainHandler.post { mainPongAt = SystemClock.uptimeMillis() }
        io.postDelayed(heartbeat, 10_000)
        return START_NOT_STICKY
    }

    /** 2 秒仍无画面就重建采集缓冲，最多 3 次。 */
    private fun watch(left: Int) {
        io.postDelayed({
            if (frames == 0) {
                if (left > 0) {
                    val old = reader
                    if (visible && old != null) {
                        L.i("采集", "会话#$sessionId 2 秒无画面，重建缓冲 ${old.width}x${old.height}，剩余尝试 ${left - 1}")
                        display?.surface = newReader(old.width, old.height).surface
                        old.close()
                    } else if (!visible) {
                        L.i("采集", "会话#$sessionId 尚无首帧且目标不可见，等待切回前台（剩余尝试 $left）")
                    }
                    watch(if (visible) left - 1 else left)
                } else {
                    L.i("采集", "会话#$sessionId 连续重建缓冲后仍未收到首帧（可见=$visible 缓冲=${reader?.width}x${reader?.height}）")
                }
            }
        }, 2000)
    }

    private fun newReader(w: Int, h: Int): ImageReader {
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        var lastAt = 0L
        var readerFirst = true
        val grab = Runnable {
            if (reader !== r) return@Runnable
            val img = r.acquireLatestImage()
            if (img == null) { nullAcquires++; return@Runnable }
            lastAt = SystemClock.uptimeMillis()
            lastFrameAt = lastAt
            img.use {
                val plane = it.planes[0]
                val full = plane.rowStride / plane.pixelStride
                if (frames++ == 0) {
                    readerFirst = false
                    L.i("采集", "会话#$sessionId 收到首帧 画面=${it.width}x${it.height} 步幅=$full(row=${plane.rowStride},px=${plane.pixelStride}) 耗时=${lastAt - startedAt}ms")
                } else if (readerFirst) {
                    readerFirst = false
                    if (full != it.width) L.i("采集", "会话#$sessionId 新缓冲首帧 画面=${it.width}x${it.height} 步幅补齐=$full")
                }
                val slot = Frames.free(buffers)
                if (slot < 0) {
                    bufferDrops++
                    if (bufferDrops == 1 || bufferDrops % 30 == 0) L.i("采集", "会话#$sessionId 帧缓冲池耗尽，累计丢帧 $bufferDrops")
                    return@use
                }
                var bmp = buffers[slot]
                if (bmp == null || bmp.width != full || bmp.height != it.height) {
                    allocs++
                    bmp = Bitmap.createBitmap(full, it.height, Bitmap.Config.ARGB_8888); buffers[slot] = bmp
                }
                bmp!!.copyPixelsFromBuffer(plane.buffer)
                Frames.written(bmp!!)
                if (OverlayService.instance?.sawItself(bmp!!, it.width) == true) {
                    val mark = OverlayService.instance?.markDesc() ?: ""
                    val fw = it.width; val fh = it.height
                    val debuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
                    if (debuggable) {
                        // Emulator auto-test targets Qingyi's own debug page; anti-self-record would always fire.
                        if (frames < 3) L.i("采集", "会话#$sessionId debug包录到自己($mark 画面=${fw}x${fh})，仅记录不停止")
                    } else {
                        mainHandler.post {
                            OverlayService.instance?.hide()
                            android.widget.Toast.makeText(this, "录到了自己：请重新开始并选“单个应用”", android.widget.Toast.LENGTH_LONG).show()
                            L.i("采集", "会话#$sessionId 录到自己($mark 画面=${fw}x${fh})，停止"); stopSelf()
                        }
                        return@use
                    }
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
        running = false; if (instance === this) instance = null
        stopped = true
        val dur = if (startedAt > 0) "%.1f".format(java.util.Locale.US, (SystemClock.uptimeMillis() - startedAt) / 1000f) else "0.0"
        val sid = sessionId
        val fCnt = frames; val rCnt = resizes; val aCnt = allocs; val nCnt = nullAcquires; val dCnt = bufferDrops
        io.removeCallbacks(heartbeat)
        io.post {
            if (sid > 0) {
                L.i("会话汇总", "会话#$sid 时长=${dur}s 总帧=$fCnt(重设尺寸=$rCnt,缓冲分配=$aCnt,空读=$nCnt,满池丢帧=$dCnt)；${analyzer.summary()}；${L.peakSummary()}")
            }
            analyzer.close(); buffers.fill(null); thread.quitSafely()
            L.flushAsync()
        }
        L.i("采集", "会话#$sessionId 结束 时长=${dur}s 总帧=$frames")
        display?.release(); projection?.stop(); reader?.close()
        OverlayService.instance?.hide()
    }
}
