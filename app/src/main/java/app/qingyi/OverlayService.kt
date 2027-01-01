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
    @Volatile private var hideWholeOverlay = false
    /** 被采集翻译的目标应用包名：仅在目标可见且前台窗口属于屏幕上最底层的大面积应用窗口时更新，避免被弹窗包名覆盖。 */
    private var capturedPkg: String? = null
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
    /** 窗口/应用切换代次：仅在非白名单的真实切页/切应用/拉下通知栏/切窗动画时递增，用于清场与作废跨窗口迟到 OCR。 */
    @Volatile var windowEpoch: Long = 0L
        private set
    /** 含白名单事件在内的拓扑序号（诊断用；白名单变化不推进 windowEpoch、不清场）。 */
    @Volatile var topologyEpoch: Long = 0L
        private set
    @Volatile internal var lastGenerationKind: GenerationPolicy.ChangeKind = GenerationPolicy.ChangeKind.NONE
        private set
    private var prevWindowState = GenerationPolicy.PrevWindowState()
    @Volatile var activePkgName: String? = null
        private set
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
    override fun onDestroy() { L.i("无障碍", "服务销毁(onDestroy)"); hide(); reader.shutdownNow(); instance = null; avoidRects = emptyList() }
    @Volatile private var lastContentWakeAt = 0L
    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        val t = e?.eventType ?: 0
        when (t) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if (e?.packageName?.toString() != packageName) {
                    Analyzer.signalWake("a11y_scroll")
                }
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (e?.packageName?.toString() != packageName) {
                    val now = SystemClock.uptimeMillis()
                    if (now - lastContentWakeAt >= 50L) {
                        lastContentWakeAt = now
                        Analyzer.signalWake("a11y_content")
                    }
                }
            }
            else -> {
                // 窗口状态/窗口列表变化：立即重算避让并唤醒识别，绝不拖拍
                refresh()
                Analyzer.signalWake("a11y_window")
            }
        }
    }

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
        val show = CaptureService.running && capturedVisible && !shade && !switching && !hideWholeOverlay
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

    private data class AvoidResult(val rects: List<Rect>, val hideWholeOverlay: Boolean)

    private fun winPkg(w: AccessibilityWindowInfo): String? = runCatching { w.root?.packageName?.toString() }.getOrNull()

    /**
     * 采集所有压在目标应用（如 Firefox）之上的真实弹窗与悬浮条（屏幕坐标）：
     * 顶部控制条 / 悬浮球 / 半屏确认弹窗（如 DSH Go · 等你查看）/ 系统与应用对话框 -> 精确抠空；
     * 拿走焦点且几乎覆盖全屏的外部弹窗 -> 整层隐藏译文。
     */
    private fun collectUpperOcclusions(
        wins: List<AccessibilityWindowInfo>,
        targetPkg: String?,
        screenW: Int,
        screenH: Int,
        statusBarH: Int,
        navBarH: Int
    ): AvoidResult {
        val ownPkg = packageName
        val ownBtnRects = ownButtonRects()
        val screenArea = screenW.toLong() * screenH.toLong()

        // 1) 找到目标应用窗口的基准层级（找不到时退化为最低的应用窗口层）
        val targetWin = wins.firstOrNull { w ->
            w.type == AccessibilityWindowInfo.TYPE_APPLICATION && targetPkg != null && winPkg(w) == targetPkg
        } ?: wins.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.minByOrNull { it.layer }
        val targetLayer = targetWin?.layer ?: 0
        val out = ArrayList<Rect>()
        val desc = ArrayList<String>()
        var hideAll = false

        for (w in wins) {
            if (w === targetWin) continue
            // 只关心层级在目标应用之上的窗口
            if (w.layer <= targetLayer) continue
            val r = Rect()
            w.getBoundsInScreen(r)
            if (r.isEmpty || r.width() < 24 || r.height() < 24) continue
            if (r.right <= 0 || r.bottom <= 0 || r.left >= screenW || r.top >= screenH) continue

            val pkg = winPkg(w)
            // 护栏 1：跳过轻译自身画布与停止/录制按钮容器
            if (pkg == ownPkg) continue
            if (ownBtnRects.any { isNearSameRect(it, r, 24) }) continue

            // 护栏 2：跳过纯状态栏 / 底部导航栏
            if (w.type == AccessibilityWindowInfo.TYPE_SYSTEM) {
                val isStatusBar = r.top <= 4 && r.bottom <= statusBarH + 24
                val isNavBar = r.bottom >= screenH - 4 && r.top >= screenH - navBarH - 24
                if (isStatusBar || isNavBar) continue
            }

            val isNearlyFull = r.width() >= screenW * 0.95f && r.height() >= screenH * 0.90f
            val hasFocus = w.isFocused || w.isActive
            // 护栏 3：无焦点且接近全屏的透明容器窗口，跳过以防误切整屏
            if (isNearlyFull && !hasFocus) continue
            // 有焦点且接近全屏的外部弹窗（全屏权限页/系统遮罩等），整层隐藏译文
            if (isNearlyFull && hasFocus && pkg != targetPkg) { hideAll = true; break }

            // 半屏弹窗、系统对话框、悬浮条、浮球：精确抠空；面积上限放宽到 80%，超过则整层隐藏
            val area = r.width().toLong() * r.height().toLong()
            if (screenArea > 0 && area * 100L / screenArea > 80L) { hideAll = true; break }

            out.add(r)
            val title = runCatching { w.title?.toString()?.replace('\n', ' ')?.take(20) }.getOrNull().orEmpty()
            desc.add("L${w.layer}[${r.left},${r.top}][${r.right},${r.bottom}]${if (title.isNotEmpty()) "(${title})" else ""}")
        }

        val sig = if (hideAll) "HIDE_ALL" else desc.joinToString(" | ")
        if (sig != lastAvoidSig) {
            lastAvoidSig = sig
            L.i("避让", if (hideAll) "大弹窗覆盖 -> 暂停译文层" else "避让区=${out.size}${if (out.isNotEmpty()) " ${sig}" else ""} 目标=${targetPkg ?: "?"}@L${targetLayer}")
        }
        return if (hideAll) AvoidResult(emptyList(), true) else AvoidResult(out, false)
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
        mirror?.let { it.clear(); runCatching { wm.removeView(it) }.onFailure { e -> L.e("悬浮窗异常", "移除画面层失败", e) } }
        close = null
        mirror = null; close = null; markX = -1; markY = -1; lastState = ""
        prevWindowState = GenerationPolicy.PrevWindowState()
        lastGenerationKind = GenerationPolicy.ChangeKind.NONE
    }

    private fun toGenWindowType(t: Int): GenerationPolicy.WindowType = when (t) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> GenerationPolicy.WindowType.APPLICATION
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> GenerationPolicy.WindowType.INPUT_METHOD
        AccessibilityWindowInfo.TYPE_SYSTEM -> GenerationPolicy.WindowType.SYSTEM
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> GenerationPolicy.WindowType.ACCESSIBILITY_OVERLAY
        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> GenerationPolicy.WindowType.SPLIT_SCREEN_DIVIDER
        AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY -> GenerationPolicy.WindowType.MAGNIFICATION_OVERLAY
        else -> GenerationPolicy.WindowType.OTHER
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
        val winDescs = ArrayList<GenerationPolicy.WindowDesc>(ws.size)
        for (w in ws) {
            w.getBoundsInScreen(r)
            winDescs.add(
                GenerationPolicy.WindowDesc(
                    type = toGenWindowType(w.type),
                    layer = w.layer,
                    box = LineBox(r.left, r.top, r.right, r.bottom),
                    pkg = winPkg(w),
                    title = runCatching { w.title?.toString() }.getOrNull(),
                    focused = w.isFocused,
                    active = w.isActive
                )
            )
            when (w.type) {
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> bottom = minOf(bottom, r.top)
                AccessibilityWindowInfo.TYPE_SYSTEM -> if (r.height() > screen.height() / 2 && r.width() >= (screen.width() * 0.70f).toInt()) shade = true
                AccessibilityWindowInfo.TYPE_APPLICATION -> if (r.width() * r.height() > screen.width() * screen.height() / 2 && (r.left < 0 || r.right > screen.width())) moving = true
                else if (r.width() * r.height() > best && r.width() * r.height() > screen.width() * screen.height() / 2) {
                    best = r.width() * r.height(); appLeft = r.left; appTop = r.top
                }
            }
        }
        val p = m.layoutParams as WindowManager.LayoutParams
        val h = maxOf(1, bottom - top)
        if (p.y != top || p.height != h) {
            p.y = top; p.height = h
            runCatching { wm.updateViewLayout(m, p) }.onFailure { L.e("悬浮窗异常", "更新悬浮层尺寸失败", it) }
        }
        val imeH = maxOf(0, navBottom - bottom)
        val pkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull() ?: "未知"
        val insets = wm.currentWindowMetrics.windowInsets
        val statusBarH = insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
        val navBarH = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom
        if (CaptureService.running && capturedVisible && !shade) {
            val base = ws.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.minByOrNull { it.layer }
            val activePkg = if (pkg == "未知") null else pkg
            if (base != null && activePkg != null && activePkg != packageName && winPkg(base) == activePkg) capturedPkg = activePkg
            val avoidRes = collectUpperOcclusions(ws, capturedPkg ?: activePkgName ?: activePkg, screen.width(), screen.height(), statusBarH, navBarH)
            avoidRects = avoidRes.rects
            hideWholeOverlay = avoidRes.hideWholeOverlay
        } else {
            avoidRects = emptyList()
            hideWholeOverlay = false
        }
        val transition = GenerationPolicy.classifyWindowTransition(
            windows = winDescs,
            rootActivePkg = pkg,
            ownPkg = packageName,
            screenW = screen.width(),
            screenH = screen.height(),
            imeHeight = imeH,
            avoidRects = avoidRects.map { LineBox(it.left, it.top, it.right, it.bottom) },
            prev = prevWindowState,
            statusBarH = statusBarH,
            navBarH = navBarH
        )
        shade = transition.isRealShade
        moving = transition.isWindowSwitching
        unstable = moving
        switching = moving
        prevWindowState = transition.nextState
        if (transition.effectiveActivePkg != null) {
            activePkgName = transition.effectiveActivePkg
        }
        lastGenerationKind = transition.kind
        if (transition.kind != GenerationPolicy.ChangeKind.NONE) {
            topologyEpoch++
            if (transition.shouldClear) {
                val beforeEpoch = windowEpoch
                windowEpoch++
                L.i("切页清场", "generation_change kind=${transition.kind.logTag} before=$beforeEpoch after=$windowEpoch pkg=${activePkgName ?: pkg}")
            } else {
                L.i("代次白名单", "generation_whitelist kind=${transition.kind.logTag} topo=$topologyEpoch epoch=$windowEpoch pkg=${activePkgName ?: pkg} ime=$imeH avoid=${avoidRects.size}")
            }
        }
        m.apply()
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
        m.invalidate()
        val cost = SystemClock.uptimeMillis() - t0
        if (cost > 20) L.i("主线程慢", "refresh 耗时 ${cost}ms 窗口数=${ws.size}")
    }

    internal class Snap(
        val texts: List<Pair<Rect, String>>,
        val content: Rect?,
        val pkg: String?,
        val nodes: Int,
        val truncated: Boolean,
        val overLong: Int,
        val ms: Long,
        val rootNull: Boolean,
        val nodeMetas: List<InheritancePolicy.A11yNodeMeta> = emptyList(),
        val activeLayer: Int = 0,
        val focusedWindowId: Int = -1,
        val hasPasswordNode: Boolean = false
    )
    private val reader = java.util.concurrent.Executors.newSingleThreadExecutor()

    private fun isButtonSemantic(n: android.view.accessibility.AccessibilityNodeInfo): Boolean {
        val cls = n.className?.toString() ?: ""
        return cls.contains("Button", ignoreCase = true) ||
            cls.contains("Switch", ignoreCase = true) ||
            cls.contains("CheckBox", ignoreCase = true) ||
            cls.contains("Radio", ignoreCase = true) ||
            cls.contains("Tab", ignoreCase = true) ||
            cls.contains("Chip", ignoreCase = true) ||
            n.isCheckable
    }

    /** 读取可见控件文字、可点击元信息、密码信号和最大的滚动区；跳过密码框和输入框。坐标换算为画面坐标。 */
    internal fun snapshot(done: (Snap) -> Unit) {
        val task = Runnable {
            val t0 = SystemClock.uptimeMillis()
            val texts = ArrayList<Pair<Rect, String>>()
            val metas = ArrayList<InheritancePolicy.A11yNodeMeta>()
            var content: Rect? = null
            var count = 0
            var overLong = 0
            var pkg: String? = null
            var rootNull = true
            var activeLayer = 0
            var focusedWinId = -1
            var hasPwd = false
            fun walk(n: android.view.accessibility.AccessibilityNodeInfo, ancestorClickable: Boolean) {
                if (count++ > 600 || !n.isVisibleToUser) return
                if (n.isPassword) { hasPwd = true; return }
                if (n.isEditable) return
                val r = Rect(); n.getBoundsInScreen(r); r.offset(-appLeft, -appTop)
                val clickable = ancestorClickable || n.isClickable
                val btnSem = isButtonSemantic(n)
                if (r.width() > 0 && r.height() > 0) {
                    metas.add(InheritancePolicy.A11yNodeMeta(LineBox(r.left, r.top, r.right, r.bottom), clickable, n.isFocusable, btnSem))
                }
                (n.text ?: n.contentDescription)?.toString()?.let { s ->
                    if (s.length > 1500) overLong++
                    else if (s.length >= 3) texts.add(r to s)
                }
                if (n.isScrollable && r.height() > r.width() / 2 && r.width() * r.height() > (content?.let { it.width() * it.height() } ?: 0)) content = r
                for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, clickable) }
            }
            try {
                val root = rootInActiveWindow
                if (root != null) {
                    rootNull = false
                    pkg = root.packageName?.toString()
                    focusedWinId = root.windowId
                    runCatching { root.window?.let { activeLayer = it.layer } }
                    walk(root, false)
                }
            } catch (e: Exception) { L.e("无障碍取字", e) }
            done(Snap(texts, content, pkg, count, count > 600, overLong, SystemClock.uptimeMillis() - t0, rootNull, metas, activeLayer, focusedWinId, hasPwd))
        }
        if (reader.isShutdown) {
            L.i("无障碍取字", "读取线程已关闭，忽略本次取字")
            done(Snap(emptyList(), null, null, 0, false, 0, 0, true))
            return
        }
        try {
            reader.execute(task)
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            L.i("无障碍取字", "读取线程已关闭，忽略本次取字")
            done(Snap(emptyList(), null, null, 0, false, 0, 0, true))
        }
    }

    fun passwordFocused() = runCatching { rootInActiveWindow?.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)?.isPassword == true }.getOrDefault(false)

    fun submit(f: Frame) { mirror?.let { it.frame = f; it.apply() } }

    inner class Mirror(c: Context) : View(c) {
        var frame: Frame? = null
        private var drawnFrame: Frame? = null
        private val at = IntArray(2)
        private val magentaPaint = Paint().apply { color = Color.MAGENTA }
        private val greenPaint = Paint().apply { color = Color.GREEN }
        fun clear() { frame = null; drawnFrame = null }
        fun apply() {
            val f = frame
            val wasVis = visibility == VISIBLE
            if (!wasVis) skipStat = true
            val nowVis = f != null && !f.black && capturedVisible && !shade && !hideWholeOverlay
            visibility = if (nowVis) VISIBLE else GONE
            if (wasVis != nowVis && f != null) {
                L.i("悬浮层", "画面层可见性 -> ${nowVis}（帧#${f.seq} 黑屏=${f.black} 目标可见=${capturedVisible} 通知栏=${shade} 大弹窗覆盖=${hideWholeOverlay}）")
            }
            invalidate()
        }
        override fun onDraw(c: Canvas) {
            val f = frame ?: return
            if (f.bitmap.isRecycled) return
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
            // 两遍绘制：先铺全屏遮罩再画中文，避免邻块遮罩裁切译文
            for (l in f.labels) l.drawMask(c)
            for (l in f.labels) l.drawText(c)
            c.restore()
            if (f !== drawnFrame) {
                drawnFrame = f
                val keys = f.labels.filter { it.hasText && it.key.isNotEmpty() }.map { it.key }
                if (keys.isNotEmpty()) Translator.shown?.drawn(keys)
            }
            c.restore()
            recorder?.add(f)
            c.drawRect(40f, 80f, 64f, 104f, magentaPaint)
            c.drawRect(64f, 80f, 88f, 104f, greenPaint)
            markX = at[0] + 40; markY = at[1] + 80
            L.drawCost((System.nanoTime() - tDraw) / 1e6f)
        }
    }
}
