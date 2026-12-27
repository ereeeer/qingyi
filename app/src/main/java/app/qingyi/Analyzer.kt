package app.qingyi

import android.content.Context
import android.graphics.*
import android.os.Handler
import android.os.SystemClock
import android.text.*
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.math.abs
import java.util.Locale
import java.util.concurrent.Executor

private val clipped = java.util.Collections.synchronizedSet(HashSet<Int>())
private val overflowCount = java.util.concurrent.atomic.AtomicInteger()
class Label(
    private val box: Rect,
    private val zh: String?,
    private val look: Style,
    private val size: Float,
    private val maxRight: Int,
    internal val key: String = ""
) {
    val hasText get() = zh != null

    fun draw(c: Canvas) {
        val text = zh ?: return
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = look.ink; isFakeBoldText = look.bold; textSize = size }
        // 放不下时：先向右借空白，再收行距，最后才缩字（不低于 80%）
        val width = maxOf(box.width(), minOf(maxRight - box.left, paint.measureText(text).toInt() + 2))
        fun build(spacing: Float) = StaticLayout.Builder.obtain(text, 0, text.length, paint, maxOf(1, width))
            .setIncludePad(false).setLineSpacing(0f, spacing).build()
        var layout = build(1.1f)
        if (layout.height > box.height() + 6) layout = build(1.0f)
        while (layout.height > box.height() + 6 && paint.textSize > size * 0.8f) { paint.textSize -= 1f; layout = build(1.0f) }
        if (key.isNotEmpty() && layout.height > box.height() + 12) {
            if (clipped.size > 2000) clipped.clear()
            if (clipped.add(java.util.Objects.hash(key, box.width(), box.height()))) {
                overflowCount.incrementAndGet()
                val s0 = "%.1f".format(java.util.Locale.US, size)
                val s1 = "%.1f".format(java.util.Locale.US, paint.textSize)
                L.i("排版", "译文高度溢出 原框=${box.width()}x${box.height()}(右借=${width - box.width()}) 译高=${layout.height}(${layout.lineCount}行) 字号=$s0->$s1 ${L.preview(text, 40)}")
            }
        }
        // 遮罩略外扩盖住残笔；左侧只扩 2px，避免压到图标
        c.drawRect(box.left - 2f, box.top - 5f, maxOf(box.right, box.left + width) + 4f,
            maxOf(box.bottom, box.top + layout.height) + 5f, Paint().apply { color = look.paper })
        val top = box.top + maxOf(0, (box.height() - layout.height) / 2)
        c.save(); c.translate(box.left.toFloat(), top.toFloat()); layout.draw(c); c.restore()
    }
}
class Frame(val bitmap: Bitmap, val width: Int, val time: Long, val seq: Int, val labels: List<Label>, val black: Boolean)

/** 所有状态只在采集线程读写。每一帧都在当前画面里重新定位文字块。 */
class Analyzer(private val app: Context, private val io: Handler, private val emit: (Frame) -> Unit) {
    private class Item(val key: String, val text: String, val box: Rect, val sig: IntArray, val style: Style, val line: Float, val room: Int) { var error = 0f; var miss = 0; var suspectDrift = false }
    private val ocr = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val translator = Translator(app) { io.post { publish(); schedule() } }
    init { Translator.shown = translator }
    private var items = listOf<Item>()
    private var sums = IntArray(0); private var cols = 0
    private var profile = IntArray(0); private var shift = 0
    private var last: Bitmap? = null
    private var width = 0
    private var time = 0L
    private var seq = 0
    private var scanSeq = 0
    private var generation = 0
    private var busy = false
    private var unconfirmed = setOf<String>()
    private var closed = false
    private var wasBlack: Boolean? = null
    private var wasPwd = false
    private var lastErrorShown: String? = null
    private var frames = 0; private var lostTrack = 0; private var lostOverlap = 0; private var holdCount = 0
    private var prepNs = 0L; private var trackNs = 0L; private var maxShift = 0; private var since = 0L
    private var skipShade = 0; private var skipUnstable = 0; private var skipBusy = 0; private var skipPwd = 0
    private var ocrDone = 0; private var ocrSumMs = 0L; private var ocrMaxMs = 0L
    private var totalFixed = 0; private var totalMiss = 0
    // 跟踪诊断：失跟块与重叠误删块的匹配误差分布、异常位移
    private val lostErrors = ArrayList<Float>()
    private val overlapErrors = ArrayList<Float>()
    private var abnormalShift = 0
    private val shiftSamples = ArrayList<String>(3)
    private var prevShift = 0
    // 滑动停稳到首次扫描
    private var scrolling = false
    private var settleAt = 0L
    private var settlePending = false
    private var filterSampleAt = 0L
    private var styleLoggedAt = 0L
    private var bigSig = ""
    private var bigLoggedAt = 0L
    private var driftLoggedAt = 0L
    private var tierFrozenLoggedAt = 0L

    init { overflowCount.set(0); clipped.clear() }

    fun statusBrief() = "现有=${items.size}块 已译=${items.count { translator.cache.containsKey(it.key) }} 识别忙=$busy 已扫=$scanSeq"

    fun summary(): String {
        val avgOcr = if (ocrDone > 0) ocrSumMs / ocrDone else 0L
        return "扫描=${scanSeq}次(成$ocrDone) OCR均耗时=${avgOcr}ms/最大=${ocrMaxMs}ms 无障碍累计纠正=${totalFixed}处(未命中=$totalMiss) 排版溢出=${overflowCount.get()}处；${translator.summary()}"
    }

    fun stop() {
        // 已提交的快照和 OCR 仍会回调，等它们释放截图后才能扫描新帧。
        generation++
        last = null
        unconfirmed = emptySet()
        io.removeCallbacks(later)
        translator.clear()
    }
    fun close() { if (closed) return; closed = true; stop(); translator.close(); ocr.close(); items = emptyList() }

    fun onFrame(b: Bitmap, w: Int, t: Long) {
        if (closed) return
        last = b; width = w; time = t; seq++
        val tPrep = System.nanoTime()
        prepare(b)
        estimateShift(b.height)
        val tTrack = System.nanoTime()
        prepNs += tTrack - tPrep
        maxShift = maxOf(maxShift, abs(shift))
        val before = items.size
        val tracked = items.filter { n ->
            if (track(b, n)) { n.miss = 0; true }
            else if (n.miss < 2 && nearlySame(n)) { n.miss++; holdCount++; true }
            else { if (lostErrors.size < 400) lostErrors.add(n.error); false }
        }
        val kept = ArrayList<Item>()
        tracked.sortedBy { it.error }.forEach { n ->
            if (kept.none { overlap(it.box, n.box) }) kept.add(n)
            else if (overlapErrors.size < 400) overlapErrors.add(n.error)
        }
        if (abs(shift) >= 300) {
            // 单帧大位移：幸存旧块可能已漂移到别的行，标记为疑似漂移，停稳扫描时按原文内容复核
            var marked = 0
            for (n in kept) if (!n.suspectDrift) { n.suspectDrift = true; marked++ }
            if (marked > 0 && System.currentTimeMillis() - driftLoggedAt > 2000) {
                driftLoggedAt = System.currentTimeMillis()
                L.i("跟踪", "单帧大位移 ${shift}px(帧seq=${seq})，标记疑似漂移旧块 ${marked} 个")
            }
        }
        if (abs(shift) >= 400 || abs(shift - prevShift) >= 300) {
            abnormalShift++
            if (shiftSamples.size < 3) shiftSamples.add("seq=$seq 位移${prevShift}->${shift}px")
        }
        prevShift = shift
        // 滑动中 -> 停稳
        if (abs(shift) >= 4) { scrolling = true; settlePending = false }
        else if (scrolling) { scrolling = false; settleAt = SystemClock.uptimeMillis(); settlePending = true }
        items = kept
        frames++
        lostTrack += before - tracked.size
        lostOverlap += tracked.size - kept.size
        trackNs += System.nanoTime() - tTrack
        if (t - since > 2_000_000_000L) {
            val prepMs = "%.1f".format(java.util.Locale.US, prepNs / frames / 1e6)
            val trkMs = "%.1f".format(java.util.Locale.US, trackNs / frames / 1e6)
            val doneCnt = items.count { translator.cache.containsKey(it.key) }
            L.i("帧", "帧数 $frames(seq=$seq)，预处理均值 ${prepMs}ms，跟踪均值 ${trkMs}ms，最大位移 ${maxShift}px，原位保留 $holdCount 次，丢失 ${lostTrack + lostOverlap} 块(失跟 $lostTrack/重叠 $lostOverlap)，现有 ${items.size} 块，已译 $doneCnt，缓存 ${translator.cache.size}")
            L.perf(L.drawStats(), "，渲染覆盖丢帧 ${Frames.takeOverwritten()} 次")
            if (skipShade + skipUnstable + skipPwd > 0) {
                L.i("识别跳过", "周期内跳过扫描：通知栏=$skipShade 窗口切换=$skipUnstable 密码框=$skipPwd 繁忙=$skipBusy")
            }
            if (lostErrors.isNotEmpty() || overlapErrors.isNotEmpty() || abnormalShift > 0) {
                L.i("跟踪", "周期内失跟误差 ${errDist(lostErrors)}；重叠删除误差 ${errDist(overlapErrors)}；异常位移 $abnormalShift 次${if (shiftSamples.isNotEmpty()) " 样本=${shiftSamples.joinToString("; ")}" else ""}")
            }
            lostErrors.clear(); overlapErrors.clear(); abnormalShift = 0; shiftSamples.clear()
            frames = 0; lostTrack = 0; lostOverlap = 0; holdCount = 0; prepNs = 0; trackNs = 0; maxShift = 0; since = t
            skipShade = 0; skipUnstable = 0; skipBusy = 0; skipPwd = 0
        }
        publish(); schedule()
    }

    private val later = Runnable { lastScan = System.currentTimeMillis(); scan() }
    private var lastScan = 0L
    private fun schedule() {
        if (last == null) return
        io.removeCallbacks(later)
        io.postDelayed(later, if (System.currentTimeMillis() - lastScan > 1500) 0L else 250L)
    }

    private fun publish() {
        val b = last ?: return
        var black = true
        for (y in 0 until b.height step 97) for (x in 0 until width step 89)
            if (b.getPixel(x, y) and 0xF0F0F0 != 0) black = false
        if (black != wasBlack) {
            if (black) L.i("画面", "检测到全黑帧(seq=$seq)，可能为防截屏/DRM或切换黑场，暂停译文显示")
            else if (wasBlack == true) L.i("画面", "全黑帧恢复正常(seq=$seq)")
            wasBlack = black
        }
        val sizes = tiers(items.map { it.line })
        val scale = app.getSharedPreferences("s", 0).getInt("scale", 100) / 100f
        val labels = items.map {
            // 同一行右侧有别的文字块时不越过它
            val next = items.filter { o -> o !== it && o.box.left >= it.box.right && o.box.top < it.box.bottom && o.box.bottom > it.box.top }.minOfOrNull { o -> o.box.left - 8 }
            Label(Rect(it.box), translator.cache[it.key], it.style, sizes(it.line) * scale, minOf(it.box.right + it.room, next ?: width), it.key)
        }.toMutableList()
        val err = translator.error
        if (err != lastErrorShown) {
            lastErrorShown = err
            L.i("画面提示", if (err != null) "显示错误横幅：$err" else "错误横幅已清除")
        }
        err?.let { labels.add(Label(Rect(24, 420, width - 24, 640), it, Style(Color.WHITE, Color.RED, false), 40f, width - 24)) }
        emit(Frame(b, width, time, seq, labels, black))
    }

    private fun bigramSim(x: String, y: String): Double {
        if (x.length < 2 || y.length < 2) return 0.0
        val g = x.windowed(2).toSet(); val h = y.windowed(2).toSet()
        return if (g.isEmpty() && h.isEmpty()) 0.0 else g.intersect(h).size * 2.0 / (g.size + h.size)
    }

    private fun scan() {
        val b = last ?: return
        val service = OverlayService.instance ?: return
        // 通知栏展开或窗口还在切换动画中：暂不识别
        if (!closed && (service.shade || service.unstable)) {
            if (service.shade) skipShade++
            if (service.unstable) skipUnstable++
            service.main.post { service.refresh() }; io.postDelayed(later, 300); return
        }
        if (closed) return
        if (busy) { skipBusy++; return }
        val pwd = OverlayService.instance?.passwordFocused() == true
        if (pwd != wasPwd) {
            wasPwd = pwd
            L.i("安全", if (pwd) "检测到密码框获焦，暂停文字识别" else "密码框失焦，恢复文字识别")
        }
        if (pwd) { skipPwd++; return }
        if (settlePending) {
            settlePending = false
            L.i("停稳", "滑动停稳到首次真正开始扫描 间隔 ${SystemClock.uptimeMillis() - settleAt}ms（帧seq=$seq）")
        }
        val id = ++scanSeq
        val shot = try {
            checkNotNull(b.copy(Bitmap.Config.ARGB_8888, false)) { "截图复制失败" }
        } catch (e: RuntimeException) {
            L.e("识别失败", "扫描#$id", e)
            return
        }
        busy = true
        val startedIn = generation
        val at = seq
        val shotSums = sums.copyOf()
        val began = System.currentTimeMillis()

        fun finish() {
            busy = false
            shot.recycle()
            if (at != seq) schedule()
        }

        // 采集线程已退出时无法再派发回调，直接释放该阶段持有的截图。
        val callback = Executor { if (!io.post(it)) shot.recycle() }
        fun recognize(snap: OverlayService.Snap) {
            if (startedIn != generation) return finish()
            val ocrBegan = System.currentTimeMillis()
            val task = try {
                ocr.process(InputImage.fromBitmap(shot, 0))
            } catch (e: RuntimeException) {
                L.e("识别失败", "扫描#$id", e)
                return finish()
            }

            fun applyResult(result: Text) {
                val now = last ?: return
                var fixed = 0
                val ocrMs = System.currentTimeMillis() - ocrBegan
                val totalMs = System.currentTimeMillis() - began
                val lag = seq - at
                ocrDone++; ocrSumMs += ocrMs; ocrMaxMs = maxOf(ocrMaxMs, ocrMs)
                if (shot.width != now.width || shot.height != now.height) {
                    L.i("识别", "#$id 尺寸变化丢弃结果 shot=${shot.width}x${shot.height} now=${now.width}x${now.height} 耗时=${totalMs}ms")
                    return
                }
                val area = snap.content
                val avoidRects = OverlayService.avoidRectsSnapshot().map { Rect(it).apply { offset(-service.frameLeft, -service.frameTop) } }
                var rawLines = 0; var dropGarbled = 0; var dropEdge = 0; var dropArea = 0; var dropTiny = 0; var dropOccluded = 0
                var trimLead = 0; var lowContrast = 0
                val filterSamples = ArrayList<String>(3)
                fun filterSample(reason: String, b: Rect, t: String) { if (filterSamples.size < 3) filterSamples.add("$reason${b.toShortString()} ${L.preview(t, 30)}") }
                val garbledSamples = ArrayList<String>(2)
                class L1(val text: String, val box: Rect, val style: Style)
                val rows = result.textBlocks.flatMap { it.lines }.mapNotNull { l ->
                    rawLines++
                    val b = l.boundingBox ?: run { dropTiny++; return@mapNotNull null }
                    if (garbled(l.text)) {
                        dropGarbled++
                        if (garbledSamples.size < 2) garbledSamples.add(L.preview(l.text, 50))
                        return@mapNotNull null
                    }
                    if (avoidRects.isNotEmpty() && isOccludedByOverlay(b, avoidRects)) { dropOccluded++; filterSample("遮挡", b, l.text); return@mapNotNull null }
                    if (b.top <= 3 || b.bottom >= shot.height - 3) { dropEdge++; filterSample("贴边", b, l.text); return@mapNotNull null }
                    if (area != null && area.contains(b.centerX(), b.centerY()) && (b.top <= area.top + 6 || b.bottom >= area.bottom - 6)) { dropArea++; filterSample("滚边", b, l.text); return@mapNotNull null }
                    val r = Rect(b)
                    if (!r.intersect(0, 0, width, shot.height) || r.height() < 8) { dropTiny++; return@mapNotNull null }
                    var t = l.text
                    val e = l.elements
                    val a0 = e.getOrNull(0)?.boundingBox; val a1 = e.getOrNull(1)?.boundingBox
                    if (a0 != null && a1 != null && e[0].text.length <= 2 && a1.left - a0.right > a0.height() * 0.6f) {
                        r.left = a1.left; t = t.removePrefix(e[0].text).trim(); trimLead++
                    }
                    val st = Style.sample(shot, r)
                    if (st.lowContrast) lowContrast++
                    L1(t, r, st)
                }.sortedWith(compareBy({ it.box.top }, { it.box.left }))
                // 只有字号、颜色、粗细一致且左对齐的紧邻行才合并
                var splitGap = 0; var splitSize = 0; var splitStyle = 0; var splitIndent = 0
                val splitSamples = ArrayList<String>(2)
                val groups = ArrayList<MutableList<L1>>()
                for (row in rows) {
                    val g = groups.lastOrNull { g ->
                        val p = g.last(); val h = p.box.height().toFloat()
                        abs(row.box.height() - h) < h * 0.22f && row.style.same(p.style) &&
                            abs(row.box.left - p.box.left) < h && row.box.top - p.box.bottom in (-h * 0.3f).toInt()..(h * 0.7f).toInt()
                    }
                    if (g != null) g.add(row) else {
                        if (groups.isNotEmpty()) {
                            val p = groups.last().last(); val h = p.box.height().toFloat()
                            val gap = row.box.top - p.box.bottom
                            if (gap < (h * 2.2f).toInt()) when {
                                gap !in (-h * 0.3f).toInt()..(h * 0.7f).toInt() -> splitGap++
                                abs(row.box.height() - h) >= h * 0.22f -> {
                                    splitSize++
                                    if (splitSamples.size < 2) splitSamples.add("字号(${p.box.height()}->${row.box.height()})")
                                }
                                !row.style.same(p.style) -> {
                                    splitStyle++
                                    if (splitSamples.size < 2) splitSamples.add("样式(${row.style.diffDesc(p.style)})")
                                }
                                abs(row.box.left - p.box.left) >= h -> {
                                    splitIndent++
                                    if (splitSamples.size < 2) splitSamples.add("缩进(Δx=${row.box.left - p.box.left},行高=${h.toInt()})")
                                }
                            }
                        }
                        groups.add(mutableListOf(row))
                    }
                }
                fun exact(box: Rect, t: String) = snap.texts.firstOrNull { (b, s) ->
                    b.contains(box.centerX(), box.centerY()) && close(s, t) }?.second
                var missNoBox = 0; var missLen = 0; var missSim = 0; var dropNoAlpha = 0
                val missSamples = ArrayList<String>(2)
                fun recordMiss(box: Rect, t: String) {
                    val inside = snap.texts.filter { (b, _) -> b.contains(box.centerX(), box.centerY()) }
                    if (inside.isEmpty()) { missNoBox++; return }
                    val x = t.lowercase().filter { it.isLetterOrDigit() }
                    var bestS = ""; var bestY = ""; var bestSim = -1.0; var anyLenOk = false
                    for ((_, s) in inside) {
                        val y = s.lowercase().filter { it.isLetterOrDigit() }
                        val lenOk = x.length >= 3 && y.length >= 3 && x.length <= y.length * 1.25 && y.length <= x.length * 1.25
                        if (lenOk) anyLenOk = true
                        val sim = bigramSim(x, y)
                        if (sim > bestSim) { bestSim = sim; bestS = s; bestY = y }
                    }
                    if (!anyLenOk) {
                        missLen++
                        if (missSamples.size < 2) missSamples.add("长差(OCR=${x.length}/控件=${bestY.length})")
                    } else {
                        missSim++
                        if (missSamples.size < 2) {
                            val simStr = "%.2f".format(java.util.Locale.US, bestSim)
                            if (L.withText) missSamples.add("低似($simStr: OCR[${t.take(32)}] vs 控件[${bestS.replace('\n', '↵').take(32)}])")
                            else missSamples.add("低似($simStr,长=${x.length}/${bestY.length})")
                        }
                    }
                }
                val found = groups.mapNotNull { g ->
                    val r = Rect(g[0].box); g.forEach { r.union(it.box) }
                    val joined = g.joinToString(" ") { it.text }
                    val whole = exact(r, joined)
                    var rowFixed = 0
                    var text = whole ?: g.joinToString(" ") { row -> exact(row.box, row.text)?.also { fixed++; rowFixed++ } ?: row.text }
                    if (whole != null) fixed++ else if (rowFixed == 0) recordMiss(r, joined)
                    if (text.count { it in 'a'..'z' || it in 'A'..'Z' } < 3) { dropNoAlpha++; filterSample("少字", r, text); return@mapNotNull null }
                    text = text.replace('\n', ' ').replace(Regex("""\bAl\b(?= (?i:art|services|headhunter|video|agent|model))"""), "AI")
                    var key = text.lowercase().filter { it.isLetterOrDigit() }
                    (items.map { it.key } + translator.cache.keys).firstOrNull { similar(it, key) }?.let { key = it }
                    val heights = g.map { it.box.height() }.sorted()
                    Item(key, text, r, signature(r, shotSums), g[0].style, heights[heights.size / 2].toFloat(), Style.room(shot, r, width, g[0].style.paper))
                }
                totalFixed += fixed; totalMiss += missNoBox + missLen + missSim
                val whole = found.filter { n -> found.none { m ->
                    m !== n && m.key.length > n.key.length && m.key.contains(n.key) &&
                        Rect.intersects(Rect(m.box).apply { inset(0, -(n.line * 2).toInt()) }, n.box) } }
                val subDedup = found.size - whole.size
                val trackedNow = whole.filter { track(now, it) }
                val dropMoved = whole.size - trackedNow.size
                // 已译区域锁定：只有新段落明显更完整（多 40% 以上文字）才替换；
                // 且新旧原文必须是同一段文字，否则视为漂移到别的行的错行旧块，不再锁死新段。
                val lockSamples = ArrayList<String>(3)
                val staleBlocks = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Item, Boolean>())
                val staleSegs = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Item, Boolean>())
                var deferStale = 0
                fun sameAs(old: Item, n: Item): Boolean {
                    if (!isSameSourceText(old.text, n.text)) return false
                    // 大位移后疑似漂移的旧块：只有原文完全一致才继续锁定
                    if (old.suspectDrift && normSource(old.text) != normSource(n.text)) return false
                    return true
                }
                val accepted = trackedNow.filter { n ->
                    val blockers = items.filter { Rect.intersects(it.box, n.box) && translator.cache.containsKey(it.key) }
                    val stale = blockers.filter { !sameAs(it, n) }
                    val sameLocks = blockers.filter { sameAs(it, n) }
                    if (stale.isNotEmpty()) {
                        if (lag > 0) {
                            // 刚停稳的滞后帧：先不替换，等下一帧清晰扫描确认，避免滑动余震期误删
                            deferStale++
                            if (lockSamples.size < 3) lockSamples.add("${n.box.toShortString()} 新=${L.preview(n.text, 30)} 错行旧块待确认=${L.preview(stale[0].text, 30)}")
                            return@filter false
                        }
                        // 同位仍有同源旧块时，沿用原“明显更完整才替换”规则
                        val okStale = sameLocks.all { n.key.length > it.key.length * 1.4 }
                        if (okStale) { staleBlocks.addAll(stale); staleSegs.add(n) }
                        return@filter okStale
                    }
                    val ok = sameLocks.all { n.key.length > it.key.length * 1.4 }
                    if (!ok && lockSamples.size < 3) {
                        val old = sameLocks.firstOrNull { n.key.length <= it.key.length * 1.4 }
                        lockSamples.add("${n.box.toShortString()} 新=${L.preview(n.text, 30)} 被已译旧块锁住=${old?.let { L.preview(it.text, 30) } ?: "?"}")
                    }
                    ok
                }
                val dropLocked = trackedNow.size - accepted.size
                // 错行替换已在停稳清晰帧直接完成，不再走二次确认
                val replacing = accepted.filter { n -> n !in staleSegs && items.any { translator.cache.containsKey(it.key) && Rect.intersects(it.box, n.box) } }
                val waiting = replacing.filter { it.key !in unconfirmed }
                unconfirmed = replacing.map { it.key }.toSet()
                if (waiting.isNotEmpty()) { L.i("确认帧", "扫描#$id ${waiting.size} 段待复核"); schedule() }
                val ready = accepted.filter { it !in waiting }.filter { n -> translator.cache.containsKey(n.key) ||
                    items.none { translator.cache.containsKey(it.key) && Rect.intersects(it.box, n.box) } }
                val staleReady = accepted.filter { it in staleSegs }
                val staleRemoved = items.count { it in staleBlocks }
                items = items.filter { old -> old !in staleBlocks && staleReady.none { Rect.intersects(it.box, old.box) } && ready.none { Rect.intersects(it.box, old.box) } } + ready.filter { r -> staleReady.none { Rect.intersects(it.box, r.box) } } + staleReady
                // 停稳清晰帧上与新段同源的疑似漂移块，说明仍在原位，解除漂移标记
                if (lag == 0) for (n in trackedNow) for (old in items) if (old.suspectDrift && Rect.intersects(old.box, n.box) && isSameSourceText(old.text, n.text)) old.suspectDrift = false
                if (deferStale > 0) schedule()
                translator.request((accepted + items).associate { it.key to it.text }, id)
                val sampleNote = buildString {
                    if (garbledSamples.isNotEmpty()) append(" 乱码样本=${garbledSamples.joinToString("; ")}")
                    if (splitSamples.isNotEmpty()) append(" 断行样本=${splitSamples.joinToString("; ")}")
                }
                L.i("识别", "#$id OCR=${ocrMs}ms(总${totalMs}ms,滞后${lag}帧) 原始=${result.textBlocks.size}块/${rawLines}行 过滤[乱码=$dropGarbled,贴边=$dropEdge,滚边=$dropArea,过小=$dropTiny,少字=$dropNoAlpha,遮挡=$dropOccluded] 去前缀=$trimLead 低对比=$lowContrast -> ${rows.size}行合${groups.size}段(断行:行距=$splitGap/字号=$splitSize/样式=$splitStyle/缩进=$splitIndent)$sampleNote")
                val pkgTag = snap.pkg ?: if (snap.rootNull) "空根" else "未知"
                val missNote = if (missSamples.isNotEmpty()) " 样本=${missSamples.joinToString("; ")}" else ""
                L.i("无障碍", "包=$pkgTag 节点=${snap.nodes}${if (snap.truncated) "(超600截断)" else ""} 控件文字 ${snap.texts.size}(超长跳过=${snap.overLong}) 耗时=${snap.ms}ms，纠正 $fixed 处，未命中[无框=$missNoBox/长差=$missLen/低似=$missSim]$missNote，滚动区 ${snap.content?.toShortString()}")
                val nowMs = System.currentTimeMillis()
                val allowSample = nowMs - filterSampleAt > 2000
                var sampleUsed = false
                val filterNote = if (allowSample && filterSamples.isNotEmpty()) { sampleUsed = true; " 过滤样本=${filterSamples.joinToString("; ")}" } else ""
                val lockNote = if (allowSample && lockSamples.isNotEmpty()) { sampleUsed = true; " 锁定样本=${lockSamples.joinToString("; ")}" } else ""
                if (sampleUsed) filterSampleAt = nowMs
                if (dropEdge + dropArea + dropNoAlpha > 0) L.i("识别", "#$id 过滤明细：贴边=$dropEdge 滚边=$dropArea 少字=$dropNoAlpha$filterNote")
                L.i("锁定", "扫描#$id 采用新段 ${ready.size}，等待替换 ${accepted.size - ready.size}，子串去重 $subDedup，滞后失跟 $dropMoved，锁定拦截 $dropLocked，错行解锁=${staleRemoved}(采纳${staleReady.size})，错行待确认=${deferStale}，现有 ${items.size}$lockNote")
                // 取色 / 粗细 / 右借位：异常时或每 5 秒抽样一次
                if (found.isNotEmpty()) {
                    val odd = found.filter { it.style.lowContrast || it.style.bold || it.room < 12 }
                    if ((odd.isNotEmpty() && nowMs - styleLoggedAt > 2000) || nowMs - styleLoggedAt > 5000) {
                        styleLoggedAt = nowMs
                        val picks = (odd + found.filter { o -> odd.none { it === o } }).take(3)
                        val desc = picks.joinToString("; ") { n -> "纸=${hex(n.style.paper)} 字=${hex(n.style.ink)} 粗=${n.style.bold} 右借=${n.room}px${if (n.style.lowContrast) " 低对比" else ""} ${n.box.toShortString()} ${L.preview(n.text, 24)}" }
                        L.i("取色", "扫描#$id 采样 ${found.size} 段：低对比=${found.count { it.style.lowContrast }} 粗体=${found.count { it.style.bold }} 右借<12px=${found.count { it.room < 12 }} 右借最大=${found.maxOf { it.room }}px；样本=$desc")
                    }
                }
                publish()
            }
            task.addOnCompleteListener(callback) { completed ->
                try {
                    if (startedIn != generation || completed.isCanceled) return@addOnCompleteListener
                    if (completed.isSuccessful) applyResult(completed.result)
                    else completed.exception?.let { L.e("识别失败", "扫描#$id", it) }
                } catch (e: RuntimeException) {
                    L.e("识别失败", "扫描#$id 处理结果", e)
                } finally {
                    finish()
                }
            }
        }

        try {
            service.snapshot { snap -> callback.execute { recognize(snap) } }
        } catch (e: RuntimeException) {
            L.e("识别失败", "扫描#$id 无障碍快照", e)
            finish()
        }
    }

    /** 误差 = 最佳匹配差异 / 容许上限：<0.25 很像，>=1 表示搜索范围内没有可用匹配。 */
    private fun errDist(e: List<Float>): String {
        if (e.isEmpty()) return "0 块"
        val v = e.sorted()
        fun f(x: Float) = "%.2f".format(java.util.Locale.US, x)
        val b1 = v.count { it < 0.25f }; val b2 = v.count { it >= 0.25f && it < 0.5f }
        val b3 = v.count { it >= 0.5f && it < 1f }; val b4 = v.count { it >= 1f }
        return "${v.size} 块(最小${f(v.first())}/中位${f(v[v.size / 2])}/最大${f(v.last())}；<0.25:$b1, 0.25~0.5:$b2, 0.5~1:$b3, >=1:$b4)"
    }

    private fun hex(c: Int) = String.format(java.util.Locale.US, "#%06X", c and 0xFFFFFF)

    private val DIGITS_RE = Regex("""\d+""")
    private val NON_ALNUM_RE = Regex("""[^a-z0-9\u4e00-\u9fff]+""")

    private fun normSource(raw: String) = raw.lowercase(Locale.US).replace(NON_ALNUM_RE, "")

    /** 判定新旧两段 OCR 文本是否为同一原文（容忍大小写、标点及少量 OCR 抖动，拒绝串行模板撞车） */
    private fun isSameSourceText(oldRaw: String, newRaw: String): Boolean {
        val a = normSource(oldRaw)
        val b = normSource(newRaw)
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        // 1. 关键数字强校验：避免 "382 points ... 149 comments" 被 "95 points ... 10 comments" 误锁
        val da = DIGITS_RE.findAll(oldRaw).map { it.value }.toList()
        val db = DIGITS_RE.findAll(newRaw).map { it.value }.toList()
        if (da.isNotEmpty() && db.isNotEmpty() && da != db) {
            val overlap = da.count { it in db }
            if (overlap == 0 || overlap * 2 < maxOf(da.size, db.size)) return false
        }
        // 2. 子串包含，需短串占比足够高
        val shorter = minOf(a.length, b.length)
        val longer = maxOf(a.length, b.length)
        if (shorter >= 6 && (a.contains(b) || b.contains(a)) && shorter.toFloat() / longer >= 0.65f) return true
        // 3. 归一化编辑相似度
        val dist = levenshtein(a, b, maxAllowed = (longer * 0.30f).toInt().coerceAtLeast(2))
        val sim = 1f - dist.toFloat() / longer
        return sim >= 0.72f
    }

    private fun levenshtein(a: String, b: String, maxAllowed: Int): Int {
        if (abs(a.length - b.length) > maxAllowed) return maxAllowed + 1
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            var rowMin = i
            val ca = a[i - 1]
            for (j in 1..b.length) {
                val cost = if (ca == b[j - 1]) 0 else 1
                val v = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
                curr[j] = v
                if (v < rowMin) rowMin = v
            }
            if (rowMin > maxAllowed) return maxAllowed + 1
            val tmp = prev; prev = curr; curr = tmp
        }
        return prev[b.length]
    }

    /** 文字框中心落在第三方悬浮窗内，或被其覆盖面积 >= 25%，视为被遮挡。 */
    private fun isOccludedByOverlay(box: Rect, avoids: List<Rect>): Boolean {
        val area = box.width().toLong() * box.height()
        if (area <= 0) return false
        val t = Rect()
        for (a in avoids) {
            if (a.contains(box.centerX(), box.centerY())) return true
            if (t.setIntersect(box, a) && t.width().toLong() * t.height() * 4 >= area) return true
        }
        return false
    }

    private fun overlap(a: Rect, b: Rect): Boolean {
        val r = Rect()
        return r.setIntersect(a, b) && r.height() * 2 > minOf(a.height(), b.height())
    }
    private var small = 0f
    private var large = 0f
    /** 按原文行高分两级；变化超过 8% 才更新，避免字号跳动。大标题保留自身大小。 */
    private fun tiers(lines: List<Float>): (Float) -> Float {
        // 已建立档位后，只剩 1~3 行的过渡帧（弹输入法、切页）不更新档位，避免冲乱大小两级字号
        val frozen = lines.isNotEmpty() && small > 0f && lines.size < 4
        if (frozen && System.currentTimeMillis() - tierFrozenLoggedAt > 3000) {
            tierFrozenLoggedAt = System.currentTimeMillis()
            L.i("字号档", "少样本冻结：本帧行高 ${lines.size} 个(<4)，保持 小档 ${"%.1f".format(Locale.US, small)} 大档 ${"%.1f".format(Locale.US, large)}")
        }
        if (lines.isNotEmpty() && !frozen) {
            val v = lines.sorted()
            var lo = v[v.size / 4]; var hi = v[v.size * 3 / 4]
            if (hi < lo * 1.18f) { lo = v[v.size / 2]; hi = lo }
            val oldS = small; val oldL = large
            if (abs(lo - small) > small * 0.08f) small = lo
            if (abs(hi - large) > large * 0.08f) large = hi
            if (small != oldS || large != oldL) {
                fun f(x: Float) = "%.1f".format(java.util.Locale.US, x)
                val kind = if (oldS == 0f && oldL == 0f) "建立" else "变化(超过8%阈值)"
                L.i("字号档", "档位$kind：小档 ${f(oldS)}->${f(small)} 大档 ${f(oldL)}->${f(large)}，本帧行高 ${v.size} 个 四分位=${f(lo)}/${f(hi)} 行高范围=${f(v.first())}~${f(v.last())}")
            }
        }
        val lg = large; val sm = small
        val big = items.filter { it.line > lg * 1.5f }
        val sig = big.joinToString("|") { it.key }
        val nowMs = System.currentTimeMillis()
        if (sig != bigSig && nowMs - bigLoggedAt > 2000) {
            bigSig = sig; bigLoggedAt = nowMs
            val desc = big.take(3).joinToString("; ") { "行高=${"%.0f".format(java.util.Locale.US, it.line)} ${it.box.toShortString()} ${L.preview(it.text, 24)}" }
            L.i("字号档", "判为大标题(行高>大档x1.5) ${big.size} 块${if (desc.isNotEmpty()) "：$desc" else ""}")
        }
        return { line -> 0.86f * if (line > lg * 1.5f) line else if (abs(line - lg) < abs(line - sm)) lg else sm }
    }

    private fun garbled(t: String): Boolean {
        val words = t.split(' ').filter { it.length > 1 }
        val odd = words.count { w ->
            Regex("[a-z][A-Z]|[A-Z]{2}[a-z]|[0-9][a-z]{3}|([aeiou])\\1\\1").containsMatchIn(w) ||
                (w.length >= 5 && w.all { it.isLetter() } && w.any { it.isLowerCase() } && w.lowercase().none { it in "aeiouy" }) }
        return words.isNotEmpty() && odd * 10 > words.size * 3
    }
    /** 无障碍文字与识别结果足够像，才认为是同一段。 */
    private fun close(a: String, b: String): Boolean {
        val x = a.lowercase().filter { it.isLetterOrDigit() }; val y = b.lowercase().filter { it.isLetterOrDigit() }
        if (x.length < 3 || y.length < 3 || x.length > y.length * 1.25 || y.length > x.length * 1.25) return false
        val g = x.windowed(2).toSet(); val h = y.windowed(2).toSet()
        return g.intersect(h).size * 2 > (g.size + h.size) * 0.7
    }
    private fun similar(a: String, b: String): Boolean {
        if (a == b) return true
        if (minOf(a.length, b.length) < 12 || abs(a.length - b.length) > 3) return false
        val x = a.windowed(2).toSet(); val y = b.windowed(2).toSet()
        return x.intersect(y).size * 2 > (x.size + y.size) * 0.92
    }

    private fun prepare(b: Bitmap) {
        cols = b.width / 4 + 1
        if (sums.size != cols * b.height) sums = IntArray(cols * b.height)
        val row = IntArray(b.width)
        for (y in 0 until b.height) {
            b.getPixels(row, 0, b.width, 0, y, b.width, 1)
            var s = 0; var k = y * cols
            sums[k] = 0
            for (x in 0 until b.width - 3 step 4) { s += (row[x] shr 8) and 255; sums[++k] = s }
        }
    }
    /** 比较前后两帧的整行亮度，估计整屏纵向位移。只用已发生的画面，不做预测。 */
    private fun estimateShift(h: Int) {
        val now = IntArray(h) { sums[it * cols + cols - 1] }
        shift = 0
        if (profile.size == h) {
            var best = Long.MAX_VALUE
            for (d in -600..600 step 2) {
                var diff = 0L
                var y = h / 5
                while (y < h * 4 / 5) { val o = y - d; if (o in 0 until h) diff += abs(now[y] - profile[o]); y += 6 }
                if (diff < best || (diff == best && abs(d) < abs(shift))) { best = diff; shift = d }
            }
        }
        profile = now
    }
    private fun rowSum(r: Rect, y: Int, source: IntArray = sums) =
        source[y * cols + r.right / 4] - source[y * cols + r.left / 4]
    private fun signature(r: Rect, source: IntArray) = IntArray(r.height()) { rowSum(r, r.top + it, source) }

    private fun nearlySame(n: Item): Boolean {
        val r = n.box
        if (r.top < 0 || r.right / 4 >= cols || (r.top + n.sig.size) * cols > sums.size) return false
        var diff = 0L
        for (i in n.sig.indices) diff += abs(rowSum(r, r.top + i) - n.sig[i])
        return diff < n.sig.size.toLong() * ((r.width() + 3) / 4) * 8 * 3 / 2
    }

    private fun track(b: Bitmap, it: Item): Boolean {
        val r = it.box
        if (r.right > b.width) return false
        val lo = maxOf(0, r.top - 600)
        val hi = minOf(b.height, r.bottom + 600)
        if (hi - lo < r.height()) return false
        val limit = it.sig.size * ((r.width() + 3) / 4) * 8
        var best = limit
        var bestTop = -1
        fun test(top: Int) {
            if (top < lo || top + it.sig.size > hi) return
            var diff = 0
            var i = 0
            while (i < it.sig.size && diff < best) { diff += abs(rowSum(r, top + i) - it.sig[i]); i++ }
            if (diff < best) { best = diff; bestTop = top }
        }
        // 先试原位置（固定栏）和整屏位移处，都不像再向两侧搜索
        val hint = r.top + shift
        test(r.top); test(hint)
        if (best > limit / 8) for (d in 1..600) { test(hint - d); test(hint + d) }
        it.error = best.toFloat() / limit
        if (bestTop < 0) return false
        r.offsetTo(r.left, bestTop)
        return true
    }
}
