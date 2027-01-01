package app.qingyi

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class SlowDragFollowTest {

    // ================= 1) generation 白名单单元测试 =================

    @Test
    fun generationWhitelist_preservesBlocksOnImeSystemOverlayAndAvoidRect() {
        val ownPkg = "app.qingyi"
        val appPkg = "com.duckduckgo.mobile.android"
        val w = 1080
        val h = 2376

        val baseApp = GenerationPolicy.WindowDesc(
            type = GenerationPolicy.WindowType.APPLICATION,
            layer = 0,
            box = LineBox(0, 0, w, h),
            pkg = appPkg,
            title = "DuckDuckGo",
            focused = true,
            active = true
        )
        val statusBar = GenerationPolicy.WindowDesc(
            type = GenerationPolicy.WindowType.SYSTEM,
            layer = 1,
            box = LineBox(0, 0, w, 132),
            pkg = "com.android.systemui"
        )
        val navBar = GenerationPolicy.WindowDesc(
            type = GenerationPolicy.WindowType.SYSTEM,
            layer = 2,
            box = LineBox(0, 2322, w, h),
            pkg = "com.android.systemui"
        )
        val ownA11y = GenerationPolicy.WindowDesc(
            type = GenerationPolicy.WindowType.ACCESSIBILITY_OVERLAY,
            layer = 4,
            box = LineBox(0, 1378, 290, 1536),
            pkg = ownPkg
        )

        // 初始稳定态
        val r0 = GenerationPolicy.classifyWindowTransition(
            windows = listOf(ownA11y, navBar, statusBar, baseApp),
            rootActivePkg = appPkg,
            ownPkg = ownPkg,
            screenW = w,
            screenH = h,
            imeHeight = 0,
            avoidRects = emptyList(),
            prev = GenerationPolicy.PrevWindowState()
        )
        assertEquals(appPkg, r0.effectiveActivePkg)
        assertFalse(r0.shouldClear)

        // 场景 A：系统浮层胶囊出现（对应真机日志第 51 行 系统#L2[0,0][1080,120](,)）
        val sysPill = GenerationPolicy.WindowDesc(
            type = GenerationPolicy.WindowType.SYSTEM,
            layer = 2,
            box = LineBox(0, 0, w, 120),
            pkg = "com.android.systemui",
            title = ","
        )
        val rSysPill = GenerationPolicy.classifyWindowTransition(
            windows = listOf(ownA11y, navBar.copy(layer = 3), sysPill, statusBar, baseApp),
            rootActivePkg = "com.android.systemui",
            ownPkg = ownPkg,
            screenW = w,
            screenH = h,
            imeHeight = 0,
            avoidRects = emptyList(),
            prev = r0.nextState
        )
        assertTrue("系统浮层胶囊必须在白名单内", rSysPill.whitelisted)
        assertFalse("系统浮层胶囊不得触发清场", rSysPill.shouldClear)
        assertEquals(GenerationPolicy.ChangeKind.SYSTEM_OVERLAY, rSysPill.kind)
        assertEquals(appPkg, rSysPill.effectiveActivePkg)

        // 场景 B：输入法弹出 + 避让区变化 + 输入法包短暂抢占 rootInActiveWindow（对应真机日志第 52-55 行）
        val imeWin = GenerationPolicy.WindowDesc(
            type = GenerationPolicy.WindowType.INPUT_METHOD,
            layer = 1,
            box = LineBox(0, 1152, w, h),
            pkg = "com.google.android.inputmethod.latin",
            focused = true,
            active = true
        )
        val rIme = GenerationPolicy.classifyWindowTransition(
            windows = listOf(ownA11y.copy(layer = 5), navBar.copy(layer = 4), sysPill.copy(layer = 3), statusBar.copy(layer = 2), imeWin, baseApp),
            rootActivePkg = "com.google.android.inputmethod.latin",
            ownPkg = ownPkg,
            screenW = w,
            screenH = h,
            imeHeight = 1170,
            avoidRects = listOf(LineBox(0, 1152, w, h)),
            prev = rSysPill.nextState
        )
        assertTrue("输入法弹出必须在白名单内", rIme.whitelisted)
        assertFalse("输入法弹出不得触发清场", rIme.shouldClear)
        assertEquals(GenerationPolicy.ChangeKind.IME, rIme.kind)
        assertEquals("输入法不得污染目标应用包名", appPkg, rIme.effectiveActivePkg)
        assertFalse(
            "即使外部代次推进，白名单内 IME 变化也禁止清场",
            GenerationPolicy.shouldClearForGeneration(prevEpoch = 2L, newEpoch = 3L, kind = rIme.kind, winBlocked = false)
        )

        // 场景 C：窄条高系统侧边浮层（height > screenH/2 但 width < 70%）不应误判为通知栏
        val sidePanel = GenerationPolicy.WindowDesc(
            type = GenerationPolicy.WindowType.SYSTEM,
            layer = 3,
            box = LineBox(960, 200, w, 1800),
            pkg = "com.android.systemui",
            focused = true
        )
        val rSide = GenerationPolicy.classifyWindowTransition(
            windows = listOf(ownA11y, sidePanel, navBar, statusBar, baseApp),
            rootActivePkg = "com.android.systemui",
            ownPkg = ownPkg,
            screenW = w,
            screenH = h,
            imeHeight = 0,
            avoidRects = listOf(sidePanel.box),
            prev = r0.nextState
        )
        assertFalse("窄侧边系统浮层不得误判为全屏通知栏", rSide.isRealShade)
        assertTrue("窄侧边系统浮层必须在白名单内", rSide.whitelisted)
        assertFalse("窄侧边系统浮层不得清场", rSide.shouldClear)

        // 场景 D：第三方避让区悬浮窗（如宠物/浮球/小窗）出现并短暂获焦
        val avoidPet = GenerationPolicy.WindowDesc(
            type = GenerationPolicy.WindowType.APPLICATION,
            layer = 3,
            box = LineBox(680, 420, 1040, 820),
            pkg = "com.thirdparty.floatingpet",
            focused = true,
            active = true
        )
        val rAvoid = GenerationPolicy.classifyWindowTransition(
            windows = listOf(ownA11y, avoidPet, navBar, statusBar, baseApp.copy(focused = false, active = false)),
            rootActivePkg = "com.thirdparty.floatingpet",
            ownPkg = ownPkg,
            screenW = w,
            screenH = h,
            imeHeight = 0,
            avoidRects = listOf(avoidPet.box),
            prev = r0.nextState
        )
        assertTrue("避让区浮窗必须在白名单内", rAvoid.whitelisted)
        assertFalse("避让区浮窗不得清场", rAvoid.shouldClear)
        assertEquals(GenerationPolicy.ChangeKind.AVOID_RECT, rAvoid.kind)
        assertEquals("避让区浮窗不得覆盖底层目标应用包名", appPkg, rAvoid.effectiveActivePkg)
        assertFalse(
            "白名单 AVOID_RECT 代次变化不得清场",
            GenerationPolicy.shouldClearForGeneration(prevEpoch = 2L, newEpoch = 3L, kind = GenerationPolicy.ChangeKind.AVOID_RECT, winBlocked = false)
        )
    }

    @Test
    fun generationWhitelist_clearsOnGenuinePkgPageShadeAndWindowSwitch() {
        val ownPkg = "app.qingyi"
        val appPkg = "com.duckduckgo.mobile.android"
        val w = 1080
        val h = 2376

        val baseApp = GenerationPolicy.WindowDesc(
            type = GenerationPolicy.WindowType.APPLICATION,
            layer = 0,
            box = LineBox(0, 0, w, h),
            pkg = appPkg,
            title = "DuckDuckGo",
            focused = true,
            active = true
        )
        val r0 = GenerationPolicy.classifyWindowTransition(
            windows = listOf(baseApp),
            rootActivePkg = appPkg,
            ownPkg = ownPkg,
            screenW = w,
            screenH = h,
            imeHeight = 0,
            avoidRects = emptyList(),
            prev = GenerationPolicy.PrevWindowState()
        )

        // 1) 真实同包大弹层/切页（对应真机日志第 105 行 应用#L1*+[0,419][1080,2795] 覆盖 L0）
        val sheetApp = GenerationPolicy.WindowDesc(
            type = GenerationPolicy.WindowType.APPLICATION,
            layer = 1,
            box = LineBox(0, 419, w, 2795),
            pkg = appPkg,
            focused = true,
            active = true
        )
        val rPage = GenerationPolicy.classifyWindowTransition(
            windows = listOf(sheetApp, baseApp.copy(focused = false, active = false)),
            rootActivePkg = appPkg,
            ownPkg = ownPkg,
            screenW = w,
            screenH = h,
            imeHeight = 0,
            avoidRects = emptyList(),
            prev = r0.nextState
        )
        assertEquals(GenerationPolicy.ChangeKind.PAGE_CHANGE, rPage.kind)
        assertTrue("真实同包切页必须清场", rPage.shouldClear)
        assertTrue(GenerationPolicy.shouldClearForGeneration(3L, 4L, rPage.kind, false))

        // 2) 真实切换前台应用（对应真机日志第 352-356 行 切到桌面 com.bbk.launcher2）
        val launcher = GenerationPolicy.WindowDesc(
            type = GenerationPolicy.WindowType.APPLICATION,
            layer = 0,
            box = LineBox(0, 0, w, h),
            pkg = "com.bbk.launcher2",
            title = "系统桌面",
            focused = true,
            active = true
        )
        val rPkg = GenerationPolicy.classifyWindowTransition(
            windows = listOf(launcher),
            rootActivePkg = "com.bbk.launcher2",
            ownPkg = ownPkg,
            screenW = w,
            screenH = h,
            imeHeight = 0,
            avoidRects = emptyList(),
            prev = r0.nextState
        )
        assertEquals(GenerationPolicy.ChangeKind.PKG_CHANGE, rPkg.kind)
        assertTrue("真实切包必须清场", rPkg.shouldClear)
        assertTrue(GenerationPolicy.shouldClearForGeneration(4L, 5L, rPkg.kind, false))

        // 3) 真实全屏下拉通知栏
        val fullShade = GenerationPolicy.WindowDesc(
            type = GenerationPolicy.WindowType.SYSTEM,
            layer = 5,
            box = LineBox(0, 0, w, h),
            pkg = "com.android.systemui",
            focused = true,
            active = true
        )
        val rShade = GenerationPolicy.classifyWindowTransition(
            windows = listOf(fullShade, baseApp),
            rootActivePkg = "com.android.systemui",
            ownPkg = ownPkg,
            screenW = w,
            screenH = h,
            imeHeight = 0,
            avoidRects = emptyList(),
            prev = r0.nextState
        )
        assertEquals(GenerationPolicy.ChangeKind.SHADE, rShade.kind)
        assertTrue(rShade.isRealShade)
        assertTrue("真实下拉通知栏必须清场", rShade.shouldClear)

        // 4) 真实多任务切窗动画（大应用窗口滑出屏幕边界）
        val switchingWin = baseApp.copy(box = LineBox(-220, 0, w - 220, h))
        val rSwitch = GenerationPolicy.classifyWindowTransition(
            windows = listOf(switchingWin),
            rootActivePkg = appPkg,
            ownPkg = ownPkg,
            screenW = w,
            screenH = h,
            imeHeight = 0,
            avoidRects = emptyList(),
            prev = r0.nextState
        )
        assertEquals(GenerationPolicy.ChangeKind.WINDOW_SWITCH, rSwitch.kind)
        assertTrue(rSwitch.isWindowSwitching)
        assertTrue("真实切窗动画必须清场", rSwitch.shouldClear)
    }

    // ================= 2) 反号/低置信漂移块不画单元测试 =================

    @Test
    fun drawGate_blocksOppositeSignAndLowConfidenceDriftedBlocksButAllowsHealthyAndFixed() {
        // 1) 方向反号块（主滚动 -24px，块误配到 +14px）-> 禁止绘制
        val oppY = BlockDrawGate.evaluate(
            BlockDrawGate.BlockDrawState(
                isFixed = false,
                trackState = ShiftTrack.TrackState.VERIFIED,
                matchScore = 5.0f,
                rowError = 0.20f,
                blockDx = 0,
                blockDy = 14,
                expectedDx = 0,
                expectedDy = -24,
                hasExpectedMotion = true,
                suspectDrift = false,
                signReversed = false
            )
        )
        assertEquals(BlockDrawGate.DrawDecision.SUPPRESS_SIGN_REVERSED, oppY)
        assertFalse(oppY.shouldDraw)

        // 横向反号块 -> 禁止绘制
        val oppX = BlockDrawGate.evaluate(
            BlockDrawGate.BlockDrawState(
                isFixed = false,
                trackState = ShiftTrack.TrackState.VERIFIED,
                matchScore = 4.0f,
                rowError = 0.10f,
                blockDx = 12,
                blockDy = 0,
                expectedDx = -20,
                expectedDy = 0,
                hasExpectedMotion = true,
                suspectDrift = false,
                signReversed = false
            )
        )
        assertEquals(BlockDrawGate.DrawDecision.SUPPRESS_SIGN_REVERSED, oppX)
        assertFalse(oppX.shouldDraw)

        // 2) 低置信且位置漂移块（高 matchScore 或高 rowError 且偏离共识 >16px）-> 禁止绘制
        val lowConfDrift = BlockDrawGate.evaluate(
            BlockDrawGate.BlockDrawState(
                isFixed = false,
                trackState = ShiftTrack.TrackState.VERIFIED,
                matchScore = 11.5f, // > 8.5f
                rowError = 0.30f,
                blockDx = 0,
                blockDy = -48,
                expectedDx = 0,
                expectedDy = -16, // 偏离 32px > 16px
                hasExpectedMotion = true,
                suspectDrift = false,
                signReversed = false
            )
        )
        assertEquals(BlockDrawGate.DrawDecision.SUPPRESS_LOW_CONF_DRIFT, lowConfDrift)
        assertFalse(lowConfDrift.shouldDraw)

        val highRowErrDrift = BlockDrawGate.evaluate(
            BlockDrawGate.BlockDrawState(
                isFixed = false,
                trackState = ShiftTrack.TrackState.VERIFIED,
                matchScore = 4.0f,
                rowError = 0.62f, // >= 0.45f
                blockDx = 0,
                blockDy = -50,
                expectedDx = 0,
                expectedDy = -14, // 偏离 36px > 16px
                hasExpectedMotion = true,
                suspectDrift = false,
                signReversed = false
            )
        )
        assertEquals(BlockDrawGate.DrawDecision.SUPPRESS_LOW_CONF_DRIFT, highRowErrDrift)
        assertFalse(highRowErrDrift.shouldDraw)

        // 3) 大位移/反号振荡标记 suspectDrift -> 未重新核验前禁止绘制
        assertTrue(BlockDrawGate.isSharpFrameSignFlip(400, -358))
        assertFalse(BlockDrawGate.isSharpFrameSignFlip(-12, -10))
        val suspect = BlockDrawGate.evaluate(
            BlockDrawGate.BlockDrawState(
                isFixed = false,
                trackState = ShiftTrack.TrackState.VERIFIED,
                matchScore = 3.0f,
                rowError = 0.10f,
                blockDx = 0,
                blockDy = 0,
                expectedDx = 0,
                expectedDy = 0,
                hasExpectedMotion = false,
                suspectDrift = true,
                signReversed = false
            )
        )
        assertEquals(BlockDrawGate.DrawDecision.SUPPRESS_SUSPECT_DRIFT, suspect)
        assertFalse(suspect.shouldDraw)

        // 4) 固定顶栏 (0,0) 在页面滚动 -30px 时不算反号、不漂移 -> 正常绘制
        val fixedHeader = BlockDrawGate.evaluate(
            BlockDrawGate.BlockDrawState(
                isFixed = true,
                trackState = ShiftTrack.TrackState.VERIFIED,
                matchScore = 0.5f,
                rowError = 0.05f,
                blockDx = 0,
                blockDy = 0,
                expectedDx = 0,
                expectedDy = -30,
                hasExpectedMotion = true,
                suspectDrift = false,
                signReversed = false
            )
        )
        assertEquals(BlockDrawGate.DrawDecision.ALLOW, fixedHeader)
        assertTrue(fixedHeader.shouldDraw)

        // 5) 正常高置信同向块 -> 正常绘制
        val healthy = BlockDrawGate.evaluate(
            BlockDrawGate.BlockDrawState(
                isFixed = false,
                trackState = ShiftTrack.TrackState.VERIFIED,
                matchScore = 2.5f,
                rowError = 0.12f,
                blockDx = 0,
                blockDy = -12,
                expectedDx = 0,
                expectedDy = -10,
                hasExpectedMotion = true,
                suspectDrift = false,
                signReversed = false
            )
        )
        assertEquals(BlockDrawGate.DrawDecision.ALLOW, healthy)
        assertTrue(healthy.shouldDraw)

        // 6) 低置信但未漂移（位置吻合共识）-> 允许绘制，避免无故闪烁
        val lowConfNoDrift = BlockDrawGate.evaluate(
            BlockDrawGate.BlockDrawState(
                isFixed = false,
                trackState = ShiftTrack.TrackState.VERIFIED,
                matchScore = 10.5f,
                rowError = 0.20f,
                blockDx = 0,
                blockDy = -10,
                expectedDx = 0,
                expectedDy = -10,
                hasExpectedMotion = true,
                suspectDrift = false,
                signReversed = false
            )
        )
        assertEquals(BlockDrawGate.DrawDecision.ALLOW, lowConfNoDrift)
        assertTrue(lowConfNoDrift.shouldDraw)
    }

    // ================= 3) 慢拖预测不闪回单元测试 =================

    @Test
    fun slowDragPredictor_monotonicSmoothFollowWithoutFlashbackAndConfirmsTrueReversal() {
        val predictor = SlowDragPredictor()
        var y = 1000
        val ys = ArrayList<Int>()
        ys.add(y)

        // 连续 4 帧慢拖上滑 (-8, -10, -8, -10)
        for (dy in listOf(-8, -10, -8, -10)) {
            predictor.onVerifiedMotion(0, dy, highConfidence = true)
            val clamp = predictor.clampMonotonicPosition(0, y, 0, y + dy)
            y = clamp.top
            ys.add(y)
        }
        assertTrue(predictor.isActive)
        assertEquals(-1, predictor.dirY)

        // 第 5 帧丢失匹配，进入慢拖预测（无共识，靠平滑速度延续）
        val p1 = predictor.predictStep(consensusDx = null, consensusDy = null, predictedIndex = 0)
        assertNotNull("慢拖预测帧应给出平滑延续步长", p1)
        assertTrue("慢拖上滑预测步长必须 <= 0，实得 ${p1!!.second}", p1.second < 0)
        assertTrue("慢拖预测步长应平滑有界", abs(p1.second) <= 16)
        y += p1.second
        ys.add(y)

        // 第 6 帧共识噪声偶发反向 +6 -> 预测步长必须钳为 0，不得闪回
        val pOppNoise = predictor.predictStep(consensusDx = 0, consensusDy = 6, predictedIndex = 1)
        assertNotNull(pOppNoise)
        assertEquals("反向噪声下预测不得闪回", 0, pOppNoise!!.second)
        y += pOppNoise.second
        ys.add(y)

        // 第 7 帧预测超调后实测回拉 +6px（单帧反向噪声，未确认换向）-> 单调钳位在前沿不闪回
        predictor.onVerifiedMotion(0, 6, highConfidence = true) // 仅第 1 帧反向，不立即换向
        assertFalse(predictor.lastFrameConfirmedReversal)
        val clampOvershoot = predictor.clampMonotonicPosition(0, y, 0, y + 6)
        assertTrue("预测超调后的小幅回拉必须被单调钳位", clampOvershoot.clamped)
        assertFalse(clampOvershoot.severeBackwardConflict)
        assertEquals(y, clampOvershoot.top)
        ys.add(clampOvershoot.top)

        // 迟到 OCR 企图把块回锚到旧位置 y + 20 -> must detect flashback
        assertTrue("迟到 OCR 回拉旧位置必须被拦截", predictor.wouldFlashBack(0, y, 0, y + 20))
        assertFalse("沿当前拖动方向前进不算闪回", predictor.wouldFlashBack(0, y, 0, y - 4))

        // 验证整段慢拖轨迹严格单调非增（0 次闪回）
        for (i in 1 until ys.size) {
            assertTrue("慢拖上滑位置发生闪回: frame ${i - 1}=${ys[i - 1]} -> frame $i=${ys[i]}", ys[i] <= ys[i - 1])
        }

        // 连续第 2 帧高置信反向 (+10) -> 确认用户真正反向拖动，允许正常换向
        predictor.onVerifiedMotion(0, 10, highConfidence = true)
        assertTrue("连续 2 帧高置信反向应确认换向", predictor.lastFrameConfirmedReversal)
        assertEquals(1, predictor.dirY)
        val afterFlip = predictor.clampMonotonicPosition(0, y, 0, y + 10)
        assertFalse(afterFlip.clamped)
        assertEquals(y + 10, afterFlip.top)

        // 连续 2 帧静止 -> 退出慢拖状态
        predictor.onVerifiedMotion(0, 0, highConfidence = true)
        assertTrue(predictor.isActive)
        predictor.onVerifiedMotion(0, 0, highConfidence = true)
        assertFalse("连续 2 帧静止应重置慢拖态", predictor.isActive)
    }

    @Test
    fun shiftTrack_slowDragDoesNotStickAtZeroOnLightBackgroundWhileFixedHeaderStaysZero() {
        val w = 360
        val h = 640
        // 构造大面积白底 + 稀疏浅灰细字块：移动 -6px 时原位差 s0 介于 3..13（<= GOOD=14），但真实位移 -6px 处得分为 0
        val bg = 0xFFF8F8F8.toInt()
        val ink = 0xFFB0B0B0.toInt()
        val pxA = IntArray(w * h) { bg }
        // 顶部固定栏（高度 40，黑字）
        for (y in 20 until 52) for (x in 40 until 260 step 12) {
            for (dx in 0 until 4) pxA[y * w + x + dx] = 0xFF101010.toInt()
        }
        // 正文细字块（位于 y=240..300，浅灰细笔画，使 6px 位移的 s0 落在 4..12 之间）
        for (y in 252 until 288 step 6) {
            for (x in 40 until 320 step 16) {
                for (dx in 0 until 6) pxA[y * w + x + dx] = ink
                for (dx in 0 until 6) pxA[(y + 2) * w + x + dx] = ink
            }
        }
        // 第二帧：固定栏不动，正文区域 (y >= 100) 慢拖上移 -6px
        val pxB = pxA.copyOf()
        for (y in 100 until h) {
            val sy = y + 6
            for (x in 0 until w) {
                pxB[y * w + x] = if (sy in 100 until h) pxA[sy * w + x] else bg
            }
        }

        val gA = ShiftTrack.buildGrid(pxA, w, h, w)
        val gB = ShiftTrack.buildGrid(pxB, w, h, w)
        val bodyPatch = ShiftTrack.extract(gA, 32, 240, 328, 300)
        val s0 = ShiftTrack.score(gB, bodyPatch, 32, 240, 0, 0, 0.2f)
        val sReal = ShiftTrack.score(gB, bodyPatch, 32, 240, 0, -6)
        assertTrue("构造用例需满足 2 < s0 <= GOOD，实得 s0=$s0", s0 > 2.0f && s0 <= ShiftTrack.GOOD)
        assertTrue("真实位移 -6px 得分应接近 0，实得 sReal=$sReal", sReal < 1.0f)

        val budget = ShiftTrack.SearchBudget()
        val mBody = ShiftTrack.track(
            gB, bodyPatch, 32, 240, 328, 300,
            verticalDy = null, hintDx = 0, hintDy = -6,
            maxSearch = 96, frameW = w, frameH = h,
            budget = budget, allow2D = false, predDx = 0, predDy = -6
        )
        assertTrue("慢拖正文块应跟踪到 -6px 而非粘在原位 0px", mBody.ok && mBody.dy == -6)
        assertEquals("快路径比对零探索预算", 0, budget.usedSamples)

        val headerPatch = ShiftTrack.extract(gA, 32, 16, 268, 56)
        val mHeader = ShiftTrack.track(
            gB, headerPatch, 32, 16, 268, 56,
            verticalDy = 0, hintDx = 0, hintDy = -6,
            maxSearch = 96, frameW = w, frameH = h,
            budget = budget, allow2D = false, predDx = 0, predDy = -6
        )
        assertTrue("固定顶栏必须稳停原位 (0,0)", mHeader.ok && mHeader.dx == 0 && mHeader.dy == 0)
        assertEquals(0, budget.usedSamples)
    }

    // ================= 4) 量化验收回放（修复前 vs 修复后） =================

    @Test
    fun quantitativeAcceptance_logReplayAndConstructedBenchmarks() {
        val ownPkg = "app.qingyi"
        val ddgPkg = "com.duckduckgo.mobile.android"
        val launcherPkg = "com.bbk.launcher2"
        val w = 1080
        val h = 2376

        // --- A. generation 白名单量化验收（回放真机日志 qingyi-20270101-134615-s1_0_g663.txt + 构造白名单场景） ---
        data class WinScenario(
            val name: String,
            val isRealPageOrPkgChange: Boolean,
            val existingBlocks: Int,
            val windows: List<GenerationPolicy.WindowDesc>,
            val rootPkg: String?,
            val imeH: Int,
            val avoids: List<LineBox>,
            val logObservedLegacyClear: Boolean // 真机日志/旧逻辑下是否触发了清场
        )

        val baseDdg = GenerationPolicy.WindowDesc(GenerationPolicy.WindowType.APPLICATION, 0, LineBox(0, 0, w, h), ddgPkg, "DuckDuckGo", true, true)
        val status = GenerationPolicy.WindowDesc(GenerationPolicy.WindowType.SYSTEM, 1, LineBox(0, 0, w, 132), "com.android.systemui")
        val nav = GenerationPolicy.WindowDesc(GenerationPolicy.WindowType.SYSTEM, 2, LineBox(0, 2322, w, h), "com.android.systemui")
        val a11y = GenerationPolicy.WindowDesc(GenerationPolicy.WindowType.ACCESSIBILITY_OVERLAY, 4, LineBox(0, 1378, 290, 1536), ownPkg)
        val sysPill = GenerationPolicy.WindowDesc(GenerationPolicy.WindowType.SYSTEM, 2, LineBox(0, 0, w, 120), "com.android.systemui", ",")
        val imeFull = GenerationPolicy.WindowDesc(GenerationPolicy.WindowType.INPUT_METHOD, 1, LineBox(0, 1152, w, h), "com.google.android.inputmethod.latin", focused = true, active = true)
        val imeMid = GenerationPolicy.WindowDesc(GenerationPolicy.WindowType.INPUT_METHOD, 1, LineBox(0, 1776, w, 3000), "com.google.android.inputmethod.latin")
        val sideBar = GenerationPolicy.WindowDesc(GenerationPolicy.WindowType.SYSTEM, 3, LineBox(960, 200, w, 1800), "com.android.systemui", focused = true)
        val avoidPet = GenerationPolicy.WindowDesc(GenerationPolicy.WindowType.APPLICATION, 3, LineBox(680, 420, 1040, 820), "com.thirdparty.pet", focused = true, active = true)
        val ddgSheet = GenerationPolicy.WindowDesc(GenerationPolicy.WindowType.APPLICATION, 1, LineBox(0, 419, w, 2795), ddgPkg, focused = true, active = true)
        val launcher = GenerationPolicy.WindowDesc(GenerationPolicy.WindowType.APPLICATION, 0, LineBox(0, 0, w, h), launcherPkg, "系统桌面", true, true)

        val genScenarios = listOf(
            // 真机日志第 51 行：系统顶部小浮层出现
            WinScenario("log_L51_sys_pill", false, 8, listOf(a11y, nav.copy(layer = 3), sysPill, status, baseDdg), "com.android.systemui", 0, emptyList(), true),
            // 真机日志第 52-55 行：输入法弹出（日志实际清场 10 块）
            WinScenario("log_L52_ime_open", false, 10, listOf(a11y.copy(layer = 5), nav.copy(layer = 4), sysPill.copy(layer = 3), status.copy(layer = 2), imeFull, baseDdg), "com.google.android.inputmethod.latin", 1170, listOf(imeFull.box), true),
            // 真机日志第 75-77 行：输入法半收起
            WinScenario("log_L75_ime_shrink", false, 3, listOf(a11y.copy(layer = 5), nav.copy(layer = 4), sysPill.copy(layer = 3), status.copy(layer = 2), imeMid, baseDdg), ddgPkg, 546, listOf(imeMid.box), false),
            // 真机日志第 84-86 行：输入法完全收起
            WinScenario("log_L84_ime_close", false, 3, listOf(a11y, nav.copy(layer = 3), sysPill, status, baseDdg), ddgPkg, 0, emptyList(), false),
            // 构造：高窄系统侧边浮层（旧逻辑 r.height() > h/2 误判 shade=true 清场）
            WinScenario("synth_narrow_sys_sidebar", false, 10, listOf(a11y, sideBar, nav, status, baseDdg), "com.android.systemui", 0, listOf(sideBar.box), true),
            // 构造：第三方避让区浮窗短暂抢焦（旧逻辑 normPkg != activePkgName 误清场）
            WinScenario("synth_avoid_pet_focus", false, 10, listOf(a11y, avoidPet, nav, status, baseDdg.copy(focused = false, active = false)), "com.thirdparty.pet", 0, listOf(avoidPet.box), true),
            // 真机日志第 104-105 行：真实同包大弹层菜单（真切页，应清场）
            WinScenario("log_L105_ddg_sheet", true, 9, listOf(a11y.copy(layer = 5), nav.copy(layer = 4), sysPill.copy(layer = 3), status.copy(layer = 2), ddgSheet, baseDdg.copy(focused = false, active = false)), ddgPkg, 0, emptyList(), true),
            // 真机日志第 352-356 行：真实切回桌面（真切包，应清场）
            WinScenario("log_L352_launcher_pkg", true, 11, listOf(a11y.copy(layer = 2), nav.copy(layer = 1), launcher), launcherPkg, 0, emptyList(), true)
        )

        var prevState = GenerationPolicy.classifyWindowTransition(
            windows = listOf(a11y, nav, status, baseDdg),
            rootActivePkg = ddgPkg, ownPkg = ownPkg, screenW = w, screenH = h, imeHeight = 0, avoidRects = emptyList(),
            prev = GenerationPolicy.PrevWindowState()
        ).nextState

        var legacyFalseClears = 0
        var legacyFalseClearedBlocks = 0
        var fixedFalseClears = 0
        var fixedFalseClearedBlocks = 0
        var fixedTrueClears = 0
        var totalTrueChanges = 0

        for (sc in genScenarios) {
            val res = GenerationPolicy.classifyWindowTransition(
                windows = sc.windows,
                rootActivePkg = sc.rootPkg,
                ownPkg = ownPkg,
                screenW = w,
                screenH = h,
                imeHeight = sc.imeH,
                avoidRects = sc.avoids,
                prev = prevState
            )
            prevState = res.nextState
            if (sc.isRealPageOrPkgChange) {
                totalTrueChanges++
                if (res.shouldClear) fixedTrueClears++
                // 为后续场景恢复基态（切回 DDG 前）
                if (sc.name == "log_L105_ddg_sheet") {
                    prevState = prevState.copy(largeAppCount = 1, topLargeAppBox = baseDdg.box)
                }
            } else {
                if (sc.logObservedLegacyClear) {
                    legacyFalseClears++
                    legacyFalseClearedBlocks += sc.existingBlocks
                }
                if (res.shouldClear) {
                    fixedFalseClears++
                    fixedFalseClearedBlocks += sc.existingBlocks
                }
            }
        }
        assertEquals("白名单内误清场次数必须降为 0", 0, fixedFalseClears)
        assertEquals("白名单内误清译文块数必须降为 0", 0, fixedFalseClearedBlocks)
        assertEquals("真实切页/切包清场召回必须保持 100%", totalTrueChanges, fixedTrueClears)
        assertTrue("基线应存在误清场以验证修复收益", legacyFalseClears >= 4)

        // --- B. 反号/低置信漂移块绘制量化验收（真机日志大位移/反号段 + 构造 40 块集） ---
        // 真机日志：seq=26(320px, 10块 suspectDrift * 1帧) + seq=48..50(400->-358->0, 8块 * 3帧) + seq=55..66(342px, 8块 * 12帧)
        val logDriftBlockFrames = ArrayList<BlockDrawGate.BlockDrawState>()
        repeat(10) {
            logDriftBlockFrames.add(BlockDrawGate.BlockDrawState(false, ShiftTrack.TrackState.VERIFIED, 4f, 0.2f, 0, 320, 0, 320, true, suspectDrift = true, signReversed = false))
        }
        repeat(8 * 3) {
            logDriftBlockFrames.add(BlockDrawGate.BlockDrawState(false, ShiftTrack.TrackState.VERIFIED, 6f, 0.2f, 0, -358, 0, 400, true, suspectDrift = true, signReversed = true))
        }
        repeat(8 * 12) {
            logDriftBlockFrames.add(BlockDrawGate.BlockDrawState(false, ShiftTrack.TrackState.VERIFIED, 5f, 0.2f, 0, 342, 0, 342, true, suspectDrift = true, signReversed = false))
        }
        // 构造集：12 块反号 + 10 块低置信且漂移 + 8 块疑似漂移 + 10 块健康/固定栏
        val constructedBad = ArrayList<BlockDrawGate.BlockDrawState>()
        repeat(12) {
            constructedBad.add(BlockDrawGate.BlockDrawState(false, ShiftTrack.TrackState.VERIFIED, 5.5f, 0.2f, 0, 14, 0, -22, true, suspectDrift = false, signReversed = false))
        }
        repeat(10) {
            constructedBad.add(BlockDrawGate.BlockDrawState(false, ShiftTrack.TrackState.VERIFIED, 11.2f, 0.55f, 0, -44, 0, -12, true, suspectDrift = false, signReversed = false))
        }
        repeat(8) {
            constructedBad.add(BlockDrawGate.BlockDrawState(false, ShiftTrack.TrackState.PREDICTED, 9.5f, 0.5f, 0, -10, 0, 0, false, suspectDrift = false, signReversed = false, unverifiedDriftPx = 28))
        }
        val constructedGood = List(10) { i ->
            BlockDrawGate.BlockDrawState(isFixed = (i < 2), ShiftTrack.TrackState.VERIFIED, 2.0f, 0.08f, 0, if (i < 2) 0 else -12, 0, -12, true, suspectDrift = false, signReversed = false)
        }

        val legacyLogBadDraws = logDriftBlockFrames.size // 旧 publish() 无绘制门禁，全量绘制
        val fixedLogBadDraws = logDriftBlockFrames.count { BlockDrawGate.evaluate(it).shouldDraw }
        val legacyConstructedBadDraws = constructedBad.size
        val fixedConstructedBadDraws = constructedBad.count { BlockDrawGate.evaluate(it).shouldDraw }
        val fixedConstructedGoodDraws = constructedGood.count { BlockDrawGate.evaluate(it).shouldDraw }

        assertEquals("日志回放疑似漂移/反号块绘制次数必须降为 0", 0, fixedLogBadDraws)
        assertEquals("构造集反号/低置信漂移块绘制次数必须降为 0", 0, fixedConstructedBadDraws)
        assertEquals("健康块与固定栏绘制保持 100%", constructedGood.size, fixedConstructedGoodDraws)

        // --- C. 慢拖预测闪回量化验收（3 条慢拖轨迹 × 20 帧 = 60 帧，含丢帧预测、超调回拉、单帧反向噪声、迟到 OCR 回锚） ---
        // 事件序列（每帧：expectedDelta, isMissedFrame, noisyCandidateOffsetFromPrev, lateOcrStaleLagPx）
        data class DragStep(val realDelta: Int, val missed: Boolean, val verifiedMeasDelta: Int, val lateOcrBehindPx: Int)
        val steps = listOf(
            DragStep(-8, false, -8, 0),
            DragStep(-8, false, -8, 0),
            DragStep(-6, true, 0, 0),      // 预测帧
            DragStep(-8, false, +4, 0),    // 预测超调后单帧回拉 +4px（旧逻辑闪回）
            DragStep(-8, false, -10, 14),  // 迟到 OCR 滞后 +14px 试图 REANCHOR（旧逻辑闪回）
            DragStep(-6, false, -6, 0),
            DragStep(-10, true, 0, 0),     // 预测帧
            DragStep(-8, true, +6, 0),     // 共识单帧反号噪声 +6px（旧逻辑闪回）
            DragStep(-8, false, -8, 0),
            DragStep(-6, false, +2, 0),    // 单帧微小回抖 +2px（旧逻辑闪回）
            DragStep(-8, false, -8, 16),   // 迟到 OCR 回锚（旧逻辑闪回）
            DragStep(-10, false, -10, 0),
            DragStep(-8, true, 0, 0),
            DragStep(-8, false, +5, 0),    // 预测后回拉 +5px（旧逻辑闪回）
            DragStep(-6, false, -6, 0),
            DragStep(-8, false, -8, 0),
            DragStep(-8, true, +4, 0),     // 预测帧遇单帧反号噪声（旧逻辑闪回）
            DragStep(-6, false, -6, 12),   // 迟到 OCR 回锚（旧逻辑闪回）
            DragStep(-8, false, -8, 0),
            DragStep(-8, false, -8, 0)
        )

        var legacyFlashbacks = 0
        var fixedFlashbacks = 0
        var totalFrames = 0

        data class AxisTrajectory(val horizontal: Boolean, val dirSign: Int)
        val trajectories = listOf(
            AxisTrajectory(horizontal = false, dirSign = -1), // 慢拖上滑 (-Y)
            AxisTrajectory(horizontal = false, dirSign = 1),  // 慢拖下滑 (+Y)
            AxisTrajectory(horizontal = true, dirSign = -1)   // 慢拖左滑 (-X)
        )

        for (traj in trajectories) {
            val dirSign = traj.dirSign
            var legacyPos = 1000
            var fixedPos = 1000
            val pred = SlowDragPredictor()
            var predIdx = 0
            for (st in steps) {
                totalFrames++
                val signedMeas = st.verifiedMeasDelta * (-dirSign)
                val signedLateLag = st.lateOcrBehindPx * (-dirSign)

                // 修复前基线：直接接受实测/共识（含单帧噪声与超调回拉），并允许迟到 OCR 直接 REANCHOR
                val prevLegacy = legacyPos
                legacyPos += signedMeas
                if ((dirSign < 0 && legacyPos > prevLegacy) || (dirSign > 0 && legacyPos < prevLegacy)) {
                    legacyFlashbacks++
                }
                if (st.lateOcrBehindPx > 0) {
                    val afterReanchor = legacyPos + signedLateLag
                    if ((dirSign < 0 && afterReanchor > legacyPos) || (dirSign > 0 && afterReanchor < legacyPos)) {
                        legacyFlashbacks++
                    }
                    legacyPos = afterReanchor
                }

                // 修复后：SlowDragPredictor 单调平滑预测 + clampMonotonicPosition + REANCHOR 防闪回
                val prevFixed = fixedPos
                if (st.missed) {
                    val cons = if (signedMeas != 0) signedMeas else null
                    val step = if (traj.horizontal) {
                        pred.predictStep(consensusDx = cons, consensusDy = null, predictedIndex = predIdx)
                    } else {
                        pred.predictStep(consensusDx = null, consensusDy = cons, predictedIndex = predIdx)
                    }
                    val delta = if (traj.horizontal) (step?.first ?: 0) else (step?.second ?: 0)
                    val cl = if (traj.horizontal) {
                        pred.clampMonotonicPosition(fixedPos, 0, fixedPos + delta, 0)
                    } else {
                        pred.clampMonotonicPosition(0, fixedPos, 0, fixedPos + delta)
                    }
                    fixedPos = if (traj.horizontal) cl.left else cl.top
                    predIdx++
                } else {
                    if (traj.horizontal) {
                        pred.onVerifiedMotion(signedMeas, 0, highConfidence = true)
                        val cl = pred.clampMonotonicPosition(fixedPos, 0, fixedPos + signedMeas, 0)
                        fixedPos = cl.left
                    } else {
                        pred.onVerifiedMotion(0, signedMeas, highConfidence = true)
                        val cl = pred.clampMonotonicPosition(0, fixedPos, 0, fixedPos + signedMeas)
                        fixedPos = cl.top
                    }
                    predIdx = 0
                }
                if ((dirSign < 0 && fixedPos > prevFixed) || (dirSign > 0 && fixedPos < prevFixed)) {
                    fixedFlashbacks++
                }
                if (st.lateOcrBehindPx > 0) {
                    val cand = fixedPos + signedLateLag
                    val blocked = if (traj.horizontal) {
                        pred.wouldFlashBack(fixedPos, 0, cand, 0)
                    } else {
                        pred.wouldFlashBack(0, fixedPos, 0, cand)
                    }
                    if (!blocked) {
                        if ((dirSign < 0 && cand > fixedPos) || (dirSign > 0 && cand < fixedPos)) {
                            fixedFlashbacks++
                        }
                        fixedPos = cand
                    }
                }
            }
        }

        assertEquals("修复后慢拖预测与回锚闪回次数必须为 0", 0, fixedFlashbacks)
        assertTrue("修复前基线应复现明显闪回", legacyFlashbacks >= 20)

        println(
            "ACCEPTANCE_METRICS | " +
                "gen_false_clears=$legacyFalseClears->$fixedFalseClears " +
                "gen_false_cleared_blocks=$legacyFalseClearedBlocks->$fixedFalseClearedBlocks " +
                "gen_true_clears=$fixedTrueClears/$totalTrueChanges | " +
                "log_bad_block_draws=$legacyLogBadDraws->$fixedLogBadDraws " +
                "synth_bad_block_draws=$legacyConstructedBadDraws->$fixedConstructedBadDraws " +
                "synth_good_block_draws=$fixedConstructedGoodDraws/${constructedGood.size} | " +
                "slow_drag_frames=$totalFrames slow_drag_flashbacks=$legacyFlashbacks->$fixedFlashbacks"
        )
    }
}
