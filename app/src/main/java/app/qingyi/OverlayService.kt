package app.qingyi

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.*
import android.os.*
import android.view.*
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.LinearLayout

class OverlayService : AccessibilityService() {
    companion object {
        @Volatile var instance: OverlayService? = null
        /** 第三方悬浮窗（屏幕坐标）避让区快照，供识别线程读取。 */
        @Volatile private var avoidRects: List<Rect> = emptyList()
        fun avoidRectsSnapshot(): List<Rect> = avoidRects
        /** 运行/录制状态变化后，由采集服务在主线程外调用，刷新悬浮控制按钮。 */
        fun syncControls() { instance?.let { s -> s.main.post { s.updateControlButtons() } } }
    }
    private var controls: LinearLayout? = null
    @Volatile private var switching = false
    private var lastAvoidSig = ""
    private var dragDownY = 0f
    private var dragStartTop = 0
    private var dragging = false
    val main = Handler(Looper.getMainLooper())
    var capturedVisible = true
    private var mirror: Mirror? = null
    private var close: Button? = null
    private var rec: Button? = null
    private var recorder: Recorder? = null
    @Volatile var unstable = false
    private var skipStat = false
    @Volatile var shade = false
        private set
    private var lastState = ""
    private var drawn = 0L
    @Volatile private var markX = -1
    @Volatile private var markY = -1

    fun markDesc() = "mark=$markX,$markY"

    fun sawItself(b: Bitmap, width: Int): Boolean {
        val x = markX; val y = markY
        if (x < 0 || y < 0 || x + 36 >= width || y + 12 >= b.height) return false
        val l = b.getPixel(x + 12, y + 12); val r = b.getPixel(x + 36, y + 12)
        return Color.red(l) > 200 && Color.green(l) < 60 && Color.blue(l) > 200 &&
            Color.red(r) < 60 && Color.green(r) > 200 && Color.blue(r) < 60
    }
    private var appLeft = 0
    private var appTop = 0
    val frameLeft get() = appLeft
    val frameTop get() = appTop
    private val wm by lazy { getSystemService(WindowManager::class.java) }

    override fun onServiceConnected() { instance = this; L.i("无障碍", "已连接 flags=${serviceInfo?.flags}") }
    override fun onInterrupt() { L.i("无障碍", "服务中断(onInterrupt)") }
    override fun onDestroy() { L.i("无障碍", "服务销毁(onDestroy)"); hide(); instance = null; avoidRects = emptyList() }
    override fun onAccessibilityEvent(e: AccessibilityEvent?) { refresh() }

    private fun params(w: Int, h: Int, extra: Int) = WindowManager.LayoutParams(w, h,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or extra, PixelFormat.TRANSLUCENT).apply {
        fitInsetsTypes = 0
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    fun show() {
        hide()
        capturedVisible = true
        lastState = ""
        try {
            val m = Mirror(this)
            wm.addView(m, params(-1, 1, WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE).apply { gravity = Gravity.TOP })
            mirror = m
            // 停止 / 录制 合并为一个竖排容器，默认放在左侧中下部，避开右侧 AndVM 侧边标签与 DSH 宠物；可上下拖动并记住位置
            val c = Button(this).apply { text = "停止"; setOnClickListener { L.i("操作", "点击悬浮停止按钮"); CaptureService.sendAction(this@OverlayService, CaptureService.ACTION_STOP, "悬浮窗") } }
            val button = Button(this).apply { text = "录制"; setOnClickListener { CaptureService.sendAction(this@OverlayService, CaptureService.ACTION_TOGGLE_RECORD, "悬浮窗") } }
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(c); addView(button)
                c.setOnTouchListener { _, ev -> onControlsTouch(ev) }
                button.setOnTouchListener { _, ev -> onControlsTouch(ev) }
                setOnTouchListener { _, ev -> onControlsTouch(ev) }
            }
            val screenH = wm.maximumWindowMetrics.bounds.height()
            val savedY = getSharedPreferences("s", MODE_PRIVATE).getInt("ctrlY", -1)
            wm.addView(box, params(-2, -2, 0).apply {
                gravity = Gravity.START or Gravity.TOP
                x = 0
                y = if (savedY >= 0) savedY else (screenH * 0.58f).toInt()
            })
            controls = box
            close = c
            rec = button
            refresh()
        } catch (e: Exception) {
            L.e("悬浮窗异常", "创建悬浮层失败", e)
        }
    }


    /** 容器空白处上下拖动；按钮自身的点击仍由按钮处理。 */
    private fun onControlsTouch(ev: MotionEvent): Boolean {
        val box = controls ?: return false
        val p = box.layoutParams as WindowManager.LayoutParams
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { dragDownY = ev.rawY; dragStartTop = p.y; dragging = false }
            MotionEvent.ACTION_MOVE -> {
                val dy = ev.rawY - dragDownY
                if (dragging || kotlin.math.abs(dy) > 24f) {
                    dragging = true
                    val screenH = wm.maximumWindowMetrics.bounds.height()
                    p.y = (dragStartTop + dy.toInt()).coerceIn(0, maxOf(0, screenH - box.height))
                    runCatching { wm.updateViewLayout(box, p) }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                dragging = false
                getSharedPreferences("s", MODE_PRIVATE).edit().putInt("ctrlY", p.y).apply()
                L.i("操作", "拖动悬浮控制按钮到 y=${p.y}")
            }
        }
        return dragging
    }

    /** 录制状态由 OverlayService 持有，供 CaptureService 统一调度。 */
    fun isRecording() = recorder != null
    fun currentFrame() = mirror?.frame
    fun toggleRecordNow() = toggleRecord()
    fun stopRecordNow() = stopRecord()

    /** 只在测试运行中、目标可见、通知栏未展开且窗口未切换时显示控制按钮。 */
    fun updateControlButtons() {
        val box = controls ?: return
        val show = CaptureService.running && capturedVisible && !shade && !switching
        val vis = if (show) View.VISIBLE else View.GONE
        if (box.visibility != vis) {
            box.visibility = vis
            L.i("悬浮层", "控制按钮可见性 -> ${show}（运行=${CaptureService.running} 目标可见=${capturedVisible} 通知栏=${shade} 切换中=${switching}）")
        }
        val label = if (recorder != null) "停录" else "录制"
        if (rec?.text?.toString() != label) rec?.text = label
    }

    private fun ownButtonRects(): List<Rect> {
        val box = controls ?: return emptyList()
        if (!box.isAttachedToWindow || box.visibility != View.VISIBLE) return emptyList()
        val at = IntArray(2); box.getLocationOnScreen(at)
        return listOf(Rect(at[0], at[1], at[0] + box.width, at[1] + box.height))
    }

    private fun isNearSameRect(a: Rect, b: Rect, tol: Int) =
        kotlin.math.abs(a.left - b.left) <= tol && kotlin.math.abs(a.top - b.top) <= tol &&
            kotlin.math.abs(a.right - b.right) <= tol && kotlin.math.abs(a.bottom - b.bottom) <= tol

    /** 收集压在目标应用上方的第三方无障碍悬浮窗，作为译文避让区（屏幕坐标）。 */
    private fun collectAvoidRects(ws: List<AccessibilityWindowInfo>, screenW: Int, screenH: Int): List<Rect> {
        val own = ownButtonRects()
        val out = ArrayList<Rect>()
        val screenArea = screenW.toLong() * screenH
        for (w in ws) {
            if (w.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
            val r = Rect(); w.getBoundsInScreen(r)
            if (r.width() < 24 || r.height() < 24) continue
            if (r.width() >= screenW * 0.95f && r.height() >= screenH * 0.85f) continue
            if (r.width().toLong() * r.height() > screenArea * 0.35) continue
            if (r.right <= 0 || r.bottom <= 0 || r.left >= screenW || r.top >= screenH) continue
            if (own.any { isNearSameRect(it, r, 24) }) continue
            out.add(r)
        }
        return out
    }

    private val tick = object : Runnable {
        override fun run() { if (recorder != null) { mirror?.invalidate(); main.postDelayed(this, 100) } }
    }
    private fun toggleRecord() {
        if (recorder != null) { stopRecord(); return }
        val f = mirror?.frame
        if (f == null) { L.i("录屏", "点击录制但当前尚无画面帧"); return }
        try { recorder = Recorder(this, f.width, f.bitmap.height, f.seq); rec?.text = "停录"; main.post(tick) }
        catch (e: Exception) { L.e("录屏启动", e); android.widget.Toast.makeText(this, "无法开始录制", 1).show() }
    }
    private fun stopRecord() {
        val r = recorder ?: return
        recorder = null; rec?.text = "录制"
        android.widget.Toast.makeText(this, r.stop(mirror?.frame?.seq ?: 0), 1).show()
    }

    fun hide() {
        stopRecord()
        controls?.let { runCatching { wm.removeView(it) }.onFailure { e -> L.e("悬浮窗异常", "移除控制按钮容器失败", e) } }
        controls = null
        avoidRects = emptyList(); lastAvoidSig = ""
        rec = null
        mirror?.let { runCatching { wm.removeView(it) }.onFailure { e -> L.e("悬浮窗异常", "移除画面层失败", e) } }
        close = null
        mirror = null; close = null; markX = -1; markY = -1; lastState = ""
    }

    private fun winType(t: Int) = when (t) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> "应用"
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "输入法"
        AccessibilityWindowInfo.TYPE_SYSTEM -> "系统"
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "无障碍"
        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "分屏条"
        AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY -> "放大镜"
        else -> "类型$t"
    }

    /** 只盖住应用区域：避开状态栏、导航栏和输入法；通知栏拉下时隐藏。 */
    fun refresh() {
        val m = mirror ?: return
        val t0 = SystemClock.uptimeMillis()
        val metrics = wm.maximumWindowMetrics
        val screen = metrics.bounds
        val top = metrics.windowInsets.getInsets(WindowInsets.Type.statusBars()).top
        val navBottom = screen.height() - metrics.windowInsets.getInsets(WindowInsets.Type.navigationBars()).bottom
        var bottom = navBottom
        shade = false
        var best = 0
        var moving = false
        appLeft = 0; appTop = 0
        val r = Rect()
        val ws = runCatching { windows }.getOrDefault(emptyList())
        for (w in ws) {
            w.getBoundsInScreen(r)
            when (w.type) {
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> bottom = minOf(bottom, r.top)
                AccessibilityWindowInfo.TYPE_SYSTEM -> if (r.height() > screen.height() / 2) shade = true
                AccessibilityWindowInfo.TYPE_APPLICATION -> if (r.width() * r.height() > screen.width() * screen.height() / 2 && (r.left < 0 || r.right > screen.width())) moving = true
                else if (r.width() * r.height() > best && r.width() * r.height() > screen.width() * screen.height() / 2) {
                    best = r.width() * r.height(); appLeft = r.left; appTop = r.top
                }
            }
        }
        unstable = moving
        switching = moving
        val p = m.layoutParams as WindowManager.LayoutParams
        val h = maxOf(1, bottom - top)
        if (p.y != top || p.height != h) {
            p.y = top; p.height = h
            runCatching { wm.updateViewLayout(m, p) }.onFailure { L.e("悬浮窗异常", "更新悬浮层尺寸失败", it) }
        }
        m.apply()
        val imeH = maxOf(0, navBottom - bottom)
        val pkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull() ?: "未知"
        val key = "${m.visibility == View.VISIBLE}|${p.height}|$top|$imeH|$shade|$unstable|$capturedVisible|${m.frame?.black == true}|$appLeft,$appTop|$pkg"
        if (key != lastState) {
            lastState = key
            L.i("悬浮层", "显示=${m.visibility == View.VISIBLE} 高=${p.height} 顶=$top 输入法=$imeH 通知栏=$shade 切换中=$unstable 目标可见=$capturedVisible 黑屏=${m.frame?.black == true} 应用原点=$appLeft,$appTop 前台=$pkg 窗口数=${ws.size}")
            if (shade || unstable || appLeft != 0 || appTop != 0) {
                val detail = ws.joinToString(" | ") { w ->
                    val b = Rect().also { w.getBoundsInScreen(it) }
                    val flags = (if (w.isFocused) "*" else "") + (if (w.isActive) "+" else "")
                    val title = w.title?.toString()?.replace('\n', ' ')?.take(20)?.let { "($it)" } ?: ""
                    "${winType(w.type)}#L${w.layer}$flags${b.toShortString()}$title"
                }
                L.i("窗口明细", detail)
            }
        }
        updateControlButtons()
        if (CaptureService.running && capturedVisible && !shade) {
            avoidRects = collectAvoidRects(ws, screen.width(), screen.height())
        } else avoidRects = emptyList()
        val avoidSig = avoidRects.joinToString("|") { it.toShortString() }
        if (avoidSig != lastAvoidSig) {
            lastAvoidSig = avoidSig
            L.i("避让", "避让区=${avoidRects.size}${if (avoidRects.isNotEmpty()) " " + avoidSig else ""} 应用原点=${appLeft},${appTop}")
        }
        m.invalidate()
        val cost = SystemClock.uptimeMillis() - t0
        if (cost > 20) L.i("主线程慢", "refresh 耗时 ${cost}ms 窗口数=${ws.size}")
    }

    class Snap(
        val texts: List<Pair<Rect, String>>,
        val content: Rect?,
        val pkg: String?,
        val nodes: Int,
        val truncated: Boolean,
        val overLong: Int,
        val ms: Long,
        val rootNull: Boolean
    )
    private val reader = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** 读取可见控件文字和最大的滚动区；跳过密码框和输入框。坐标换算为画面坐标。 */
    fun snapshot(done: (Snap) -> Unit) {
        reader.execute {
            val t0 = SystemClock.uptimeMillis()
            val texts = ArrayList<Pair<Rect, String>>()
            var content: Rect? = null
            var count = 0
            var overLong = 0
            var pkg: String? = null
            var rootNull = true
            fun walk(n: android.view.accessibility.AccessibilityNodeInfo) {
                if (count++ > 600 || !n.isVisibleToUser || n.isPassword || n.isEditable) return
                val r = Rect(); n.getBoundsInScreen(r); r.offset(-appLeft, -appTop)
                (n.text ?: n.contentDescription)?.toString()?.let { s ->
                    if (s.length > 1500) overLong++
                    else if (s.length >= 3) texts.add(r to s)
                }
                if (n.isScrollable && r.height() > r.width() / 2 && r.width() * r.height() > (content?.let { it.width() * it.height() } ?: 0)) content = r
                for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it) }
            }
            try {
                val root = rootInActiveWindow
                if (root != null) { rootNull = false; pkg = root.packageName?.toString(); walk(root) }
            } catch (e: Exception) { L.e("无障碍取字", e) }
            done(Snap(texts, content, pkg, count, count > 600, overLong, SystemClock.uptimeMillis() - t0, rootNull))
        }
    }

    fun passwordFocused() = runCatching { rootInActiveWindow?.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)?.isPassword == true }.getOrDefault(false)

    fun submit(f: Frame) { mirror?.let { it.frame = f; it.apply() } }

    inner class Mirror(c: Context) : View(c) {
        var frame: Frame? = null
        private var drawnFrame: Frame? = null
        private val at = IntArray(2)
        fun apply() {
            val f = frame
            val wasVis = visibility == VISIBLE
            if (!wasVis) skipStat = true
            val nowVis = f != null && !f.black && capturedVisible && !shade
            visibility = if (nowVis) VISIBLE else INVISIBLE
            if (wasVis != nowVis && f != null) {
                L.i("悬浮层", "画面层可见性 -> $nowVis（帧#${f.seq} 黑屏=${f.black} 目标可见=$capturedVisible 通知栏=$shade）")
            }
            invalidate()
        }
        override fun onDraw(c: Canvas) {
            val f = frame ?: return
            val tDraw = System.nanoTime()
            getLocationOnScreen(at)
            if (f.time != drawn) { drawn = f.time; if (skipStat) skipStat = false else L.draw((tDraw - f.time) / 1e6f) }
            c.save()
            c.translate((appLeft - at[0]).toFloat(), (appTop - at[1]).toFloat())
            val src = Rect(0, 0, f.width, f.bitmap.height)
            // 第三方悬浮窗区域整块裁掉（画面与译文都不画），露出其下方真实的悬浮窗，避免盖住或截断文字
            val avoids = OverlayService.avoidRectsSnapshot()
            c.save()
            for (a in avoids) c.clipOutRect((a.left - appLeft).toFloat(), (a.top - appTop).toFloat(), (a.right - appLeft).toFloat(), (a.bottom - appTop).toFloat())
            c.drawBitmap(f.bitmap, src, src, null)
            for (l in f.labels) l.draw(c)
            c.restore()
            if (f !== drawnFrame) {
                drawnFrame = f
                val keys = f.labels.filter { it.hasText && it.key.isNotEmpty() }.map { it.key }
                if (keys.isNotEmpty()) Translator.shown?.drawn(keys)
            }
            c.restore()
            recorder?.add(f)
            c.drawRect(40f, 80f, 64f, 104f, Paint().apply { color = Color.MAGENTA })
            c.drawRect(64f, 80f, 88f, 104f, Paint().apply { color = Color.GREEN })
            markX = at[0] + 40; markY = at[1] + 80
            L.drawCost((System.nanoTime() - tDraw) / 1e6f)
        }
    }
}
