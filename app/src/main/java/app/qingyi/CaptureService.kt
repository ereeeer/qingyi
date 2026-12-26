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
    companion object {
        private var sessionSeq = 0
        const val ACTION_STOP = "app.qingyi.action.STOP"
        const val ACTION_TOGGLE_RECORD = "app.qingyi.action.TOGGLE_RECORD"
        const val ACTION_STATE_CHANGED = "app.qingyi.action.STATE_CHANGED"
        const val EXTRA_FROM = "from"
        private const val NOTIF_ID = 1
        private const val CHANNEL_ID = "c"
        @Volatile var running = false
        @Volatile var recording = false
        @Volatile private var alive: CaptureService? = null
        @Volatile private var lastTipAt = 0L

        /** 悬浮窗、通知栏、主页统一经此入口控制会话；服务未运行时不主动拉起服务。 */
        fun sendAction(ctx: android.content.Context, action: String, from: String) {
            if (!running && alive == null) { L.i("操作", "忽略 ${action}（来源=${from}）：当前没有运行中的会话"); return }
            runCatching { ctx.startService(Intent(ctx, CaptureService::class.java).setAction(action).putExtra(EXTRA_FROM, from)) }
                .onFailure { L.e("操作", "发送控制指令失败 ${action}", it) }
        }
    }
    private var sessionId = 0
    private var startedAt = 0L
    private var lastFrameAt = 0L
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    @Volatile private var frames = 0
    @Volatile private var stopped = false
    /** 当前会话的屏幕共享是否已被系统停止。旧会话回调靠 sessionGen 忽略。 */
    @Volatile private var projectionStopped = false
    @Volatile private var sessionGen = 0
    @Volatile private var ending = false
    private var projCallback: MediaProjection.Callback? = null
    private val readerLock = Any()
    private var launchIdForLog = 0L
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

    private fun servicePi(action: String, req: Int): PendingIntent = PendingIntent.getService(this, req,
        Intent(this, CaptureService::class.java).setAction(action).putExtra(EXTRA_FROM, "通知栏"),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun buildNotification(): Notification {
        val openPi = PendingIntent.getActivity(this, 10, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL_ID).setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("轻译验证版运行中")
            .setContentText(if (recording) "正在录制" else "测试进行中")
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(Notification.Action.Builder(null, if (recording) "停止录制" else "开始录制", servicePi(ACTION_TOGGLE_RECORD, 11)).build())
            .addAction(Notification.Action.Builder(null, "停止测试", servicePi(ACTION_STOP, 12)).build())
            .build()
    }

    private fun updateNotification() {
        if (!running) return
        runCatching { getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification()) }
            .onFailure { L.e("通知", "更新通知失败", it) }
    }

    private fun notifyStateChanged() {
        updateNotification()
        OverlayService.syncControls()
        sendBroadcast(Intent(ACTION_STATE_CHANGED).setPackage(packageName))
    }

    override fun onCreate() {
        super.onCreate()
        alive = this
        ensureNotificationChannel()
    }

    private fun ensureNotificationChannel() {
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.createNotificationChannel(NotificationChannel(CHANNEL_ID, "测试中", NotificationManager.IMPORTANCE_LOW))
        }.onFailure { L.e("通知", "创建通知渠道失败", it) }
    }

    private fun backgroundRestricted(): Boolean = runCatching {
        getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true
    }.getOrDefault(false)

    private fun enterForeground(): Boolean {
        ensureNotificationChannel()
        return try {
            startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            true
        } catch (e: SecurityException) {
            L.e("采集", "startForeground 被拒绝 SecurityException: ${e.message}", e)
            false
        } catch (e: IllegalStateException) {
            L.e("采集", "startForeground 失败 IllegalStateException: ${e.message}", e)
            false
        } catch (e: Exception) {
            L.e("采集", "startForeground 失败 ${e.javaClass.simpleName}: ${e.message}", e)
            false
        }
    }

    /** 丢弃一次未能成为有效会话的启动：满足前台服务契约后退出，不把异常抛出进程。 */
    private fun abandonStart(reason: String, tip: String?) {
        L.i("采集", "放弃启动：$reason")
        enterForeground()
        if (tip != null) showTip(tip)
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { stopSelf() }
    }

    private fun showTip(msg: String) {
        val app = applicationContext
        mainHandler.post {
            val now = SystemClock.uptimeMillis()
            if (now - lastTipAt < 4000) return@post
            lastTipAt = now
            runCatching { android.widget.Toast.makeText(app, msg, android.widget.Toast.LENGTH_LONG).show() }
        }
    }

    /** 与 MainActivity 写入的一次性启动凭据对应。返回 null 表示可用，否则为丢弃原因。 */
    private fun rejectLaunch(intent: Intent): String? {
        val launchId = intent.getLongExtra("launchId", 0L)
        val launchAt = intent.getLongExtra("launchAtMs", 0L)
        val originPid = intent.getIntExtra("originPid", -1)
        launchIdForLog = launchId
        val now = SystemClock.elapsedRealtime()
        if (launchId <= 0L) return "缺少有效 launchId"
        if (originPid != Process.myPid()) return "originPid 不匹配 origin=$originPid 当前=${Process.myPid()}"
        val age = now - launchAt
        if (launchAt <= 0L || age < 0L || age > 15_000L) return "授权已过期或时间无效 age=${age}ms launchId=$launchId"
        val sp = getSharedPreferences("launch", MODE_PRIVATE)
        if (sp.getLong("lastLaunchId", 0L) == launchId) return "launchId 已消费 launchId=$launchId"
        val saved = sp.edit().putLong("lastLaunchId", launchId).commit()
        if (!saved) return "无法记录 launchId=$launchId"
        return null
    }


    override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
        return try {
            handleStart(intent)
        } catch (e: Exception) {
            L.e("采集", "onStartCommand 未预期异常 ${e.javaClass.simpleName}: ${e.message}", e)
            if (projection == null && !running) {
                enterForeground()
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                runCatching { stopSelf() }
            } else {
                runCatching { endSession("启动过程异常", true) }
            }
            START_NOT_STICKY
        }
    }

    private fun handleStart(intent: Intent?): Int {
        val act = intent?.action
        if (act == ACTION_TOGGLE_RECORD || act == ACTION_STOP) {
            val from = intent.getStringExtra(EXTRA_FROM) ?: "未知"
            if (act == ACTION_TOGGLE_RECORD) {
                if (!running) {
                    L.i("操作", "忽略切换录制（来源=${from}）：当前没有运行中的会话")
                    if (projection == null) stopSelf()
                    return START_NOT_STICKY
                }
                val ov = OverlayService.instance
                if (ov == null) L.i("录屏", "切换录制失败：无障碍服务未连接（来源=${from}）")
                else {
                    ov.toggleRecordNow()
                    recording = ov.isRecording()
                    L.i("操作", "切换录制（来源=${from}）-> ${if (recording) "开始录制" else "停止录制"}")
                }
                notifyStateChanged()
                return START_NOT_STICKY
            }
            L.i("操作", "收到停止会话指令（来源=${from}）")
            if (recording) {
                OverlayService.instance?.stopRecordNow()
                recording = false
            }
            running = false
            OverlayService.syncControls()
            sendBroadcast(Intent(ACTION_STATE_CHANGED).setPackage(packageName))
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent == null || projection != null || ending) {
            L.i("采集", "忽略启动请求 intent=${intent != null} 已有会话=${projection != null} 正在结束=$ending")
            // 重复启动若来自 startForegroundService，仍需进入前台，但不能停掉正在进行的会话。
            if (projection != null && !ending) enterForeground()
            else if (projection == null && !running) abandonStart("空 Intent 或服务正在结束", null)
            return START_NOT_STICKY
        }
        val fgAt = SystemClock.uptimeMillis()
        val fgOk = enterForeground()
        L.i("采集", "startForeground t=$fgAt ok=$fgOk backgroundRestricted=${backgroundRestricted()}")
        if (!fgOk) {
            abandonStart("startForeground 失败", "无法进入前台，请重新点击开始测试")
            return START_NOT_STICKY
        }
        val data = intent.getParcelableExtra("data", Intent::class.java)
        if (data == null) {
            L.i("采集", "启动失败：缺少授权 data")
            abandonStart("缺少授权 data", "没有拿到屏幕共享授权，请重新点击开始测试")
            return START_NOT_STICKY
        }
        val reject = rejectLaunch(intent)
        if (reject != null) {
            L.i("采集", "丢弃重放或过期的启动请求：$reject launchId=$launchIdForLog")
            abandonStart(reject, "这次启动已失效，请重新点击开始测试")
            return START_NOT_STICKY
        }
        val code = intent.getIntExtra("code", 0)
        val p = try {
            getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data)
        } catch (e: SecurityException) {
            L.e("采集", "启动失败：getMediaProjection SecurityException ${e.message} launchId=$launchIdForLog", e)
            endSession("获取屏幕共享失败", true)
            return START_NOT_STICKY
        } catch (e: Exception) {
            L.e("采集", "启动失败：getMediaProjection 异常 ${e.javaClass.simpleName}: ${e.message} launchId=$launchIdForLog", e)
            endSession("获取屏幕共享失败", true)
            return START_NOT_STICKY
        }
        val projAt = SystemClock.uptimeMillis()
        L.i("采集", "getMediaProjection t=$projAt +${projAt - fgAt}ms launchId=$launchIdForLog backgroundRestricted=${backgroundRestricted()} null=${p == null}")
        if (p == null) {
            L.i("采集", "启动失败：getMediaProjection 返回空 code=$code")
            endSession("获取屏幕共享失败", true)
            return START_NOT_STICKY
        }
        projection = p
        sessionId = ++sessionSeq
        startedAt = projAt
        stopped = false
        ending = false
        frames = 0
        // 拿到投影后立刻注册回调（早于日志会话、屏幕尺寸读取、ImageReader 创建）。
        projectionStopped = false
        val gen = ++sessionGen
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                if (gen != sessionGen) {
                    L.i("采集", "忽略旧会话的共享停止回调（会话序号 $gen，当前 $sessionGen）")
                    return
                }
                projectionStopped = true
                stopped = true
                val elapsed = SystemClock.uptimeMillis() - projAt
                val frameCount = frames
                L.i("采集", "会话#$sessionId 系统停止了共享，距拿到投影 ${elapsed}ms（已采 $frameCount 帧）backgroundRestricted=${backgroundRestricted()}")
                mainHandler.post {
                    if (gen != sessionGen || ending) return@post
                    val early = elapsed <= 3000 && frameCount == 0
                    endSession("系统停止了屏幕共享", early)
                }
            }
            override fun onCapturedContentResize(w: Int, h: Int) {
                if (gen != sessionGen || stopped || ending || projectionStopped || w <= 0 || h <= 0) return
                runCatching {
                    synchronized(readerLock) {
                        if (gen != sessionGen || stopped || ending || projectionStopped) return
                        val old = reader
                        if (old != null && old.width == w && old.height == h) return
                        resizes++
                        L.i("采集", "会话#$sessionId 尺寸 ${w}x$h（原 ${old?.width}x${old?.height}，第 $resizes 次）")
                        val nr = newReader(w, h)
                        display?.resize(w, h, resources.displayMetrics.densityDpi)
                        display?.surface = nr.surface
                        if (old != null && old !== nr) runCatching { old.close() }
                    }
                }.onFailure { L.e("采集", "会话#$sessionId 处理尺寸变化失败 ${it.javaClass.simpleName}: ${it.message}", it) }
            }
            override fun onCapturedContentVisibilityChanged(v: Boolean) {
                if (gen != sessionGen || stopped || ending) return
                L.i("采集", "会话#$sessionId 目标可见=$v（已采 $frames 帧）")
                visible = v
                if (!v) analyzer.stop()
                OverlayService.instance?.let { s -> s.main.post { s.capturedVisible = v; s.refresh() } }
            }
        }
        projCallback = cb
        try {
            p.registerCallback(cb, io)
        } catch (e: Exception) {
            L.e("采集", "注册屏幕共享回调失败 ${e.javaClass.simpleName}: ${e.message}", e)
            endSession("注册屏幕共享回调失败", true)
            return START_NOT_STICKY
        }
        val regAt = SystemClock.uptimeMillis()
        L.i("采集", "registerCallback t=$regAt +${regAt - projAt}ms gen=$gen launchId=$launchIdForLog")
        L.startSession(sessionId)
        L.resetPeaks()
        val m = resources.displayMetrics
        val wm = getSystemService(android.view.WindowManager::class.java)
        val full = wm.maximumWindowMetrics.bounds
        val insets = wm.maximumWindowMetrics.windowInsets
        val sb = insets.getInsets(android.view.WindowInsets.Type.statusBars()).top
        val nb = insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
        L.i("采集", "会话#$sessionId 开始 屏幕=${full.width()}x${full.height()}@${m.densityDpi}dpi 状态栏=$sb 导航栏=$nb 方向=${resources.configuration.orientation}；${L.configSummary()}")
        if (gen != sessionGen || stopped || ending || projectionStopped) {
            L.i("采集", "会话#$sessionId 创建虚拟显示前发现屏幕共享已停止或会话已结束（距拿到投影 ${SystemClock.uptimeMillis() - projAt}ms），放弃创建")
            endSession("屏幕共享在创建画面前已被系统停止", true)
            return START_NOT_STICKY
        }
        try {
            val created = synchronized(readerLock) {
                if (gen != sessionGen || stopped || ending || projectionStopped) null
                else {
                    val nr = newReader(full.width(), full.height())
                    p.createVirtualDisplay("qingyi", full.width(), full.height(), m.densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, nr.surface, null, io)
                }
            }
            val vdAt = SystemClock.uptimeMillis()
            L.i("采集", "createVirtualDisplay t=$vdAt +${vdAt - projAt}ms null=${created == null} stopped=$projectionStopped")
            if (gen != sessionGen || stopped || ending || projectionStopped) {
                display = created
                L.i("采集", "会话#$sessionId 创建虚拟显示期间屏幕共享已停止，结束会话")
                endSession("屏幕共享在创建画面时已被系统停止", true)
                return START_NOT_STICKY
            }
            if (created == null) {
                L.i("采集", "会话#$sessionId 创建虚拟显示返回空（距拿到投影 ${vdAt - projAt}ms）")
                endSession("创建屏幕采集失败", true)
                return START_NOT_STICKY
            }
            display = created
        } catch (e: SecurityException) {
            L.e("采集", "会话#$sessionId 创建虚拟显示失败 SecurityException（距拿到投影 ${SystemClock.uptimeMillis() - projAt}ms，共享已停止=$projectionStopped）: ${e.message}", e)
            endSession("创建屏幕采集失败", true)
            return START_NOT_STICKY
        } catch (e: Exception) {
            L.e("采集", "会话#$sessionId 创建虚拟显示失败 ${e.javaClass.simpleName}（距拿到投影 ${SystemClock.uptimeMillis() - projAt}ms，共享已停止=$projectionStopped）: ${e.message}", e)
            endSession("创建屏幕采集失败", true)
            return START_NOT_STICKY
        }
        running = true
        recording = false
        OverlayService.instance?.show()
        notifyStateChanged()
        watch(3, gen)
        prevPingAt = startedAt
        mainHandler.post { mainPongAt = SystemClock.uptimeMillis() }
        io.postDelayed(heartbeat, 10_000)
        return START_NOT_STICKY
    }

    /** 2 秒仍无画面就重建采集缓冲，最多 3 次。 */
    private fun watch(left: Int, gen: Int) {
        io.postDelayed({
            if (gen != sessionGen || stopped || ending || projectionStopped) return@postDelayed
            if (frames == 0) {
                if (left > 0) {
                    runCatching {
                        synchronized(readerLock) {
                            if (gen != sessionGen || stopped || ending || projectionStopped) return@synchronized
                            val old = reader
                            if (visible && old != null) {
                                L.i("采集", "会话#$sessionId 2 秒无画面，重建缓冲 ${old.width}x${old.height}，剩余尝试 ${left - 1}")
                                val nr = newReader(old.width, old.height)
                                display?.surface = nr.surface
                                if (old !== nr) runCatching { old.close() }
                            } else if (!visible) {
                                L.i("采集", "会话#$sessionId 尚无首帧且目标不可见，等待切回前台（剩余尝试 $left）")
                            }
                        }
                    }.onFailure { L.e("采集", "会话#$sessionId 重建缓冲失败 ${it.javaClass.simpleName}: ${it.message}", it) }
                    watch(if (visible) left - 1 else left, gen)
                } else {
                    L.i("采集", "会话#$sessionId 连续重建缓冲后仍未收到首帧（可见=$visible 缓冲=${reader?.width}x${reader?.height}）")
                }
            }
        }, 2000)
    }

    private fun newReader(w: Int, h: Int): ImageReader {
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        var lastAt = 0L
        var readerFirst = true
        val grab = Runnable {
          synchronized(readerLock) {
            if (stopped || ending || projectionStopped || reader !== r) return@Runnable
            val img = try {
                r.acquireLatestImage()
            } catch (e: Exception) {
                L.e("采集", "会话#$sessionId 读取画面失败 ${e.javaClass.simpleName}: ${e.message}", e)
                return@Runnable
            }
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
                if (bmp == null || bmp.isRecycled || bmp.width != full || bmp.height != it.height) {
                    bmp?.let { old -> if (!old.isRecycled) old.recycle() }
                    allocs++
                    bmp = Bitmap.createBitmap(full, it.height, Bitmap.Config.ARGB_8888); buffers[slot] = bmp
                }
                bmp!!.copyPixelsFromBuffer(plane.buffer)
                Frames.written(bmp!!)
                if (OverlayService.instance?.sawItself(bmp!!, it.width) == true) {
                    val mark = OverlayService.instance?.markDesc() ?: ""
                    mainHandler.post {
                        OverlayService.instance?.hide()
                        android.widget.Toast.makeText(this, "录到了自己：请重新开始并选“单个应用”", android.widget.Toast.LENGTH_LONG).show()
                        L.i("采集", "会话#$sessionId 录到自己($mark 画面=${it.width}x${it.height})，停止"); stopSelf()
                    }
                    return@use
                }
                analyzer.onFrame(bmp!!, it.width, it.timestamp)
            }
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

    private fun releaseCaptureResources() {
        val vd = display
        display = null
        runCatching { vd?.surface = null }
        runCatching { vd?.release() }
        val rd = synchronized(readerLock) {
            val cur = reader
            reader = null
            cur
        }
        runCatching { rd?.close() }
        val cb = projCallback
        projCallback = null
        val pr = projection
        projection = null
        runCatching { pr?.stop() }
        if (cb != null && pr != null) runCatching { pr.unregisterCallback(cb) }
    }

    /**
     * 统一的安全收尾：按 VirtualDisplay -> ImageReader -> MediaProjection.stop -> unregisterCallback 释放。
     * 可重复调用。
     */
    private fun endSession(reason: String, tip: Boolean) {
        if (ending) return
        ending = true
        stopped = true
        val sid = sessionId
        L.i("采集", "会话#$sid 结束本次会话：$reason")
        releaseCaptureResources()
        running = false
        if (recording) runCatching { OverlayService.instance?.stopRecordNow() }
        recording = false
        runCatching { OverlayService.syncControls() }
        runCatching { sendBroadcast(Intent(ACTION_STATE_CHANGED).setPackage(packageName)) }
        if (tip) {
            val restricted = backgroundRestricted()
            val msg = if (restricted) {
                "屏幕共享被系统中断。系统正在限制轻译后台运行，请到应用信息中允许后台运行，然后重新点击开始测试"
            } else {
                "系统已停止屏幕共享，请重新点击开始测试"
            }
            showTip(msg)
        }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { stopSelf() }
    }

    override fun onDestroy() {
        stopped = true
        ending = true
        sessionGen++
        if (recording) { OverlayService.instance?.stopRecordNow() }
        running = false
        recording = false
        alive = null
        OverlayService.syncControls()
        sendBroadcast(Intent(ACTION_STATE_CHANGED).setPackage(packageName))
        val dur = if (startedAt > 0) "%.1f".format(java.util.Locale.US, (SystemClock.uptimeMillis() - startedAt) / 1000f) else "0.0"
        val sid = sessionId
        val fCnt = frames; val rCnt = resizes; val aCnt = allocs; val nCnt = nullAcquires; val dCnt = bufferDrops
        L.i("采集", "会话#$sessionId 结束 时长=${dur}s 总帧=$frames")
        releaseCaptureResources()
        OverlayService.instance?.hide()
        io.removeCallbacks(heartbeat)
        io.post {
            if (sid > 0) {
                L.i("会话汇总", "会话#$sid 时长=${dur}s 总帧=$fCnt(重设尺寸=$rCnt,缓冲分配=$aCnt,空读=$nCnt,满池丢帧=$dCnt)；${analyzer.summary()}；${L.peakSummary()}")
            }
            analyzer.close()
            Frames.clear()
            val toRecycle = buffers.filterNotNull()
            buffers.fill(null)
            if (toRecycle.isNotEmpty()) {
                mainHandler.postDelayed({ toRecycle.forEach { if (!it.isRecycled) it.recycle() } }, 250)
            }
            thread.quitSafely()
            L.flushAsync()
        }
    }
}
