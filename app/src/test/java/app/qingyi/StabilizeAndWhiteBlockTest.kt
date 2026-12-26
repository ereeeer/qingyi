package app.qingyi

import org.junit.Assert.*
import org.junit.Test

class StabilizeAndWhiteBlockTest {

    @Test
    fun scanDeadline_keepsEarliestScanAcrossFrequentFramesAndAllowsWake() {
        val deadline = StabilizePolicy.ScanDeadline()
        assertTrue(deadline.plan(1000L, 250L))
        for (now in 1010L..1240L step 10) {
            assertFalse(deadline.plan(now, 250L))
        }
        assertEquals(1250L, deadline.dueAtMs)
        assertTrue(deadline.plan(1240L, 0L))
        assertFalse(deadline.plan(1241L, 250L))
        assertEquals(1240L, deadline.dueAtMs)
        deadline.clear()
        assertNull(deadline.dueAtMs)
        assertTrue(deadline.plan(1300L, 60L))
        // 即使 OCR 到 1500 才空闲，也不能从 1500 重新等待 60ms。
        assertFalse(deadline.plan(1500L, 60L))
        assertEquals(1360L, deadline.dueAtMs)
    }

    // --- 1. 静止渐进降频 + 瞬间拉起 ---

    @Test
    fun stillBackoff_progressesToHeartbeatAndWakesInstantly() {
        val ctrl = StabilizePolicy.StillBackoffController()
        assertFalse(ctrl.settled)

        // 连续 4 帧无变化且无未译项 -> 进入 settled
        repeat(4) {
            assertFalse(ctrl.onFrameMotion(scrolling = false, windowChanged = false, gridDiffSignificant = false, hasUntranslated = false))
        }
        assertTrue(ctrl.settled)
        assertEquals(250L, ctrl.nextDelayMs(settlePending = false, msSinceLastScan = 100L, hasUntranslated = false))

        // 每次静止扫描无变更，逐步退避至 10s
        val expected = longArrayOf(600L, 1500L, 3000L, 6000L, 10_000L, 10_000L)
        for (exp in expected) {
            ctrl.onScanFinished(hadCommittedChange = false, hasUntranslated = false)
            assertEquals(exp, ctrl.nextDelayMs(settlePending = false, msSinceLastScan = 100L, hasUntranslated = false))
        }

        // 无障碍滚动/内容事件或底图变化 -> 瞬间唤醒，延迟立即归 0ms
        ctrl.wake("a11y_scroll")
        assertFalse(ctrl.settled)
        assertEquals(0L, ctrl.nextDelayMs(settlePending = false, msSinceLastScan = 100L, hasUntranslated = false))
        assertTrue(ctrl.consumeWakePending())

        // 再次进入 settled 后，局部底图 diff 也能瞬间唤醒
        repeat(4) { ctrl.onFrameMotion(false, false, false, false) }
        assertTrue(ctrl.settled)
        assertTrue(ctrl.onFrameMotion(scrolling = false, windowChanged = false, gridDiffSignificant = true, hasUntranslated = false))
        assertFalse(ctrl.settled)
        assertEquals(0L, ctrl.nextDelayMs(false, 50L, false))
    }

    @Test
    fun gridDiff_detectsLocalTileChangeAndIsolatesRegion() {
        val w = 32; val h = 32
        val base = IntArray(w * h) { 120 }
        val same = IntArray(w * h) { 121 } // 1 级微噪
        val g0 = ShiftTrack.Grid(w, h, base)
        val gSame = ShiftTrack.Grid(w, h, same)
        assertFalse(StabilizePolicy.computeGridDiff(g0, gSame).significant)

        // 仅在右下角局部 1/16 区块出现明显内容变化（如弹窗/时钟/新卡片）
        val localChanged = base.copyOf()
        for (y in 24 until 32) for (x in 24 until 32) localChanged[y * w + x] = 220
        val gLocal = ShiftTrack.Grid(w, h, localChanged)
        val diff = StabilizePolicy.computeGridDiff(g0, gLocal)
        assertTrue("局部区块变化应触发唤醒", diff.significant)

        // 区域 diff：左上角块底图未变，右下角块底图已变
        val topLeftDiff = StabilizePolicy.computeRegionDiff(g0, gLocal, LineBox(0, 0, 40, 40))
        val bottomRightDiff = StabilizePolicy.computeRegionDiff(g0, gLocal, LineBox(24 * ShiftTrack.STEP, 24 * ShiftTrack.STEP, 31 * ShiftTrack.STEP, 31 * ShiftTrack.STEP))
        assertTrue(topLeftDiff < StabilizePolicy.REGION_DIFF_CHANGED_THRESHOLD)
        assertTrue(bottomRightDiff >= StabilizePolicy.REGION_DIFF_CHANGED_THRESHOLD)
    }

    // --- 2. 微抖死区（相对基准框防累积漂移） ---

    @Test
    fun anchorDeadzone_suppressesMicroJitterAndPreventsCumulativeDrift() {
        val anchor = LineBox(100, 400, 700, 480)
        val anchorLine = 32f

        // 连续 ±2px 宽/高/Y/行高微抖：全部被基准框死区吸收
        val jitters = listOf(
            LineBox(101, 402, 702, 481) to 33f,
            LineBox(99, 398, 698, 479) to 31f,
            LineBox(102, 401, 703, 482) to 32.5f,
            LineBox(100, 399, 697, 478) to 31.5f
        )
        for ((cand, candLine) in jitters) {
            assertTrue("±2px 微抖应在死区内: $cand", StabilizePolicy.isWithinAnchorDeadzone(anchor, anchorLine, cand, candLine))
        }

        // 每帧 +1px 累积到 +10px 时，相对原始基准框必须超出死区（不跟随上一帧无限漂移）
        val drifted = LineBox(100, 410, 700, 490)
        assertFalse("累积 10px 偏移必须超出基准框死区", StabilizePolicy.isWithinAnchorDeadzone(anchor, anchorLine, drifted, anchorLine))
    }

    // --- 3. 次数 + 单调时间双门限确认器 ---

    @Test
    fun candidateConfirmTracker_requiresBothCountAndElapsedTime() {
        val tracker = StabilizePolicy.CandidateConfirmTracker()
        val id = 42L

        // 快速连扫 3 次（仅 180ms < 650ms）：绝不放行
        assertFalse(tracker.observe(id, "topo:splitA", nowUptimeMs = 1000L, minCount = 3, minElapsedMs = 650L))
        assertFalse(tracker.observe(id, "topo:splitA", nowUptimeMs = 1060L, minCount = 3, minElapsedMs = 650L))
        assertFalse(tracker.observe(id, "topo:splitA", nowUptimeMs = 1180L, minCount = 3, minElapsedMs = 650L))

        // 第 4 次跨过 650ms -> 放行
        assertTrue(tracker.observe(id, "topo:splitA", nowUptimeMs = 1700L, minCount = 3, minElapsedMs = 650L))

        // 候选签名中途变化 -> 立即重置计数与时间
        assertFalse(tracker.observe(id, "topo:splitB", nowUptimeMs = 2000L, minCount = 3, minElapsedMs = 650L))
        assertFalse(tracker.observe(id, "topo:splitB", nowUptimeMs = 2400L, minCount = 3, minElapsedMs = 650L))
        assertFalse(tracker.observe(id, "topo:splitC", nowUptimeMs = 2800L, minCount = 3, minElapsedMs = 650L)) // 重置!
        assertFalse(tracker.observe(id, "topo:splitC", nowUptimeMs = 3100L, minCount = 3, minElapsedMs = 650L))
        assertTrue(tracker.observe(id, "topo:splitC", nowUptimeMs = 3500L, minCount = 3, minElapsedMs = 650L))

        // clearAll 立即作废
        assertFalse(tracker.observe(id, "topo:splitD", nowUptimeMs = 4000L, minCount = 3, minElapsedMs = 650L))
        tracker.clearAll()
        assertEquals(0, tracker.pendingSize())
    }

    // --- 4. 框外环带取色 + 白块自检（红底白字 / 暗色底 / 渐变卡片） ---

    @Test
    fun styleOuterRing_handlesRedBannerDarkModeAndGradientSafely() {
        val red = (0xFF shl 24) or (0xD3 shl 16) or (0x2F shl 8) or 0x2F
        val white = 0xFFFFFFFF.toInt()
        val dark = (0xFF shl 24) or (0x14 shl 16) or (0x14 shl 8) or 0x14

        // 场景 A：红底白字横幅（框内白字像素占 60%，旧版众数会误刷大白块；新版环带全是红底 -> 准确取红）
        val w = 40; val h = 20
        val redInner = IntArray(w * h) { i -> if (i % 5 < 3) white else red }
        val redRing = IntArray(64) { red }
        val stRed = Style.samplePixelsWithRing(redInner, w, h, redRing, redRing.size)
        assertTrue("红底白字应采信环带且允许安全遮罩", stRed.ringSampled && stRed.maskSafe)
        assertTrue("纸色应接近红色而非白色", Style.dist(stRed.paper, red) < 20)
        assertTrue("字色应接近白色", Style.dist(stRed.ink, white) < 20)

        // 场景 B：暗色模式（深灰底 + 白字）
        val darkInner = IntArray(w * h) { i -> if (i % 4 == 0) white else dark }
        val darkRing = IntArray(64) { dark }
        val stDark = Style.samplePixelsWithRing(darkInner, w, h, darkRing, darkRing.size)
        assertTrue(stDark.ringSampled && stDark.maskSafe)
        assertTrue(Style.dist(stDark.paper, dark) < 20)
        assertTrue(Style.dist(stDark.ink, white) < 20)

        // 场景 C：彩虹/渐变卡片（环带分散多色 -> 低置信度 -> 跳过遮罩露出原文，绝不盖白块）
        val gradRing = IntArray(64) { i ->
            val r = (i * 4) and 0xFF
            val g = (255 - i * 4) and 0xFF
            val b = ((i * 7) % 256)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val stGrad = Style.samplePixelsWithRing(redInner, w, h, gradRing, gradRing.size)
        assertFalse("渐变/复杂底色环带低置信度必须跳过遮罩", stGrad.maskSafe)

        // 场景 D：大面积异常纯白块自检
        val suspiciousWhite = Style(
            paper = white,
            ink = 0xFF000000.toInt(),
            bold = false,
            lowContrast = false,
            maskSafe = true,
            paperConfidence = 0.60f,
            ringSampled = false,
            ringPaper = red
        ).withLargeMaskCheck(boxW = 900, boxH = 200, screenW = 1080, screenH = 2400)
        assertFalse(suspiciousWhite.maskSafe)
        assertTrue(suspiciousWhite.largeWhiteSuspicious)

        // 场景 E：跨色边界合并段（红底行 + 白底行）-> mergeGroupStyle 标记 maskSafe=false
        val merged = mergeGroupStyle(listOf(stRed, Style(white, 0xFF000000.toInt(), false)))
        assertFalse("跨红/白底合并段落不得强行用单一底色刷白", merged.maskSafe)
    }

    // --- 5. 数字安全校验 + 保守首字母剥离 + 句内重复清理 ---

    @Test
    fun numberSafety_blocksMagnitudeDriftAndAllowsCorrectConversion() {
        // 836 million = 8.36亿
        assertTrue(NumberSafety.checkTranslationConsistency("The number reached 836 million users.", "用户数达到8.36亿。").ok)
        assertFalse(NumberSafety.checkTranslationConsistency("The number reached 836 million users.", "用户数达到83.6万辆。").ok)
        assertFalse(NumberSafety.checkTranslationConsistency("The number reached 836 million users.", "用户数达到83.6亿。").ok)
        assertFalse(NumberSafety.checkTranslationConsistency("The number reached 836 million users.", "用户数达到836亿。").ok)

        // 金额与百分比
        assertTrue(NumberSafety.checkTranslationConsistency("Price is $19.99 (50% off)", "价格为19.99美元（50%折扣）").ok)
        assertFalse(NumberSafety.checkTranslationConsistency("Price is $19.99 (50% off)", "价格为199.9美元（5%折扣）").ok)

        // 冲突检测
        assertTrue(NumberSafety.hasNumberConflict("83.6 million users", "836 million users"))
        assertFalse(NumberSafety.hasNumberConflict("83.6 million users", "83.6 million people"))
    }

    @Test
    fun leadingResidueAndDuplicateGuards_areConservativeAndSafe() {
        assertEquals("艺术", LeadingResidueGuard.stripConservative("Find art", "F艺术"))
        assertEquals("展开你的团队", LeadingResidueGuard.stripConservative("Expand your team", "E展开你的团队"))
        // 保护合法专名与单字母词
        assertEquals("B站", LeadingResidueGuard.stripConservative("Bilibili", "B站"))
        assertEquals("A股市场", LeadingResidueGuard.stripConservative("A-share market", "A股市场"))
        assertEquals("iOS 18 发布", LeadingResidueGuard.stripConservative("iOS 18 released", "iOS 18 发布"))
        assertEquals("AI 艺术", LeadingResidueGuard.stripConservative("AI art", "AI 艺术"))

        // 重复句清理
        assertEquals(
            "The report was released on Wednesday",
            DuplicateSentenceGuard.dedupConsecutive("The report was released on Wednesday The report was released on Wednesday")
        )
    }

    // --- 6. 单飞去重计数 & 行内横切分母诊断 ---

    @Test
    fun queueInFlightSuppressionAndInlineSplitDiagnostics_countAccurately() {
        val q = VisibilityTranslationQueue()
        val stats = q.syncOnScreen(
            onScreenNormToRaw = mapOf("k1" to "Hello world", "k2" to "Second item"),
            nowMs = 1000L,
            isCached = { false },
            isGiveUp = { false },
            isInFlight = { it == "k1" }
        )
        assertEquals(1, stats.inFlightSuppressed)
        assertEquals(1, q.inFlightSuppressedTotal)
        assertEquals(1, stats.addedNew)

        val splitRes = InlineSplit.splitLineByElements(
            elements = listOf(
                InlineSplit.ElemBox("Home", 10, 100, 90, 130),
                InlineSplit.ElemBox("News", 110, 100, 190, 130),   // gap=20, refH=30 -> ratio=0.67 (rejected)
                InlineSplit.ElemBox("Settings", 300, 100, 420, 130) // gap=110, refH=30 -> ratio=3.67 (split)
            ),
            fallbackText = "Home News Settings",
            fallbackBox = LineBox(10, 100, 420, 130)
        )
        assertEquals(2, splitRes.candidatePairs)
        assertEquals(1, splitRes.splitCount)
        assertEquals(1, splitRes.rejectedByGap)
        assertTrue(splitRes.maxGapRatio > 3.0f)
    }
}
