package app.qingyi

import android.content.Context
import android.graphics.*
import android.os.Handler
import android.text.*
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.math.abs

private val clipped = java.util.Collections.synchronizedSet(HashSet<Int>())
class Label(private val box: Rect, private val zh: String?, private val look: Style, private val size: Float, private val maxRight: Int, private val edge: Int = 0) {
    val hasText get() = !zh.isNullOrBlank()
    companion object { private val layouts = java.util.Collections.synchronizedMap(object : LinkedHashMap<String, Pair<StaticLayout, Int>>(256, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Pair<StaticLayout, Int>>) = size > 512 }) }
    fun draw(c: Canvas) {
        val text = zh ?: return
        val cacheKey = text + "|" + box.width() + "|" + box.height() + "|" + size + "|" + (maxRight - box.left) + "|" + look.ink + "|" + look.bold
        val cached = layouts[cacheKey]
        val layout: StaticLayout; val width: Int
        if (cached != null) { layout = cached.first; width = cached.second } else {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = look.ink; isFakeBoldText = look.bold; textSize = size }
        width = maxOf(box.width(), minOf(maxRight - box.left, paint.measureText(text).toInt() + 2))
        fun build(spacing: Float) = StaticLayout.Builder.obtain(text, 0, text.length, paint, maxOf(1, width))
            .setIncludePad(false).setLineSpacing(0f, spacing).build()
        var built = build(1.1f)
        if (built.height > box.height() + 6) built = build(1.0f)
        while (built.height > box.height() + 6 && paint.textSize > size * 0.8f) { paint.textSize -= 1f; built = build(1.0f) }
        layout = built; layouts[cacheKey] = layout to width }
        // 遮罩略外扩盖住残笔；左侧只扩 2px，避免压到图标
        // 边缘半截段落（edge!=0）：遮罩与译文严格裁在可见切片内，不越界盖邻段、不露半截遮罩
        c.save()
        if (edge != 0) c.clipRect(box.left - 2, box.top, maxOf(maxRight, box.left + width) + 4, box.bottom)
        c.drawRect(box.left - 2f, box.top - 5f, maxOf(maxRight, box.left + width) + 4f,
            maxOf(box.bottom, box.top + layout.height) + 5f, Paint().apply { color = look.paper })
        // 上边缘半截贴底、下边缘半截贴顶，露出的那部分与原文同侧对齐
        val top = when {
            edge < 0 -> box.bottom - layout.height
            edge > 0 -> box.top
            else -> box.top + maxOf(0, (box.height() - layout.height) / 2)
        }
        c.translate(box.left.toFloat(), top.toFloat()); layout.draw(c); c.restore()
    }
}
class Frame(val bitmap: Bitmap, val width: Int, val time: Long, val labels: List<Label>, val black: Boolean)

/** 所有状态只在采集线程读写。每一帧都在当前画面里重新定位文字块。 */
class Analyzer(private val app: Context, private val io: Handler, private val emit: (Frame) -> Unit) {
    private class Item(val key: String, val text: String, val box: Rect, val sig: IntArray, val style: Style, val line: Float, val room: Int, val edge: Int = 0) { var error = 0f; var lostAt = 0L; var tracked = true }
    private val ocr = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val translator = Translator(app) { io.post { publish(); schedule() } }
    private var items = listOf<Item>()
    private var sums = IntArray(0); private var cols = 0
    private var profile = IntArray(0); private var shift = 0
    private var last: Bitmap? = null
    private var width = 0
    private var time = 0L
    private var seq = 0
    private var busy = false
    private var closed = false
    private var frames = 0; private var lost = 0; private var trackNs = 0L; private var since = 0L

    fun stop() { io.removeCallbacks(later); translator.clear() }
    fun close() { if (closed) return; closed = true; stop(); translator.close(); ocr.close(); items = emptyList(); last = null }

    fun onFrame(b: Bitmap, w: Int, t: Long) {
        last = b; width = w; time = t; seq++
        prepare(b)
        estimateShift(b.height)
        // 快滑不清表（旧版清表导致完整率瞬间归零）：先让签名跟踪逐块验证，
        // 验证不过的块按整屏位移短暂跟随（publish 限 350ms），等无障碍整表重锁纠正。
        // 权衡：位移估计错时可能短暂旧位，但 350ms 内必被权威坐标替换，不会长期残留错位。
        if (abs(shift) > 180 && items.isNotEmpty()) L.i("快滑", "位移 $shift，保留 ${items.size} 块跟随重锁")
        val start = System.nanoTime(); val before = items.size
        items = items.filter { item ->
            if (track(b, item)) { item.lostAt = 0L; item.tracked = true; true }
            else {
                item.tracked = false
                val now = System.currentTimeMillis()
                if (item.lostAt == 0L) item.lostAt = now
                if (now - item.lostAt < 350) { item.box.offset(0, shift); item.box.bottom > 0 && item.box.top < b.height } else false
            }
        }
        val kept = ArrayList<Item>()
        items.sortedBy { it.error }.forEach { n -> if (kept.none { it.key == n.key || overlap(it.box, n.box) }) kept.add(n) }
        items = kept
        frames++; lost += before - items.size; trackNs += System.nanoTime() - start
        if (t - since > 2_000_000_000L) {
            L.i("帧", "帧数 $frames，跟踪均值 ${trackNs / frames / 1000000}ms，丢失 $lost 块，现有 ${items.size} 块，已译 ${items.count { translator.cache.containsKey(it.key) }}")
            L.i("性能", L.drawStats() + "；" + L.health())
            frames = 0; lost = 0; trackNs = 0; since = t
        }
        publish(); schedule()
    }

    private val later = Runnable { lastScan = System.currentTimeMillis(); scan() }
    private var lastScan = 0L
    private fun schedule() {
        io.removeCallbacks(later)
        // 跟踪块太少（快滑后）时尽快无障碍重锁，缩短跟随窗口；平时 250ms 省电
        val urgent = items.count { it.tracked } < 3
        io.postDelayed(later, when {
            System.currentTimeMillis() - lastScan > 1500 -> 0L
            urgent -> 60L
            else -> 250L
        })
    }

    private fun publish() {
        val b = last ?: return
        var black = true
        for (y in 0 until b.height step 97) for (x in 0 until width step 89)
            if (b.getPixel(x, y) and 0xF0F0F0 != 0) black = false
        val sizes = tiers(items.map { it.line })
        val scale = app.getSharedPreferences("s", 0).getInt("scale", 100) / 100f
        val nowMs = System.currentTimeMillis()
        // tracked 正常画；刚丢失的块 350ms 内按位移跟随画，避免快滑瞬间全屏消失
        val labels = items.filter { it.tracked || (it.lostAt != 0L && nowMs - it.lostAt < 350) }.map {
            // 同一行右侧有别的文字块时不越过它
            val next = items.filter { o -> o !== it && o.box.left >= it.box.right && o.box.top < it.box.bottom && o.box.bottom > it.box.top }.minOfOrNull { o -> o.box.left - 8 }
            Label(Rect(it.box), translator.cache[it.key], it.style, sizes(it.line) * scale, minOf(it.box.right + it.room, next ?: width), it.edge)
        }.toMutableList()
        translator.error?.let { labels.add(Label(Rect(24, 420, width - 24, 640), it, Style(Color.WHITE, Color.RED, false), 40f, width - 24)) }
        emit(Frame(b, width, time, labels, black))
    }

    private fun scan() {
        val b = last ?: return
        val service = OverlayService.instance ?: return
        // 通知栏展开或窗口还在切换动画中：暂不识别
        if (!closed && (service.shade || service.unstable)) { service.main.post { service.refresh() }; io.postDelayed(later, 300); return }
        if (closed || busy || OverlayService.instance?.passwordFocused() == true) return
        busy = true
        val shot = b.copy(Bitmap.Config.ARGB_8888, false)
        val at = seq
        val shotSums = sums.copyOf()
        val began = System.currentTimeMillis()
        service.snapshot { snap -> io.post {
        if (closed) return@post
        var fixed = 0
        // 无障碍优先：系统给的文字+坐标是权威位置，不靠签名猜跟踪；够多就整表替换，杜绝残留错位
        val a11y = snap.texts.mapNotNull { (r0, t0) ->
            val t = t0.replace('\n', ' ').trim()
            if (t.count { it in 'a'..'z' || it in 'A'..'Z' } < 3) return@mapNotNull null
            val r = Rect(r0); if (!r.intersect(0, 0, width, shot.height) || r.height() < 20 || r.width() < 40) return@mapNotNull null
            if (r.top <= 3 && r.height() < 200) return@mapNotNull null
            // 边缘半截：可见不足整段 45% 就整段不画（露出的原文是半截，盖半截遮罩更难看），
            // 滑进来够多后下一轮重锁自然补上；够多的标记 edge，绘制时裁齐在可见切片内
            val edge = when { r0.top < 0 -> -1; r0.bottom > shot.height -> 1; else -> 0 }
            if (edge != 0 && r.height() < r0.height() * 0.45f) return@mapNotNull null
            var key = t.lowercase().filter { it.isLetterOrDigit() }
            (items.map { it.key } + translator.cache.keys).firstOrNull { similar(it, key) }?.let { key = it }
            val style = Style.sample(shot, r)
            Item(key, t, r, signature(r), style, 64f, Style.room(shot, r, width, style.paper), edge)
        }.distinctBy { it.key }.sortedBy { it.box.top }
        if (a11y.size >= 3) {
            items = a11y
            translator.request(a11y.associate { it.key to it.text })
            L.i("无障碍锁定", "段 ${a11y.size}，已译 ${a11y.count { translator.cache.containsKey(it.key) }}")
            busy = false; shot.recycle(); publish(); schedule(); return@post
        }
        ocr.process(InputImage.fromBitmap(shot, 0))
            .addOnSuccessListener({ io.post(it) }) { result ->
                if (seq - at > 90 || shot.width != last!!.width || shot.height != last!!.height) return@addOnSuccessListener
                val live = sums
                sums = shotSums
                val area = snap.content
                class L1(val text: String, val box: Rect, val style: Style)
                val rows = result.textBlocks.flatMap { it.lines }.mapNotNull { l ->
                    val b = l.boundingBox ?: return@mapNotNull null
                    if (garbled(l.text) || b.top <= 3 || b.bottom >= shot.height - 3) return@mapNotNull null
                    if (area != null && area.contains(b.centerX(), b.centerY()) && (b.top <= area.top + 6 || b.bottom >= area.bottom - 6)) return@mapNotNull null
                    val r = Rect(b)
                    if (!r.intersect(0, 0, width, shot.height) || r.height() < 8) return@mapNotNull null
                    var t = l.text
                    val e = l.elements
                    val a0 = e.getOrNull(0)?.boundingBox; val a1 = e.getOrNull(1)?.boundingBox
                    if (a0 != null && a1 != null && e[0].text.length <= 2 && a1.left - a0.right > a0.height() * 0.6f) {
                        r.left = a1.left; t = t.removePrefix(e[0].text).trim()
                    }
                    L1(t, r, Style.sample(shot, r))
                }.sortedWith(compareBy({ it.box.top }, { it.box.left }))
                // 只有字号、颜色、粗细一致且左对齐的紧邻行才合并
                val groups = ArrayList<MutableList<L1>>()
                for (row in rows) {
                    val g = groups.lastOrNull { g ->
                        val p = g.last(); val h = p.box.height().toFloat()
                        abs(row.box.height() - h) < h * 0.22f && row.style.same(p.style) &&
                            abs(row.box.left - p.box.left) < h && row.box.top - p.box.bottom in (-h * 0.3f).toInt()..(h * 0.7f).toInt()
                    }
                    if (g != null) g.add(row) else groups.add(mutableListOf(row))
                }
                fun exact(box: Rect, t: String) = snap.texts.firstOrNull { (b, s) ->
                    b.contains(box.centerX(), box.centerY()) && close(s, t) }?.second
                val found = groups.mapNotNull { g ->
                    val r = Rect(g[0].box); g.forEach { r.union(it.box) }
                    val whole = exact(r, g.joinToString(" ") { it.text })
                    var text = whole ?: g.joinToString(" ") { row -> exact(row.box, row.text)?.also { fixed++ } ?: row.text }
                    if (whole != null) fixed++
                    if (text.count { it in 'a'..'z' || it in 'A'..'Z' } < 3) return@mapNotNull null
                    text = text.replace('\n', ' ').replace(Regex("""\bAl\b(?= (?i:art|services|headhunter|video|agent|model))"""), "AI")
                    var key = text.lowercase().filter { it.isLetterOrDigit() }
                    (items.map { it.key } + translator.cache.keys).firstOrNull { similar(it, key) }?.let { key = it }
                    val heights = g.map { it.box.height() }.sorted()
                    Item(key, text, r, signature(r), g[0].style, heights[heights.size / 2].toFloat(), Style.room(shot, r, width, g[0].style.paper))
                }
                sums = live
                val whole = found.filter { n -> found.none { m ->
                    m !== n && m.key.length > n.key.length && m.key.contains(n.key) &&
                        Rect.intersects(Rect(m.box).apply { inset(0, -(n.line * 2).toInt()) }, n.box) } }
                val now = last!!
                // 已译区域锁定：只有新段落明显更完整（多 40% 以上文字）才替换
                val accepted = whole.filter { track(now, it) }.filter { n ->
                    items.filter { Rect.intersects(it.box, n.box) }.all { old ->
                        !translator.cache.containsKey(old.key) || n.key.length > old.key.length * 1.4 } }
                val ready = accepted.filter { n -> translator.cache.containsKey(n.key) ||
                    items.none { translator.cache.containsKey(it.key) && Rect.intersects(it.box, n.box) } }
                items = items.filter { old -> ready.none { Rect.intersects(it.box, old.box) } } + ready
                translator.request((accepted + items).associate { it.key to it.text })
                L.i("无障碍", "控件文字 ${snap.texts.size}，纠正 $fixed 处，滚动区 ${snap.content?.toShortString()}")
                L.i("锁定", "采用新段 ${ready.size}，等待替换 ${accepted.size - ready.size}，现有 ${items.size}")
                publish()
            }
            .addOnFailureListener({ io.post(it) }) { L.e("识别失败", it) }
            .addOnCompleteListener({ io.post(it) }) { busy = false; shot.recycle(); if (at != seq) schedule() }
        } }
    }

    private fun overlap(a: Rect, b: Rect): Boolean {
        val r = Rect()
        return r.setIntersect(a, b) && r.height() * 2 > minOf(a.height(), b.height())
    }
    private var small = 0f
    private var large = 0f
    /** 按原文行高分两级；变化超过 8% 才更新，避免字号跳动。大标题保留自身大小。 */
    private fun tiers(lines: List<Float>): (Float) -> Float {
        if (lines.isNotEmpty()) {
            val v = lines.sorted()
            var lo = v[v.size / 4]; var hi = v[v.size * 3 / 4]
            if (hi < lo * 1.18f) { lo = v[v.size / 2]; hi = lo }
            if (abs(lo - small) > small * 0.08f) small = lo
            if (abs(hi - large) > large * 0.08f) large = hi
        }
        return { line -> 0.86f * if (line > large * 1.5f) line else if (abs(line - large) < abs(line - small)) large else small }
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
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        for (y in 0 until b.height) {
            var s = 0; var k = y * cols; val base = y * b.width
            sums[k] = 0
            for (x in 0 until b.width - 3 step 4) { s += (px[base + x] shr 8) and 255; sums[++k] = s }
        }
    }
    /** 比较前后两帧的整行亮度，估计整屏纵向位移。只用已发生的画面，不做预测。 */
    private fun estimateShift(h: Int) {
        val now = IntArray(h) { sums[it * cols + cols - 1] }
        shift = 0
        if (profile.size == h) {
            var best = Long.MAX_VALUE
            for (d in -600..600 step 4) {
                var diff = 0L
                var y = h / 5
                while (y < h * 4 / 5) { val o = y - d; if (o in 0 until h) diff += abs(now[y] - profile[o]); y += 12 }
                val score = diff + abs(d) * 300L
                if (score < best) { best = score; shift = d }
            }
        }
        profile = now
    }
    private fun rowSum(r: Rect, y: Int) = sums[y * cols + r.right / 4] - sums[y * cols + r.left / 4]
    private fun signature(r: Rect) = IntArray(r.height()) { rowSum(r, r.top + it) }

    private fun track(b: Bitmap, it: Item): Boolean {
        val r = it.box
        if (r.right > b.width) return false
        val hint0 = r.top + shift
        val lo = maxOf(0, hint0 - 90)
        val hi = minOf(b.height, hint0 + r.height() + 90)
        if (hi - lo < r.height()) return false
        val limit = it.sig.size * ((r.width() + 3) / 4) * 8
        var best = (limit * 0.6).toInt()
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
        test(hint); if (r.top < 300) test(r.top)
        if (best > limit / 8) for (d in 1..90) { test(hint - d); test(hint + d) }
        it.error = best.toFloat() / limit
        if (bestTop < 0) return false
        r.offsetTo(r.left, bestTop)
        return true
    }
}
