package app.qingyi

import kotlin.math.abs

/**
 * 继承方向状态机、可点击性判定、幽灵保活条件与重翻占位策略。
 */
internal object InheritancePolicy {
    const val CONTAINMENT_THRESHOLD = 0.80f
    const val SUSPECT_DRIFT_PX = 300
    const val MAX_GRACE_MISSES = 2

    enum class Clickability {
        CONFIRMED_NON_CLICKABLE,
        CLICKABLE,
        UNKNOWN // 缺失无障碍节点时必须保守放行，绝不视为不可点击
    }

    data class A11yNodeMeta(
        val box: LineBox,
        val clickable: Boolean,
        val focusable: Boolean,
        val buttonSemantic: Boolean
    )

    data class BlockIdentity(
        val blockId: Long,
        val text: String,
        val normKey: String,
        val box: LineBox,
        val windowEpoch: Long,
        val layerId: Int,
        val focusId: Int,
        val appPkg: String?,
        val sessionId: Long,
        val suspectDrift: Boolean = false,
        val translated: Boolean = false,
        val clickability: Clickability = Clickability.UNKNOWN,
        val strippedIconV: Boolean = false
    )

    enum class Action {
        KEEP_OLD_SAME_TEXT,
        REANCHOR_OLD_TO_NEW_POS,
        HOLD_OLD_BLOCK_NEW,
        ALLOW_NEW_DO_NOT_COVER,
        TRANSITION_KEEP_OLD_BOX_EXPOSE_NEW_AREA,
        CLEAR_OLD_AND_ACCEPT_NEW,
        NO_INHERITANCE
    }

    data class Decision(
        val action: Action,
        val reason: String
    )

    fun containmentRatio(inner: LineBox, outer: LineBox): Float {
        val innerArea = inner.width.toLong() * inner.height.toLong()
        if (innerArea <= 0L) return 0f
        val l = maxOf(inner.left, outer.left)
        val t = maxOf(inner.top, outer.top)
        val r = minOf(inner.right, outer.right)
        val b = minOf(inner.bottom, outer.bottom)
        if (r <= l || b <= t) return 0f
        val interArea = (r - l).toLong() * (b - t).toLong()
        return interArea.toFloat() / innerArea.toFloat()
    }

    fun resolveClickability(box: LineBox, nodes: List<A11yNodeMeta>): Clickability {
        if (nodes.isEmpty()) return Clickability.UNKNOWN
        val cx = (box.left + box.right) / 2
        val cy = (box.top + box.bottom) / 2
        val boxArea = box.width.toLong() * box.height.toLong()
        if (boxArea <= 0L) return Clickability.UNKNOWN

        var matchedAny = false
        for (n in nodes) {
            val centerIn = cx in n.box.left..n.box.right && cy in n.box.top..n.box.bottom
            val contain = containmentRatio(box, n.box)
            if (centerIn || contain >= 0.5f) {
                matchedAny = true
                if (n.clickable || n.focusable || n.buttonSemantic) {
                    return Clickability.CLICKABLE
                }
            }
        }
        return if (matchedAny) Clickability.CONFIRMED_NON_CLICKABLE else Clickability.UNKNOWN
    }

    fun isShortNewBlock(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.length <= 6) return true
        val words = trimmed.split(Regex("""\s+""")).filter { it.isNotEmpty() }
        return words.size <= 2
    }

    private fun isAlignedColumnOrBaseline(a: LineBox, b: LineBox): Boolean {
        val refH = maxOf(a.height, b.height, 1)
        val baselineDiff = abs(a.bottom - b.bottom)
        val centerYDiff = abs(((a.top + a.bottom) - (b.top + b.bottom)) / 2)
        val leftDiff = abs(a.left - b.left)
        return centerYDiff <= refH * 2 || baselineDiff <= refH * 2 || leftDiff <= refH * 2
    }

    private fun hasFragmentEvidence(
        oldText: String,
        newText: String,
        siblingsInsideOld: List<BlockIdentity>
    ): Boolean {
        val oldNorm = CacheKeys.losslessNormKey(oldText)
        val newNorm = CacheKeys.losslessNormKey(newText)
        if (oldNorm.isEmpty() || newNorm.isEmpty()) return false

        // 1. 兄弟碎片按阅读顺序拼回旧文
        if (siblingsInsideOld.size >= 2) {
            val ordered = siblingsInsideOld.sortedWith(compareBy({ it.box.top }, { it.box.left }))
            val joined = CacheKeys.losslessNormKey(ordered.joinToString(" ") { it.text })
            if (joined == oldNorm || CacheKeys.isSafeFuzzyMatch(joined, oldNorm)) {
                return true
            }
        }

        // 2. 前缀或后缀残缺碎片（至少 8 字符且占比合理，避免短词误套）
        if (newNorm.length >= 8 && oldNorm.length > newNorm.length) {
            if (oldNorm.startsWith(newNorm) || oldNorm.endsWith(newNorm)) {
                return true
            }
        }
        return false
    }

    /**
     * 完整继承方向状态机：
     * - 跨窗口/层级/焦点/应用/会话 -> 立即清场；
     * - suspectDrift 或大位移(>=300)或位移未验证 -> 禁用包含率继承，仅认 exact/norm；
     * - 旧 ⊇ 新：仅同窗同层 + 已确认不可点击 + 非短块 + 有兄弟拼接或前/后缀残缺证据才拦新保旧；
     *   可点击或未知可点击（缺无障碍节点）一律保守放行；
     * - 新 ⊇ 旧：绝不拉伸旧遮罩、绝不按英文长度比例硬切中文；新增区含可点击或层级变更立刻清旧；
     * - 部分重叠/错位：仅可信位移且文本一致时按新位置续用；高重叠但内容不同绝不继承。
     */
    fun evaluate(
        oldBlock: BlockIdentity,
        newBlock: BlockIdentity,
        siblingsInsideOld: List<BlockIdentity> = emptyList(),
        displacementVerified: Boolean = true,
        shiftMagnitudePx: Int = 0,
        newAreaHasClickable: Boolean = false
    ): Decision {
        // 0. 窗口、层级、焦点、应用或会话切换 -> 立即清场，绝不保活
        if (oldBlock.sessionId != newBlock.sessionId ||
            oldBlock.windowEpoch != newBlock.windowEpoch ||
            oldBlock.layerId != newBlock.layerId ||
            oldBlock.focusId != newBlock.focusId ||
            (oldBlock.appPkg != null && newBlock.appPkg != null && oldBlock.appPkg != newBlock.appPkg)
        ) {
            return Decision(Action.CLEAR_OLD_AND_ACCEPT_NEW, "window_layer_focus_changed")
        }

        val exactSame = oldBlock.normKey.isNotEmpty() && oldBlock.normKey == newBlock.normKey

        // 1. 大滚动 / suspectDrift / 未验证位移 -> 关闭包含率兜底，仅认 exact/norm 相等
        if (oldBlock.suspectDrift || !displacementVerified || shiftMagnitudePx >= SUSPECT_DRIFT_PX) {
            return if (exactSame) {
                Decision(Action.REANCHOR_OLD_TO_NEW_POS, "drift_exact_norm_match")
            } else {
                Decision(Action.CLEAR_OLD_AND_ACCEPT_NEW, "drift_disables_containment")
            }
        }

        val newInOld = containmentRatio(newBlock.box, oldBlock.box)
        val oldInNew = containmentRatio(oldBlock.box, newBlock.box)
        val safeSame = exactSame || CacheKeys.isSafeFuzzyMatch(
            newBlock.text, oldBlock.text,
            candidateStrippedIconV = newBlock.strippedIconV,
            existingStrippedIconV = oldBlock.strippedIconV
        )

        // 2. 相同原文或确认的 OCR 抖动
        if (safeSame) {
            if (newInOld >= CONTAINMENT_THRESHOLD || oldInNew >= CONTAINMENT_THRESHOLD) {
                return Decision(Action.KEEP_OLD_SAME_TEXT, "same_text_high_containment")
            }
            if (exactSame && displacementVerified) {
                return Decision(Action.REANCHOR_OLD_TO_NEW_POS, "partial_overlap_same_text_reanchor")
            }
        }

        // 3. 旧 ⊇ 新（新框落在旧框内）
        if (newInOld >= CONTAINMENT_THRESHOLD && newInOld >= oldInNew) {
            if (isShortNewBlock(newBlock.text)) {
                return Decision(Action.ALLOW_NEW_DO_NOT_COVER, "short_new_block_passthrough")
            }
            if (newBlock.clickability != Clickability.CONFIRMED_NON_CLICKABLE) {
                val r = if (newBlock.clickability == Clickability.CLICKABLE) "clickable_passthrough" else "unknown_clickability_passthrough"
                return Decision(Action.ALLOW_NEW_DO_NOT_COVER, r)
            }
            if (!isAlignedColumnOrBaseline(oldBlock.box, newBlock.box)) {
                return Decision(Action.CLEAR_OLD_AND_ACCEPT_NEW, "column_baseline_mismatch")
            }
            if (hasFragmentEvidence(oldBlock.text, newBlock.text, siblingsInsideOld)) {
                return Decision(Action.HOLD_OLD_BLOCK_NEW, "old_contains_new_fragment_verified")
            }
            // 高重叠但内容不同 -> 绝不继承
            return Decision(Action.CLEAR_OLD_AND_ACCEPT_NEW, "high_overlap_different_text")
        }

        // 4. 新 ⊇ 旧（合并变长）
        if (oldInNew >= CONTAINMENT_THRESHOLD) {
            if (newAreaHasClickable || newBlock.clickability == Clickability.CLICKABLE) {
                return Decision(Action.CLEAR_OLD_AND_ACCEPT_NEW, "expanded_area_clickable_clear")
            }
            val oldNorm = CacheKeys.losslessNormKey(oldBlock.text)
            val newNorm = CacheKeys.losslessNormKey(newBlock.text)
            if (oldNorm.length >= 6 && newNorm.length > oldNorm.length &&
                (newNorm.startsWith(oldNorm) || newNorm.endsWith(oldNorm) || newNorm.contains(oldNorm))
            ) {
                // 过渡期仅保留旧框（绝不拉伸覆盖新增区域，新增区露出原文等新译文回来）
                return Decision(Action.TRANSITION_KEEP_OLD_BOX_EXPOSE_NEW_AREA, "new_contains_old_keep_old_box_only")
            }
            return Decision(Action.CLEAR_OLD_AND_ACCEPT_NEW, "new_contains_old_unrelated_text")
        }

        // 5. 部分重叠（双侧包含率均 < 0.8）
        if (exactSame && displacementVerified) {
            return Decision(Action.REANCHOR_OLD_TO_NEW_POS, "partial_overlap_verified_same_text")
        }
        return Decision(Action.NO_INHERITANCE, "partial_overlap_no_inheritance")
    }

    /**
     * 重翻期间是否允许旧译文继续占位：
     * 仅在文字证据确认属于 OCR 抖动 / 同一内容时返回 true；
     * 一旦数字、否定词、开关、主语、专名、时间、动作可能变化或不确定，一律返回 false（先撤掉露出原文）。
     */
    fun shouldKeepOldMaskDuringRetranslate(oldText: String, newText: String): Boolean {
        val kOld = CacheKeys.losslessNormKey(oldText)
        val kNew = CacheKeys.losslessNormKey(newText)
        if (kOld.isNotEmpty() && kOld == kNew) return true
        return CacheKeys.isSafeFuzzyMatch(newText, oldText)
    }

    /**
     * 幽灵保活资格判定（改造既有 miss < 2 逻辑，按 miss 次数驱动，不写死毫秒数）：
     * - 必须同窗同层无遮挡/切换；
     * - 必须有可信位移并随位移移动裁剪到可视区（绝不原地钉死）；
     * - suspectDrift 或单帧大位移 >= 300 立刻禁保活。
     */
    fun canRenewKeepalive(
        missCount: Int,
        sameWindowAndLayer: Boolean,
        displacementVerified: Boolean,
        suspectDrift: Boolean,
        dx: Int,
        dy: Int,
        box: LineBox,
        frameW: Int,
        frameH: Int
    ): LineBox? {
        if (missCount >= MAX_GRACE_MISSES) return null
        if (!sameWindowAndLayer) return null
        if (!displacementVerified) return null
        if (suspectDrift) return null
        if (abs(dx) >= SUSPECT_DRIFT_PX || abs(dy) >= SUSPECT_DRIFT_PX) return null

        val nl = box.left + dx
        val nt = box.top + dy
        val nr = box.right + dx
        val nb = box.bottom + dy
        // 裁剪到可视区并确保可见面积足够
        val cl = maxOf(0, nl)
        val ct = maxOf(0, nt)
        val cr = minOf(frameW, nr)
        val cb = minOf(frameH, nb)
        if (cr <= cl || cb <= ct) return null
        val origW = (box.right - box.left).coerceAtLeast(1)
        val origH = (box.bottom - box.top).coerceAtLeast(1)
        val visW = cr - cl
        val visH = cb - ct
        if (visW < origW * 0.35f || visH < origH * 0.35f) return null
        return LineBox(cl, ct, cr, cb)
    }
}
