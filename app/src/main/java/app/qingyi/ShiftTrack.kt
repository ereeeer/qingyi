package app.qingyi

import kotlin.math.abs

/**
 * 横向 + 纵向（2D）位移估计、共识门禁、三态生命周期与滞后位移链的纯数组实现，
 * 不依赖 Android Bitmap，便于 JVM 单测。
 */
internal object ShiftTrack {
    const val STEP = 2

    enum class MatchStatus { VERIFIED, BUDGET_EXHAUSTED, MISMATCH, FLAT }
    enum class TrackState { VERIFIED, PREDICTED, LOST }

    class Grid(val w: Int, val h: Int, val v: IntArray) {
        fun at(gx: Int, gy: Int) = v[gy * w + gx]
    }

    class Patch(val w: Int, val h: Int, val v: IntArray, val energy: Int) {
        /** 样本起伏很小（空白或纯色），不能用来判断位置。 */
        val flat: Boolean get() = w <= 0 || h <= 0 || energy < 24
    }

    class Match(
        val dx: Int,
        val dy: Int,
        val score: Float,
        val ok: Boolean,
        val status: MatchStatus = if (ok) MatchStatus.VERIFIED else MatchStatus.MISMATCH
    )

    data class BlockObservation(
        val regionId: Int,
        val isFixed: Boolean,
        val dx: Int,
        val dy: Int,
        val verified: Boolean
    )

    data class ConsensusShift(
        val dx: Int,
        val dy: Int,
        val supportCount: Int,
        val regionId: Int
    )

    data class LifecycleOutcome(
        val state: TrackState,
        val dx: Int,
        val dy: Int,
        val predictedFrames: Int,
        val alpha: Int
    )

    data class FrameShiftRecord(
        val seq: Int,
        val timeNs: Long,
        val dx: Int,
        val dy: Int,
        val trusted: Boolean,
        val budgetExhausted: Boolean,
        val windowEpoch: Long
    )

    /** 逐帧位移环形历史：仅当 lag 窗口内每一帧都可信、未触顶且窗口代次未变化时，才返回累计位移。 */
    class ShiftHistory(private val capacity: Int = 64) {
        private val ring = ArrayDeque<FrameShiftRecord>(capacity)

        fun record(rec: FrameShiftRecord) {
            if (ring.size >= capacity) ring.removeFirst()
            ring.addLast(rec)
        }

        fun clear() { ring.clear() }

        fun accumulateTrusted(fromSeq: Int, toSeq: Int, expectedWindowEpoch: Long): Pair<Int, Int>? {
            if (toSeq < fromSeq) return null
            if (toSeq == fromSeq) {
                val last = ring.lastOrNull()
                if (last != null && last.seq == toSeq && last.windowEpoch != expectedWindowEpoch) return null
                return 0 to 0
            }
            val needed = toSeq - fromSeq
            if (needed > capacity) return null
            var sumDx = 0
            var sumDy = 0
            var matched = 0
            var expectSeq = fromSeq + 1
            for (r in ring) {
                if (r.seq < expectSeq) continue
                if (r.seq > expectSeq) return null
                if (!r.trusted || r.budgetExhausted || r.windowEpoch != expectedWindowEpoch) return null
                sumDx += r.dx
                sumDy += r.dy
                matched++
                expectSeq++
                if (expectSeq > toSeq) break
            }
            return if (matched == needed) sumDx to sumDy else null
        }
    }

    /** 从整幅位图像素构建抽样网格；只取逻辑宽度 [logicalW] 内的像素，避开步幅补齐区。 */
    fun buildGrid(px: IntArray, bmpW: Int, bmpH: Int, logicalW: Int): Grid {
        val useW = minOf(bmpW, if (logicalW > 0) logicalW else bmpW)
        val gw = maxOf(1, (useW + STEP - 1) / STEP)
        val gh = maxOf(1, (bmpH + STEP - 1) / STEP)
        val v = IntArray(gw * gh)
        var gy = 0
        var y = 0
        while (gy < gh) {
            val base = y * bmpW
            var gx = 0
            var x = 0
            while (gx < gw) {
                v[gy * gw + gx] = (px[base + x] shr 8) and 255
                gx++; x += STEP
            }
            gy++; y += STEP
        }
        return Grid(gw, gh, v)
    }

    private fun g0(p: Int) = Math.floorDiv(p, STEP)
    private fun g1(p: Int) = -Math.floorDiv(-p, STEP) // ceil

    /** 截取矩形内的样本。矩形会被裁到画面内；完全在画面外时返回空块。 */
    fun extract(g: Grid, left: Int, top: Int, right: Int, bottom: Int): Patch {
        val gx0 = maxOf(0, g0(left)); val gy0 = maxOf(0, g0(top))
        val gx1 = minOf(g.w, g1(right)); val gy1 = minOf(g.h, g1(bottom))
        val w = gx1 - gx0; val h = gy1 - gy0
        if (w <= 0 || h <= 0) return Patch(0, 0, IntArray(0), 0)
        val v = IntArray(w * h)
        var mn = 255; var mx = 0
        for (y in 0 until h) {
            val src = (gy0 + y) * g.w + gx0
            for (x in 0 until w) {
                val s = g.v[src + x]
                v[y * w + x] = s
                if (s < mn) mn = s
                if (s > mx) mx = s
            }
        }
        return Patch(w, h, v, mx - mn)
    }

    /**
     * 共享探索预算，支持按块切分子预算（child），避免高块数/高 lag 时前几块吃光全局 24 万点饿死后续块。
     */
    class SearchBudget(
        val maxSamples: Int = 240_000,
        private val deadlineNs: Long = Long.MAX_VALUE,
        private val now: () -> Long = System::nanoTime,
        private val parent: SearchBudget? = null
    ) {
        var usedSamples = 0
            private set
        var exhausted = false
            private set
        val remainingSamples: Int
            get() = maxOf(0, maxSamples - usedSamples)

        fun spend(samples: Int): Boolean {
            if (samples > maxSamples - usedSamples || now() >= deadlineNs) {
                exhausted = true
                return false
            }
            if (parent != null && !parent.spend(samples)) {
                exhausted = true
                return false
            }
            usedSamples += samples
            return true
        }

        fun child(maxChildSamples: Int): SearchBudget {
            val cap = minOf(maxChildSamples, remainingSamples)
            return SearchBudget(maxSamples = cap, deadlineNs = deadlineNs, now = now, parent = this)
        }
    }

    fun frameBudget() = SearchBudget(deadlineNs = System.nanoTime() + 8_000_000L)

    /** 公平分摊单块探索预算：保障每块至少有 floorSamples（在全局余量允许内），且不超过 ceilingSamples。 */
    fun perBlockBudget(
        globalRemaining: Int,
        remainingBlocks: Int,
        floorSamples: Int = 6_000,
        ceilingSamples: Int = 24_000
    ): Int {
        if (globalRemaining <= 0 || remainingBlocks <= 0) return 0
        val fairShare = globalRemaining / remainingBlocks
        val desired = maxOf(floorSamples, fairShare).coerceAtMost(ceilingSamples)
        return minOf(desired, globalRemaining)
    }

    /**
     * 计算同一滚动区域内多个可信块的共识位移：
     * - 排除固定栏/静止块（isFixed=true）和不同滚动区（regionId 不匹配）；
     * - 要求至少 [minSupport] 个已验证的移动块同向且幅度相近（与中位数差 <= [tolerancePx]）。
     */
    fun computeConsensusShift(
        observations: List<BlockObservation>,
        regionId: Int,
        minSupport: Int = 2,
        tolerancePx: Int = 16
    ): ConsensusShift? {
        val moving = observations.filter {
            it.verified && !it.isFixed && it.regionId == regionId && (abs(it.dx) >= 4 || abs(it.dy) >= 4)
        }
        if (moving.size < minSupport) return null
        val dxs = moving.map { it.dx }.sorted()
        val dys = moving.map { it.dy }.sorted()
        val medDx = dxs[dxs.size / 2]
        val medDy = dys[dys.size / 2]
        val coherent = moving.filter { o ->
            val xSignOk = (medDx == 0 && abs(o.dx) <= tolerancePx) || (medDx > 0 && o.dx > 0) || (medDx < 0 && o.dx < 0)
            val ySignOk = (medDy == 0 && abs(o.dy) <= tolerancePx) || (medDy > 0 && o.dy > 0) || (medDy < 0 && o.dy < 0)
            xSignOk && ySignOk && abs(o.dx - medDx) <= tolerancePx && abs(o.dy - medDy) <= tolerancePx
        }
        if (coherent.size < minSupport) return null
        val avgDx = coherent.sumOf { it.dx } / coherent.size
        val avgDy = coherent.sumOf { it.dy } / coherent.size
        return ConsensusShift(avgDx, avgDy, coherent.size, regionId)
    }

    /**
     * 三态生命周期决策（彻底消除 miss<2 旧坐标原地滞留）：
     * - 已验证（VERIFIED）：正常全不透明绘制（alpha=255）；
     * - 短暂预测（PREDICTED）：仅非固定块在存在可靠同区共识位移且此前预测帧数 < 1 时允许，最多 1 帧并半透明弱化（alpha=140）；
     * - 失跟（LOST）：真失配无共识、预算耗尽无共识、预测已满 1 帧仍未验证、或移动帧无纹理块，立即隐藏不画。
     */
    fun resolveBlockLifecycle(
        match: Match,
        isFixed: Boolean,
        prevPredictedFrames: Int,
        consensus: ConsensusShift?
    ): LifecycleOutcome {
        if (match.status == MatchStatus.VERIFIED && match.ok) {
            return LifecycleOutcome(TrackState.VERIFIED, match.dx, match.dy, 0, 255)
        }
        if (match.status == MatchStatus.FLAT) {
            return if (match.ok && consensus == null) {
                LifecycleOutcome(TrackState.VERIFIED, 0, 0, 0, 255)
            } else {
                LifecycleOutcome(TrackState.LOST, 0, 0, 0, 0)
            }
        }
        // BUDGET_EXHAUSTED 或 MISMATCH：禁止原位保留旧坐标压字
        if (!isFixed && consensus != null && prevPredictedFrames < 1) {
            return LifecycleOutcome(TrackState.PREDICTED, consensus.dx, consensus.dy, prevPredictedFrames + 1, 140)
        }
        return LifecycleOutcome(TrackState.LOST, 0, 0, 0, 0)
    }

    /** 将 [left, top, right, bottom] 形式的阻塞框坐标同步平移，保证共享位移后锁定判断坐标系一致。 */
    fun translateRects(rects: List<IntArray>, dx: Int, dy: Int): List<IntArray> =
        rects.map { r -> intArrayOf(r[0] + dx, r[1] + dy, r[2] + dx, r[3] + dy) }

    fun rectsIntersect(a: IntArray, b: IntArray): Boolean =
        a[0] < b[2] && b[0] < a[2] && a[1] < b[3] && b[1] < a[3]

    private const val VERIFY_SAMPLES = 4096
    private const val PROBE_SAMPLES = 96

    /** Uniformly spaced grid samples, capped regardless of paragraph size. */
    private fun sampleShape(p: Patch, target: Int): Pair<Int, Int> {
        if (p.w.toLong() * p.h <= target) return 1 to 1
        val stride = kotlin.math.sqrt(p.w.toDouble() * p.h / target)
        var sx = maxOf(1, kotlin.math.ceil(stride).toInt())
        var sy = sx
        while (((p.w + sx - 1) / sx).toLong() * ((p.h + sy - 1) / sy) > target) {
            if ((p.w + sx - 1) / sx >= (p.h + sy - 1) / sy) sx++ else sy++
        }
        return sx to sy
    }

    private fun sampledScore(
        g: Grid, p: Patch, left: Int, top: Int, dx: Int, dy: Int,
        minVisible: Float, sx: Int, sy: Int, cutoff: Float = Float.MAX_VALUE
    ): Float {
        if (p.w <= 0 || p.h <= 0) return -1f
        val bx = g0(left + dx); val by = g0(top + dy)
        val x0 = maxOf(0, -bx); val y0 = maxOf(0, -by)
        val x1 = minOf(p.w, g.w - bx); val y1 = minOf(p.h, g.h - by)
        if (x0 >= x1 || y0 >= y1) return -1f
        val area = (x1 - x0).toLong() * (y1 - y0)
        if (area < p.w.toLong() * p.h * minVisible) return -1f
        val firstX = ((x0 + sx - 1) / sx) * sx
        val firstY = ((y0 + sy - 1) / sy) * sy
        if (firstX >= x1 || firstY >= y1) return -1f
        val n = ((x1 - firstX + sx - 1) / sx) * ((y1 - firstY + sy - 1) / sy)
        val limit = cutoff * n
        var diff = 0L
        var y = firstY
        while (y < y1) {
            val gr = (by + y) * g.w + bx
            val pr = y * p.w
            var x = firstX
            while (x < x1) {
                diff += abs(g.v[gr + x] - p.v[pr + x])
                if (diff > limit) return Float.MAX_VALUE
                x += sx
            }
            y += sy
        }
        return diff.toFloat() / n
    }

    /** Bounded verification, also used by Analyzer's direct candidate checks. */
    fun score(g: Grid, p: Patch, left: Int, top: Int, dx: Int, dy: Int, minVisible: Float = 0.45f): Float {
        val (sx, sy) = sampleShape(p, VERIFY_SAMPLES)
        return sampledScore(g, p, left, top, dx, dy, minVisible, sx, sy)
    }

    /** Recheck a difficult block against both its original patch and the last
     * frame translated by the current region motion. At timer expiry (no
     * previous frame), require a direct near-exact match to the original. */
    fun confirmsMotion(
        previous: Grid?, current: Grid, patch: Patch, left: Int, top: Int, dx: Int, dy: Int
    ): Boolean {
        if (patch.flat || maxOf(abs(dx), abs(dy)) >= InheritancePolicy.SUSPECT_DRIFT_PX) return false
        if (previous != null && (previous.w != current.w || previous.h != current.h)) return false
        val x = g0(left)
        val y = g0(top)
        val nx = g0(left + dx)
        val ny = g0(top + dy)
        val (sx, sy) = sampleShape(patch, 1024)
        var diff = 0
        var minDelta = 255
        var maxDelta = -255
        var count = 0
        var low = 255
        var high = 0
        for (j in 0 until patch.h step sy) {
            if (y + j !in 0 until current.h || ny + j !in 0 until current.h) continue
            for (i in 0 until patch.w step sx) {
                if (x + i !in 0 until current.w || nx + i !in 0 until current.w) continue
                val sample = current.at(nx + i, ny + j)
                // Allow a global brightness change, but reject a locally different
                // glyph even when most samples fall on the same blank background.
                val delta = sample - patch.v[j * patch.w + i]
                minDelta = minOf(minDelta, delta)
                maxDelta = maxOf(maxDelta, delta)
                if (maxDelta - minDelta > 24 || abs(delta) > 48) return false
                low = minOf(low, sample)
                high = maxOf(high, sample)
                diff += if (previous != null) abs(previous.at(x + i, y + j) - sample) else abs(delta)
                count++
            }
        }
        val total = ((patch.w + sx - 1) / sx) * ((patch.h + sy - 1) / sy)
        return count >= maxOf(16, total / 3) && high - low >= 24 && diff <= count * 4
    }

    /** 一维剖面位移估计：返回使 profile 对齐的位移（像素，STEP 的倍数）。剖面太平坦时返回 0。 */
    fun estimateProfileShift(prev: IntArray, now: IntArray, maxShiftPx: Int): Int {
        if (prev.size != now.size || now.size < 8) return 0
        val n = now.size
        var mn = Int.MAX_VALUE; var mx = Int.MIN_VALUE
        for (x in now) { if (x < mn) mn = x; if (x > mx) mx = x }
        if (mx - mn < n / 50 + 2) return 0
        val maxD = maxOf(1, maxShiftPx / STEP)
        val lo = n / 5; val hi = n * 4 / 5
        var best = Long.MAX_VALUE; var bestD = 0; var zero = Long.MAX_VALUE
        for (d in -maxD..maxD) {
            var diff = 0L; var cnt = 0
            var i = lo
            while (i < hi) {
                val o = i - d
                if (o in 0 until n) { diff += abs(now[i] - prev[o]); cnt++ }
                i++
            }
            if (cnt == 0) continue
            val norm = diff * (hi - lo) / cnt
            if (d == 0) zero = norm
            if (norm < best || (norm == best && abs(d) < abs(bestD))) { best = norm; bestD = d }
        }
        if (bestD != 0 && zero != Long.MAX_VALUE && best * 10 > zero * 8) return 0
        return bestD * STEP
    }

    fun columnProfile(g: Grid): IntArray = IntArray(g.w) { x ->
        var s = 0
        val y0 = g.h / 8; val y1 = g.h - g.h / 8
        for (y in y0 until y1) s += g.v[y * g.w + x]
        s
    }

    const val GOOD = 14f      // 平均差低于此值视为吻合
    const val ACCEPT = 12f    // 搜索结果的接受上限

    /**
     * 在当前网格里重新定位文字块。
     * 顺序：原位置（固定栏）-> 上一帧可信位移预测 -> 纵向快路径 ->（仅在允许 2D 时）整屏提示、横向搜索与有限二维粗搜。
     * 返回显式区分 VERIFIED / BUDGET_EXHAUSTED / MISMATCH / FLAT 的 Match。
     */
    fun track(
        g: Grid,
        p: Patch,
        left: Int, top: Int, right: Int, bottom: Int,
        verticalDy: Int?,
        hintDx: Int, hintDy: Int,
        maxSearch: Int,
        frameW: Int, frameH: Int,
        budget: SearchBudget = SearchBudget(),
        allow2D: Boolean = true,
        predDx: Int = 0,
        predDy: Int = 0,
        rowError: Float? = null
    ): Match {
        val s0 = score(g, p, left, top, 0, 0, 0.2f)
        if (p.flat) return Match(0, 0, s0, s0 in 0f..GOOD, MatchStatus.FLAT)
        // Full-height row signatures and the frame profile agree. Check that location
        // before accepting a merely similar stationary patch or starting a search.
        // Odd-pixel scrolling can alias the STEP=2 grid even with exact row sums.
        if (rowError != null && rowError <= 0.5f && verticalDy != null &&
            abs(verticalDy - hintDy) <= STEP && abs(verticalDy) < InheritancePolicy.SUSPECT_DRIFT_PX &&
            (verticalDy != 0 || s0 > GOOD)) {
            val moved = if (verticalDy == 0) s0 else score(g, p, left, top, 0, verticalDy)
            val limit = if (rowError <= 0.125f && verticalDy % STEP != 0) GOOD * 2 else GOOD
            if (moved in 0f..limit && (s0 < 0f || s0 > GOOD || moved + 2f < s0)) {
                return Match(0, verticalDy, moved, true, MatchStatus.VERIFIED)
            }
        }
        if (s0 in 0f..GOOD) return Match(0, 0, s0, true, MatchStatus.VERIFIED)

        var bestScore = Float.MAX_VALUE
        var bestDx = 0
        var bestDy = 0
        fun inRange(dx: Int, dy: Int): Boolean =
            abs(dx) <= maxSearch + 8 && abs(dy) <= maxSearch + 8 &&
                right + dx > 0 && left + dx < frameW && bottom + dy > 0 && top + dy < frameH
        fun verify(dx: Int, dy: Int) {
            if ((dx == 0 && dy == 0) || !inRange(dx, dy)) return
            val s = score(g, p, left, top, dx, dy)
            if (s < 0f) return
            if (s < bestScore - 0.75f ||
                (s < bestScore + 0.75f && abs(dx) + abs(dy) < abs(bestDx) + abs(bestDy))) {
                bestScore = s; bestDx = dx; bestDy = dy
            }
        }

        // 1) 上一帧可信位移预测（零搜索预算）
        if (predDx != 0 || predDy != 0) verify(predDx, predDy)
        // 2) 纵向快路径
        verticalDy?.let { verify(0, it) }
        if (hintDy != 0) verify(0, hintDy)
        if (bestScore <= GOOD) return Match(bestDx, bestDy, bestScore, true, MatchStatus.VERIFIED)

        // 若未启用 2D 探索，直接返回 MISMATCH，不消耗搜索预算
        if (!allow2D) return Match(0, 0, bestScore, false, MatchStatus.MISMATCH)

        // 3) 2D 直接提示验证
        verticalDy?.let { if (hintDx != 0) verify(hintDx, it) }
        if (hintDx != 0 || hintDy != 0) verify(hintDx, hintDy)
        if (hintDx != 0) verify(hintDx, 0)
        if (bestScore <= GOOD) return Match(bestDx, bestDy, bestScore, true, MatchStatus.VERIFIED)

        val (sx, sy) = sampleShape(p, PROBE_SAMPLES)
        val probeCost = ((p.w + sx - 1) / sx) * ((p.h + sy - 1) / sy)
        data class Candidate(val dx: Int, val dy: Int, val s: Float)
        val shortlist = ArrayList<Candidate>(8)
        val seen = HashSet<Long>()
        val checked = HashSet<Long>()
        val (vx, vy) = sampleShape(p, VERIFY_SAMPLES)
        val verifyCost = ((p.w + vx - 1) / vx) * ((p.h + vy - 1) / vy)
        fun key(dx: Int, dy: Int) = (dx.toLong() shl 32) xor (dy.toLong() and 0xffffffffL)
        fun probe(dx: Int, dy: Int): Boolean {
            if ((dx == 0 && dy == 0) || !inRange(dx, dy)) return true
            if (!seen.add(key(dx, dy))) return true
            if (!budget.spend(probeCost)) return false
            val cutoff = if (shortlist.size < 8) 36f else minOf(36f, shortlist.last().s + 2f)
            val s = sampledScore(g, p, left, top, dx, dy, 0.45f, sx, sy, cutoff)
            if (s < 0f || s > cutoff) return true
            val i = shortlist.indexOfFirst {
                s < it.s - 0.5f || (s < it.s + 0.5f && abs(dx) + abs(dy) < abs(it.dx) + abs(it.dy))
            }
            if (i >= 0) {
                shortlist.add(i, Candidate(dx, dy, s))
                if (shortlist.size > 8) shortlist.removeAt(shortlist.size - 1)
            } else if (shortlist.size < 8) {
                shortlist.add(Candidate(dx, dy, s))
            }
            return true
        }
        fun verifyShortlist() {
            var verified = 0
            for (c in shortlist) {
                if (!checked.add(key(c.dx, c.dy))) continue
                if (verified > 0 && !budget.spend(verifyCost)) break
                verify(c.dx, c.dy)
                verified++
                if (bestScore <= 2f) break
            }
        }

        // Bounded horizontal exploration
        val xStep = STEP
        var d = xStep
        horizontal@ while (d <= maxSearch) {
            if (!probe(-d, 0) || !probe(d, 0)) break
            if (hintDy != 0 && (!probe(-d, hintDy) || !probe(d, hintDy))) break@horizontal
            d += xStep
        }
        verifyShortlist()
        if (bestScore <= ACCEPT) return Match(bestDx, bestDy, bestScore, true, MatchStatus.VERIFIED)

        // Bounded 2D search around motion hint
        val radius = if (maxSearch > 128) 24 else minOf(maxSearch, 96)
        val cx = if (maxSearch > 128) hintDx.coerceIn(-maxSearch, maxSearch) else 0
        val cy = if (maxSearch > 128) (verticalDy ?: hintDy).coerceIn(-maxSearch, maxSearch) else 0
        val coarse = STEP * 4
        var ring = 0
        search@ while (ring <= radius) {
            var y = -ring
            while (y <= ring) {
                var x = -ring
                while (x <= ring) {
                    if (maxOf(abs(x), abs(y)) == ring && !probe(cx + x, cy + y)) break@search
                    x += coarse
                }
                y += coarse
            }
            ring += coarse
        }
        if (bestScore <= 0.01f) return Match(bestDx, bestDy, bestScore, true, MatchStatus.VERIFIED)
        val seeds = shortlist.take(6)
        refine@ for (c in seeds) {
            for (dy in -coarse / 2..coarse / 2 step STEP) {
                for (dx in -coarse / 2..coarse / 2 step STEP) {
                    if (!probe(c.dx + dx, c.dy + dy)) break@refine
                }
            }
        }
        verifyShortlist()
        if (bestScore <= ACCEPT) return Match(bestDx, bestDy, bestScore, true, MatchStatus.VERIFIED)
        val status = if (budget.exhausted) MatchStatus.BUDGET_EXHAUSTED else MatchStatus.MISMATCH
        return Match(0, 0, bestScore, false, status)
    }
}
