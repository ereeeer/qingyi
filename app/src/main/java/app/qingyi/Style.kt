package app.qingyi

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.abs

/** 原文的纸色、字色和粗细。取色思路移植自旧版：框内最多的颜色是纸色，字色取离纸色最远的核心笔画。 */
class Style(val paper: Int, val ink: Int, val bold: Boolean, val lowContrast: Boolean = false) {
    fun same(o: Style) = bold == o.bold && dist(ink, o.ink) < 70 && dist(paper, o.paper) < 40
    fun diffDesc(prev: Style) = "粗:${prev.bold}->${bold},字差=${dist(ink, prev.ink)},纸差=${dist(paper, prev.paper)}"

    companion object {
        fun dist(a: Int, b: Int) = abs(Color.red(a) - Color.red(b)) + abs(Color.green(a) - Color.green(b)) + abs(Color.blue(a) - Color.blue(b))

        // 每个采样线程最多保留 512 KiB 像素，超大框单独分配。
        private const val MAX_PIXELS = 128 * 1024
        private val pixels = ThreadLocal<IntArray>()

        fun sample(b: Bitmap, r: Rect): Style {
            val w = r.width(); val h = r.height()
            val size = w * h
            val px = if (size !in 1..MAX_PIXELS) IntArray(size) else {
                val old = pixels.get()
                if (old != null && old.size >= size) old
                else IntArray(size).also { pixels.set(it) }
            }
            b.getPixels(px, 0, w, r.left, r.top, w, h)
            val count = IntArray(512)
            fun bucket(c: Int) = (Color.red(c) shr 5) * 64 + (Color.green(c) shr 5) * 8 + (Color.blue(c) shr 5)
            for (i in 0 until size step 3) count[bucket(px[i])]++
            var top = 0
            for (i in 1 until count.size) if (count[i] > count[top]) top = i
            var n = 0; var pr = 0; var pg = 0; var pb = 0
            for (i in 0 until size step 3) if (bucket(px[i]) == top) { n++; pr += Color.red(px[i]); pg += Color.green(px[i]); pb += Color.blue(px[i]) }
            val paper = Color.rgb(pr / n, pg / n, pb / n)
            var far = 0
            for (i in 0 until size step 3) far = maxOf(far, dist(px[i], paper))
            // 只取对比度最高的像素，避开抗锯齿浅边
            var m = 0; var ir = 0; var ig = 0; var ib = 0
            for (i in 0 until size step 2) if (dist(px[i], paper) >= far * 0.75f) { m++; ir += Color.red(px[i]); ig += Color.green(px[i]); ib += Color.blue(px[i]) }
            val dark = Color.red(paper) + Color.green(paper) + Color.blue(paper) > 384
            val low = m == 0 || far < 90
            val ink = if (low) (if (dark) Color.BLACK else Color.WHITE) else Color.rgb(ir / m, ig / m, ib / m)
            // 平均笔画宽度相对行高判断粗体
            var runs = 0; var total = 0
            for (y in 0 until h step 2) {
                var len = 0
                for (x in 0..w) {
                    if (x < w && dist(px[y * w + x], paper) > far / 2) len++
                    else if (len > 0) { if (len < h / 2) { runs++; total += len }; len = 0 }
                }
            }
            return Style(paper, ink, runs > 0 && total.toFloat() / runs > h * 0.125f, low)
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
