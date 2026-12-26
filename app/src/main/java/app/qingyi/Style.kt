package app.qingyi

import android.graphics.Bitmap
import android.graphics.Rect
import kotlin.math.abs

/**
 * 原文的纸色、字色、粗细与遮罩安全置信度。
 * 0.14.103 优先采样文本框外圈 2–4px 环带的同底色主簇中位色，避开框内白字/高光误当白底；
 * 面对渐变/图片/跨边界低置信度或异常大面积纯白块，宁可跳过遮罩露出原文，绝不盖不透明大白块。
 */
class Style(
    val paper: Int,
    val ink: Int,
    val bold: Boolean,
    val lowContrast: Boolean = false,
    val strokeRatio: Float = if (bold) 0.18f else 0.09f,
    val maskSafe: Boolean = !lowContrast,
    val paperConfidence: Float = if (lowContrast) 0.3f else 1.0f,
    val ringSampled: Boolean = false,
    val largeWhiteSuspicious: Boolean = false,
    val ringPaper: Int? = null
) {
    fun same(o: Style): Boolean {
        if (dist(ink, o.ink) >= 70 || dist(paper, o.paper) >= 40) return false
        if (bold == o.bold) return true
        // 仅在笔画粗细确实有显著差异时才按粗体断行，避免普通正文在阈值边缘抖动劈段
        return abs(strokeRatio - o.strokeRatio) < BOLD_DIFF_THRESHOLD
    }

    fun diffDesc(prev: Style) =
        "粗:${prev.bold}->${bold}(${"%.2f".format(java.util.Locale.US, prev.strokeRatio)}->${"%.2f".format(java.util.Locale.US, strokeRatio)}),字差=${dist(ink, prev.ink)},纸差=${dist(paper, prev.paper)}"

    fun withLargeMaskCheck(boxW: Int, boxH: Int, screenW: Int, screenH: Int): Style {
        if (!maskSafe || screenW <= 0 || screenH <= 0) return this
        val area = boxW.toLong() * boxH.toLong()
        val screenArea = screenW.toLong() * screenH.toLong()
        val isLarge = (boxW > screenW * 0.55f && boxH > 100) || (screenArea > 0L && area * 100L >= screenArea * 10L)
        if (!isLarge) return this
        val nearWhite = rOf(paper) > 235 && gOf(paper) > 235 && bOf(paper) > 235
        if (!nearWhite) return this
        val ringMismatch = ringPaper != null && dist(paper, ringPaper) > 45
        if (ringMismatch || paperConfidence < 0.65f) {
            return Style(
                paper = paper,
                ink = ink,
                bold = bold,
                lowContrast = lowContrast,
                strokeRatio = strokeRatio,
                maskSafe = false,
                paperConfidence = paperConfidence,
                ringSampled = ringSampled,
                largeWhiteSuspicious = true,
                ringPaper = ringPaper
            )
        }
        return this
    }

    companion object {
        internal const val BOLD_THRESHOLD = 0.155f
        internal const val BOLD_DIFF_THRESHOLD = 0.045f

        internal fun rOf(c: Int) = (c ushr 16) and 0xFF
        internal fun gOf(c: Int) = (c ushr 8) and 0xFF
        internal fun bOf(c: Int) = c and 0xFF
        private fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
        private fun bucket(c: Int) = (rOf(c) shr 5) * 64 + (gOf(c) shr 5) * 8 + (bOf(c) shr 5)

        fun dist(a: Int, b: Int) = abs(rOf(a) - rOf(b)) + abs(gOf(a) - gOf(b)) + abs(bOf(a) - bOf(b))

        internal fun computeStrokeRatio(px: IntArray, w: Int, h: Int, paper: Int, far: Int): Pair<Float, Int> {
            if (w <= 0 || h <= 0 || far < 90 || px.size < w * h) return 0f to 0
            val thresh = maxOf(far * 55 / 100, 45)
            val maxRun = maxOf(2, (h * 0.35f).toInt())
            val runs = IntArray(minOf(4096, maxOf(64, (w * h) / 16)))
            var count = 0
            for (y in 0 until h step 2) {
                val base = y * w
                var len = 0
                for (x in 0..w) {
                    if (x < w && dist(px[base + x], paper) > thresh) {
                        len++
                    } else if (len > 0) {
                        if (len < maxRun && count < runs.size) {
                            runs[count++] = len
                        }
                        len = 0
                    }
                }
            }
            if (count == 0) return 0f to 0
            java.util.Arrays.sort(runs, 0, count)
            val median = runs[count / 2].toFloat()
            return (median / h.toFloat()) to count
        }

        private data class RingSummary(
            val medianColor: Int,
            val dominantShare: Float,
            val clusterMad: Float,
            val totalMad: Float
        )

        private fun analyzeRing(ringPx: IntArray, ringCount: Int): RingSummary? {
            if (ringCount < 12) return null
            val counts = IntArray(512)
            for (i in 0 until ringCount) counts[bucket(ringPx[i])]++
            var top = 0
            for (i in 1 until 512) if (counts[i] > counts[top]) top = i
            val topCnt = counts[top]
            if (topCnt <= 0) return null
            val rs = IntArray(topCnt)
            val gs = IntArray(topCnt)
            val bs = IntArray(topCnt)
            var idx = 0
            for (i in 0 until ringCount) {
                val c = ringPx[i]
                if (bucket(c) == top) {
                    rs[idx] = rOf(c); gs[idx] = gOf(c); bs[idx] = bOf(c)
                    idx++
                }
            }
            java.util.Arrays.sort(rs, 0, idx)
            java.util.Arrays.sort(gs, 0, idx)
            java.util.Arrays.sort(bs, 0, idx)
            val medColor = rgb(rs[idx / 2], gs[idx / 2], bs[idx / 2])
            var clusterDiff = 0L
            for (i in 0 until idx) {
                clusterDiff += abs(rs[i] - rOf(medColor)) + abs(gs[i] - gOf(medColor)) + abs(bs[i] - bOf(medColor))
            }
            var totalDiff = 0L
            for (i in 0 until ringCount) {
                totalDiff += dist(ringPx[i], medColor)
            }
            return RingSummary(
                medianColor = medColor,
                dominantShare = topCnt.toFloat() / ringCount.toFloat(),
                clusterMad = clusterDiff.toFloat() / idx.toFloat(),
                totalMad = totalDiff.toFloat() / ringCount.toFloat()
            )
        }

        internal fun samplePixels(px: IntArray, w: Int, h: Int): Style =
            samplePixelsWithRing(px, w, h, IntArray(0), 0)

        /**
         * 结合框内像素与框外环带像素计算纸色、字色、粗细与遮罩安全性。
         * - 环带同色主簇占比 >= 55% 且离散度低 -> 直接采信环带中位色作 paper（彻底解决红底/深色底白字被框内白字带偏成白块）；
         * - 环带高方差/多色（渐变/图片/跨边界） -> maskSafe = false（宁可暂不遮罩，不盖大白块或发灰半透明块）。
         */
        internal fun samplePixelsWithRing(
            px: IntArray,
            w: Int,
            h: Int,
            ringPx: IntArray,
            ringCount: Int
        ): Style {
            if (w <= 0 || h <= 0 || px.size < w * h) {
                return Style(0xFFFFFFFF.toInt(), 0xFF000000.toInt(), false, true, 0f, maskSafe = false, paperConfidence = 0f)
            }
            val count = IntArray(512)
            var totalInner = 0
            for (i in 0 until w * h step 3) { count[bucket(px[i])]++; totalInner++ }
            var top = 0
            for (i in 1 until 512) if (count[i] > count[top]) top = i
            var n = 0; var pr = 0; var pg = 0; var pb = 0
            for (i in 0 until w * h step 3) if (bucket(px[i]) == top) {
                n++; pr += rOf(px[i]); pg += gOf(px[i]); pb += bOf(px[i])
            }
            val innerPaper = if (n > 0) rgb(pr / n, pg / n, pb / n) else 0xFFFFFFFF.toInt()
            val innerShare = if (totalInner > 0) n.toFloat() / totalInner.toFloat() else 0f

            val ring = analyzeRing(ringPx, ringCount)
            val paper: Int
            val paperConf: Float
            val ringSampled: Boolean
            var maskSafe: Boolean

            if (ring != null) {
                if (ring.dominantShare >= 0.55f && ring.clusterMad <= 26f) {
                    paper = ring.medianColor
                    paperConf = ring.dominantShare
                    ringSampled = true
                    maskSafe = ring.totalMad <= 46f || (ring.dominantShare >= 0.68f && ring.clusterMad <= 18f)
                } else {
                    // 环带颜色杂乱（渐变卡片、照片、贴边跨区）：低置信度，宁可暂不遮罩
                    paper = innerPaper
                    paperConf = ring.dominantShare
                    ringSampled = false
                    maskSafe = false
                }
            } else {
                paper = innerPaper
                paperConf = innerShare
                ringSampled = false
                maskSafe = innerShare >= 0.45f
            }

            var far = 0
            for (i in 0 until w * h step 3) far = maxOf(far, dist(px[i], paper))
            var m = 0; var ir = 0; var ig = 0; var ib = 0
            val inkCut = (far * 0.75f).toInt()
            for (i in 0 until w * h step 2) if (dist(px[i], paper) >= inkCut) {
                m++; ir += rOf(px[i]); ig += gOf(px[i]); ib += bOf(px[i])
            }
            val lightPaper = rOf(paper) + gOf(paper) + bOf(paper) > 384
            val low = m == 0 || far < 90
            if (low) maskSafe = false
            val ink = if (low) (if (lightPaper) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()) else rgb(ir / m, ig / m, ib / m)
            val (ratio, runs) = computeStrokeRatio(px, w, h, paper, far)
            val isBold = !low && runs >= 8 && ratio > BOLD_THRESHOLD
            return Style(
                paper = paper,
                ink = ink,
                bold = isBold,
                lowContrast = low,
                strokeRatio = ratio,
                maskSafe = maskSafe,
                paperConfidence = paperConf,
                ringSampled = ringSampled,
                largeWhiteSuspicious = false,
                ringPaper = ring?.medianColor
            )
        }

        /** 采样文本框及外圈 2–4px 环带像素。 */
        fun sample(b: Bitmap, r: Rect): Style {
            val w = r.width(); val h = r.height()
            if (w <= 0 || h <= 0) return Style(0xFFFFFFFF.toInt(), 0xFF000000.toInt(), false, true, 0f, maskSafe = false, paperConfidence = 0f)
            val px = IntArray(w * h)
            b.getPixels(px, 0, w, r.left, r.top, w, h)

            val pad = 4
            val ringBuf = IntArray(512)
            var ringCnt = 0
            fun addPixel(x: Int, y: Int) {
                if (ringCnt < ringBuf.size && x in 0 until b.width && y in 0 until b.height) {
                    ringBuf[ringCnt++] = b.getPixel(x, y)
                }
            }
            val stepX = maxOf(2, w / 28)
            val stepY = maxOf(2, h / 12)
            // 上下外环（距框 2px 与 4px）
            for (d in intArrayOf(2, pad)) {
                val ty = r.top - d
                val by = r.bottom + d - 1
                var x = r.left
                while (x < r.right) {
                    addPixel(x, ty)
                    addPixel(x, by)
                    x += stepX
                }
            }
            // 左右外环（距框 2px 与 4px）
            for (d in intArrayOf(2, pad)) {
                val lx = r.left - d
                val rx = r.right + d - 1
                var y = r.top
                while (y < r.bottom) {
                    addPixel(lx, y)
                    addPixel(rx, y)
                    y += stepY
                }
            }
            return samplePixelsWithRing(px, w, h, ringBuf, ringCnt)
                .withLargeMaskCheck(w, h, b.width, b.height)
        }

        /** 右侧连续空白的宽度；遇到图标、开关或箭头即停。 */
        fun room(b: Bitmap, r: Rect, width: Int, paper: Int): Int {
            var x = r.right + 6
            val limit = (width * 0.95f).toInt()
            while (x < limit && (0..4).all { dist(b.getPixel(x, r.top + (r.height() - 1) * it / 4), paper) < 36 }) x += 6
            return maxOf(0, x - r.right - 16)
        }
    }
}
