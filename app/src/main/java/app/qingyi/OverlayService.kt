package app.qingyi

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.*
import android.os.*
import android.view.*
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button

class OverlayService : AccessibilityService() {
    companion object { @Volatile var instance: OverlayService? = null }
    val main = Handler(Looper.getMainLooper())
    var capturedVisible = true
    private var mirror: Mirror? = null
    private var close: Button? = null
    private var rec: Button? = null
    private var recorder: Recorder? = null
    private val recExec = java.util.concurrent.Executors.newSingleThreadExecutor()
    @Volatile private var recBusy = false
    @Volatile var unstable = false
    private var skipStat = false
    @Volatile var shade = false
        private set
    private var lastState = ""
    private var drawn = 0L
    @Volatile private var showAtMs = 0L
    @Volatile private var autoRecordDone = false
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
    private val wm by lazy { getSystemService(WindowManager::class.java) }

    override fun onServiceConnected() {
        instance = this; L.i("无障碍", "已连接 flags=${serviceInfo?.flags}")
        if (CaptureService.running) {
            L.i("无障碍", "重连时采集会话仍在运行，自动恢复悬浮层")
            main.post { show { CaptureService.instance?.stopSelf() } }
        }
    }
    override fun onInterrupt() { L.i("无障碍", "服务中断(onInterrupt)") }
    override fun onDestroy() { L.i("无障碍", "服务销毁(onDestroy)"); hide(); instance = null }
    override fun onAccessibilityEvent(e: AccessibilityEvent?) { refresh() }

    private fun params(w: Int, h: Int, extra: Int) = WindowManager.LayoutParams(w, h,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or extra, PixelFormat.TRANSLUCENT).apply {
        fitInsetsTypes = 0
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    fun show(onClose: () -> Unit) {
        showAtMs = android.os.SystemClock.uptimeMillis()
        hide()
        capturedVisible = true
        lastState = ""
        try {
            val m = Mirror(this)
            wm.addView(m, params(-1, 1, WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE).apply { gravity = Gravity.TOP })
            mirror = m
            val c = Button(this).apply { text = "停止"; setOnClickListener { L.i("操作", "点击悬浮停止按钮"); onClose() } }
            wm.addView(c, params(-2, -2, 0).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL })
            close = c
            val button = Button(this).apply { text = "录制"; setOnClickListener { toggleRecord() } }
            wm.addView(button, params(-2, -2, 0).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL; y = 180 })
            rec = button
            refresh()
            // Debug-only emulator auto-test: floating buttons are not reachable via uiautomator/screenshot,
            // so auto-start recording and auto-stop the session when pref autoRecord>0. Release builds unaffected.
            val debuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
            val autoSec = getSharedPreferences("s", MODE_PRIVATE).getInt("autoRecord", 0)
            if (debuggable && autoSec > 0) {
                L.i("录屏", "debug自动录制将在${getSharedPreferences("s", MODE_PRIVATE).getInt("recordDelaySec", 6)}秒后开始，${autoSec}秒后停录并停止会话")
                main.postDelayed({ stopRecord(); onClose() }, autoSec * 1000L)
            }
        } catch (e: Exception) {
            L.e("悬浮窗异常", "创建悬浮层失败", e)
        }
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
        runCatching { recExec.submit { }.get(3, java.util.concurrent.TimeUnit.SECONDS) }
        android.widget.Toast.makeText(this, r.stop(mirror?.frame?.seq ?: 0), 1).show()
    }

    fun hide() {
        stopRecord()
        rec?.let { runCatching { wm.removeView(it) }.onFailure { e -> L.e("悬浮窗异常", "移除录制按钮失败", e) } }; rec = null
        mirror?.let { runCatching { wm.removeView(it) }.onFailure { e -> L.e("悬浮窗异常", "移除画面层失败", e) } }
        close?.let { runCatching { wm.removeView(it) }.onFailure { e -> L.e("悬浮窗异常", "移除停止按钮失败", e) } }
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

    fun submit(f: Frame) { mirror?.let { it.frame = f; it.apply() }
        val debuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val delaySec = getSharedPreferences("s", MODE_PRIVATE).getInt("recordDelaySec", 0)
        if (debuggable && !autoRecordDone && recorder == null && getSharedPreferences("s", MODE_PRIVATE).getInt("autoRecord", 0) > 0 && android.os.SystemClock.uptimeMillis() - showAtMs >= delaySec * 1000L) {
            autoRecordDone = true
            L.i("录屏", "debug到达录制延迟，自动开始录制 帧#${f.seq}")
            toggleRecord()
        }
    }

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
            // debug 整屏采集会把镜像位图又录回去形成反馈锁死旧帧；只画译文标签
            val debuggable = (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
            if (!debuggable) c.drawBitmap(f.bitmap, src, src, null)
            for (l in f.labels) l.draw(c)
            if (f !== drawnFrame) {
                drawnFrame = f
                val keys = f.labels.filter { it.hasText && it.key.isNotEmpty() }.map { it.key }
                if (keys.isNotEmpty()) Translator.shown?.drawn(keys)
            }
            c.restore()
            // 录制移出 UI 主线程：忙时丢帧，不拖死 onDraw
            val r = recorder
            if (r != null && !recBusy) { recBusy = true; recExec.execute { try { r.add(f) } finally { recBusy = false } } }
            c.drawRect(40f, 80f, 64f, 104f, Paint().apply { color = Color.MAGENTA })
            c.drawRect(64f, 80f, 88f, 104f, Paint().apply { color = Color.GREEN })
            markX = at[0] + 40; markY = at[1] + 80
            L.drawCost((System.nanoTime() - tDraw) / 1e6f)
        }
    }
}
