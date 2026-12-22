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
    @Volatile private var recorder: Recorder? = null
    @Volatile private var lastFrame: Frame? = null
    private val recThread = HandlerThread("recorder").apply { start() }
    private val recHandler = Handler(recThread.looper)
    @Volatile var unstable = false
    private var skipStat = false
    @Volatile var shade = false
        private set
    private var lastH = 0
    private var drawn = 0L
    @Volatile private var markX = -1
    @Volatile private var markY = -1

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

    override fun onServiceConnected() { instance = this; L.i("无障碍", "已连接") }
    override fun onInterrupt() {}
    override fun onDestroy() { hide(); instance = null }
    private var lastRefresh = 0L
    override fun onAccessibilityEvent(e: AccessibilityEvent?) { val now = SystemClock.uptimeMillis(); if (now - lastRefresh > 200) { lastRefresh = now; refresh() } }

    private fun params(w: Int, h: Int, extra: Int) = WindowManager.LayoutParams(w, h,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or extra, PixelFormat.TRANSLUCENT).apply {
        fitInsetsTypes = 0
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    fun show(onClose: () -> Unit) {
        hide()
        autoDone = false
        capturedVisible = true
        val m = Mirror(this)
        wm.addView(m, params(-1, 1, WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE).apply { gravity = Gravity.TOP })
        mirror = m
        val c = Button(this).apply { text = "停止"; setOnClickListener { onClose() } }
        wm.addView(c, params(-2, -2, 0).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL })
        close = c
        val button = Button(this).apply { text = "录制"; setOnClickListener { toggleRecord() } }
        wm.addView(button, params(-2, -2, 0).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL; y = 180 })
        rec = button
        refresh()
    }

    private val tick = object : Runnable {
        override fun run() { if (recorder != null) { lastFrame?.let { recorder?.add(it) }; recHandler.postDelayed(this, 33) } }
    }
    private var autoDone = false
    private fun startRecord(f: Frame): Boolean {
        if (recorder != null) return true
        return try { recorder = Recorder(this, f.width, f.bitmap.height); rec?.text = "停录"; recHandler.post(tick); true }
        catch (e: Exception) { L.e("录屏启动", e); android.widget.Toast.makeText(this, "无法开始录制", 1).show(); false }
    }
    private fun toggleRecord() {
        if (recorder != null) { stopRecord(); return }
        val f = mirror?.frame ?: return
        startRecord(f)
    }
    private fun stopRecord() {
        val r = recorder ?: return
        recorder = null; rec?.text = "录制"
        recHandler.post { val msg = r.stop(); main.post { android.widget.Toast.makeText(this, msg, 1).show() } }
    }

    fun hide() {
        stopRecord()
        rec?.let { wm.removeView(it) }; rec = null
        mirror?.let { wm.removeView(it) }; close?.let { wm.removeView(it) }
        mirror = null; close = null; markX = -1; markY = -1
    }

    /** 只盖住应用区域：避开状态栏、导航栏和输入法；通知栏拉下时隐藏。 */
    fun refresh() {
        val m = mirror ?: return
        val metrics = wm.maximumWindowMetrics
        val screen = metrics.bounds
        val top = metrics.windowInsets.getInsets(WindowInsets.Type.statusBars()).top
        var bottom = screen.height() - metrics.windowInsets.getInsets(WindowInsets.Type.navigationBars()).bottom
        shade = false
        var best = 0
        var moving = false
        appLeft = 0; appTop = 0
        val oldShade = m.visibility
        val r = Rect()
        for (w in windows) {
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
        if (p.y != top || p.height != h) { p.y = top; p.height = h; wm.updateViewLayout(m, p) }
        m.apply()
        if (oldShade != m.visibility || p.height != lastH) { lastH = p.height; L.i("悬浮层", "显示=${m.visibility == View.VISIBLE} 高=${p.height} 通知栏=$shade 应用原点=$appLeft,$appTop") }
    }

    class Snap(val texts: List<Pair<Rect, String>>, val content: Rect?)
    private val reader = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** 读取可见控件文字和最大的滚动区；跳过密码框和输入框。坐标换算为画面坐标。 */
    fun snapshot(done: (Snap) -> Unit) {
        reader.execute {
            val texts = ArrayList<Pair<Rect, String>>()
            var content: Rect? = null
            var count = 0
            fun walk(n: android.view.accessibility.AccessibilityNodeInfo) {
                if (count++ > 600 || !n.isVisibleToUser || n.isPassword || n.isEditable) return
                val r = Rect(); n.getBoundsInScreen(r); r.offset(-appLeft, -appTop)
                (n.text ?: n.contentDescription)?.toString()?.takeIf { it.length in 3..1500 }?.let { texts.add(r to it) }
                if (n.isScrollable && r.height() > r.width() / 2 && r.width() * r.height() > (content?.let { it.width() * it.height() } ?: 0)) content = r
                for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it) }
            }
            try { rootInActiveWindow?.let { walk(it) } } catch (e: Exception) { L.e("无障碍取字", e) }
            done(Snap(texts, content))
        }
    }

    fun passwordFocused() = rootInActiveWindow?.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)?.isPassword == true

    fun submit(f: Frame) {
        mirror?.let { it.frame = f; it.apply() }
        // 内置录屏不依赖悬浮层是否可见/是否点中按钮：有译文才自动开录（autoRecord=秒数，测试用），每帧直写合成画面
        val secs = getSharedPreferences("s", 0).getInt("autoRecord", 0)
        if (secs > 0 && !autoDone && recorder == null && f.labels.count { it.hasText } >= 3) {
            if (startRecord(f)) { autoDone = true; L.i("录屏", "自动录制 ${secs} 秒，译文 ${f.labels.count { it.hasText }} 块")
                main.postDelayed({ stopRecord() }, secs * 1000L) }
        }
        lastFrame = f
    }

    inner class Mirror(c: Context) : View(c) {
        var frame: Frame? = null
        private val at = IntArray(2)
        fun apply() {
            val f = frame
            if (visibility != VISIBLE) skipStat = true
            visibility = if (f != null && !f.black && capturedVisible && !shade) VISIBLE else INVISIBLE
            invalidate()
        }
        override fun onDraw(c: Canvas) {
            val f = frame ?: return
            getLocationOnScreen(at)
            if (f.time != drawn) { drawn = f.time; if (skipStat) skipStat = false else L.draw((System.nanoTime() - f.time) / 1e6f) }
            c.save()
            c.translate((appLeft - at[0]).toFloat(), (appTop - at[1]).toFloat())
            for (l in f.labels) l.draw(c)
            c.restore()
            c.drawRect(40f, 80f, 64f, 104f, Paint().apply { color = Color.MAGENTA })
            c.drawRect(64f, 80f, 88f, 104f, Paint().apply { color = Color.GREEN })
            markX = at[0] + 40; markY = at[1] + 80
        }
    }
}
