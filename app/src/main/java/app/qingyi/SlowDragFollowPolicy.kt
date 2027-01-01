package app.qingyi

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 轻译慢拖跟随三大护栏（纯 Kotlin、零 Android Framework 依赖，便于 JVM 单测与日志回放）：
 * 1) GenerationPolicy：generation 白名单（输入法 / 系统浮层 / 避让区 / 悬浮层尺寸变化不得误清场）；
 * 2) BlockDrawGate：反号块与低置信漂移块绘制门禁（不得绘制错位/闪烁块）；
 * 3) SlowDragPredictor：慢速拖动预测单调/平滑跟随状态机（不得闪回旧位置）。
 */
internal object GenerationPolicy {
    enum class WindowType {
        APPLICATION,
        INPUT_METHOD,
        SYSTEM,
        ACCESSIBILITY_OVERLAY,
        SPLIT_SCREEN_DIVIDER,
        MAGNIFICATION_OVERLAY,
        OTHER
    }

    enum class ChangeKind(val whitelisted: Boolean, val logTag: String) {
        NONE(true, "none"),
        IME(true, "ime"),
        SYSTEM_OVERLAY(true, "system_overlay"),
        AVOID_RECT(true, "avoid_rect"),
        OVERLAY_RESIZE(true, "overlay_resize"),
        A11Y_OVERLAY(true, "a11y_overlay"),
        PKG_CHANGE(false, "pkg_change"),
        PAGE_CHANGE(false, "page_change"),
        SHADE(false, "shade"),
        WINDOW_SWITCH(false, "window_switch"),
        SESSION_RESET(false, "session_reset")
    }

    /** 白名单内的代次/拓扑变化不得清空已有译文块。 */
    val WHITELISTED_KINDS: Set<ChangeKind> = ChangeKind.entries.filter { it.whitelisted }.toSet()

    private val IME_PKG_KEYWORDS = listOf(
        "inputmethod", ".ime", "keyboard", "gboard", "sogou", "baidu.input", "iflytek", "swiftkey", "latinime"
    )
    private val SYSTEM_OVERLAY_PKGS = setOf(
        "com.android.systemui",
        "android"
    )

    data class WindowDesc(
        val type: WindowType,
        val layer: Int,
        val box: LineBox,
        val pkg: String? = null,
        val title: String? = null,
        val focused: Boolean = false,
        val active: Boolean = false
    )

    data class PrevWindowState(
        val activePkg: String? = null,
        val imeHeight: Int = 0,
        val avoidSignature: String = "",
        val largeAppCount: Int = 0,
        val topLargeAppBox: LineBox? = null,
        val topLargeAppTitle: String? = null,
        val nonAppOverlayCount: Int = 0,
        val shade: Boolean = false,
        val moving: Boolean = false
    )

    data class TransitionResult(
        val kind: ChangeKind,
        val whitelisted: Boolean,
        val shouldClear: Boolean,
        val effectiveActivePkg: String?,
        val isRealShade: Boolean,
        val isWindowSwitching: Boolean,
        val nextState: PrevWindowState
    )

    fun isLikelyImePkg(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        val low = pkg.lowercase()
        return IME_PKG_KEYWORDS.any { low.contains(it) }
    }

    private fun clippedArea(box: LineBox, screenW: Int, screenH: Int): Long {
        if (screenW <= 0 || screenH <= 0) return 0L
        val l = maxOf(0, box.left)
        val t = maxOf(0, box.top)
        val r = minOf(screenW, box.right)
        val b = minOf(screenH, box.bottom)
        if (r <= l || b <= t) return 0L
        return (r - l).toLong() * (b - t).toLong()
    }

    private fun isNearSameBox(a: LineBox, b: LineBox, tol: Int = 24): Boolean =
        abs(a.left - b.left) <= tol && abs(a.top - b.top) <= tol &&
            abs(a.right - b.right) <= tol && abs(a.bottom - b.bottom) <= tol

    /**
     * 对窗口列表与焦点包名变化进行分类，输出是否属于白名单变化以及是否应该清场。
     */
    fun classifyWindowTransition(
        windows: List<WindowDesc>,
        rootActivePkg: String?,
        ownPkg: String,
        screenW: Int,
        screenH: Int,
        imeHeight: Int,
        avoidRects: List<LineBox>,
        prev: PrevWindowState,
        statusBarH: Int = 132,
        navBarH: Int = 54
    ): TransitionResult {
        val screenArea = screenW.toLong() * screenH.toLong()
        val halfScreenArea = screenArea / 2L

        // 1. 真实下拉通知栏：系统窗口必须同时占满较宽与较高区域，排除窄侧边栏/悬浮音量条/状态胶囊
        val isRealShade = windows.any { w ->
            w.type == WindowType.SYSTEM &&
                w.box.height > screenH / 2 &&
                w.box.width >= (screenW * 0.70f).toInt()
        }

        // 2. 真实窗口切换动画：大面积应用窗口横向滑出屏幕边缘
        val isWindowSwitching = windows.any { w ->
            w.type == WindowType.APPLICATION &&
                w.pkg != ownPkg &&
                w.box.width.toLong() * w.box.height.toLong() > halfScreenArea &&
                (w.box.left < 0 || w.box.right > screenW)
        }

        val imeWindows = windows.filter { it.type == WindowType.INPUT_METHOD }
        val imePkgs = imeWindows.mapNotNull { it.pkg }.toSet()

        // 大面积应用窗口（排除本应用与避让区小浮窗）
        val appWindows = windows.filter { it.type == WindowType.APPLICATION && it.pkg != ownPkg }
        val largeAppWindows = appWindows.filter { w ->
            val area = clippedArea(w.box, screenW, screenH)
            area >= halfScreenArea && avoidRects.none { isNearSameBox(it, w.box) }
        }
        val primaryApp = largeAppWindows
            .sortedWith(compareByDescending<WindowDesc> { it.focused || it.active }.thenByDescending { it.layer })
            .firstOrNull()
            ?: appWindows
                .filter { w -> avoidRects.none { isNearSameBox(it, w.box) } }
                .maxByOrNull { clippedArea(it.box, screenW, screenH) }

        val nonAppOverlays = windows.filter { w ->
            when (w.type) {
                WindowType.INPUT_METHOD,
                WindowType.ACCESSIBILITY_OVERLAY,
                WindowType.MAGNIFICATION_OVERLAY,
                WindowType.SPLIT_SCREEN_DIVIDER -> true
                WindowType.SYSTEM -> {
                    val isStatus = w.box.top <= 4 && w.box.bottom <= statusBarH + 24
                    val isNav = w.box.bottom >= screenH - 4 && w.box.top >= screenH - navBarH - 24
                    !isStatus && !isNav && !isRealShade
                }
                else -> false
            }
        }

        val focusedWin = windows
            .filter { it.focused || it.active }
            .maxByOrNull { it.layer }

        val focusedIsAvoidFloating = focusedWin != null &&
            focusedWin.type == WindowType.APPLICATION &&
            focusedWin.pkg != ownPkg &&
            (avoidRects.any { isNearSameBox(it, focusedWin.box) } ||
                (clippedArea(focusedWin.box, screenW, screenH) < halfScreenArea && primaryApp != null && primaryApp !== focusedWin))

        val focusedIsWhitelistedOverlay = focusedWin != null && (
            focusedWin.type == WindowType.INPUT_METHOD ||
                focusedWin.type == WindowType.ACCESSIBILITY_OVERLAY ||
                focusedWin.type == WindowType.MAGNIFICATION_OVERLAY ||
                focusedWin.type == WindowType.SPLIT_SCREEN_DIVIDER ||
                (focusedWin.type == WindowType.SYSTEM && !isRealShade) ||
                focusedIsAvoidFloating
            )

        val rawPkg = rootActivePkg?.takeIf { it.isNotBlank() && it != "未知" && it != ownPkg }
        val rootIsWhitelistedPkg = rawPkg != null && (
            rawPkg in imePkgs ||
                isLikelyImePkg(rawPkg) ||
                (!isRealShade && rawPkg in SYSTEM_OVERLAY_PKGS)
            )

        // 当输入法/系统浮层/避让区浮窗短暂抢焦，且底层主应用窗口仍在时，保持原目标包名不被污染
        val primaryAppPkg = primaryApp?.pkg?.takeIf {
            it.isNotBlank() && it != ownPkg && it !in imePkgs && !isLikelyImePkg(it) && it !in SYSTEM_OVERLAY_PKGS
        }
        val effectivePkg = when {
            primaryAppPkg != null -> primaryAppPkg
            rawPkg != null && !rootIsWhitelistedPkg && !focusedIsWhitelistedOverlay -> rawPkg
            prev.activePkg != null && (focusedIsWhitelistedOverlay || rootIsWhitelistedPkg || primaryApp != null) -> prev.activePkg
            else -> prev.activePkg
        }

        val avoidSig = avoidRects.joinToString("|") { "${it.left},${it.top},${it.right},${it.bottom}" }
        val topBox = primaryApp?.box
        val topTitle = primaryApp?.title?.takeIf { it.isNotBlank() }

        // 判断是否为真正的同包切页/大弹层切换（如应用内 L1 大面积菜单/底部页压在 L0 上）
        val newLargeSheetStacked = prev.largeAppCount > 0 &&
            largeAppWindows.size > prev.largeAppCount &&
            primaryApp != null &&
            (primaryApp.focused || primaryApp.active) &&
            (prev.topLargeAppBox == null || !isNearSameBox(prev.topLargeAppBox, primaryApp.box, tol = 48))

        val kind = when {
            isRealShade -> ChangeKind.SHADE
            isWindowSwitching -> ChangeKind.WINDOW_SWITCH
            prev.activePkg != null && effectivePkg != null && effectivePkg != prev.activePkg -> ChangeKind.PKG_CHANGE
            newLargeSheetStacked -> ChangeKind.PAGE_CHANGE
            imeHeight != prev.imeHeight || (imeWindows.isNotEmpty() && (focusedWin?.type == WindowType.INPUT_METHOD || rawPkg in imePkgs || isLikelyImePkg(rawPkg))) -> ChangeKind.IME
            avoidSig != prev.avoidSignature || focusedIsAvoidFloating -> ChangeKind.AVOID_RECT
            focusedWin?.type == WindowType.ACCESSIBILITY_OVERLAY -> ChangeKind.A11Y_OVERLAY
            nonAppOverlays.size != prev.nonAppOverlayCount ||
                (focusedWin?.type == WindowType.SYSTEM && !isRealShade) ||
                (!isRealShade && rawPkg in SYSTEM_OVERLAY_PKGS) -> ChangeKind.SYSTEM_OVERLAY
            prev.topLargeAppBox != null && topBox != null && !isNearSameBox(prev.topLargeAppBox, topBox, tol = 16) &&
                effectivePkg == prev.activePkg && largeAppWindows.size == prev.largeAppCount -> ChangeKind.OVERLAY_RESIZE
            else -> ChangeKind.NONE
        }

        val nextState = PrevWindowState(
            activePkg = effectivePkg ?: prev.activePkg,
            imeHeight = imeHeight,
            avoidSignature = avoidSig,
            largeAppCount = largeAppWindows.size,
            topLargeAppBox = topBox,
            topLargeAppTitle = topTitle,
            nonAppOverlayCount = nonAppOverlays.size,
            shade = isRealShade,
            moving = isWindowSwitching
        )

        return TransitionResult(
            kind = kind,
            whitelisted = kind.whitelisted,
            shouldClear = !kind.whitelisted,
            effectiveActivePkg = effectivePkg,
            isRealShade = isRealShade,
            isWindowSwitching = isWindowSwitching,
            nextState = nextState
        )
    }

    /**
     * 清场总闸：白名单内的 generation 变化绝不清场，只有真正的 generation 变更才清场。
     */
    fun shouldClearForGeneration(
        prevEpoch: Long,
        newEpoch: Long,
        kind: ChangeKind,
        winBlocked: Boolean
    ): Boolean {
        if (winBlocked) return true
        if (kind in WHITELISTED_KINDS) return false
        if (prevEpoch >= 0L && newEpoch != prevEpoch) return true
        return !kind.whitelisted
    }
}

/**
 * 反号块 / 低置信漂移块绘制门禁：
 * - 方向反号（与主滚动/共识方向相反的非固定块）不得绘制；
 * - 疑似漂移或低置信且位置漂移的块不得绘制；
 * 避免错位盖字与来回闪烁。
 */
internal object BlockDrawGate {
    const val DOMINANT_MOTION_MIN_PX = 6
    const val OPPOSITE_SIGN_MIN_PX = 4
    const val LOW_CONF_MATCH_SCORE = 8.5f
    const val LOW_CONF_ROW_ERROR = 0.45f
    const val DRIFT_DEVIATION_PX = 16
    const val MAX_UNVERIFIED_DRIFT_PX = 24
    const val SHARP_SIGN_FLIP_PREV_PX = 200
    const val SHARP_SIGN_FLIP_CURR_PX = 150

    enum class DrawDecision(val shouldDraw: Boolean, val reason: String) {
        ALLOW(true, "ok"),
        SUPPRESS_SIGN_REVERSED(false, "sign_reversed"),
        SUPPRESS_SUSPECT_DRIFT(false, "suspect_drift"),
        SUPPRESS_LOW_CONF_DRIFT(false, "low_conf_drift")
    }

    data class BlockDrawState(
        val isFixed: Boolean,
        val trackState: ShiftTrack.TrackState,
        val matchScore: Float,
        val rowError: Float,
        val blockDx: Int,
        val blockDy: Int,
        val expectedDx: Int,
        val expectedDy: Int,
        val hasExpectedMotion: Boolean,
        val suspectDrift: Boolean,
        val signReversed: Boolean,
        val unverifiedDriftPx: Int = 0
    )

    /** 非固定块若沿主运动轴出现反向位移，判定为反号。固定栏 (0,0) 永不算反号。 */
    fun isOppositeSign(
        blockDx: Int,
        blockDy: Int,
        dominantDx: Int,
        dominantDy: Int,
        isFixed: Boolean = false
    ): Boolean {
        if (isFixed) return false
        val oppY = abs(dominantDy) >= DOMINANT_MOTION_MIN_PX &&
            abs(blockDy) >= OPPOSITE_SIGN_MIN_PX &&
            ((dominantDy > 0 && blockDy < 0) || (dominantDy < 0 && blockDy > 0))
        val oppX = abs(dominantDx) >= DOMINANT_MOTION_MIN_PX &&
            abs(blockDx) >= OPPOSITE_SIGN_MIN_PX &&
            ((dominantDx > 0 && blockDx < 0) || (dominantDx < 0 && blockDx > 0))
        return oppY || oppX
    }

    /** 相邻帧整屏大位移剧烈反号（如日志 seq=48->49: +400 -> -358）。 */
    fun isSharpFrameSignFlip(prevShift: Int, currShift: Int): Boolean =
        abs(prevShift) >= SHARP_SIGN_FLIP_PREV_PX &&
            abs(currShift) >= SHARP_SIGN_FLIP_CURR_PX &&
            ((prevShift > 0 && currShift < 0) || (prevShift < 0 && currShift > 0))

    fun evaluate(s: BlockDrawState): DrawDecision {
        if (s.signReversed) return DrawDecision.SUPPRESS_SIGN_REVERSED
        if (s.hasExpectedMotion && isOppositeSign(s.blockDx, s.blockDy, s.expectedDx, s.expectedDy, s.isFixed)) {
            return DrawDecision.SUPPRESS_SIGN_REVERSED
        }
        if (s.suspectDrift) return DrawDecision.SUPPRESS_SUSPECT_DRIFT

        val lowConf = (s.matchScore > LOW_CONF_MATCH_SCORE) ||
            (s.rowError >= LOW_CONF_ROW_ERROR) ||
            (s.trackState == ShiftTrack.TrackState.PREDICTED && !s.hasExpectedMotion) ||
            (s.trackState == ShiftTrack.TrackState.LOST)

        val deviationFromExpected = if (s.hasExpectedMotion && !s.isFixed) {
            maxOf(abs(s.blockDx - s.expectedDx), abs(s.blockDy - s.expectedDy))
        } else 0
        val movedSignificantly = abs(s.blockDx) >= OPPOSITE_SIGN_MIN_PX || abs(s.blockDy) >= OPPOSITE_SIGN_MIN_PX
        val positionDrifted = (deviationFromExpected > DRIFT_DEVIATION_PX) ||
            (s.unverifiedDriftPx >= MAX_UNVERIFIED_DRIFT_PX) ||
            (s.trackState == ShiftTrack.TrackState.PREDICTED && !s.hasExpectedMotion && movedSignificantly)

        if (lowConf && positionDrifted) {
            return DrawDecision.SUPPRESS_LOW_CONF_DRIFT
        }
        return DrawDecision.ALLOW
    }
}

/**
 * 慢速拖动预测器：
 * - 用 EMA 平滑慢拖速度，在丢跟/预测帧平滑延续位移；
 * - 硬保证预测位置沿当前拖动方向单调前进，禁止因单帧噪声、预测超调回拉或迟到 OCR 回锚而闪回旧位置；
 * - 只有连续 >=2 帧高置信反向（或明显大幅反向 >=24px、或连续 2 帧静止）才确认换向/停稳。
 */
internal class SlowDragPredictor {
    companion object {
        const val SLOW_DRAG_MIN_STEP_PX = 2
        const val SLOW_DRAG_MAX_STEP_PX = 48
        const val EMA_ALPHA = 0.45f
        const val STILL_RESET_FRAMES = 2
        const val REVERSAL_CONFIRM_FRAMES = 2
        const val LARGE_REVERSAL_PX = 24
        const val MAX_OVERSHOOT_HOLD_PX = 24
        const val MAX_CONSECUTIVE_PREDICTED = 3
        const val PREDICT_DECAY = 0.85f
    }

    var dirX: Int = 0
        private set
    var dirY: Int = 0
        private set
    var velX: Float = 0f
        private set
    var velY: Float = 0f
        private set
    var stillStreak: Int = 0
        private set
    private var oppositeStreakX: Int = 0
    private var oppositeStreakY: Int = 0
    var lastFrameConfirmedReversal: Boolean = false
        private set

    val isActive: Boolean get() = dirX != 0 || dirY != 0

    data class MonotonicClampResult(
        val left: Int,
        val top: Int,
        val clamped: Boolean,
        val severeBackwardConflict: Boolean
    )

    fun reset() {
        dirX = 0; dirY = 0
        velX = 0f; velY = 0f
        stillStreak = 0
        oppositeStreakX = 0; oppositeStreakY = 0
        lastFrameConfirmedReversal = false
    }

    private fun signOf(v: Int): Int = when {
        v > 0 -> 1
        v < 0 -> -1
        else -> 0
    }

    /** 以单帧已验证的共识/可信位移更新慢拖方向与平滑速度。 */
    fun onVerifiedMotion(dx: Int, dy: Int, highConfidence: Boolean) {
        lastFrameConfirmedReversal = false
        if (dx == 0 && dy == 0) {
            stillStreak++
            if (stillStreak >= STILL_RESET_FRAMES) reset()
            return
        }
        stillStreak = 0

        // 更新 X 轴
        updateAxis(
            d = dx,
            highConfidence = highConfidence,
            curDir = dirX,
            curVel = velX,
            curOpp = oppositeStreakX
        ) { newDir, newVel, newOpp, reversed ->
            dirX = newDir; velX = newVel; oppositeStreakX = newOpp
            if (reversed) lastFrameConfirmedReversal = true
        }

        // 更新 Y 轴
        updateAxis(
            d = dy,
            highConfidence = highConfidence,
            curDir = dirY,
            curVel = velY,
            curOpp = oppositeStreakY
        ) { newDir, newVel, newOpp, reversed ->
            dirY = newDir; velY = newVel; oppositeStreakY = newOpp
            if (reversed) lastFrameConfirmedReversal = true
        }
    }

    private inline fun updateAxis(
        d: Int,
        highConfidence: Boolean,
        curDir: Int,
        curVel: Float,
        curOpp: Int,
        apply: (Int, Float, Int, Boolean) -> Unit
    ) {
        if (d == 0) return
        if (abs(d) > SLOW_DRAG_MAX_STEP_PX) {
            // 超出慢拖范围（高速甩滑）：退出慢拖平滑态
            apply(0, 0f, 0, false)
            return
        }
        val s = signOf(d)
        if (curDir == 0) {
            if (highConfidence && abs(d) >= SLOW_DRAG_MIN_STEP_PX) {
                apply(s, d.toFloat(), 0, false)
            }
            return
        }
        if (s == curDir) {
            val blended = EMA_ALPHA * d.toFloat() + (1f - EMA_ALPHA) * curVel
            apply(curDir, blended, 0, false)
            return
        }
        // 反方向：必须高置信且连续 >=2 帧（或明显大幅反向 >=24px）才确认换向，单帧噪声绝不闪回
        if (highConfidence) {
            val nextOpp = curOpp + 1
            if (nextOpp >= REVERSAL_CONFIRM_FRAMES || abs(d) >= LARGE_REVERSAL_PX) {
                apply(s, d.toFloat(), 0, true)
            } else {
                apply(curDir, curVel, nextOpp, false)
            }
        }
    }

    /** 供下一帧跟踪快路径使用的平滑位移提示。 */
    fun predictedHint(): Pair<Int, Int> {
        val hx = if (dirX != 0) enforceMonotonicStep(velX.roundToInt(), dirX, velX) else 0
        val hy = if (dirY != 0) enforceMonotonicStep(velY.roundToInt(), dirY, velY) else 0
        return hx to hy
    }

    /**
     * 计算单调平滑的预测步长（供 PREDICTED / 慢拖保活帧使用）。
     * 若无有效拖动方向且无共识支撑，或已超连续预测上限，返回 null（不原地钉死、不反向闪回）。
     */
    fun predictStep(
        consensusDx: Int?,
        consensusDy: Int?,
        predictedIndex: Int = 0
    ): Pair<Int, Int>? {
        val stepX = predictAxis(consensusDx, dirX, velX, predictedIndex)
        val stepY = predictAxis(consensusDy, dirY, velY, predictedIndex)
        if (stepX == null && stepY == null) return null
        val dx = stepX ?: 0
        val dy = stepY ?: 0
        if (dx == 0 && dy == 0 && !isActive) return null
        return dx to dy
    }

    private fun predictAxis(consensusD: Int?, activeDir: Int, vel: Float, predictedIndex: Int): Int? {
        val effDir = when {
            activeDir != 0 -> activeDir
            consensusD != null && abs(consensusD) in SLOW_DRAG_MIN_STEP_PX..SLOW_DRAG_MAX_STEP_PX -> signOf(consensusD)
            else -> 0
        }
        if (effDir == 0) return null

        // 共识若与当前慢拖方向相反（未确认换向），钳为 0 保持单调前沿，绝不闪回
        if (consensusD != null && consensusD != 0 && signOf(consensusD) != effDir) {
            return 0
        }

        val raw = when {
            consensusD != null && signOf(consensusD) == effDir && abs(consensusD) <= SLOW_DRAG_MAX_STEP_PX -> {
                if (abs(vel) >= 1f) 0.60f * consensusD + 0.40f * vel else consensusD.toFloat()
            }
            predictedIndex < MAX_CONSECUTIVE_PREDICTED && abs(vel) >= 1f -> {
                val decay = PREDICT_DECAY.pow(predictedIndex + 1)
                vel * decay
            }
            else -> return null
        }

        return enforceMonotonicStep(raw.roundToInt(), effDir, if (abs(vel) >= 1f) vel else raw)
    }

    private fun enforceMonotonicStep(rawStep: Int, dir: Int, refVel: Float): Int {
        val mono = if (dir < 0) minOf(0, rawStep) else maxOf(0, rawStep)
        val maxMag = maxOf(6, ceil(abs(refVel) * 1.5f).toInt()).coerceAtMost(SLOW_DRAG_MAX_STEP_PX)
        return mono.coerceIn(-maxMag, maxMag)
    }

    /**
     * 对任意候选新位置执行慢拖单调防闪回钳位：
     * - 预测超调导致的小幅回拉（<=24px）钳在当前单调前沿不闪回；
     * - 大幅反向冲突（>24px）标记 severeBackwardConflict，交由上层按漂移抑制绘制。
     */
    fun clampMonotonicPosition(
        prevLeft: Int,
        prevTop: Int,
        candidateLeft: Int,
        candidateTop: Int,
        isFixed: Boolean = false,
        allowReversal: Boolean = lastFrameConfirmedReversal
    ): MonotonicClampResult {
        if (isFixed || !isActive || allowReversal) {
            return MonotonicClampResult(candidateLeft, candidateTop, clamped = false, severeBackwardConflict = false)
        }
        var outL = candidateLeft
        var outT = candidateTop
        var clamped = false
        var severe = false

        val dx = candidateLeft - prevLeft
        if (dirX != 0 && dx != 0 && signOf(dx) != dirX) {
            if (abs(dx) <= MAX_OVERSHOOT_HOLD_PX) {
                outL = prevLeft
                clamped = true
            } else {
                outL = prevLeft
                clamped = true
                severe = true
            }
        }
        val dy = candidateTop - prevTop
        if (dirY != 0 && dy != 0 && signOf(dy) != dirY) {
            if (abs(dy) <= MAX_OVERSHOOT_HOLD_PX) {
                outT = prevTop
                clamped = true
            } else {
                outT = prevTop
                clamped = true
                severe = true
            }
        }
        return MonotonicClampResult(outL, outT, clamped, severe)
    }

    /** 判断候选位置（如迟到 OCR REANCHOR）相对当前已跟踪位置是否发生慢拖闪回。 */
    fun wouldFlashBack(currentLeft: Int, currentTop: Int, candidateLeft: Int, candidateTop: Int): Boolean {
        if (!isActive || lastFrameConfirmedReversal) return false
        val dx = candidateLeft - currentLeft
        val dy = candidateTop - currentTop
        val backX = dirX != 0 && dx != 0 && signOf(dx) != dirX
        val backY = dirY != 0 && dy != 0 && signOf(dy) != dirY
        return backX || backY
    }
}
