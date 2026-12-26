package app.qingyi

/**
 * ML Kit 行内元素（line.elements）级横向硬间隔切分、行尾图标下拉箭头剥离与完整分母诊断。
 * 在生成 L1 行与 mergeParagraphLines 之前执行，防止工具栏并排按钮被 OCR 拼成同一行。
 */
internal object InlineSplit {
    const val DEFAULT_HORIZONTAL_GAP_RATIO = 1.8f

    private val DROPDOWN_ARROW_CHARS = setOf("v", "V", "∨", "▾", "⌄")

    data class ElemBox(
        val text: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    ) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
    }

    data class SplitSegment(
        val text: String,
        val box: LineBox,
        val strippedTrailingIconV: Boolean = false,
        val trimmedLeadingIcon: Boolean = false
    )

    data class SplitResult(
        val segments: List<SplitSegment>,
        val splitCount: Int,
        val iconVStripped: Int,
        val leadTrimmed: Int,
        val splitLogs: List<String>,
        val candidatePairs: Int = 0,
        val rejectedByGap: Int = 0,
        val maxGapRatio: Float = 0f,
        val leadNearMissCount: Int = 0
    )

    /**
     * 按相邻 element 的横向间隙切分单行，同时输出完整候选对分母与拒绝原因计数。
     */
    fun splitLineByElements(
        elements: List<ElemBox>,
        fallbackText: String,
        fallbackBox: LineBox,
        gapRatio: Float = DEFAULT_HORIZONTAL_GAP_RATIO
    ): SplitResult {
        if (elements.size <= 1) {
            val clean = fallbackText.trim()
            val seg = if (clean.isEmpty()) emptyList() else listOf(SplitSegment(clean, fallbackBox))
            return SplitResult(seg, splitCount = 0, iconVStripped = 0, leadTrimmed = 0, splitLogs = emptyList())
        }

        val sorted = elements.sortedBy { it.left }
        val groups = ArrayList<MutableList<ElemBox>>()
        val logs = ArrayList<String>(4)
        var splits = 0
        var pairs = 0
        var rejGap = 0
        var maxRatio = 0f

        var current = mutableListOf(sorted[0])
        for (i in 1 until sorted.size) {
            val prev = sorted[i - 1]
            val curr = sorted[i]
            val gap = curr.left - prev.right
            val refH = maxOf(prev.height, curr.height).coerceAtLeast(1)
            val ratio = gap.toFloat() / refH.toFloat()
            if (ratio > maxRatio) maxRatio = ratio
            pairs++
            val thresholdPx = gapRatio * refH
            // 104 横切禁句中切：前词小写续句、后词小写开头时不切（除非栏间距极大）；
            // 句末标点后或明显栏间距才切。
            val prevText = prev.text.trim()
            val currText = curr.text.trim()
            val sentenceEnd = prevText.lastOrNull() in setOf('.', '!', '?', '。', '！', '？', ':', '：', ';', '；')
            val midSentence = !sentenceEnd &&
                prevText.lastOrNull()?.isLowerCase() == true &&
                currText.firstOrNull()?.isLowerCase() == true &&
                gap <= refH * 3.5f
            if (gap > thresholdPx && !midSentence) {
                groups.add(current)
                current = mutableListOf(curr)
                splits++
                if (logs.size < 4) {
                    logs.add("横切(gap=${gap}px>${"%.0f".format(java.util.Locale.US, thresholdPx)}px,refH=${refH}px)")
                }
            } else {
                rejGap++
                current.add(curr)
            }
        }
        groups.add(current)

        val out = ArrayList<SplitSegment>(groups.size)
        var iconVCount = 0
        var leadTrimCount = 0
        var leadNearMiss = 0

        for (grp in groups) {
            var elems: List<ElemBox> = grp
            var trimmedLead = false
            var strippedIconV = false

            // 沿用已有行首短图标修剪（长度 <= 2 且与下一词间隔 > 0.6 倍字高）；同时记录 0.25~0.6 区间候选诊断
            if (elems.size >= 2) {
                val e0 = elems[0]
                val e1 = elems[1]
                val gap = e1.left - e0.right
                val h0 = e0.height.coerceAtLeast(1)
                if (e0.text.length <= 2 && gap > h0 * 0.6f) {
                    elems = elems.drop(1)
                    trimmedLead = true
                    leadTrimCount++
                } else if (e0.text.length <= 2 && gap > h0 * 0.25f) {
                    leadNearMiss++
                }
            }

            if (elems.size >= 2) {
                val prev = elems[elems.size - 2]
                val last = elems.last()
                if (isTrailingDropdownIcon(prev, last)) {
                    elems = elems.dropLast(1)
                    strippedIconV = true
                    iconVCount++
                }
            }

            if (elems.isEmpty()) continue
            val text = elems.joinToString(" ") { it.text.trim() }.trim()
            if (text.isEmpty()) continue
            val l = elems.minOf { it.left }
            val t = elems.minOf { it.top }
            val r = elems.maxOf { it.right }
            val b = elems.maxOf { it.bottom }
            out.add(SplitSegment(text, LineBox(l, t, r, b), strippedIconV, trimmedLead))
        }

        return SplitResult(out, splits, iconVCount, leadTrimCount, logs, pairs, rejGap, maxRatio, leadNearMiss)
    }

    internal fun isTrailingDropdownIcon(prev: ElemBox, last: ElemBox): Boolean {
        val t = last.text.trim()
        if (t !in DROPDOWN_ARROW_CHARS) return false
        val prevText = prev.text.trim()
        if (prevText.isNotEmpty() && prevText.last().isDigit()) return false
        val prevH = prev.height.coerceAtLeast(1)
        val gap = last.left - prev.right
        val clearlySmallerHeight = last.height <= prevH * 0.72f
        val compactIconBox = last.height <= prevH * 0.85f && last.width <= prevH * 0.65f && gap >= prevH * 0.25f
        return clearlySmallerHeight || compactIconBox
    }
}
