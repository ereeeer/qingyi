package app.qingyi

import android.content.Context
import android.graphics.*
import android.os.Handler
import android.os.SystemClock
import android.text.*
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.math.abs
import java.util.Locale

private val clipped = java.util.Collections.synchronizedSet(HashSet<Int>())
private val overflowCount = java.util.concurrent.atomic.AtomicInteger()
internal data class LayoutKey(
    val key: String,
    val text: String,
    val boxW: Int,
    val boxH: Int,
    val size10: Int,
    val bold: Boolean,
    val ink: Int,
    val availW: Int
)

class PreparedLayout(val layout: StaticLayout, val width: Int)

data class LineBox(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
}

internal object MaskGeometry {
    /** Per-line mask rects (not full paragraph box): each original line covered, gaps bridged at midpoints. */
    fun lineMaskRects(box: LineBox, lines: List<LineBox>): List<LineBox> {
        val inside = lines.filter { it.right > it.left && it.bottom > it.top }
            .sortedWith(compareBy({ it.top }, { it.left }))
        if (inside.isEmpty()) return listOf(box)
        return inside.mapIndexed { i, l ->
            val top = if (i == 0) box.top else maxOf(box.top, (inside[i - 1].bottom + l.top) / 2)
            val bottom = if (i == inside.lastIndex) box.bottom else minOf(box.bottom, (l.bottom + inside[i + 1].top) / 2)
            LineBox(
                maxOf(box.left, l.left - 2), top.coerceAtLeast(box.top),
                minOf(box.right, l.right + 2), bottom.coerceAtMost(box.bottom)
            )
        }.filter { it.right > it.left && it.bottom > it.top }
    }
    fun maxLines(boxH: Int, lineH: Int): Int = if (lineH <= 0) 1 else maxOf(1, boxH / lineH)
    /** Middle-ellipsize keeping the tail (numbers/units at sentence end must survive). */
    fun ellipsizePreservingTail(text: String, keepHead: Int, keepTail: Int = 20): String {
        if (text.length <= keepHead + keepTail + 1) return text
        return text.take(keepHead.coerceAtLeast(0)) + "…" + text.takeLast(keepTail)
    }
    fun tailHasNumber(text: String): Boolean = text.takeLast(24).any { it.isDigit() }
    /** Shrink first (to 60%): ellipsized layout fits height yet truncates, so it must also shrink. */
    fun needsShrink(layoutHeight: Int, boxH: Int, ellipsized: Boolean, textSize: Float, minSize: Float): Boolean =
        (layoutHeight > boxH + 6 || ellipsized) && textSize > minSize
    // Longest first so 不能/没有 win over the single-char 不/没 inside them.
    private val negations = listOf(
        "禁止", "不能", "没有", "不会", "不是", "不得", "不应", "不该", "不许", "不要",
        "无法", "未曾", "不必", "无须", "不", "没", "无", "未", "非", "别", "勿", "否"
    )
    private val midNumberRe = Regex("""\d+(?:\.\d+)?(?:万|亿)?%?""")
    /** Negation phrases and numbers inside the omitted middle, in order, non-overlapping. */
    internal fun preservedMiddleTokens(omitted: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < omitted.length) {
            val neg = negations.firstOrNull { omitted.startsWith(it, i) }
            if (neg != null) { out.add(neg); i += neg.length; continue }
            val num = midNumberRe.matchAt(omitted, i)
            if (num != null && omitted[i].isDigit()) { out.add(num.value); i += num.value.length; continue }
            i++
        }
        return out
    }
    /** Middle-ellipsize for any tail (numeric or not) within a hard length budget:
     *  result length <= keepHead + keepTail + 1. Negations/numbers in the omitted middle
     *  are kept inline (…不能、1500…tail) and eat into head/tail instead of expanding the
     *  result back toward the original — the old tail-start pull-back made long texts with
     *  an early 不 nearly full-length, so layout END-truncated the tail anyway. */
    fun ellipsizeMiddle(text: String, keepHead: Int, keepTail: Int = 20): String {
        val budget = keepHead.coerceAtLeast(0) + keepTail.coerceAtLeast(0) + 1
        if (text.length <= budget) return text
        var head = keepHead.coerceIn(0, text.length)
        var tail = keepTail.coerceIn(0, text.length - head)
        val omitted = text.substring(head, text.length - tail)
        val tokens = preservedMiddleTokens(omitted).toMutableList()
        fun total(): Int = head + 1 + tail +
            if (tokens.isEmpty()) 0 else tokens.sumOf { it.length } + (tokens.size - 1) + 1
        while (total() > budget && head > 2) head--
        while (total() > budget && tail > 6) tail--
        // Still over: drop surplus negations first (one marker keeps the polarity),
        // then trailing tokens; head/tail minimums and the first negation survive.
        while (total() > budget && tokens.size > 1) {
            val negIdxs = tokens.indices.filter { tokens[it] in negations }
            tokens.removeAt(if (negIdxs.size > 1) negIdxs.last() else tokens.lastIndex)
        }
        val mid = if (tokens.isEmpty()) "" else tokens.joinToString("、") + "…"
        return text.take(head) + "…" + mid + text.takeLast(tail)
    }
    /** Below-60% floor used only when middle-ellipsized text still overflows:
     *  shrink smaller rather than let layout END-truncate the tail. */
    fun overflowMinSize(size: Float): Float = size * 0.4f
}

internal object RetainPolicy {
    /** Only confirmed non-clickable blocks may be retained; UNKNOWN is excluded like CLICKABLE. */
    fun clickabilityAllows(c: InheritancePolicy.Clickability): Boolean =
        c == InheritancePolicy.Clickability.CONFIRMED_NON_CLICKABLE
    fun expired(sinceMs: Long, nowMs: Long, capMs: Long = 1500L): Boolean = nowMs - sinceMs > capMs
    enum class TimerAction { STOP, RETRY_BUSY, FORCE_EXIT, SCAN }
    /** 1500ms hard cap is unconditional: even while a scan is busy, retention exits. */
    fun timerAction(closed: Boolean, retained: Boolean, busy: Boolean, sinceMs: Long, nowMs: Long): TimerAction = when {
        closed || !retained -> TimerAction.STOP
        expired(sinceMs, nowMs) -> TimerAction.FORCE_EXIT
        busy -> TimerAction.RETRY_BUSY
        else -> TimerAction.SCAN
    }
}

internal data class MergeInput(val text: String, val box: LineBox, val style: Style)

internal data class MergeStats(
    val groups: List<List<MergeInput>>,
    val splitGap: Int,
    val splitSize: Int,
    val splitStyle: Int,
    val splitIndent: Int,
    val splitSamples: List<String>
)

internal fun mergeParagraphLines(rows: List<MergeInput>): MergeStats {
    var splitGap = 0; var splitSize = 0; var splitStyle = 0; var splitIndent = 0
    val splitSamples = ArrayList<String>(2)
    val groups = ArrayList<MutableList<MergeInput>>()
    for (row in rows) {
        val g = groups.lastOrNull { grp ->
            val p = grp.last()
            val heights = grp.map { it.box.height }.sorted()
            val refH = heights[heights.size / 2].toFloat().coerceAtLeast(1f)
            val pH = p.box.height.toFloat().coerceAtLeast(1f)
            val rH = row.box.height.toFloat().coerceAtLeast(1f)
            val sizeRatio = minOf(refH, rH) / maxOf(refH, rH)
            val lineRef = maxOf(pH, rH)
            val gap = row.box.top - p.box.bottom
            sizeRatio >= 0.70f &&
                row.style.same(p.style) &&
                abs(row.box.left - p.box.left) < maxOf(refH, rH) &&
                gap in (-lineRef * 0.3f).toInt()..(lineRef * 0.75f).toInt()
        }
        if (g != null) {
            g.add(row)
        } else {
            if (groups.isNotEmpty()) {
                val grp = groups.last()
                val p = grp.last()
                val heights = grp.map { it.box.height }.sorted()
                val refH = heights[heights.size / 2].toFloat().coerceAtLeast(1f)
                val pH = p.box.height.toFloat().coerceAtLeast(1f)
                val rH = row.box.height.toFloat().coerceAtLeast(1f)
                val lineRef = maxOf(pH, rH)
                val gap = row.box.top - p.box.bottom
                if (gap < (lineRef * 2.2f).toInt()) when {
                    gap !in (-lineRef * 0.3f).toInt()..(lineRef * 0.75f).toInt() -> splitGap++
                    minOf(refH, rH) / maxOf(refH, rH) < 0.70f -> {
                        splitSize++
                        if (splitSamples.size < 2) splitSamples.add("字号(${p.box.height}->${row.box.height})")
                    }
                    !row.style.same(p.style) -> {
                        splitStyle++
                        if (splitSamples.size < 2) splitSamples.add("样式(${row.style.diffDesc(p.style)})")
                    }
                    abs(row.box.left - p.box.left) >= maxOf(refH, rH) -> {
                        splitIndent++
                        if (splitSamples.size < 2) splitSamples.add("缩进(Δx=${row.box.left - p.box.left},行高=${refH.toInt()})")
                    }
                }
            }
            groups.add(mutableListOf(row))
        }
    }
    return MergeStats(groups, splitGap, splitSize, splitStyle, splitIndent, splitSamples)
}

internal fun mergeGroupStyle(styles: List<Style>): Style {
    if (styles.size <= 1) return styles.first()
    val boldCount = styles.count { it.bold }
    val majorityBold = boldCount * 2 > styles.size
    val ratios = styles.map { it.strokeRatio }.sorted()
    val medianRatio = ratios[ratios.size / 2]
    val safeStyles = styles.filter { it.maskSafe }
    val pool = if (safeStyles.isNotEmpty()) safeStyles else styles
    // 逐行中位纸色，避免仅取首行样式把跨色边界整段刷白
    val rs = pool.map { Style.rOf(it.paper) }.sorted()
    val gs = pool.map { Style.gOf(it.paper) }.sorted()
    val bs = pool.map { Style.bOf(it.paper) }.sorted()
    val medPaper = (0xFF shl 24) or (rs[rs.size / 2] shl 16) or (gs[gs.size / 2] shl 8) or bs[bs.size / 2]
    val paperConflict = styles.any { Style.dist(it.paper, medPaper) > 48 }
    val base = pool.firstOrNull { it.bold == majorityBold } ?: pool[0]
    val confs = styles.map { it.paperConfidence }.sorted()
    val medConf = confs[confs.size / 2]
    val anyLargeWhite = styles.any { it.largeWhiteSuspicious }
    val groupMaskSafe = safeStyles.size * 2 >= styles.size && !paperConflict && !anyLargeWhite && !base.lowContrast
    return Style(
        paper = medPaper,
        ink = base.ink,
        bold = majorityBold,
        lowContrast = base.lowContrast,
        strokeRatio = medianRatio,
        maskSafe = groupMaskSafe,
        paperConfidence = medConf,
        ringSampled = pool.any { it.ringSampled },
        largeWhiteSuspicious = anyLargeWhite,
        ringPaper = base.ringPaper
    )
}

private val MATCH_DIGITS_RE = Regex("""\d+""")
private val MATCH_NON_ALNUM_RE = Regex("""[^a-z0-9\u4e00-\u9fff]+""")

internal fun normSourceText(raw: String) = raw.lowercase(Locale.US).replace(MATCH_NON_ALNUM_RE, "")

internal fun isSubFragmentOf(longerRaw: String, shorterRaw: String): Boolean {
    val a = normSourceText(longerRaw)
    val b = normSourceText(shorterRaw)
    return b.length >= 8 && a.length > b.length && a.contains(b)
}

internal fun levenshteinDist(a: String, b: String, maxAllowed: Int): Int {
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

/** 判定新旧两段 OCR 文本是否为同一原文（容忍大小写、标点及少量 OCR 抖动，拒绝串行模板撞车） */
internal fun isSameSourceTextHelper(oldRaw: String, newRaw: String): Boolean {
    val a = normSourceText(oldRaw)
    val b = normSourceText(newRaw)
    if (a.isEmpty() || b.isEmpty()) return false
    if (a == b) return true
    // 1. 关键数字强校验：避免 "382 points ... 149 comments" 被 "95 points ... 10 comments" 误锁
    val da = MATCH_DIGITS_RE.findAll(oldRaw).map { it.value }.toList()
    val db = MATCH_DIGITS_RE.findAll(newRaw).map { it.value }.toList()
    if (da.isNotEmpty() && db.isNotEmpty() && da != db) {
        val overlap = da.count { it in db }
        if (overlap == 0 || overlap * 2 < maxOf(da.size, db.size)) return false
    }
    // 2. 子串包含，需短串占比足够高
    val shorter = minOf(a.length, b.length)
    val longer = maxOf(a.length, b.length)
    if (shorter >= 6 && (a.contains(b) || b.contains(a)) && shorter.toFloat() / longer >= 0.65f) return true
    // 3. 归一化编辑相似度
    val dist = levenshteinDist(a, b, maxAllowed = (longer * 0.30f).toInt().coerceAtLeast(2))
    val sim = 1f - dist.toFloat() / longer
    return sim >= 0.72f
}

/**
 * 判定已译旧块与新识别段是否属于同一段落（含“整段覆盖子碎片”或“完整段升级旧碎片”），
 * 避免同一段落因偶发断行差异被误判为错行旧块而反复删除闪烁。
 */
internal fun isSameOrCoveringSource(oldRaw: String, newRaw: String, oldSuspectDrift: Boolean): Boolean {
    if (oldSuspectDrift) return normSourceText(oldRaw) == normSourceText(newRaw)
    if (isSameSourceTextHelper(oldRaw, newRaw)) return true
    if (isSubFragmentOf(oldRaw, newRaw) || isSubFragmentOf(newRaw, oldRaw)) return true
    return false
}

class Label(
    private val box: Rect,
    private val zh: String?,
    private val look: Style,
    private val size: Float,
    private val maxRight: Int,
    internal val key: String = "",
    private var prepared: PreparedLayout? = null,
    private val alpha: Int = 255,
    private val lineBoxes: List<LineBox> = emptyList()
) {
    val hasText get() = zh != null
    private val maskPaint = Paint().apply {
        color = look.paper or (0xFF shl 24)
        style = Paint.Style.FILL
        alpha = 255 // 104：遮罩恒不透明，只淡文字，防预测态重影露原文
    }

    private fun ensurePrepared(): PreparedLayout? {
        val text = zh ?: return null
        prepared?.let { return it }
        val built = buildPreparedLayout(text, box.width(), box.height(), look, size, maxRight - box.left, key)
        prepared = built
        return built
    }

    fun drawMask(c: Canvas) {
        if (!look.maskSafe) return
        ensurePrepared() ?: return
        // Per-line mask: cover each original line (top lines included), not the full paragraph box.
        c.save()
        c.clipRect(box.left, box.top, box.right, box.bottom)
        for (r in MaskGeometry.lineMaskRects(LineBox(box.left, box.top, box.right, box.bottom), lineBoxes)) {
            c.drawRect(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat(), maskPaint)
        }
        c.restore()
    }

    fun drawText(c: Canvas) {
        if (!look.maskSafe) return
        val p = ensurePrepared() ?: return
        val top = box.top + maxOf(0, (box.height() - p.layout.height) / 2)
        c.save(); c.clipRect(box.left, box.top, maxRight, box.bottom)
        if (alpha < 255) {
            val right = maxOf(box.right, box.left + p.width) + 8f
            val bottom = top + p.layout.height + 8f
            val layer = c.saveLayerAlpha(box.left - 8f, top - 8f, right, bottom, alpha.coerceIn(0, 255))
            c.translate(box.left.toFloat(), top.toFloat()); p.layout.draw(c)
            c.restoreToCount(layer)
        } else {
            c.save(); c.translate(box.left.toFloat(), top.toFloat()); p.layout.draw(c); c.restore()
        }
        c.restore()
    }

    fun draw(c: Canvas) {
        drawMask(c)
        drawText(c)
    }

    companion object {
        internal fun buildPreparedLayout(
            text: String,
            boxW: Int,
            boxH: Int,
            look: Style,
            size: Float,
            availW: Int,
            key: String
        ): PreparedLayout {
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = look.ink
                isFakeBoldText = look.bold
                textSize = size
            }
            // 放不下时：先向右借空白，再收行距，最后才缩字（不低于 80%）
            val width = maxOf(boxW, minOf(availW, paint.measureText(text).toInt() + 2))
            fun build(spacing: Float): StaticLayout {
                val lineH = (paint.fontMetrics.descent - paint.fontMetrics.ascent).toInt().coerceAtLeast(1)
                return StaticLayout.Builder.obtain(text, 0, text.length, paint, maxOf(1, width))
                    .setIncludePad(false).setLineSpacing(0f, spacing)
                    .setMaxLines(MaskGeometry.maxLines(boxH + 6, (lineH * spacing).toInt().coerceAtLeast(1)))
                    .setEllipsize(android.text.TextUtils.TruncateAt.END)
                    .build()
            }
            fun ellipsized(l: StaticLayout): Boolean =
                l.lineCount > 0 && l.getEllipsisCount(l.lineCount - 1) > 0
            var layout = build(1.1f)
            if (layout.height > boxH + 6 || ellipsized(layout)) layout = build(1.0f)
            // Shrink to 60% BEFORE any ellipsis: maxLines+END-ellipsize fits height while
            // silently truncating, so ellipsized alone must trigger shrinking.
            while (MaskGeometry.needsShrink(layout.height, boxH, ellipsized(layout), paint.textSize, size * 0.6f)) {
                paint.textSize = maxOf(size * 0.6f, paint.textSize - 1f)
                layout = build(1.0f)
            }
            // Still overflowing at 60%: middle-ellipsize (any tail, numeric or not),
            // never END-truncate the tail or drop a negation flipping meaning.
            if (ellipsized(layout)) {
                fun buildText(t: String): StaticLayout =
                    StaticLayout.Builder.obtain(t, 0, t.length, paint, maxOf(1, width))
                        .setIncludePad(false).setLineSpacing(0f, 1.0f)
                        .setMaxLines(MaskGeometry.maxLines(boxH + 6, ((paint.fontMetrics.descent - paint.fontMetrics.ascent) * 1.0f).toInt().coerceAtLeast(1)))
                        .setEllipsize(android.text.TextUtils.TruncateAt.END).build()
                var keepHead = text.length / 2
                var shortened = MaskGeometry.ellipsizeMiddle(text, keepHead)
                while (keepHead >= 8) {
                    shortened = MaskGeometry.ellipsizeMiddle(text, keepHead)
                    layout = buildText(shortened)
                    if (!ellipsized(layout)) break
                    keepHead -= 8
                }
                // Still overflowing: shrink below 60% (to 40%) so the whole
                // head…negation/numbers…tail survives; never accept END truncation.
                while (ellipsized(layout) &&
                    MaskGeometry.needsShrink(layout.height, boxH, true, paint.textSize, MaskGeometry.overflowMinSize(size))) {
                    paint.textSize = maxOf(MaskGeometry.overflowMinSize(size), paint.textSize - 1f)
                    layout = buildText(shortened)
                }
                // Extreme narrow box at 40%: trim head/tail further before giving up.
                var kh = 8; var kt = 20
                while (ellipsized(layout) && (kh > 2 || kt > 6)) {
                    if (kt > 6) kt -= 2 else kh -= 2
                    shortened = MaskGeometry.ellipsizeMiddle(text, kh, kt)
                    layout = buildText(shortened)
                }
            }
            if (key.isNotEmpty() && layout.height > boxH + 12) {
                if (clipped.size > 2000) clipped.clear()
                if (clipped.add(java.util.Objects.hash(key, boxW, boxH))) {
                    overflowCount.incrementAndGet()
                    val s0 = "%.1f".format(java.util.Locale.US, size)
                    val s1 = "%.1f".format(java.util.Locale.US, paint.textSize)
                    L.i("排版", "译文高度溢出 原框=${boxW}x${boxH}(右借=${width - boxW}) 译高=${layout.height}(${layout.lineCount}行) 字号=$s0->$s1 ${L.preview(text, 40)}")
                }
            }
            return PreparedLayout(layout, width)
        }
    }
}
class Frame(val bitmap: Bitmap, val width: Int, val time: Long, val seq: Int, val labels: List<Label>, val black: Boolean)

/** 所有状态只在采集线程读写。每一帧都在当前画面里重新定位文字块。 */
class Analyzer(private val app: Context, private val io: Handler, private val emit: (Frame) -> Unit) {
    companion object {
        private val sessionCounter = java.util.concurrent.atomic.AtomicLong()
        private val blockIdCounter = java.util.concurrent.atomic.AtomicLong()
        @Volatile private var activeInstance: Analyzer? = null
        fun signalWake(reason: String) { activeInstance?.wakeFromExternal(reason) }
    }
    private val sessionId = sessionCounter.incrementAndGet()
    private val backoff = StabilizePolicy.StillBackoffController()
    private val confirmTracker = StabilizePolicy.CandidateConfirmTracker()
    private val stability = StabilizePolicy.StabilityMetrics()
    private var prevGrid: ShiftTrack.Grid? = null
    private var lastCommittedGrid: ShiftTrack.Grid? = null
    private var stabilityLoggedAt = 0L
    // 行内横切完整分母诊断
    private var mlkitLinesTotal = 0
    private var multiElemLinesTotal = 0
    private var inlineCandidatePairsTotal = 0
    private var inlineRejectGapTotal = 0
    private var leadNearMissTotal = 0
    private val gapRatioHist = IntArray(4) // <0.5, 0.5~1.0, 1.0~1.8, >=1.8
    private val sessionFuzzy = SessionFuzzyIndex()
    private var lastWinEpoch = -1L
    private var lastTopoEpoch = -1L
    private var lastActiveLayer = 0
    private var lastFocusedWinId = -1
    private val slowDragPredictor = SlowDragPredictor()
    private var prevShiftX = 0
    private var lastExpectedDx = 0
    private var lastExpectedDy = 0
    private var lastHasExpectedMotion = false
    private var suppressedSignRev = 0
    private var suppressedLowConfDrift = 0
    private var slowDragFlashbackBlocked = 0
    private var whitelistGenPreserved = 0
    private var timeoutClears = 0
    private var staleMaskMaxMs = 0L
    private var clickableOverlapBlocks = 0
    private var falseBlockCount = 0
    private var totalLockChecks = 0
    private var inlineSplitTotal = 0
    private var iconVStrippedTotal = 0

    private class Item(
        val key: String,
        val text: String,
        val box: Rect,
        val sig: IntArray,
        val style: Style,
        val line: Float,
        val room: Int,
        val displayKey: String = key,
        val blockId: Long = blockIdCounter.incrementAndGet(),
        var windowEpoch: Long = 0L,
        var layerId: Int = 0,
        var focusId: Int = -1,
        var appPkg: String? = null,
        var clickability: InheritancePolicy.Clickability = InheritancePolicy.Clickability.UNKNOWN,
        var lineBoxes: List<LineBox> = emptyList(),
        var strippedIconV: Boolean = false,
        val isFuzzyAlias: Boolean = (displayKey != key)
    ) {
        var error = 0f
        var matchScore = 0f
        var lastDx = 0
        var lastDy = 0
        var signReversed = false
        var unverifiedDriftPx = 0
        var miss = 0
        var holdSinceMs = 0L
        var suspectDrift = false
        var patch: ShiftTrack.Patch? = null
        var trackState = ShiftTrack.TrackState.VERIFIED
        var predictedFrames = 0
        var isFixed = false
        var fixedStreak = 0
        var regionId = 1
        var textVersion = 1
        var anchorBox: LineBox = LineBox(box.left, box.top, box.right, box.bottom)
        var anchorLine: Float = line
        var replaceCount: Int = 0
        /** Per-line mask coords must move with the box while scrolling, else they expire. */
        fun shiftLineBoxes(dx: Int, dy: Int) {
            if ((dx != 0 || dy != 0) && lineBoxes.isNotEmpty()) {
                lineBoxes = lineBoxes.map { LineBox(it.left + dx, it.top + dy, it.right + dx, it.bottom + dy) }
            }
        }
        fun setBoxShifted(left: Int, top: Int, right: Int, bottom: Int) {
            shiftLineBoxes(left - box.left, top - box.top)
            box.set(left, top, right, bottom)
            anchorBox = LineBox(box.left, box.top, box.right, box.bottom)
        }
        /** Every box move goes through here so lineBoxes translate with it:
         *  main scroll track, late-OCR alignment and keepalive alike.
         *  Anchor semantics (103 design, confirmed): anchorBox is the last
         *  verified/committed position. A verified displacement (patch-tracked
         *  scroll/late-OCR alignment) re-commits it to the new box, so the
         *  still-frame deadzone compares OCR candidates against the verified
         *  position — never against an unverified candidate. OCR jitter alone
         *  does not move the anchor; only REANCHOR (confirmed) or a verified
         *  move does. anchorLine is a line height: translation does not change it. */
        fun moveTo(nl: Int, nt: Int) {
            shiftLineBoxes(nl - box.left, nt - box.top)
            box.offsetTo(nl, nt)
            anchorBox = LineBox(box.left, box.top, box.right, box.bottom)
        }

        fun toIdentity(translated: Boolean): InheritancePolicy.BlockIdentity =
            InheritancePolicy.BlockIdentity(
                blockId = blockId,
                text = text,
                normKey = key,
                box = LineBox(box.left, box.top, box.right, box.bottom),
                windowEpoch = windowEpoch,
                layerId = layerId,
                focusId = focusId,
                appPkg = appPkg,
                sessionId = 0L, // filled by caller
                suspectDrift = suspectDrift,
                translated = translated,
                clickability = clickability,
                strippedIconV = strippedIconV
            )
    }
    private val ocr = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val translator = Translator(app) { io.post { publish(); schedule() } }
    init { Translator.shown = translator }
    private var items = listOf<Item>()
    private var sums = IntArray(0); private var cols = 0
    private var profile = IntArray(0); private var shift = 0
    // 横向位移：抽样网格与列剖面
    private var grid: ShiftTrack.Grid? = null
    private var colProfile = IntArray(0)
    private var shiftX = 0
    private val shiftHistory = ShiftTrack.ShiftHistory(64)
    private var lastTrustedDx = 0
    private var lastTrustedDy = 0
    private var lastFrameTrusted = false
    private var lastScrollArea: Rect? = null
    private var predictedCount = 0
    private var dropLateChain = 0
    private var dropLateWindow = 0
    private var last: Bitmap? = null
    private var width = 0
    private var time = 0L
    private var seq = 0
    private var scanSeq = 0
    private var busy = false
    private var unconfirmed = setOf<String>()
    private var closed = false
    private var wasBlack: Boolean? = null
    private var wasPwd = false
    private var lastErrorShown: String? = null
    private var frames = 0; private var lostTrack = 0; private var lostOverlap = 0; private var holdCount = 0
    private var prepNs = 0L; private var trackNs = 0L; private var maxShift = 0; private var since = 0L
    private var maxTrackNs = 0L; private var budgetStops = 0; private var probeSamples = 0L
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
    private var stillFrames = 0
    // 复用单张 OCR 快照位图，避免每次扫描反复分配/释放 ~18MB Native 位图导致堆碎片
    private var shotBuf: Bitmap? = null
    private var shotCanvas: Canvas? = null
    private var pendingShotRecycle = false
    // 跨帧复用译文 StaticLayout，避免 60fps 滚动时每帧重建排版
    private val layoutCache = object : LinkedHashMap<LayoutKey, PreparedLayout>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<LayoutKey, PreparedLayout>?): Boolean = size > 64
    }
    private var filterSampleAt = 0L
    private var styleLoggedAt = 0L
    private var bigSig = ""
    private var bigLoggedAt = 0L
    private var driftLoggedAt = 0L
    private var tierFrozenLoggedAt = 0L
    private val retainedOldSince = HashMap<Long, Long>() // 104 lag保留旧块过期硬上限
    private val retainedPendingNew = HashMap<Long, List<String>>() // old blockId -> deferred new keys (pending storage)
    private val retainedExitReasons = HashMap<String, Int>()
    private val retainedExitDurMs = HashMap<String, Long>()
    private fun retainedExit(reason: String, blockId: Long, nowMs: Long) {
        val since = retainedOldSince.remove(blockId) ?: return // count once per retained episode
        retainedPendingNew.remove(blockId)
        retainedExitReasons[reason] = (retainedExitReasons[reason] ?: 0) + 1
        retainedExitDurMs[reason] = (retainedExitDurMs[reason] ?: 0L) + (nowMs - since).coerceAtLeast(0L)
    }
    private fun retainedExitSummary(): String = retainedExitReasons.entries.joinToString(",") { (r, n) ->
        "$r=$n/${if (n > 0) (retainedExitDurMs[r] ?: 0L) / n else 0L}ms"
    }

    init {
        overflowCount.set(0)
        clipped.clear()
        activeInstance = this
        stabilityLoggedAt = SystemClock.uptimeMillis()
    }

    private fun wakeFromExternal(reason: String) {
        io.post {
            if (closed) return@post
            backoff.wake(reason)
            stability.recordWake(reason)
            confirmTracker.clearAll()
            if (!busy && last != null) {
                io.removeCallbacks(later)
                io.post(later)
            }
        }
    }

    fun statusBrief(): String {
        val untranslated = items.any { (!translator.cache.containsKey(it.displayKey) || translator.isPartial(it.displayKey)) && !translator.isGiveUp(it.key) && !translator.isGiveUp(it.displayKey) }
        return "现有=${items.size}块 已译=${items.count { translator.cache.containsKey(it.displayKey) }} 放弃=${translator.giveUpCount()} 识别忙=$busy 静止=${backoff.settled}(${backoff.whyNotSettled(untranslated)}) 已扫=$scanSeq"
    }

    fun summary(): String {
        val avgOcr = if (ocrDone > 0) ocrSumMs / ocrDone else 0L
        val histStr = "<0.5:${gapRatioHist[0]},0.5~1:${gapRatioHist[1]},1~1.8:${gapRatioHist[2]},>=1.8:${gapRatioHist[3]}"
        return "扫描=${scanSeq}次(成$ocrDone) OCR均耗时=${avgOcr}ms/最大=${ocrMaxMs}ms 无障碍累计纠正=${totalFixed}处(未命中=$totalMiss) 排版溢出=${overflowCount.get()}处；横切诊断(行=$mlkitLinesTotal/多词行=$multiElemLinesTotal/候选对=$inlineCandidatePairsTotal/触发=$inlineSplitTotal/间距拒=$inlineRejectGapTotal/首字近距=$leadNearMissTotal/直方图[$histStr])；稳定度[${stability.formatSummary()}]；${translator.summary()}"
    }

    fun stop() { io.removeCallbacks(later); translator.clear() }
    fun close() {
        if (closed) return
        closed = true
        if (activeInstance === this) activeInstance = null
        confirmTracker.clearAll()
        prevGrid = null
        lastCommittedGrid = null
        stop()
        translator.close()
        ocr.close()
        items = emptyList()
        sessionFuzzy.clearAll()
        last = null
        sums = IntArray(0)
        profile = IntArray(0)
        grid = null; colProfile = IntArray(0)
        shiftHistory.clear()
        slowDragPredictor.reset()
        lastTrustedDx = 0; lastTrustedDy = 0; lastFrameTrusted = false
        lastExpectedDx = 0; lastExpectedDy = 0; lastHasExpectedMotion = false
        layoutCache.clear()
        if (busy) {
            pendingShotRecycle = true
        } else {
            shotBuf?.let { if (!it.isRecycled) it.recycle() }
            shotBuf = null
            shotCanvas = null
        }
    }

    fun onFrame(b: Bitmap, w: Int, t: Long) {
        last = b; width = w; time = t; seq++
        val tPrep = System.nanoTime()
        val prevG = grid?.let { pg ->
            val oldPrev = prevGrid
            val buf = if (oldPrev != null && oldPrev.w == pg.w && oldPrev.h == pg.h) oldPrev.v else IntArray(pg.v.size)
            System.arraycopy(pg.v, 0, buf, 0, pg.v.size)
            ShiftTrack.Grid(pg.w, pg.h, buf).also { prevGrid = it }
        }
        prepare(b)
        val frameGridDiff = StabilizePolicy.computeGridDiff(prevG, grid)
        estimateShift(b.height)
        estimateShiftX()
        val tTrack = System.nanoTime()
        prepNs += tTrack - tPrep
        maxShift = maxOf(maxShift, abs(shift), abs(shiftX))
        val before = items.size
        val motionBudget = ShiftTrack.frameBudget()
        val ovSvc = OverlayService.instance
        val winEpoch = ovSvc?.windowEpoch ?: 0L
        val topoEpoch = ovSvc?.topologyEpoch ?: 0L
        val winChangeKind = ovSvc?.lastGenerationKind ?: GenerationPolicy.ChangeKind.NONE
        val winBlocked = ovSvc != null && (ovSvc.shade || ovSvc.unstable)
        val winChanged = lastWinEpoch >= 0L && winEpoch != lastWinEpoch
        val topoChanged = lastTopoEpoch >= 0L && topoEpoch != lastTopoEpoch
        val shouldClearNow = GenerationPolicy.shouldClearForGeneration(
            prevEpoch = lastWinEpoch,
            newEpoch = winEpoch,
            kind = winChangeKind,
            winBlocked = winBlocked
        )
        if (shouldClearNow && (winChanged || winBlocked)) {
            if (items.isNotEmpty()) {
                val cleared = items.size
                items = emptyList()
                sessionFuzzy.clearAll()
                slowDragPredictor.reset()
                if (winChanged) L.i("保活", "窗口代次变化($lastWinEpoch->$winEpoch,原因=${winChangeKind.logTag})，立即清场 $cleared 块")
            }
            lastWinEpoch = winEpoch
        } else if ((winChanged || topoChanged) && winChangeKind.whitelisted) {
            // generation 白名单：输入法 / 系统浮层 / 避让区 / 尺寸变化不得清场，保留已有译文块并同步代次
            if (items.isNotEmpty()) {
                if (winChanged) for (n in items) n.windowEpoch = winEpoch
                whitelistGenPreserved++
            }
            lastWinEpoch = winEpoch
        } else if (lastWinEpoch < 0L) {
            lastWinEpoch = winEpoch
        }
        lastTopoEpoch = topoEpoch
        val (hintPredDx, hintPredDy) = if (slowDragPredictor.isActive) {
            slowDragPredictor.predictedHint()
        } else if (lastFrameTrusted) {
            lastTrustedDx to lastTrustedDy
        } else {
            0 to 0
        }
        val predDx = hintPredDx
        val predDy = hintPredDy
        val frameW = minOf(b.width, if (width > 0) width else b.width)
        val frameH = b.height
        val scrollArea = lastScrollArea
        val g = grid

        class Pending(val item: Item, var match: ShiftTrack.Match, val verticalDy: Int?)
        val verifiedItems = ArrayList<Item>(items.size)
        val verifiedPrevPos = HashMap<Long, Pair<Int, Int>>(items.size)
        val observations = ArrayList<ShiftTrack.BlockObservation>(items.size)
        val pending = ArrayList<Pending>()

        fun applyOffsetIfVisible(n: Item, dx: Int, dy: Int): Boolean {
            val r = n.box
            val nl = r.left + dx
            val nt = r.top + dy
            val visAfter = minOf(nl + r.width(), frameW) - maxOf(nl, 0)
            if (r.width() <= 0 || visAfter < r.width() * 0.35f || nt + r.height() <= 0 || nt >= frameH) return false
            n.moveTo(nl, nt)
            return true
        }

        // Phase 1: 零搜索预算快路径（原位固定栏 -> 上一帧可信位移预测 -> 纵向行和快路径）
        for (n in items) {
            val r = n.box
            val prevLeft = r.left
            val prevTop = r.top
            n.regionId = if (scrollArea == null || scrollArea.contains(r.centerX(), r.centerY())) 1 else 0
            val visW = minOf(r.right, frameW) - maxOf(r.left, 0)
            if (r.width() <= 0 || visW < r.width() * 0.35f || r.bottom <= 0 || r.top >= frameH) {
                if (lostErrors.size < 400) lostErrors.add(n.error)
                continue
            }
            val vTop = trackVertical(b, n, 96)
            val vDy = vTop?.let { it - r.top }
            val p = n.patch
            if (g == null || p == null) {
                val oppGlobal = BlockDrawGate.isOppositeSign(0, vDy ?: 0, shiftX, shift, n.isFixed)
                if (vDy != null && !oppGlobal && applyOffsetIfVisible(n, 0, vDy)) {
                    n.trackState = ShiftTrack.TrackState.VERIFIED
                    n.predictedFrames = 0
                    n.miss = 0; n.holdSinceMs = 0L
                    n.matchScore = 0f; n.lastDx = 0; n.lastDy = vDy; n.signReversed = false; n.unverifiedDriftPx = 0
                    if (n.regionId == 0) { n.isFixed = true } else if (vDy == 0 && (abs(shift) >= 4 || abs(shiftX) >= 4)) { n.fixedStreak++; n.isFixed = n.fixedStreak >= 2 } else { n.fixedStreak = 0; n.isFixed = false }
                    verifiedItems.add(n)
                    verifiedPrevPos[n.blockId] = prevLeft to prevTop
                    observations.add(ShiftTrack.BlockObservation(n.regionId, n.isFixed, 0, vDy, true))
                } else {
                    if (oppGlobal) { n.signReversed = true; suppressedSignRev++ }
                    if (lostErrors.size < 400) lostErrors.add(n.error)
                }
                continue
            }
            val m1 = ShiftTrack.track(
                g, p, r.left, r.top, r.right, r.bottom,
                verticalDy = vDy, hintDx = 0, hintDy = shift,
                maxSearch = 96, frameW = frameW, frameH = frameH,
                budget = motionBudget, allow2D = false, predDx = predDx, predDy = predDy
            )
            val m1OppGlobal = m1.ok && m1.status == ShiftTrack.MatchStatus.VERIFIED &&
                m1.score > 3.0f &&
                BlockDrawGate.isOppositeSign(m1.dx, m1.dy, shiftX, shift, n.isFixed)
            if (m1.ok && m1.status == ShiftTrack.MatchStatus.VERIFIED && !m1OppGlobal) {
                if (applyOffsetIfVisible(n, m1.dx, m1.dy)) {
                    n.trackState = ShiftTrack.TrackState.VERIFIED
                    n.predictedFrames = 0
                    n.miss = 0; n.holdSinceMs = 0L
                    n.matchScore = m1.score; n.lastDx = m1.dx; n.lastDy = m1.dy; n.signReversed = false; n.unverifiedDriftPx = 0
                    if (n.regionId == 0) { n.isFixed = true } else if (m1.dx == 0 && m1.dy == 0 && !p.flat && (abs(shift) >= 4 || abs(shiftX) >= 4)) { n.fixedStreak++; n.isFixed = n.fixedStreak >= 2 } else { n.fixedStreak = 0; n.isFixed = false }
                    verifiedItems.add(n)
                    verifiedPrevPos[n.blockId] = prevLeft to prevTop
                    observations.add(ShiftTrack.BlockObservation(n.regionId, n.isFixed, m1.dx, m1.dy, true))
                } else {
                    if (lostErrors.size < 400) lostErrors.add(n.error)
                }
            } else {
                if (m1OppGlobal) {
                    n.signReversed = true
                    suppressedSignRev++
                }
                pending.add(Pending(n, if (m1OppGlobal) ShiftTrack.Match(0, 0, m1.score, false, ShiftTrack.MatchStatus.MISMATCH) else m1, vDy))
            }
        }

        // Phase 2: 门控 2D 搜索（仅在存在横移证据时开启，且按块切分子预算防止前几块饿死后续块）
        val engage2D = pending.isNotEmpty() && (
            abs(shiftX) >= 4 ||
            abs(predDx) >= 4 ||
            (abs(shiftX) >= 2 && pending.size >= 2)
        )
        val stillPending = ArrayList<Pending>(pending.size)
        if (engage2D && g != null) {
            val ordered = pending.sortedByDescending { translator.cache.containsKey(it.item.displayKey) }
            for ((idx, entry) in ordered.withIndex()) {
                val n = entry.item
                val p = n.patch
                if (p == null || entry.match.status == ShiftTrack.MatchStatus.FLAT) {
                    stillPending.add(entry)
                    continue
                }
                val cap = ShiftTrack.perBlockBudget(
                    globalRemaining = motionBudget.remainingSamples,
                    remainingBlocks = ordered.size - idx,
                    floorSamples = 6_000,
                    ceilingSamples = 24_000
                )
                val blockBudget = motionBudget.child(cap)
                val r = n.box
                val prevLeft = r.left
                val prevTop = r.top
                val m2 = ShiftTrack.track(
                    g, p, r.left, r.top, r.right, r.bottom,
                    verticalDy = entry.verticalDy, hintDx = shiftX, hintDy = shift,
                    maxSearch = 96, frameW = frameW, frameH = frameH,
                    budget = blockBudget, allow2D = true, predDx = predDx, predDy = predDy
                )
                val m2OppGlobal = m2.ok && m2.status == ShiftTrack.MatchStatus.VERIFIED &&
                    m2.score > 3.0f &&
                    BlockDrawGate.isOppositeSign(m2.dx, m2.dy, shiftX, shift, n.isFixed)
                if (m2.ok && m2.status == ShiftTrack.MatchStatus.VERIFIED && !m2OppGlobal) {
                    if (applyOffsetIfVisible(n, m2.dx, m2.dy)) {
                        n.trackState = ShiftTrack.TrackState.VERIFIED
                        n.predictedFrames = 0
                        n.miss = 0; n.holdSinceMs = 0L
                        n.matchScore = m2.score; n.lastDx = m2.dx; n.lastDy = m2.dy; n.signReversed = false; n.unverifiedDriftPx = 0
                        if (n.regionId == 0) { n.isFixed = true } else if (m2.dx == 0 && m2.dy == 0 && !p.flat && (abs(shift) >= 4 || abs(shiftX) >= 4)) { n.fixedStreak++; n.isFixed = n.fixedStreak >= 2 } else { n.fixedStreak = 0; n.isFixed = false }
                        verifiedItems.add(n)
                        verifiedPrevPos[n.blockId] = prevLeft to prevTop
                        observations.add(ShiftTrack.BlockObservation(n.regionId, n.isFixed, m2.dx, m2.dy, true))
                    } else {
                        if (lostErrors.size < 400) lostErrors.add(n.error)
                    }
                } else {
                    if (m2OppGlobal) {
                        n.signReversed = true
                        suppressedSignRev++
                    }
                    entry.match = if (m2OppGlobal) ShiftTrack.Match(0, 0, m2.score, false, ShiftTrack.MatchStatus.MISMATCH) else m2
                    stillPending.add(entry)
                }
            }
        } else {
            stillPending.addAll(pending)
        }

        // Phase 3: 排除固定栏的区域共识 + 慢拖单调防闪回 + 三态生命周期（已验证 / 单调平滑预测 / 失跟隐藏）
        val scrollCandidates = items.count { it.regionId == 1 && !it.isFixed }
        val minSupport = if (scrollCandidates >= 4) 3 else 2
        val consensusMinMove = if (slowDragPredictor.isActive) SlowDragPredictor.SLOW_DRAG_MIN_STEP_PX else 4
        val consensus = ShiftTrack.computeConsensusShift(observations, regionId = 1, minSupport = minSupport, tolerancePx = 16, minMovePx = consensusMinMove)
        // 用本帧权威共识/可信位移先更新慢拖预测器（确认是否为真实换向或持续慢拖）
        val preliminaryDx = consensus?.dx ?: if (abs(shiftX) < 4) 0 else shiftX
        val preliminaryDy = consensus?.dy ?: shift
        val preliminaryHighConf = consensus != null || (!motionBudget.exhausted && abs(shift) < 400 && (before == 0 || verifiedItems.size * 2 >= before))
        if (!BlockDrawGate.isSharpFrameSignFlip(prevShift, shift) && !BlockDrawGate.isSharpFrameSignFlip(prevShiftX, shiftX)) {
            slowDragPredictor.onVerifiedMotion(preliminaryDx, preliminaryDy, preliminaryHighConf)
        }

        val tracked = ArrayList<Item>(items.size)
        for (n in verifiedItems) {
            val prevPos = verifiedPrevPos[n.blockId]
            // 1) 相对本帧共识反号：撤销错误方向移动并标记反号禁绘
            if (consensus != null && BlockDrawGate.isOppositeSign(n.lastDx, n.lastDy, consensus.dx, consensus.dy, n.isFixed)) {
                if (prevPos != null) n.moveTo(prevPos.first, prevPos.second)
                n.signReversed = true
                suppressedSignRev++
                continue
            }
            // 2) 慢拖防闪回：若预测超调后单帧回拉，钳在当前单调前沿不闪回旧位置
            if (prevPos != null && slowDragPredictor.isActive && !n.isFixed) {
                val clamp = slowDragPredictor.clampMonotonicPosition(
                    prevLeft = prevPos.first,
                    prevTop = prevPos.second,
                    candidateLeft = n.box.left,
                    candidateTop = n.box.top,
                    isFixed = n.isFixed
                )
                if (clamp.clamped) {
                    n.moveTo(clamp.left, clamp.top)
                    n.lastDx = clamp.left - prevPos.first
                    n.lastDy = clamp.top - prevPos.second
                    slowDragFlashbackBlocked++
                    if (clamp.severeBackwardConflict) {
                        n.suspectDrift = true
                    }
                }
            }
            tracked.add(n)
        }
        for (entry in stillPending) {
            val n = entry.item
            val regionConsensus = if (n.regionId == 1) consensus else null
            val p = n.patch
            // 若同区有可靠共识位移，先用一次低成本直接验证尝试升级为 VERIFIED
            if (!n.isFixed && regionConsensus != null && g != null && p != null && !p.flat) {
                val cs = ShiftTrack.score(g, p, n.box.left, n.box.top, regionConsensus.dx, regionConsensus.dy)
                val consensusLimit = if (regionConsensus.supportCount >= 3) ShiftTrack.GOOD * 1.25f else ShiftTrack.GOOD
                if (cs in 0f..consensusLimit) {
                    val prevL = n.box.left; val prevT = n.box.top
                    val clamp = slowDragPredictor.clampMonotonicPosition(
                        prevLeft = prevL, prevTop = prevT,
                        candidateLeft = prevL + regionConsensus.dx,
                        candidateTop = prevT + regionConsensus.dy,
                        isFixed = n.isFixed
                    )
                    val effDx = clamp.left - prevL
                    val effDy = clamp.top - prevT
                    if (clamp.clamped) slowDragFlashbackBlocked++
                    if (!clamp.severeBackwardConflict && applyOffsetIfVisible(n, effDx, effDy)) {
                        n.trackState = ShiftTrack.TrackState.VERIFIED
                        n.predictedFrames = 0
                        n.miss = 0; n.holdSinceMs = 0L
                        n.matchScore = cs; n.lastDx = effDx; n.lastDy = effDy; n.signReversed = false; n.unverifiedDriftPx = 0
                        tracked.add(n)
                        continue
                    }
                }
            }
            val outcome = ShiftTrack.resolveBlockLifecycle(entry.match, n.isFixed, n.predictedFrames, regionConsensus)
            when (outcome.state) {
                ShiftTrack.TrackState.VERIFIED -> {
                    if (applyOffsetIfVisible(n, outcome.dx, outcome.dy)) {
                        n.trackState = ShiftTrack.TrackState.VERIFIED
                        n.predictedFrames = 0
                        n.miss = 0; n.holdSinceMs = 0L
                        n.matchScore = entry.match.score; n.lastDx = outcome.dx; n.lastDy = outcome.dy; n.signReversed = false; n.unverifiedDriftPx = 0
                        tracked.add(n)
                    } else if (lostErrors.size < 400) lostErrors.add(n.error)
                }
                ShiftTrack.TrackState.PREDICTED -> {
                    val nowMs = SystemClock.uptimeMillis()
                    val monoStep = slowDragPredictor.predictStep(regionConsensus?.dx, regionConsensus?.dy, n.predictedFrames)
                    val stepDx = monoStep?.first ?: outcome.dx
                    val stepDy = monoStep?.second ?: outcome.dy
                    val clipped = if (monoStep != null || regionConsensus != null) InheritancePolicy.canRenewKeepalive(
                        missCount = n.miss,
                        sameWindowAndLayer = (n.windowEpoch == winEpoch && !winBlocked),
                        displacementVerified = (regionConsensus != null || lastFrameTrusted || slowDragPredictor.isActive),
                        suspectDrift = n.suspectDrift,
                        dx = stepDx,
                        dy = stepDy,
                        box = LineBox(n.box.left, n.box.top, n.box.right, n.box.bottom),
                        frameW = frameW,
                        frameH = frameH
                    ) else null
                    if (clipped != null) {
                        val prevL = n.box.left; val prevT = n.box.top
                        val clamp = slowDragPredictor.clampMonotonicPosition(prevL, prevT, clipped.left, clipped.top, n.isFixed)
                        if (clamp.clamped) slowDragFlashbackBlocked++
                        if (!clamp.severeBackwardConflict) {
                            val clW = clipped.right - clipped.left
                            val clH = clipped.bottom - clipped.top
                            n.setBoxShifted(clamp.left, clamp.top, minOf(frameW, clamp.left + clW), minOf(frameH, clamp.top + clH))
                            n.trackState = ShiftTrack.TrackState.PREDICTED
                            n.predictedFrames = outcome.predictedFrames
                            n.lastDx = clamp.left - prevL; n.lastDy = clamp.top - prevT
                            n.signReversed = false
                            n.unverifiedDriftPx += maxOf(abs(n.lastDx), abs(n.lastDy))
                            if (n.holdSinceMs == 0L) n.holdSinceMs = nowMs
                            staleMaskMaxMs = maxOf(staleMaskMaxMs, nowMs - n.holdSinceMs)
                            n.miss++
                            holdCount++
                            predictedCount++
                            tracked.add(n)
                        } else {
                            n.trackState = ShiftTrack.TrackState.LOST
                            if (lostErrors.size < 400) lostErrors.add(n.error)
                        }
                    } else {
                        if (n.miss >= InheritancePolicy.MAX_GRACE_MISSES) timeoutClears++
                        n.trackState = ShiftTrack.TrackState.LOST
                        if (lostErrors.size < 400) lostErrors.add(n.error)
                    }
                }
                ShiftTrack.TrackState.LOST -> {
                    // 改造既有 miss < 2 幽灵保活：仅对已译块在同窗同层且有单调慢拖/可信位移支撑时随位移裁剪续命，绝不原地钉死或反向闪回
                    val hasZh = translator.cache.containsKey(n.displayKey)
                    val monoStep = if (!n.isFixed) slowDragPredictor.predictStep(regionConsensus?.dx, regionConsensus?.dy, n.predictedFrames) else null
                    val dispDx = monoStep?.first ?: regionConsensus?.dx ?: if (lastFrameTrusted) lastTrustedDx else 0
                    val dispDy = monoStep?.second ?: regionConsensus?.dy ?: if (lastFrameTrusted) lastTrustedDy else 0
                    val freezeDuringDrag = !n.isFixed && slowDragPredictor.isActive && dispDx == 0 && dispDy == 0 && regionConsensus == null
                    val dispOk = !freezeDuringDrag && (
                        (regionConsensus != null) ||
                            (monoStep != null && slowDragPredictor.isActive) ||
                            (lastFrameTrusted && abs(shift) < InheritancePolicy.SUSPECT_DRIFT_PX && abs(shiftX) < InheritancePolicy.SUSPECT_DRIFT_PX)
                        )
                    val clipped = if (hasZh) InheritancePolicy.canRenewKeepalive(
                        missCount = n.miss,
                        sameWindowAndLayer = (n.windowEpoch == winEpoch && !winBlocked),
                        displacementVerified = dispOk,
                        suspectDrift = n.suspectDrift,
                        dx = dispDx,
                        dy = dispDy,
                        box = LineBox(n.box.left, n.box.top, n.box.right, n.box.bottom),
                        frameW = frameW,
                        frameH = frameH
                    ) else null
                    if (clipped != null) {
                        val prevL = n.box.left; val prevT = n.box.top
                        val clamp = slowDragPredictor.clampMonotonicPosition(prevL, prevT, clipped.left, clipped.top, n.isFixed)
                        if (clamp.clamped) slowDragFlashbackBlocked++
                        if (!clamp.severeBackwardConflict) {
                            val nowMs = SystemClock.uptimeMillis()
                            val clW = clipped.right - clipped.left
                            val clH = clipped.bottom - clipped.top
                            n.setBoxShifted(clamp.left, clamp.top, minOf(frameW, clamp.left + clW), minOf(frameH, clamp.top + clH))
                            n.trackState = ShiftTrack.TrackState.PREDICTED
                            n.predictedFrames++
                            n.lastDx = clamp.left - prevL; n.lastDy = clamp.top - prevT
                            n.signReversed = false
                            n.unverifiedDriftPx += maxOf(abs(n.lastDx), abs(n.lastDy))
                            if (n.holdSinceMs == 0L) n.holdSinceMs = nowMs
                            staleMaskMaxMs = maxOf(staleMaskMaxMs, nowMs - n.holdSinceMs)
                            n.miss++
                            holdCount++
                            predictedCount++
                            tracked.add(n)
                        } else {
                            n.trackState = ShiftTrack.TrackState.LOST
                            if (lostErrors.size < 400) lostErrors.add(n.error)
                        }
                    } else {
                        if (hasZh && n.miss >= InheritancePolicy.MAX_GRACE_MISSES) timeoutClears++
                        n.trackState = ShiftTrack.TrackState.LOST
                        if (lostErrors.size < 400) lostErrors.add(n.error)
                    }
                }
            }
        }

        // 记录逐帧可信位移门禁，供迟到 OCR 累计对齐与绘制门禁使用
        val (frameDx, frameDy, frameTrusted) = when {
            consensus != null -> Triple(consensus.dx, consensus.dy, !motionBudget.exhausted)
            abs(shiftX) < 4 && !motionBudget.exhausted && abs(shift) < 400 && (before == 0 || verifiedItems.size * 2 >= before) ->
                Triple(0, shift, true)
            else -> Triple(0, 0, false)
        }
        lastExpectedDx = consensus?.dx ?: if (frameTrusted) frameDx else 0
        lastExpectedDy = consensus?.dy ?: if (frameTrusted) frameDy else 0
        lastHasExpectedMotion = (consensus != null) || (frameTrusted && (abs(frameDx) >= SlowDragPredictor.SLOW_DRAG_MIN_STEP_PX || abs(frameDy) >= SlowDragPredictor.SLOW_DRAG_MIN_STEP_PX)) || slowDragPredictor.isActive
        shiftHistory.record(ShiftTrack.FrameShiftRecord(seq, t, frameDx, frameDy, frameTrusted, motionBudget.exhausted, winEpoch))
        lastTrustedDx = frameDx
        lastTrustedDy = frameDy
        lastFrameTrusted = frameTrusted
        val kept = ArrayList<Item>()
        tracked.sortedWith(
            compareBy<Item> { it.error >= 0.5f }
                .thenByDescending { translator.cache.containsKey(it.key) }
                .thenBy { it.error }
        ).forEach { n ->
            if (kept.none { overlap(it.box, n.box) }) kept.add(n)
            else if (overlapErrors.size < 400) overlapErrors.add(n.error)
        }
        val sharpFlipY = BlockDrawGate.isSharpFrameSignFlip(prevShift, shift)
        val sharpFlipX = BlockDrawGate.isSharpFrameSignFlip(prevShiftX, shiftX)
        if (abs(shift) >= 300 || abs(shiftX) >= 300 || sharpFlipY || sharpFlipX) {
            // 单帧大位移或剧烈反号振荡：幸存旧块可能已漂移到别的行，标记疑似漂移（反号时同时标记 signReversed）禁止绘制，待停稳 OCR 核验
            if (sharpFlipY || sharpFlipX) slowDragPredictor.reset()
            var marked = 0
            for (n in kept) {
                if (sharpFlipY || sharpFlipX) n.signReversed = true
                if (!n.suspectDrift) { n.suspectDrift = true; marked++ }
            }
            if (marked > 0 && System.currentTimeMillis() - driftLoggedAt > 2000) {
                driftLoggedAt = System.currentTimeMillis()
                L.i("跟踪", "单帧大位移/反号 纵${shift}px 横${shiftX}px(帧seq=${seq},反号=${sharpFlipY || sharpFlipX})，标记疑似漂移旧块 ${marked} 个")
            }
        }
        if (abs(shift) >= 400 || abs(shift - prevShift) >= 300 || abs(shiftX) >= 400) {
            abnormalShift++
            if (shiftSamples.size < 3) shiftSamples.add("seq=$seq 位移${prevShift}->${shift}px")
        }
        prevShift = shift
        prevShiftX = shiftX
        // 滑动中 -> 停稳（连续 2 帧静止确认停稳，快速触发扫描）
        if (abs(shift) >= 4 || abs(shiftX) >= 4 || (slowDragPredictor.isActive && (abs(frameDx) >= SlowDragPredictor.SLOW_DRAG_MIN_STEP_PX || abs(frameDy) >= SlowDragPredictor.SLOW_DRAG_MIN_STEP_PX))) {
            scrolling = true
            settlePending = false
            stillFrames = 0
        } else if (scrolling) {
            stillFrames++
            if (stillFrames >= 2) {
                scrolling = false
                settleAt = SystemClock.uptimeMillis()
                settlePending = true
            }
        }
        items = kept
        // Retained pending new blocks are not in items yet but must block frame-settled.
        val pendingUntranslatedNow = retainedPendingNew.values.flatten()
            .any { k -> (!translator.cache.containsKey(k) || translator.isPartial(k)) && !translator.isGiveUp(k) }
        val hasUntranslatedNow = pendingUntranslatedNow ||
            items.any { (!translator.cache.containsKey(it.displayKey) || translator.isPartial(it.displayKey)) && !translator.isGiveUp(it.key) && !translator.isGiveUp(it.displayKey) }
        if (backoff.onFrameMotion(scrolling, winChanged || winBlocked, frameGridDiff.significant, hasUntranslatedNow)) {
            stability.recordWake(backoff.lastWakeReason)
            confirmTracker.clearAll()
        }
        val nowUptime = SystemClock.uptimeMillis()
        if (nowUptime - stabilityLoggedAt >= 60_000L) {
            stabilityLoggedAt = nowUptime
            L.i("稳定度", "60s汇总：${stability.formatSummary()}")
            stability.resetWindow()
        }
        frames++
        lostTrack += before - tracked.size
        lostOverlap += tracked.size - kept.size
        val tookTrackNs = System.nanoTime() - tTrack
        trackNs += tookTrackNs
        maxTrackNs = maxOf(maxTrackNs, tookTrackNs)
        if (motionBudget.exhausted) budgetStops++
        probeSamples += motionBudget.usedSamples
        if (t - since > 2_000_000_000L) {
            val prepMs = "%.1f".format(java.util.Locale.US, prepNs / frames / 1e6)
            val trkMs = "%.1f".format(java.util.Locale.US, trackNs / frames / 1e6)
            val doneCnt = items.count { translator.cache.containsKey(it.displayKey) }
            L.i("帧", "帧数 $frames(seq=$seq)，预处理均值 ${prepMs}ms，跟踪均值 ${trkMs}ms，最大位移 ${maxShift}px，短暂预测 $predictedCount 次，保活续命 $holdCount 次(超时清场=$timeoutClears/最长滞留=${staleMaskMaxMs}ms/挡可点击=$clickableOverlapBlocks/误拦=$falseBlockCount/$totalLockChecks/行内横切=$inlineSplitTotal/去图标v=$iconVStrippedTotal/单飞去重=${translator.duplicateSuppressedCount()}/白名单保活=$whitelistGenPreserved/禁绘反号=$suppressedSignRev/禁绘低信漂移=$suppressedLowConfDrift/防闪回=$slowDragFlashbackBlocked)，丢失 ${lostTrack + lostOverlap} 块(失跟 $lostTrack/重叠 $lostOverlap)，现有 ${items.size} 块，已译 $doneCnt，缓存 ${translator.cache.size}，跟踪最大 ${"%.1f".format(java.util.Locale.US, maxTrackNs / 1e6)}ms，2D搜索预算触顶 $budgetStops 帧/抽样 $probeSamples 点，迟到作废(链=$dropLateChain/窗=$dropLateWindow)")
            L.perf(L.drawStats(), "，渲染覆盖丢帧 ${Frames.takeOverwritten()} 次")
            if (skipShade + skipUnstable + skipPwd > 0) {
                L.i("识别跳过", "周期内跳过扫描：通知栏=$skipShade 窗口切换=$skipUnstable 密码框=$skipPwd 繁忙=$skipBusy")
            }
            if (lostErrors.isNotEmpty() || overlapErrors.isNotEmpty() || abnormalShift > 0) {
                L.i("跟踪", "周期内失跟误差 ${errDist(lostErrors)}；重叠删除误差 ${errDist(overlapErrors)}；异常位移 $abnormalShift 次${if (shiftSamples.isNotEmpty()) " 样本=${shiftSamples.joinToString("; ")}" else ""}")
            }
            lostErrors.clear(); overlapErrors.clear(); abnormalShift = 0; shiftSamples.clear()
            frames = 0; lostTrack = 0; lostOverlap = 0; holdCount = 0; timeoutClears = 0; staleMaskMaxMs = 0L; prepNs = 0; trackNs = 0; maxShift = 0; since = t
            maxTrackNs = 0; budgetStops = 0; probeSamples = 0; predictedCount = 0; dropLateChain = 0; dropLateWindow = 0
            suppressedSignRev = 0; suppressedLowConfDrift = 0; slowDragFlashbackBlocked = 0; whitelistGenPreserved = 0
            skipShade = 0; skipUnstable = 0; skipBusy = 0; skipPwd = 0
        }
        publish(); schedule()
    }

    private val later = Runnable { lastScan = System.currentTimeMillis(); scan() }
    private var lastScan = 0L
    private fun schedule() {
        io.removeCallbacks(later)
        val hasUntranslated = retainedPendingNew.isNotEmpty() ||
            items.any { (!translator.cache.containsKey(it.displayKey) || translator.isPartial(it.displayKey)) && !translator.isGiveUp(it.key) && !translator.isGiveUp(it.displayKey) }
        val msSince = System.currentTimeMillis() - lastScan
        val delay = backoff.nextDelayMs(settlePending, msSince, hasUntranslated)
        backoff.consumeWakePending()
        io.postDelayed(later, delay)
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
        val sizes = tiers(items.map { it.anchorLine }, freezeForSettled = backoff.settled)
        val scale = app.getSharedPreferences("s", 0).getInt("scale", 100) / 100f
        val drawableItems = items.filter { it ->
            val decision = BlockDrawGate.evaluate(
                BlockDrawGate.BlockDrawState(
                    isFixed = it.isFixed,
                    trackState = it.trackState,
                    matchScore = it.matchScore,
                    rowError = it.error,
                    blockDx = it.lastDx,
                    blockDy = it.lastDy,
                    expectedDx = lastExpectedDx,
                    expectedDy = lastExpectedDy,
                    hasExpectedMotion = lastHasExpectedMotion,
                    suspectDrift = it.suspectDrift,
                    signReversed = it.signReversed,
                    unverifiedDriftPx = it.unverifiedDriftPx
                )
            )
            if (!decision.shouldDraw) {
                when (decision) {
                    BlockDrawGate.DrawDecision.SUPPRESS_SIGN_REVERSED -> suppressedSignRev++
                    BlockDrawGate.DrawDecision.SUPPRESS_SUSPECT_DRIFT,
                    BlockDrawGate.DrawDecision.SUPPRESS_LOW_CONF_DRIFT -> suppressedLowConfDrift++
                    BlockDrawGate.DrawDecision.ALLOW -> Unit
                }
            }
            decision.shouldDraw
        }
        val labels = drawableItems.map {
            // 同一行右侧有别的文字块时不越过它
            val next = drawableItems.filter { o -> o !== it && o.box.left >= it.box.right && o.box.top < it.box.bottom && o.box.bottom > it.box.top }.minOfOrNull { o -> o.box.left - 8 }
            val zh = translator.cache[it.displayKey]
            val fontSize = sizes(it.anchorLine) * scale
            val maxR = minOf(it.box.right + it.room, next ?: width)
            val prep = if (zh != null && it.style.maskSafe) {
                val lk = LayoutKey(it.displayKey, zh, it.box.width(), it.box.height(), (fontSize * 10f).toInt(), it.style.bold, it.style.ink, maxR - it.box.left)
                layoutCache[lk] ?: Label.buildPreparedLayout(zh, it.box.width(), it.box.height(), it.style, fontSize, maxR - it.box.left, it.key).also { p ->
                    layoutCache[lk] = p
                    stability.recordRelayout()
                }
            } else null
            val labelAlpha = if (it.trackState == ShiftTrack.TrackState.PREDICTED) 140 else 255
            Label(Rect(it.box), zh, it.style, fontSize, maxR, it.displayKey, prep, labelAlpha, it.lineBoxes)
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
        busy = true
        val id = ++scanSeq
        val targetW = minOf(width, b.width)
        val shot = shotBuf?.takeIf { !it.isRecycled && it.width == targetW && it.height == b.height } ?: run {
            shotBuf?.let { if (!it.isRecycled) it.recycle() }
            Bitmap.createBitmap(targetW, b.height, Bitmap.Config.ARGB_8888).also {
                shotBuf = it
                shotCanvas = Canvas(it)
            }
        }
        val copyRect = Rect(0, 0, targetW, b.height)
        shotCanvas!!.drawBitmap(b, copyRect, copyRect, null)
        val at = seq
        val atTime = time
        val captureSessionId = sessionId
        val captureWindowEpoch = service.windowEpoch
        val capturePkg = service.activePkgName
        val shotSums = sums.copyOf()
        // 复制一份：后续帧会原地覆盖网格数组，识别结果回来时要用扫描开始时的画面
        val shotGrid = grid?.let { ShiftTrack.Grid(it.w, it.h, it.v.copyOf()) }
        val began = System.currentTimeMillis()
        service.snapshot { snap -> io.post {
        if (closed) { busy = false; if (pendingShotRecycle) { shotBuf?.let { if (!it.isRecycled) it.recycle() }; shotBuf = null; shotCanvas = null; pendingShotRecycle = false }; return@post }
        var fixed = 0
        val ocrBegan = System.currentTimeMillis()
        ocr.process(InputImage.fromBitmap(shot, 0))
            .addOnSuccessListener({ io.post(it) }) { result ->
                val ocrMs = System.currentTimeMillis() - ocrBegan
                val totalMs = System.currentTimeMillis() - began
                val lag = seq - at
                ocrDone++; ocrSumMs += ocrMs; ocrMaxMs = maxOf(ocrMaxMs, ocrMs)
                val curService = OverlayService.instance
                if (closed || captureSessionId != sessionId || curService == null ||
                    curService.windowEpoch != captureWindowEpoch ||
                    (capturePkg != null && curService.activePkgName != null && capturePkg != curService.activePkgName) ||
                    (snap.pkg != null && curService.activePkgName != null && snap.pkg != curService.activePkgName)) {
                    dropLateWindow++
                    L.i("识别", "#$id 跨窗口/会话作废(lag=$lag, 采集时刻=$atTime, 代次=$captureWindowEpoch->${curService?.windowEpoch}) 耗时=${totalMs}ms")
                    return@addOnSuccessListener
                }
                if (shot.width != minOf(width, last!!.width) || shot.height != last!!.height) {
                    L.i("识别", "#$id 尺寸变化丢弃结果 shot=${shot.width}x${shot.height} now=${last!!.width}x${last!!.height} 耗时=${totalMs}ms")
                    return@addOnSuccessListener
                }
                val accShift = shiftHistory.accumulateTrusted(at, seq, captureWindowEpoch)
                if (accShift == null) {
                    dropLateChain++
                    L.i("跟踪", "扫描#$id 滞后位移链不可信，整批作废(lag=$lag, 耗时=${totalMs}ms)，重新调度扫描")
                    schedule()
                    return@addOnSuccessListener
                }
                val live = sums
                sums = shotSums
                val area = snap.content
                lastScrollArea = area
                val avoidRects = OverlayService.avoidRectsSnapshot().map { Rect(it).apply { offset(-service.frameLeft, -service.frameTop) } }
                var rawLines = 0; var dropGarbled = 0; var dropEdge = 0; var dropArea = 0; var dropTiny = 0; var dropOccluded = 0
                var trimLead = 0; var lowContrast = 0
                val filterSamples = ArrayList<String>(3)
                fun filterSample(reason: String, b: Rect, t: String) { if (filterSamples.size < 3) filterSamples.add("$reason${b.toShortString()} ${L.preview(t, 30)}") }
                val garbledSamples = ArrayList<String>(2)
                val isSensitiveCtx = pwd || snap.hasPasswordNode || (wasBlack == true)
                val effectivePkg = capturePkg ?: snap.pkg
                translator.prewarmPackageAsync(effectivePkg, isSensitiveCtx)
                lastActiveLayer = snap.activeLayer
                lastFocusedWinId = snap.focusedWindowId
                val inlineSplitLogs = ArrayList<String>(4)
                var scanInlineSplits = 0
                var scanIconVStripped = 0

                class L1(val text: String, val box: Rect, val style: Style, val strippedIconV: Boolean = false)
                val iconVByBox = HashMap<LineBox, Boolean>()
                val rows = result.textBlocks.flatMap { it.lines }.flatMap { l ->
                    rawLines++
                    val b = l.boundingBox ?: run { dropTiny++; return@flatMap emptyList<L1>() }
                    val elemBoxes = l.elements.mapNotNull { el ->
                        val eb = el.boundingBox ?: return@mapNotNull null
                        InlineSplit.ElemBox(el.text, eb.left, eb.top, eb.right, eb.bottom)
                    }
                    val splitRes = InlineSplit.splitLineByElements(
                        elements = elemBoxes,
                        fallbackText = l.text,
                        fallbackBox = LineBox(b.left, b.top, b.right, b.bottom)
                    )
                    mlkitLinesTotal++
                    if (elemBoxes.size >= 2) {
                        multiElemLinesTotal++
                        val mr = splitRes.maxGapRatio
                        val bucketIdx = when {
                            mr < 0.5f -> 0
                            mr < 1.0f -> 1
                            mr < 1.8f -> 2
                            else -> 3
                        }
                        gapRatioHist[bucketIdx]++
                    }
                    inlineCandidatePairsTotal += splitRes.candidatePairs
                    inlineRejectGapTotal += splitRes.rejectedByGap
                    leadNearMissTotal += splitRes.leadNearMissCount
                    scanInlineSplits += splitRes.splitCount
                    scanIconVStripped += splitRes.iconVStripped
                    trimLead += splitRes.leadTrimmed
                    for (lg in splitRes.splitLogs) if (inlineSplitLogs.size < 4) inlineSplitLogs.add(lg)
                    splitRes.segments.mapNotNull { seg ->
                        val sb = Rect(seg.box.left, seg.box.top, seg.box.right, seg.box.bottom)
                        if (garbled(seg.text)) {
                            dropGarbled++
                            if (garbledSamples.size < 2) garbledSamples.add(L.preview(seg.text, 50))
                            return@mapNotNull null
                        }
                        if (avoidRects.isNotEmpty() && isOccludedByOverlay(sb, avoidRects)) { dropOccluded++; filterSample("遮挡", sb, seg.text); return@mapNotNull null }
                        if (sb.top <= 3 || sb.bottom >= shot.height - 3) { dropEdge++; filterSample("贴边", sb, seg.text); return@mapNotNull null }
                        if (area != null && area.contains(sb.centerX(), sb.centerY()) && (sb.top <= area.top + 6 || sb.bottom >= area.bottom - 6)) { dropArea++; filterSample("滚边", sb, seg.text); return@mapNotNull null }
                        val r = Rect(sb)
                        if (!r.intersect(0, 0, width, shot.height) || r.height() < 8) { dropTiny++; return@mapNotNull null }
                        val st = Style.sample(shot, r)
                        if (st.lowContrast) lowContrast++
                        if (seg.strippedTrailingIconV) iconVByBox[LineBox(r.left, r.top, r.right, r.bottom)] = true
                        L1(seg.text, r, st, seg.strippedTrailingIconV)
                    }
                }.sortedWith(compareBy({ it.box.top }, { it.box.left }))
                inlineSplitTotal += scanInlineSplits
                iconVStrippedTotal += scanIconVStripped
                // 按组中位行高（容差 30%）、颜色与连续粗细差、左对齐及行距合并正文段落
                val merged = mergeParagraphLines(rows.map { MergeInput(it.text, LineBox(it.box.left, it.box.top, it.box.right, it.box.bottom), it.style) })
                val splitGap = merged.splitGap
                val splitSize = merged.splitSize
                val splitStyle = merged.splitStyle
                val splitIndent = merged.splitIndent
                val splitSamples = merged.splitSamples
                val groups = merged.groups.map { grp -> grp.map { m -> L1(m.text, Rect(m.box.left, m.box.top, m.box.right, m.box.bottom), m.style, iconVByBox[m.box] == true) } }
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
                    val usedA11yInGroup = HashSet<String>()
                    var text = whole ?: g.joinToString(" ") { row ->
                        val matched = exact(row.box, row.text)
                        if (matched != null && usedA11yInGroup.add(matched)) {
                            fixed++; rowFixed++; matched
                        } else row.text
                    }
                    if (whole != null) fixed++ else if (rowFixed == 0) recordMiss(r, joined)
                    if (text.count { it in 'a'..'z' || it in 'A'..'Z' } < 3) { dropNoAlpha++; filterSample("少字", r, text); return@mapNotNull null }
                    text = text.replace('\n', ' ').replace(Regex("""\bAl\b(?= (?i:art|services|headhunter|video|agent|model))"""), "AI")
                    text = DuplicateSentenceGuard.dedupConsecutive(text)
                    val normKey = CacheKeys.losslessNormKey(text)
                    if (normKey.isEmpty()) return@mapNotNull null
                    val lb = LineBox(r.left, r.top, r.right, r.bottom)
                    val clickability = InheritancePolicy.resolveClickability(lb, snap.nodeMetas)
                    val strippedV = g.any { it.strippedIconV }
                    // 统一检索管线：1. exact (内存) -> 2. norm (SQLite 磁盘) -> 3. 会话内区域门控 fuzzy（绝不回写磁盘、绝不链式传递）
                    val exactHit = translator.lookupExactOrDisk(normKey, text)
                    val displayKey = if (exactHit != null) {
                        normKey
                    } else {
                        sessionFuzzy.findMatch(
                            candidateRaw = text,
                            candidateBox = lb,
                            windowEpoch = captureWindowEpoch,
                            sessionId = captureSessionId,
                            sourceLang = "en",
                            hasTranslation = { translator.cache.containsKey(it) }
                        )?.normKey ?: normKey
                    }
                    val heights = g.map { it.box.height() }.sorted()
                    val grpStyle = mergeGroupStyle(g.map { it.style }).withLargeMaskCheck(r.width(), r.height(), width, shot.height)
                    if (!grpStyle.maskSafe) {
                        stability.recordMaskSkipped(grpStyle.largeWhiteSuspicious)
                        if (grpStyle.largeWhiteSuspicious) {
                            L.i("白块自检", "拦截异常大面积纯白遮罩 ${r.toShortString()} conf=${"%.2f".format(Locale.US, grpStyle.paperConfidence)}，改为露出原文")
                        }
                    }
                    Item(
                        key = normKey,
                        text = text,
                        box = r,
                        sig = signature(r),
                        style = grpStyle,
                        line = heights[heights.size / 2].toFloat(),
                        room = Style.room(shot, r, width, grpStyle.paper),
                        displayKey = displayKey,
                        windowEpoch = captureWindowEpoch,
                        layerId = snap.activeLayer,
                        focusId = snap.focusedWindowId,
                        appPkg = effectivePkg,
                        clickability = clickability,
                        lineBoxes = g.map { LineBox(it.box.left, it.box.top, it.box.right, it.box.bottom) },
                        strippedIconV = strippedV
                    ).also { n ->
                        n.patch = shotGrid?.let { ShiftTrack.extract(it, r.left, r.top, r.right, r.bottom) }
                    }
                }
                totalFixed += fixed; totalMiss += missNoBox + missLen + missSim
                sums = live
                val whole = found.filter { n -> found.none { m ->
                    m !== n && m.key.length > n.key.length && m.key.contains(n.key) &&
                        Rect.intersects(Rect(m.box).apply { inset(0, -(n.line * 2).toInt()) }, n.box) } }
                val subDedup = found.size - whole.size
                val now = last!!
                val (accDx, accDy) = accShift
                val catchupBudget = ShiftTrack.frameBudget()
                val trackedNow = ArrayList<Item>(whole.size)
                for ((idx, item) in whole.withIndex()) {
                    val cap = ShiftTrack.perBlockBudget(catchupBudget.remainingSamples, whole.size - idx, floorSamples = 6_000, ceilingSamples = 16_000)
                    if (relocalizeLateOcr(now, item, accDx, accDy, catchupBudget.child(cap))) {
                        item.regionId = if (area == null || area.contains(item.box.centerX(), item.box.centerY())) 1 else 0
                        item.trackState = ShiftTrack.TrackState.VERIFIED
                        item.predictedFrames = 0
                        trackedNow.add(item)
                    }
                }
                if (catchupBudget.exhausted) L.i("跟踪", "扫描#$id 延迟回定位预算触顶，lag=$lag，块=${whole.size}，抽样=${catchupBudget.usedSamples}点")
                val dropMoved = whole.size - trackedNow.size
                // 继承方向状态机（完成截断规则补全）：
                // 区分 normKey 与块/遮罩身份，严禁覆盖可点击/未知可点击元素，严禁拉伸旧遮罩或按英文比例切中文，
                // 大位移/suspectDrift 关闭包含率兜底，重翻占位仅限确认 OCR 抖动。
                val lockSamples = ArrayList<String>(3)
                val staleBlocks = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Item, Boolean>())
                val staleSegs = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Item, Boolean>())
                val transitionPending = ArrayList<Item>()
                var deferStale = 0
                val shiftMag = maxOf(abs(accDx), abs(accDy), abs(shift), abs(shiftX))

                val accepted = trackedNow.filter { n ->
                    val nId = n.toIdentity(translator.cache.containsKey(n.displayKey)).copy(sessionId = captureSessionId)
                    val blockers = items.filter {
                        Rect.intersects(it.box, n.box) &&
                            translator.cache.containsKey(it.displayKey) &&
                            !(lag == 0 && it.trackState == ShiftTrack.TrackState.PREDICTED)
                    }
                    if (blockers.isEmpty()) return@filter true
                    var blocked = false
                    val scanUptimeMs = SystemClock.uptimeMillis()
                    for (old in blockers) {
                        totalLockChecks++
                        val oldId = old.toIdentity(true).copy(sessionId = captureSessionId)
                        val regionDiff = StabilizePolicy.computeRegionDiff(lastCommittedGrid, shotGrid, old.anchorBox)
                        val fastDynamicExit = scrolling || lag > 0 ||
                            regionDiff >= StabilizePolicy.REGION_DIFF_CHANGED_THRESHOLD ||
                            old.windowEpoch != captureWindowEpoch ||
                            old.layerId != snap.activeLayer ||
                            old.focusId != snap.focusedWindowId

                        // 1. 静止基准框死区：相对已提交 anchorBox 判断，同步锁 Y/高/宽/行高，防止 1-2px 累积漂移与整屏重排
                        val sameTextOrOcrJitter = (old.key == n.key) || CacheKeys.isSafeFuzzyMatch(
                            n.text, old.text,
                            candidateStrippedIconV = n.strippedIconV,
                            existingStrippedIconV = old.strippedIconV
                        )
                        if (!fastDynamicExit && sameTextOrOcrJitter &&
                            StabilizePolicy.isWithinAnchorDeadzone(old.anchorBox, old.anchorLine, nId.box, n.line)
                        ) {
                            old.miss = 0
                            old.holdSinceMs = 0L
                            confirmTracker.reset(old.blockId)
                            stability.recordDeadzoneSuppressed(n.box.top - old.anchorBox.top)
                            stability.recordTrackedKept()
                            blocked = true
                            continue
                        }

                        val siblings = trackedNow.filter { s ->
                            InheritancePolicy.containmentRatio(LineBox(s.box.left, s.box.top, s.box.right, s.box.bottom), oldId.box) >= InheritancePolicy.CONTAINMENT_THRESHOLD
                        }.map { it.toIdentity(translator.cache.containsKey(it.displayKey)).copy(sessionId = captureSessionId) }
                        val newAreaHasClickable = n.clickability == InheritancePolicy.Clickability.CLICKABLE ||
                            snap.nodeMetas.any { m ->
                                (m.clickable || m.focusable || m.buttonSemantic) &&
                                    InheritancePolicy.containmentRatio(m.box, nId.box) >= 0.5f &&
                                    InheritancePolicy.containmentRatio(m.box, oldId.box) < 0.5f
                            }

                        // 2. 静止期单帧数字冲突保护：底图未变时要求双门限确认，避免 83.6万/亿/836亿 来回漂移
                        if (!fastDynamicExit && !newAreaHasClickable && NumberSafety.hasNumberConflict(old.text, n.text)) {
                            val confirmed = confirmTracker.observe(
                                incumbentBlockId = old.blockId,
                                candidateSig = "num:${n.key}",
                                nowUptimeMs = scanUptimeMs,
                                minCount = StabilizePolicy.NUMBER_CONFIRM_MIN_COUNT,
                                minElapsedMs = StabilizePolicy.NUMBER_CONFIRM_MIN_MS
                            )
                            if (!confirmed) {
                                old.miss = 0
                                old.holdSinceMs = 0L
                                stability.recordNumConflictDeferred()
                                blocked = true
                                continue
                            }
                        }

                        val decision = InheritancePolicy.evaluate(
                            oldBlock = oldId,
                            newBlock = nId,
                            siblingsInsideOld = siblings,
                            displacementVerified = true,
                            shiftMagnitudePx = shiftMag,
                            newAreaHasClickable = newAreaHasClickable
                        )
                        val newInOld = InheritancePolicy.containmentRatio(nId.box, oldId.box)
                        val oldInNew = InheritancePolicy.containmentRatio(oldId.box, nId.box)
                        val isTopologyChange = (newInOld >= InheritancePolicy.CONTAINMENT_THRESHOLD || oldInNew >= InheritancePolicy.CONTAINMENT_THRESHOLD) && !sameTextOrOcrJitter

                        when (decision.action) {
                            InheritancePolicy.Action.KEEP_OLD_SAME_TEXT,
                            InheritancePolicy.Action.HOLD_OLD_BLOCK_NEW -> {
                                old.miss = 0
                                old.holdSinceMs = 0L
                                stability.recordTrackedKept()
                                blocked = true
                                if (lockSamples.size < 3) lockSamples.add("${n.box.toShortString()} 新=${L.preview(n.text, 24)} ${decision.reason} 旧=${L.preview(old.text, 24)}")
                            }
                            InheritancePolicy.Action.REANCHOR_OLD_TO_NEW_POS -> {
                                if (!fastDynamicExit) {
                                    val posOk = confirmTracker.observe(
                                        incumbentBlockId = old.blockId,
                                        candidateSig = "pos:${n.box.left},${n.box.top},${n.box.width()},${n.box.height()}",
                                        nowUptimeMs = scanUptimeMs,
                                        minCount = StabilizePolicy.POS_CONFIRM_MIN_COUNT,
                                        minElapsedMs = StabilizePolicy.POS_CONFIRM_MIN_MS
                                    )
                                    if (!posOk) {
                                        old.miss = 0
                                        old.holdSinceMs = 0L
                                        stability.recordDeadzoneSuppressed(n.box.top - old.anchorBox.top)
                                        blocked = true
                                        continue
                                    }
                                }
                                // 慢拖防闪回：迟到 OCR 若把已向前拖动的旧块往回拉，拒绝回锚保持单调前沿
                                if (!old.isFixed && slowDragPredictor.wouldFlashBack(old.box.left, old.box.top, n.box.left, n.box.top)) {
                                    old.miss = 0
                                    old.holdSinceMs = 0L
                                    slowDragFlashbackBlocked++
                                    stability.recordTrackedKept()
                                    blocked = true
                                    continue
                                }
                                old.box.set(n.box)
                                old.lineBoxes = n.lineBoxes // adopt fresh per-line coords
                                old.anchorBox = LineBox(n.box.left, n.box.top, n.box.right, n.box.bottom)
                                old.anchorLine = n.line
                                old.miss = 0
                                old.holdSinceMs = 0L
                                old.suspectDrift = false
                                old.signReversed = false
                                old.unverifiedDriftPx = 0
                                stability.recordTrackedKept()
                                blocked = true
                            }
                            InheritancePolicy.Action.ALLOW_NEW_DO_NOT_COVER -> {
                                // 可点击块留快出口，不压按钮；不可点击且静止期的未知碎片拆合走双门限拓扑黏性
                                if (!fastDynamicExit && !newAreaHasClickable && n.clickability != InheritancePolicy.Clickability.CLICKABLE && isTopologyChange) {
                                    val topoOk = confirmTracker.observe(
                                        incumbentBlockId = old.blockId,
                                        candidateSig = "topo:${n.key}",
                                        nowUptimeMs = scanUptimeMs,
                                        minCount = StabilizePolicy.TOPOLOGY_CONFIRM_MIN_COUNT,
                                        minElapsedMs = StabilizePolicy.TOPOLOGY_CONFIRM_MIN_MS
                                    )
                                    if (!topoOk) {
                                        old.miss = 0
                                        old.holdSinceMs = 0L
                                        stability.recordTopologySuppressed()
                                        blocked = true
                                        continue
                                    }
                                    stability.recordTopologySwitch()
                                }
                                staleBlocks.add(old)
                                staleSegs.add(n)
                            }
                            InheritancePolicy.Action.TRANSITION_KEEP_OLD_BOX_EXPOSE_NEW_AREA -> {
                                // 新 ⊇ 旧：静止期走双门限防拆合弹跳；绝不把整句译文贴到半句碎片
                                if (!fastDynamicExit && !newAreaHasClickable) {
                                    val topoOk = confirmTracker.observe(
                                        incumbentBlockId = old.blockId,
                                        candidateSig = "merge:${n.key}",
                                        nowUptimeMs = scanUptimeMs,
                                        minCount = StabilizePolicy.TOPOLOGY_CONFIRM_MIN_COUNT,
                                        minElapsedMs = StabilizePolicy.TOPOLOGY_CONFIRM_MIN_MS
                                    )
                                    if (!topoOk) {
                                        old.miss = 0
                                        old.holdSinceMs = 0L
                                        stability.recordTopologySuppressed()
                                        blocked = true
                                        continue
                                    }
                                    stability.recordTopologySwitch()
                                }
                                if (translator.cache.containsKey(n.displayKey)) {
                                    staleBlocks.add(old)
                                    staleSegs.add(n)
                                } else {
                                    transitionPending.add(n)
                                    blocked = true
                                }
                            }
                            InheritancePolicy.Action.CLEAR_OLD_AND_ACCEPT_NEW -> {
                                if (!fastDynamicExit && !newAreaHasClickable && isTopologyChange) {
                                    val topoOk = confirmTracker.observe(
                                        incumbentBlockId = old.blockId,
                                        candidateSig = "clear:${n.key}",
                                        nowUptimeMs = scanUptimeMs,
                                        minCount = StabilizePolicy.TOPOLOGY_CONFIRM_MIN_COUNT,
                                        minElapsedMs = StabilizePolicy.TOPOLOGY_CONFIRM_MIN_MS
                                    )
                                    if (!topoOk) {
                                        old.miss = 0
                                        old.holdSinceMs = 0L
                                        stability.recordTopologySuppressed()
                                        blocked = true
                                        continue
                                    }
                                    stability.recordTopologySwitch()
                                }
                                if (lag > 0 && InheritancePolicy.shouldKeepOldMaskDuringRetranslate(old.text, n.text)) {
                                    deferStale++
                                    blocked = true
                                } else {
                                    staleBlocks.add(old)
                                    staleSegs.add(n)
                                }
                            }
                            InheritancePolicy.Action.NO_INHERITANCE -> {
                                // 独立放行，不继承
                            }
                        }
                    }
                    !blocked
                }
                val dropLocked = trackedNow.size - accepted.size
                val replacing = accepted.filter { n -> n !in staleSegs && items.any { translator.cache.containsKey(it.displayKey) && Rect.intersects(it.box, n.box) } }
                val waiting = replacing.filter { it.key !in unconfirmed }
                unconfirmed = replacing.map { it.key }.toSet()
                if (waiting.isNotEmpty()) { L.i("确认帧", "扫描#$id ${waiting.size} 段待复核"); schedule() }
                // 重翻占位策略：仅在确认 OCR 抖动时才保留旧遮罩占位；语义可能变化或不确定时直接撤掉旧遮罩露出原文
                val ready = accepted.filter { it !in waiting }.filter { n ->
                    translator.cache.containsKey(n.displayKey) ||
                        items.none { old ->
                            translator.cache.containsKey(old.displayKey) &&
                                Rect.intersects(old.box, n.box) &&
                                InheritancePolicy.shouldKeepOldMaskDuringRetranslate(old.text, n.text)
                        }
                }
                // 104 P1-3：改替换路径保留旧块——新块还没译出且旧块已上屏锁定时，旧块不撤，
                // 新块先不进 items（翻译请求照发），译出后再替换；保留有 1500ms 硬上限，窗口变了不保留。
                val nowRetainMs = SystemClock.uptimeMillis()
                var retainedOld = 0
                var retainedExpired = 0
                fun shouldRetainOld(old: Item, newBlocks: List<Item>): Boolean {
                    if (!translator.cache.containsKey(old.displayKey) || translator.isPartial(old.displayKey)) return false
                    // 1500ms hard cap checked first: no exit path may extend retention.
                    retainedOldSince[old.blockId]?.let { since0 ->
                        if (RetainPolicy.expired(since0, nowRetainMs)) {
                            retainedExpired++
                            retainedExit("expired_1500ms", old.blockId, nowRetainMs)
                            return false
                        }
                    }
                    if (!RetainPolicy.clickabilityAllows(old.clickability)) {
                        retainedExit(if (old.clickability == InheritancePolicy.Clickability.CLICKABLE) "clickable" else "unknown_clickable", old.blockId, nowRetainMs); return false
                    }
                    if (old.trackState == ShiftTrack.TrackState.PREDICTED) { retainedExit("predicted", old.blockId, nowRetainMs); return false }
                    if (old.windowEpoch != captureWindowEpoch) { retainedExit("window", old.blockId, nowRetainMs); return false }
                    if (old.layerId != snap.activeLayer) { retainedExit("layer", old.blockId, nowRetainMs); return false }
                    if (old.focusId != snap.focusedWindowId) { retainedExit("focus", old.blockId, nowRetainMs); return false }
                    val overlapping = newBlocks.filter { Rect.intersects(it.box, old.box) }
                    if (overlapping.isEmpty()) { retainedExit("gone", old.blockId, nowRetainMs); return false }
                    if (overlapping.any { !RetainPolicy.clickabilityAllows(it.clickability) }) {
                        retainedExit(if (overlapping.any { it.clickability == InheritancePolicy.Clickability.CLICKABLE }) "new_clickable" else "new_unknown_clickable", old.blockId, nowRetainMs); return false
                    }
                    if (overlapping.any { it.trackState == ShiftTrack.TrackState.PREDICTED }) { retainedExit("new_predicted", old.blockId, nowRetainMs); return false }
                    if (overlapping.all { translator.cache.containsKey(it.displayKey) && !translator.isPartial(it.displayKey) }) {
                        retainedExit("translated", old.blockId, nowRetainMs)
                        return false
                    }
                    if (lag == 0 && overlapping.none { isSameOrCoveringSource(old.text, it.text, old.suspectDrift) }) {
                        retainedExit("content_changed", old.blockId, nowRetainMs)
                        return false
                    }
                    val since = retainedOldSince.getOrPut(old.blockId) { nowRetainMs }
                    retainedOld++
                    retainedPendingNew[old.blockId] = overlapping.map { it.key }
                    // Hard-cap wake even without new frames/scans. If a scan is busy at expiry,
                    // keep retrying every 100ms until it runs — never abandon the 1500ms cap.
                    if (since == nowRetainMs) {
                        val blockId = old.blockId
                        lateinit var tick: Runnable
                        tick = Runnable {
                            val since0 = retainedOldSince[blockId]
                            when (RetainPolicy.timerAction(closed, since0 != null, busy,
                                since0 ?: 0L, SystemClock.uptimeMillis())) {
                                RetainPolicy.TimerAction.STOP -> Unit
                                RetainPolicy.TimerAction.RETRY_BUSY -> io.postDelayed(tick, 100L)
                                RetainPolicy.TimerAction.SCAN -> scan()
                                RetainPolicy.TimerAction.FORCE_EXIT -> {
                                    // Busy or not: drop the retained old block now, publish,
                                    // then scan when free so deferred new blocks can enter.
                                    items = items.filter { it.blockId != blockId }
                                    retainedExit("expired_1500ms", blockId, SystemClock.uptimeMillis())
                                    publish()
                                    if (busy) io.postDelayed({ if (!closed && !busy) scan() }, 100L) else scan()
                                }
                            }
                        }
                        io.postDelayed(tick, 1550L)
                    }
                    return true
                }
                val staleReadyAll = accepted.filter { it in staleSegs }
                val candidateNew = ready + staleReadyAll
                val retainedOldBlocks = items.filter { old ->
                    (old in staleBlocks || candidateNew.any { Rect.intersects(it.box, old.box) }) &&
                        shouldRetainOld(old, candidateNew)
                }
                val retainedSet = retainedOldBlocks.toSet()
                // 被保留旧块挡住的未译新块本轮不进 items，避免与旧块叠画；译出后下轮替换
                // Overlap connected component: defer every new block touching a retained old
                // block (translated or not), expanded transitively, so partial new
                // translations never overdraw the retained old block.
                val deferredSet = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Item, Boolean>())
                var grew = true
                while (grew) {
                    grew = false
                    for (n in candidateNew) {
                        if (n in deferredSet) continue
                        if (retainedOldBlocks.any { Rect.intersects(it.box, n.box) } ||
                            deferredSet.any { Rect.intersects(it.box, n.box) }) {
                            deferredSet.add(n); grew = true
                        }
                    }
                }
                val deferredNew = candidateNew.filter { it in deferredSet }
                val readyFinal = ready.filter { it !in deferredNew }
                val staleReady = staleReadyAll.filter { it !in deferredNew }
                val staleRemoved = items.count { it in staleBlocks && it !in retainedSet }
                // 每块替换次数：新块真正替换旧块时计数
                for (n in readyFinal + staleReady) {
                    if (items.any { old -> old !in retainedSet && Rect.intersects(old.box, n.box) && translator.cache.containsKey(old.displayKey) }) {
                        n.replaceCount = stability.recordBlockReplace(n.key)
                    }
                }
                items = items.filter { old -> old in retainedSet || (old !in staleBlocks && staleReady.none { Rect.intersects(it.box, old.box) } && readyFinal.none { Rect.intersects(it.box, old.box) }) } + readyFinal.filter { r -> staleReady.none { Rect.intersects(it.box, r.box) } } + staleReady
                run {
                    val liveIds = items.map { it.blockId }.toSet()
                    for (deadId in retainedOldSince.keys.filter { it !in liveIds }) {
                        retainedExit("gone", deadId, SystemClock.uptimeMillis())
                    }
                    retainedPendingNew.keys.retainAll(liveIds)
                }
                // 仅将原始精确已译块写入会话内 fuzzy 索引（绝不写入 fuzzy 别名，杜绝 A≈B, B≈C 链式传递）
                for (it in items) {
                    if (!it.isFuzzyAlias && translator.cache.containsKey(it.key)) {
                        sessionFuzzy.putOriginal(
                            SessionFuzzyIndex.Entry(
                                blockId = it.blockId,
                                normKey = it.key,
                                rawText = it.text,
                                box = LineBox(it.box.left, it.box.top, it.box.right, it.box.bottom),
                                windowEpoch = it.windowEpoch,
                                sessionId = captureSessionId,
                                textVersion = it.textVersion
                            )
                        )
                    }
                }
                if (lag == 0) for (n in trackedNow) for (old in items) if ((old.suspectDrift || old.signReversed) && Rect.intersects(old.box, n.box) && CacheKeys.losslessNormKey(old.text) == CacheKeys.losslessNormKey(n.text)) {
                    old.suspectDrift = false
                    old.signReversed = false
                    old.unverifiedDriftPx = 0
                }
                if (deferStale > 0) schedule()
                // 仅对未命中 fuzzy 别名的精确 normKey 发起翻译请求（模糊匹配不进单飞锁）
                val toTranslate = LinkedHashMap<String, String>()
                for (it in (accepted + transitionPending + items)) {
                    if (!it.isFuzzyAlias && (!translator.cache.containsKey(it.displayKey) || translator.isPartial(it.displayKey))) {
                        // partial parents re-enter queue; sentence give-up/cooldown gates inside Translator
                        toTranslate[it.key] = it.text
                    }
                }
                if (backoff.settled) stability.recordSettledScan()
                // 提交变更只算已译上屏的新段；未译段反复被采用不算变更，否则静止永不达成
                val committedChanges = readyFinal.size + staleReady.size // 103-comparable count
                val committedTranslated = (readyFinal + staleReady).count { translator.cache.containsKey(it.displayKey) && !translator.isPartial(it.displayKey) }
                if (committedChanges > 0) {
                    repeat(committedChanges) { stability.recordActualReplace() }
                    lastCommittedGrid = shotGrid
                } else if (lastCommittedGrid == null) {
                    lastCommittedGrid = shotGrid
                }
                if (toTranslate.isNotEmpty()) stability.recordEnqueuedNew(toTranslate.size)
                val pendingUntranslated = retainedPendingNew.values.flatten().any { k -> !translator.cache.containsKey(k) && !translator.isGiveUp(k) }
                val hasUntranslatedAfter = pendingUntranslated ||
                    items.any { (!translator.cache.containsKey(it.displayKey) || translator.isPartial(it.displayKey)) && !translator.isGiveUp(it.key) && !translator.isGiveUp(it.displayKey) }
                backoff.onScanFinished(
                    committedChanges > 0 || staleRemoved > 0, hasUntranslatedAfter, committedTranslated,
                    deferredCount = deferredNew.size + retainedOld,
                    hasPartial = items.any { translator.isPartial(it.displayKey) }
                )
                confirmTracker.pruneStale(SystemClock.uptimeMillis())
                translator.request(toTranslate, id, effectivePkg, isSensitiveCtx)
                val sampleNote = buildString {
                    if (garbledSamples.isNotEmpty()) append(" 乱码样本=${garbledSamples.joinToString("; ")}")
                    if (splitSamples.isNotEmpty()) append(" 断行样本=${splitSamples.joinToString("; ")}")
                    if (inlineSplitLogs.isNotEmpty()) append(" 横切样本=${inlineSplitLogs.joinToString("; ")}")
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
                if (!backoff.settled) stability.recordNotSettled(backoff.whyNotSettled(hasUntranslatedAfter, committedChanges > 0))
                L.i("锁定", "扫描#$id 采用新段 ${readyFinal.size}，等待替换 ${accepted.size - readyFinal.size}，子串去重 $subDedup，滞后失跟 $dropMoved，锁定拦截 $dropLocked，错行解锁=${staleRemoved}(采纳${staleReady.size})，错行待确认=${deferStale}，保留旧块=$retainedOld(过期$retainedExpired/待译新块=${retainedPendingNew.values.sumOf { it.size }}/退出=${retainedExitSummary()}) 已译提交=$committedTranslated 放弃=${translator.giveUpCount()} 静止=${backoff.settled}(${backoff.whyNotSettled(hasUntranslatedAfter, committedChanges > 0)})，现有 ${items.size}$lockNote")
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
            .addOnFailureListener({ io.post(it) }) { L.e("识别失败", "扫描#$id", it) }
            .addOnCompleteListener({ io.post(it) }) { busy = false; if (pendingShotRecycle) { shotBuf?.let { if (!it.isRecycled) it.recycle() }; shotBuf = null; shotCanvas = null; pendingShotRecycle = false }; if (settlePending || at != seq || backoff.wakePending) schedule() }
        } }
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
    private fun tiers(lines: List<Float>, freezeForSettled: Boolean = false): (Float) -> Float {
        // 已建立档位后，静止 settled 期间或只剩 1~3 行的过渡帧不更新档位，避免局部 2px 抖动引发整屏重排
        val frozen = lines.isNotEmpty() && small > 0f && (freezeForSettled || lines.size < 4)
        if (frozen && System.currentTimeMillis() - tierFrozenLoggedAt > 3000) {
            tierFrozenLoggedAt = System.currentTimeMillis()
            L.i("字号档", "${if (freezeForSettled) "静止冻结" else "少样本冻结"}：本帧行高 ${lines.size} 个，保持 小档 ${"%.1f".format(Locale.US, small)} 大档 ${"%.1f".format(Locale.US, large)}")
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
        val useW = minOf(b.width, if (width > 0) width else b.width)
        val gw = maxOf(1, (useW + ShiftTrack.STEP - 1) / ShiftTrack.STEP)
        val gh = maxOf(1, (b.height + ShiftTrack.STEP - 1) / ShiftTrack.STEP)
        val old = grid
        val gv = if (old != null && old.w == gw && old.h == gh) old.v else IntArray(gw * gh)
        for (y in 0 until b.height) {
            b.getPixels(row, 0, b.width, 0, y, b.width, 1)
            var s = 0; var k = y * cols
            sums[k] = 0
            for (x in 0 until b.width - 3 step 4) { s += (row[x] shr 8) and 255; sums[++k] = s }
            if (y % ShiftTrack.STEP == 0) {
                val gy = y / ShiftTrack.STEP
                if (gy < gh) {
                    val base = gy * gw
                    var gx = 0; var x = 0
                    while (gx < gw) { gv[base + gx] = (row[x] shr 8) and 255; gx++; x += ShiftTrack.STEP }
                }
            }
        }
        grid = ShiftTrack.Grid(gw, gh, gv)
    }

    /** 比较前后两帧的整列亮度，估计整屏横向位移。只作为文字块横向搜索的提示，单块是否横移仍由二维样本决定。 */
    private fun estimateShiftX() {
        val g = grid ?: return
        val now = ShiftTrack.columnProfile(g)
        shiftX = if (colProfile.size == now.size) ShiftTrack.estimateProfileShift(colProfile, now, 600) else 0
        colProfile = now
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
    private fun rowSum(r: Rect, y: Int): Int {
        // 横向滑出屏幕时 left 可能为负、right 可能超出，夹紧下标避免越界
        val hi = cols - 1
        val a = (r.left / 4).coerceIn(0, hi)
        val b = (r.right / 4).coerceIn(0, hi)
        return sums[y * cols + b] - sums[y * cols + a]
    }
    private fun signature(r: Rect) = IntArray(r.height()) { rowSum(r, r.top + it) }

    private fun nearlySame(n: Item): Boolean {
        val r = n.box
        val g = grid
        val p = n.patch
        if (g != null && p != null && !p.flat) {
            val s = ShiftTrack.score(g, p, r.left, r.top, 0, 0, 0.3f)
            return s >= 0f && s <= 30f
        }
        if (r.top < 0 || r.bottom > (if (cols > 0) sums.size / cols else 0) || (r.top + n.sig.size) * cols > sums.size) return false
        var diff = 0L
        for (i in n.sig.indices) diff += abs(rowSum(r, r.top + i) - n.sig[i])
        return diff < n.sig.size.toLong() * ((r.width() + 3) / 4) * 8 * 3 / 2
    }

    private fun track(b: Bitmap, it: Item, maxSearch: Int = 600, budget: ShiftTrack.SearchBudget): Boolean {
        val r = it.box
        val frameW = minOf(b.width, if (width > 0) width else b.width)
        val frameH = b.height
        // 大部分已经滑出左右边缘：不再保留，避免遮罩停在边上
        val visW = minOf(r.right, frameW) - maxOf(r.left, 0)
        if (r.width() <= 0 || visW < r.width() * 0.35f) return false
        if (r.bottom <= 0 || r.top >= frameH) return false
        val verticalDy = trackVertical(b, it, maxSearch)
        val g = grid
        val p = it.patch
        if (g == null || p == null) {
            if (verticalDy == null) return false
            it.moveTo(r.left, verticalDy)
            return true
        }
        val m = ShiftTrack.track(g, p, r.left, r.top, r.right, r.bottom, verticalDy?.let { it - r.top }, shiftX, shift, maxSearch, frameW, frameH, budget)
        if (!m.ok) {
            // 二维样本没找到可靠位置时，保持原来的纵向结果，避免纵向滚动退化
            if (verticalDy != null) {
                if (shiftX != 0) it.suspectDrift = true
                it.moveTo(r.left, verticalDy)
                return true
            }
            return false
        }
        val nl = r.left + m.dx
        val nt = r.top + m.dy
        val visAfter = minOf(nl + r.width(), frameW) - maxOf(nl, 0)
        if (visAfter < r.width() * 0.35f || nt + r.height() <= 0 || nt >= frameH) return false
        it.moveTo(nl, nt)
        return true
    }

    /**
     * 迟到 OCR 对齐与局部验证：
     * 先按可信累计位移 (accDx, accDy) 预对齐（固定栏也尝试原位 0,0），再做小半径局部验证（maxSearch=24），
     * 不再做 600px 全局盲搜。
     */
    private fun relocalizeLateOcr(
        b: Bitmap,
        it: Item,
        accDx: Int,
        accDy: Int,
        budget: ShiftTrack.SearchBudget
    ): Boolean {
        val r = it.box
        val frameW = minOf(b.width, if (width > 0) width else b.width)
        val frameH = b.height
        val g = grid
        val p = it.patch
        if (g == null || p == null || p.flat) {
            val nl = r.left + accDx
            val nt = r.top + accDy
            val visAfter = minOf(nl + r.width(), frameW) - maxOf(nl, 0)
            if (r.width() <= 0 || visAfter < r.width() * 0.35f || nt + r.height() <= 0 || nt >= frameH) return false
            it.moveTo(nl, nt)
            return true
        }
        // 1) 原位（固定栏）或累计位移处直接验证
        val sAcc = ShiftTrack.score(g, p, r.left, r.top, accDx, accDy)
        if (sAcc in 0f..ShiftTrack.GOOD) {
            val nl = r.left + accDx; val nt = r.top + accDy
            val visAfter = minOf(nl + r.width(), frameW) - maxOf(nl, 0)
            if (visAfter >= r.width() * 0.35f && nt + r.height() > 0 && nt < frameH) {
                it.moveTo(nl, nt)
                return true
            }
            return false
        }
        if (accDx != 0 || accDy != 0) {
            val s0 = ShiftTrack.score(g, p, r.left, r.top, 0, 0, 0.2f)
            // 仅当原位极高置信命中且明显优于累计位移处，才判为固定栏，防止慢拖迟到 OCR 弱匹配闪回旧位置
            if (s0 in 0f..6.0f && (sAcc < 0f || s0 < sAcc - 2.0f)) {
                it.isFixed = true
                return true
            }
        }
        // 2) 以累计位移为原点做紧局部验证（半径 24px）
        val baseL = r.left + accDx
        val baseT = r.top + accDy
        val baseR = r.right + accDx
        val baseB = r.bottom + accDy
        val m = ShiftTrack.track(
            g, p, baseL, baseT, baseR, baseB,
            verticalDy = null, hintDx = 0, hintDy = 0,
            maxSearch = 24, frameW = frameW, frameH = frameH,
            budget = budget, allow2D = (accDx != 0)
        )
        if (!m.ok) return false
        val nl = baseL + m.dx
        val nt = baseT + m.dy
        val visAfter = minOf(nl + r.width(), frameW) - maxOf(nl, 0)
        if (visAfter < r.width() * 0.35f || nt + r.height() <= 0 || nt >= frameH) return false
        it.moveTo(nl, nt)
        return true
    }

    /** 原来的纵向行和跟踪：返回最佳 top，找不到返回 null。不修改 box。 */
    private fun trackVertical(b: Bitmap, it: Item, maxSearch: Int): Int? {
        val r = it.box
        if (it.sig.isEmpty()) return null
        val hint = r.top + shift
        val lo = maxOf(0, minOf(r.top, hint) - maxSearch)
        val hi = minOf(b.height, maxOf(r.bottom, hint + it.sig.size) + maxSearch)
        if (hi - lo < r.height()) return null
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
        test(r.top); test(hint)
        if (best > limit / 8) for (d in 1..maxSearch) { test(hint - d); test(hint + d) }
        it.error = best.toFloat() / limit
        if (bestTop < 0) return null
        return bestTop
    }
}
