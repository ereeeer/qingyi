package app.qingyi

import org.junit.Assert.*
import org.junit.Test

class OverlayFixesTest {

    /** 构造合成文字行像素：白底黑字，包含指定宽度的竖向主笔画与若干水平横杠（模拟 e/t/E/T）。 */
    private fun synthTextLine(w: Int, h: Int, stemWidth: Int, addHorizBars: Boolean = true): IntArray {
        val white = 0xFFFEFEFE.toInt()
        val black = 0xFF020202.toInt()
        val px = IntArray(w * h) { white }
        // 每隔 24px 放一根竖向主笔画
        var x = 8
        while (x + stemWidth < w - 8) {
            for (y in 4 until h - 4) {
                for (dx in 0 until stemWidth) px[y * w + x + dx] = black
            }
            x += 24
        }
        // 加入部分长水平横杠（模拟 e/t/E/T/s），验证中位数法不会被拉偏成粗体
        if (addHorizBars) {
            val barLen = maxOf(stemWidth * 3, (h * 0.42f).toInt())
            for (barY in listOf(h / 4, h / 2)) {
                for (bx in 10 until minOf(w - barLen - 10, 400) step (barLen + 30)) {
                    for (dx in 0 until barLen) px[barY * w + bx + dx] = black
                }
            }
        }
        return px
    }

    @Test
    fun regularBodyLinesAcrossAscenderDescenderHeightsNotMarkedBold() {
        val shortLine = Style.samplePixels(synthTextLine(600, 55, stemWidth = 5), 600, 55)
        val tallLine = Style.samplePixels(synthTextLine(600, 74, stemWidth = 5), 600, 74)
        assertFalse("55px 无降部正文行不应误判为粗体 (ratio=${shortLine.strokeRatio})", shortLine.bold)
        assertFalse("74px 有降部正文行不应误判为粗体 (ratio=${tallLine.strokeRatio})", tallLine.bold)
        assertTrue("同字体不同行高应判为同一样式", shortLine.same(tallLine))
    }

    @Test
    fun genuineBoldHeadingDetectedAndSeparatedFromRegularBody() {
        val body = Style.samplePixels(synthTextLine(600, 66, stemWidth = 6), 600, 66)
        val heading = Style.samplePixels(synthTextLine(600, 66, stemWidth = 12, addHorizBars = false), 600, 66)
        assertFalse("正文应为非粗体 (ratio=${body.strokeRatio})", body.bold)
        assertTrue("真实粗体标题应判为粗体 (ratio=${heading.strokeRatio})", heading.bold)
        assertFalse("真实粗体标题与正文应区分样式", heading.same(body))
    }

    @Test
    fun borderlineBoldNoiseFlipDoesNotSplitSameStyle() {
        val s1 = Style(0xFFFEFEFE.toInt(), 0xFF020202.toInt(), bold = false, lowContrast = false, strokeRatio = 0.150f)
        val s2 = Style(0xFFFEFEFE.toInt(), 0xFF020202.toInt(), bold = true, lowContrast = false, strokeRatio = 0.160f)
        assertTrue("阈值边缘的粗体抖动不应拆段", s1.same(s2))
        assertTrue("阈值边缘的粗体抖动对称性", s2.same(s1))
    }

    @Test
    fun firefoxBodyParagraphWithHeightJitterMergesIntoSingleGroup() {
        val reg1 = Style(0xFFFEFEFE.toInt(), 0xFF020202.toInt(), false, false, 0.09f)
        val reg2 = Style(0xFFFEFEFE.toInt(), 0xFF010101.toInt(), false, false, 0.10f)
        // 模拟真实 Firefox 志中同段行高 55/71/56/74/68 的连续 5 行
        val rows = listOf(
            MergeInput("The report, released on Wednesday by", LineBox(60, 100, 1280, 155), reg1),
            MergeInput("the China Internet Network Information", LineBox(60, 175, 1310, 246), reg2),
            MergeInput("Center and titled Statistical Report on", LineBox(62, 266, 1340, 322), reg1),
            MergeInput("China's Internet Development, says that", LineBox(60, 342, 1358, 416), reg2),
            MergeInput("China had more than 1.13 billion users.", LineBox(61, 436, 1366, 504), reg1),
        )
        val stats = mergeParagraphLines(rows)
        assertEquals("同段正文应合并为 1 段", 1, stats.groups.size)
        assertEquals(5, stats.groups[0].size)
        assertEquals(0, stats.splitStyle)
        assertEquals(0, stats.splitSize)
    }

    @Test
    fun realSizeAndBoldHeadingDifferencesStillSplitGroups() {
        val boldHead = Style(0xFFFEFEFE.toInt(), 0xFF020202.toInt(), true, false, 0.19f)
        val body = Style(0xFFFEFEFE.toInt(), 0xFF020202.toInt(), false, false, 0.09f)
        val rows = listOf(
            MergeInput("AI Reshaping Economy", LineBox(60, 100, 900, 166), boldHead),
            MergeInput("Artificial intelligence is being widely", LineBox(60, 186, 1280, 250), body),
            MergeInput("applied across key industries in China.", LineBox(60, 268, 1260, 330), body),
            MergeInput("Updated: 2026-12-24 01:04", LineBox(60, 348, 600, 381), body), // 33px vs 64px (0.51 < 0.70)
        )
        val stats = mergeParagraphLines(rows)
        assertEquals("应拆为 标题 + 正文(2行) + 小字时间 共 3 段", 3, stats.groups.size)
        assertEquals(1, stats.groups[0].size)
        assertEquals(2, stats.groups[1].size)
        assertEquals(1, stats.groups[2].size)
        assertEquals(1, stats.splitStyle)
        assertEquals(1, stats.splitSize)
    }

    @Test
    fun mergeGroupStyleUsesMajorityVoteForBold() {
        val reg = Style(0xFFFEFEFE.toInt(), 0xFF020202.toInt(), false, false, 0.09f)
        val noisyBold = Style(0xFFFEFEFE.toInt(), 0xFF020202.toInt(), true, false, 0.16f)
        val merged = mergeGroupStyle(listOf(noisyBold, reg, reg, reg))
        assertFalse("少数行噪声粗体不应污染整段样式", merged.bold)
    }

    @Test
    fun subFragmentDoesNotTriggerStaleUnlockOfFullTranslatedParagraph() {
        val full = "The report, released on Wednesday by the China Internet Network Information Center and titled Statistical Report on China's Internet Development, says that China had more than 1.13 billion internet users."
        val frag = "The report, released on Wednesday by"
        assertTrue("整段包含子碎片时应判为同源，保护已译整段", isSameOrCoveringSource(full, frag, oldSuspectDrift = false))
        assertTrue("新整段包含旧碎片时应判为同源，走平滑替换", isSameOrCoveringSource(frag, full, oldSuspectDrift = false))
    }

    @Test
    fun genuinelyDifferentOrDriftedParagraphStillUnlocks() {
        val p1 = "Artificial intelligence is being widely applied across key industries."
        val p2 = "According to the report, China has 1.1 billion online video users."
        assertFalse("不同段落应允许错行解锁", isSameOrCoveringSource(p1, p2, oldSuspectDrift = false))
        assertFalse("HN 数字不同的模板行不应误锁", isSameOrCoveringSource("382 points by alice 149 comments", "95 points by bob 10 comments", oldSuspectDrift = false))
        assertFalse("疑似漂移旧块遇到不同文本必须解锁", isSameOrCoveringSource(p1, p1 + " extra words", oldSuspectDrift = true))
    }

    @Test
    fun framesClearReleasesAllSlots() {
        Frames.clear()
        val pool = arrayOfNulls<android.graphics.Bitmap>(4)
        assertEquals(0, Frames.free(pool))
        assertNull(Frames.take())
        assertEquals(0, Frames.takeOverwritten())
    }
}
