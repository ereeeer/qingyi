package app.qingyi

import kotlin.math.abs

/**
 * 0.14.103 静止降频/瞬间唤醒控制器、基准框几何死区、双门限候选确认器与稳定度指标汇总。
 * 纯 Kotlin 无 Android Framework 依赖，便于本地 JUnit 全面单测。
 */
internal object StabilizePolicy {
    /** 同一轮只保留最早的扫描时刻，连续来帧不能把停稳扫描一直往后推。 */
    class ScanDeadline {
        var dueAtMs: Long? = null
            private set

        fun plan(nowMs: Long, delayMs: Long): Boolean {
            val proposed = nowMs + delayMs
            if (proposed >= (dueAtMs ?: Long.MAX_VALUE)) return false
            dueAtMs = proposed
            return true
        }

        fun clear() { dueAtMs = null }
    }

    // 静止渐进退避阶梯（毫秒）：首扫后无变化逐步降频至 10s 心跳；任意真实变化瞬间拉起为 0ms
    val BACKOFF_STEPS_MS = longArrayOf(250L, 600L, 1500L, 3000L, 6000L, 10_000L)

    const val STILL_FRAMES_TO_SETTLE = 4
    const val GRID_MEAN_DIFF_WAKE_THRESHOLD = 2.6f
    const val GRID_TILE_DIFF_WAKE_THRESHOLD = 14.0f
    const val REGION_DIFF_CHANGED_THRESHOLD = 8.0f

    const val DEADZONE_MIN_IOU = 0.78f
    const val DEADZONE_MIN_CONTAINMENT = 0.85f

    const val POS_CONFIRM_MIN_COUNT = 2
    const val POS_CONFIRM_MIN_MS = 450L

    const val TOPOLOGY_CONFIRM_MIN_COUNT = 3
    const val TOPOLOGY_CONFIRM_MIN_MS = 650L

    const val NUMBER_CONFIRM_MIN_COUNT = 3
    const val NUMBER_CONFIRM_MIN_MS = 650L

    data class GridDiff(
        val meanDiff: Float,
        val maxTileDiff: Float,
        val significant: Boolean
    )

    /**
     * 计算前后两帧原始底图亮度网格（ShiftTrack.Grid）的全屏均值差与局部 4x4 分块最大均值差。
     * 注意：MediaProjection 采集的是目标应用原始底图，不包含本应用无障碍叠加层。
     */
    fun computeGridDiff(prev: ShiftTrack.Grid?, curr: ShiftTrack.Grid?): GridDiff {
        if (prev == null || curr == null || prev.w != curr.w || prev.h != curr.h || prev.v.size != curr.v.size || curr.v.isEmpty()) {
            return GridDiff(0f, 0f, false)
        }
        val w = curr.w
        val h = curr.h
        val pv = prev.v
        val cv = curr.v
        var sum = 0L
        var count = 0
        // 4x4 分块统计，捕获局部视频/弹窗/时钟/按钮变化
        val tiles = 4
        val tileSum = LongArray(tiles * tiles)
        val tileCnt = IntArray(tiles * tiles)
        val step = 2
        var y = 0
        while (y < h) {
            val ty = (y * tiles / h).coerceIn(0, tiles - 1)
            val rowBase = y * w
            var x = 0
            while (x < w) {
                val tx = (x * tiles / w).coerceIn(0, tiles - 1)
                val d = abs(cv[rowBase + x] - pv[rowBase + x])
                sum += d
                count++
                val tid = ty * tiles + tx
                tileSum[tid] += d
                tileCnt[tid]++
                x += step
            }
            y += step
        }
        if (count == 0) return GridDiff(0f, 0f, false)
        val mean = sum.toFloat() / count.toFloat()
        var maxTile = 0f
        for (i in tileSum.indices) {
            if (tileCnt[i] > 0) {
                val m = tileSum[i].toFloat() / tileCnt[i].toFloat()
                if (m > maxTile) maxTile = m
            }
        }
        val sig = mean >= GRID_MEAN_DIFF_WAKE_THRESHOLD || maxTile >= GRID_TILE_DIFF_WAKE_THRESHOLD
        return GridDiff(mean, maxTile, sig)
    }

    /**
     * 计算指定文字块区域内的原始底图亮度均值差，用于判断该块底图是否真的发生变化（区分真变 vs OCR 抖动）。
     */
    fun computeRegionDiff(prev: ShiftTrack.Grid?, curr: ShiftTrack.Grid?, box: LineBox): Float {
        if (prev == null || curr == null || prev.w != curr.w || prev.h != curr.h || prev.v.size != curr.v.size) {
            return 0f
        }
        val gx0 = (box.left / ShiftTrack.STEP).coerceIn(0, curr.w - 1)
        val gy0 = (box.top / ShiftTrack.STEP).coerceIn(0, curr.h - 1)
        val gx1 = ((box.right + ShiftTrack.STEP - 1) / ShiftTrack.STEP).coerceIn(gx0, curr.w - 1)
        val gy1 = ((box.bottom + ShiftTrack.STEP - 1) / ShiftTrack.STEP).coerceIn(gy0, curr.h - 1)
        var sum = 0L
        var cnt = 0
        for (gy in gy0..gy1) {
            val base = gy * curr.w
            for (gx in gx0..gx1) {
                sum += abs(curr.v[base + gx] - prev.v[base + gx])
                cnt++
            }
        }
        return if (cnt > 0) sum.toFloat() / cnt.toFloat() else 0f
    }

    fun iou(a: LineBox, b: LineBox): Float {
        val l = maxOf(a.left, b.left)
        val t = maxOf(a.top, b.top)
        val r = minOf(a.right, b.right)
        val bt = minOf(a.bottom, b.bottom)
        if (r <= l || bt <= t) return 0f
        val inter = (r - l).toLong() * (bt - t).toLong()
        val areaA = a.width.toLong() * a.height.toLong()
        val areaB = b.width.toLong() * b.height.toLong()
        val union = areaA + areaB - inter
        return if (union <= 0L) 0f else inter.toFloat() / union.toFloat()
    }

    /**
     * 相对「已提交基准框 (anchorBox)」的几何死区判断（绝不相对上一帧，防止每帧 1px 累积漂移）：
     * 同步锁定 Y、高度、宽度、行高（line），防止 2px 宽度抖动触发重折行或 2px 行高抖动触发全局字号档位重排。
     */
    fun isWithinAnchorDeadzone(
        anchorBox: LineBox,
        anchorLine: Float,
        candidateBox: LineBox,
        candidateLine: Float
    ): Boolean {
        val refLine = maxOf(anchorLine, 12f)
        val dyTop = abs(candidateBox.top - anchorBox.top)
        val dyCenter = abs(((candidateBox.top + candidateBox.bottom) - (anchorBox.top + anchorBox.bottom)) / 2)
        val dh = abs(candidateBox.height - anchorBox.height)
        val dw = abs(candidateBox.width - anchorBox.width)
        val dLine = abs(candidateLine - anchorLine)

        val yTol = maxOf(3, (refLine * 0.15f).toInt())
        val hTol = maxOf(3, (refLine * 0.15f).toInt())
        val wTol = maxOf(4, (anchorBox.width * 0.05f).toInt())
        val lineTol = maxOf(3f, refLine * 0.15f)

        if (dyTop > yTol || dyCenter > yTol || dh > hTol || dw > wTol || dLine > lineTol) {
            return false
        }
        val boxIou = iou(anchorBox, candidateBox)
        if (boxIou >= DEADZONE_MIN_IOU) return true
        val c1 = InheritancePolicy.containmentRatio(candidateBox, anchorBox)
        val c2 = InheritancePolicy.containmentRatio(anchorBox, candidateBox)
        return minOf(c1, c2) >= DEADZONE_MIN_CONTAINMENT
    }

    /**
     * 静止渐进降频 + 瞬间唤醒状态机。
     */
    class StillBackoffController(
        private val stepsMs: LongArray = BACKOFF_STEPS_MS,
        private val framesToSettle: Int = STILL_FRAMES_TO_SETTLE
    ) {
        var settled103: Boolean = false // 103-comparable: frame-streak only
            private set
        var settledByScan: Boolean = false // scan-confirmed (no-frame environments), reported separately
            private set
        /** Actual settled = 103 caliber only (comparable); settledByScan is reported separately, never OR-ed in. */
        val settled: Boolean get() = settled103
        var stepIndex: Int = 0
            private set
        var stillFrameStreak: Int = 0
            private set
        var wakePending: Boolean = false
            private set
        var lastWakeReason: String = ""
            private set

        fun onFrameMotion(
            scrolling: Boolean,
            windowChanged: Boolean,
            gridDiffSignificant: Boolean,
            hasUntranslated: Boolean
        ): Boolean {
            if (windowChanged) {
                wake("window")
                return true
            }
            if (scrolling) {
                wake("scroll")
                return true
            }
            if (gridDiffSignificant) {
                wake("frame_diff")
                return true
            }
            stillFrameStreak++
            if (!hasUntranslated && stillFrameStreak >= framesToSettle) {
                settled103 = true
            }
            return false
        }

        /** 任何真实变化（无障碍滚动/内容/窗口事件、手势、底图 diff）调用此方法立即满速唤醒。 */
        fun wake(reason: String) {
            settled103 = false
            settledByScan = false
            scanCleanStreak = 0
            stepIndex = 0
            stillFrameStreak = 0
            wakePending = true
            lastWakeReason = reason
        }

        fun consumeWakePending(): Boolean {
            val was = wakePending
            wakePending = false
            return was
        }

        /** 一次 OCR 扫描完成后调用：若画面静止且无实质变更，则步进降频；若有新译文/变更则保持活跃。 */
        private var scanCleanStreak: Int = 0
        fun onScanFinished(
            hadCommittedChange: Boolean, hasUntranslated: Boolean, committedTranslated: Int = -1,
            deferredCount: Int = 0, hasPartial: Boolean = false
        ) {
            // Scan-settled needs 2 consecutive clean scans: no just-committed change,
            // no untranslated, no deferred/retained pending, no partial display.
            val clean = !hadCommittedChange && !hasUntranslated && committedTranslated <= 0 &&
                deferredCount == 0 && !hasPartial
            if (!clean) {
                stepIndex = 0
                scanCleanStreak = 0
                settledByScan = false
                if (hadCommittedChange) {
                    settled103 = false
                    stillFrameStreak = 0
                }
                return
            }
            scanCleanStreak++
            settledByScan = scanCleanStreak >= 2
            if ((settled103 || settledByScan) && stepIndex < stepsMs.lastIndex) stepIndex++
        }

        /** 日志提案一：静止为何没达成，给出当前卡点原因。 */
        fun whyNotSettled(hasUntranslated: Boolean, hadCommittedChange: Boolean = false): String = when {
            settled103 -> "已静止(103口径)"
            settledByScan -> "已静止(扫描确认)"
            wakePending -> "待唤醒($lastWakeReason)"
            hasUntranslated -> "有未译条目"
            hadCommittedChange -> "刚有提交变更"
            stillFrameStreak < framesToSettle -> "静止帧不足($stillFrameStreak/$framesToSettle)"
            else -> "等待扫描确认"
        }

        fun nextDelayMs(settlePending: Boolean, msSinceLastScan: Long, hasUntranslated: Boolean): Long {
            if (wakePending) return 0L
            if (settlePending) return 60L
            if (hasUntranslated) return minOf(250L, stepsMs[0])
            if (!settled103 && !settledByScan) {
                return if (msSinceLastScan > 1500L) 0L else stepsMs[0]
            }
            return stepsMs[stepIndex.coerceIn(0, stepsMs.lastIndex)]
        }
    }

    /**
     * 「次数 AND 实际经过时间（单调时钟）」双门限候选确认器。
     * - 候选签名一变即重置计数与起始时间；
     * - 滚动/窗口/层级变化或区域大 diff 时调用 clearAll() 立即作废待确认候选。
     */
    class CandidateConfirmTracker {
        private data class PendingCandidate(
            val signature: String,
            var count: Int,
            val firstSeenMs: Long,
            var lastSeenMs: Long
        )

        private val pending = HashMap<Long, PendingCandidate>()

        fun observe(
            incumbentBlockId: Long,
            candidateSig: String,
            nowUptimeMs: Long,
            minCount: Int,
            minElapsedMs: Long
        ): Boolean {
            val cur = pending[incumbentBlockId]
            if (cur == null || cur.signature != candidateSig) {
                pending[incumbentBlockId] = PendingCandidate(
                    signature = candidateSig,
                    count = 1,
                    firstSeenMs = nowUptimeMs,
                    lastSeenMs = nowUptimeMs
                )
                return minCount <= 1 && minElapsedMs <= 0L
            }
            cur.count++
            cur.lastSeenMs = nowUptimeMs
            val elapsed = nowUptimeMs - cur.firstSeenMs
            if (cur.count >= minCount && elapsed >= minElapsedMs) {
                pending.remove(incumbentBlockId)
                return true
            }
            return false
        }

        fun reset(incumbentBlockId: Long) {
            pending.remove(incumbentBlockId)
        }

        fun clearAll() {
            pending.clear()
        }

        fun pruneStale(nowUptimeMs: Long, maxIdleMs: Long = 5000L) {
            val iter = pending.entries.iterator()
            while (iter.hasNext()) {
                if (nowUptimeMs - iter.next().value.lastSeenMs > maxIdleMs) iter.remove()
            }
        }

        fun pendingSize(): Int = pending.size
    }

    /**
     * 按分钟/会话汇总的稳定度指标（默认不记录用户原文，只记录计数与数值分布）。
     */
    class StabilityMetrics {
        private val yJitters = ArrayList<Int>(256)
        var maxYJitterPx: Int = 0
            private set
        var deadzoneSuppressed: Int = 0
            private set
        var topologySuppressed: Int = 0
            private set
        var topologySwitches: Int = 0
            private set
        var relayoutCount: Int = 0
            private set
        var actualReplaces: Int = 0
            private set
        var trackedKept: Int = 0
            private set
        var enqueuedNew: Int = 0
            private set
        var maskSkippedLowConf: Int = 0
            private set
        var maskLargeWhiteBlocked: Int = 0
            private set
        var numConflictDeferred: Int = 0
            private set
        var wakeScroll: Int = 0
            private set
        var wakeA11y: Int = 0
            private set
        var wakeDiff: Int = 0
            private set
        var wakeWindow: Int = 0
            private set
        var settledScans: Int = 0
            private set
        // 日志提案：静止未达成原因分布 + 每块替换次数分布
        private val notSettledReasons = HashMap<String, Int>()
        private val replaceCountByKey = HashMap<String, Int>()
        var maxReplacePerBlock: Int = 0
            private set

        fun recordYJitter(dy: Int) {
            val a = abs(dy)
            if (a > maxYJitterPx) maxYJitterPx = a
            if (yJitters.size < 2048) yJitters.add(a)
        }

        fun recordDeadzoneSuppressed(dy: Int) {
            deadzoneSuppressed++
            recordYJitter(dy)
        }

        fun recordTopologySuppressed() { topologySuppressed++ }
        fun recordTopologySwitch() { topologySwitches++ }
        fun recordRelayout() { relayoutCount++ }
        fun recordActualReplace() { actualReplaces++ }
        fun recordTrackedKept(n: Int = 1) { trackedKept += n }
        fun recordEnqueuedNew(n: Int) { enqueuedNew += n }
        fun recordMaskSkipped(largeWhite: Boolean) {
            maskSkippedLowConf++
            if (largeWhite) maskLargeWhiteBlocked++
        }
        fun recordNumConflictDeferred() { numConflictDeferred++ }
        fun recordSettledScan() { settledScans++ }
        fun recordNotSettled(reason: String) {
            val key = reason.substringBefore("(")
            notSettledReasons[key] = (notSettledReasons[key] ?: 0) + 1
        }
        fun recordBlockReplace(key: String): Int {
            val n = (replaceCountByKey[key] ?: 0) + 1
            replaceCountByKey[key] = n
            if (n > maxReplacePerBlock) maxReplacePerBlock = n
            return n
        }
        fun replaceDistribution(): String {
            if (replaceCountByKey.isEmpty()) return "无"
            val buckets = replaceCountByKey.values.groupingBy { it }.eachCount().toSortedMap()
            return buckets.entries.joinToString(",") { "${it.key}次:${it.value}块" }
        }
        fun recordWake(reason: String) {
            when {
                reason.startsWith("a11y") -> wakeA11y++
                reason == "scroll" -> wakeScroll++
                reason == "frame_diff" -> wakeDiff++
                reason == "window" -> wakeWindow++
            }
        }

        fun yJitterP95(): Int {
            if (yJitters.isEmpty()) return 0
            val s = yJitters.sorted()
            val idx = ((s.size - 1) * 95) / 100
            return s[idx]
        }

        fun formatSummary(): String =
            "Y抖动(最大=${maxYJitterPx}px/p95=${yJitterP95()}px) 死区抑制=$deadzoneSuppressed 拓扑(抑制=$topologySuppressed/切换=$topologySwitches) 重排=$relayoutCount 实际替换=$actualReplaces 每块替换[${replaceDistribution()}/最大${maxReplacePerBlock}次] 锁住复用=$trackedKept 新入队=$enqueuedNew 跳过遮罩=$maskSkippedLowConf(大白块=$maskLargeWhiteBlocked) 数字延后=$numConflictDeferred 静止扫=$settledScans 未静止原因=$notSettledReasons 唤醒(滑=$wakeScroll/无障碍=$wakeA11y/底图=$wakeDiff/窗=$wakeWindow)"

        fun resetWindow() {
            yJitters.clear()
            maxYJitterPx = 0
            deadzoneSuppressed = 0
            topologySuppressed = 0
            topologySwitches = 0
            relayoutCount = 0
            actualReplaces = 0
            trackedKept = 0
            enqueuedNew = 0
            maskSkippedLowConf = 0
            maskLargeWhiteBlocked = 0
            numConflictDeferred = 0
            wakeScroll = 0
            wakeA11y = 0
            wakeDiff = 0
            wakeWindow = 0
            settledScans = 0
            notSettledReasons.clear()
            // replaceCountByKey 是会话级每块计数，不随60s窗口清
        }
    }
}
