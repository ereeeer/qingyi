package app.qingyi

/**
 * 可见性 + 等待时长优先级队列调度器与 exact normKey 单飞锁（带 generation 防迟到回填）。
 * 优先级：在屏未译 (ON_SCREEN_UNTRANSLATED) > 保活续命 (KEEPALIVE_RENEWAL) > 预热 (PREWARM)。
 */
internal enum class QueuePriority(val rank: Int) {
    ON_SCREEN_UNTRANSLATED(0),
    KEEPALIVE_RENEWAL(1),
    PREWARM(2)
}

internal data class QueuedTask(
    val normKey: String,
    val rawText: String,
    val priority: QueuePriority,
    val firstQueuedAtMs: Long,
    val visible: Boolean = true
)

internal data class QueueUpdateStats(
    val keptOnScreen: Int,
    val droppedScrolledOff: Int,
    val droppedExpired: Int,
    val addedNew: Int,
    val inFlightSuppressed: Int = 0
)

internal class VisibilityTranslationQueue(
    val maxWaitMs: Long = 15_000L
) {
    private val queue = LinkedHashMap<String, QueuedTask>()
    var inFlightSuppressedTotal: Int = 0
        private set

    @Synchronized
    fun size(): Int = queue.size

    @Synchronized
    fun clear(): Int {
        val n = queue.size
        queue.clear()
        return n
    }

    @Synchronized
    fun remove(normKey: String) {
        queue.remove(normKey)
    }

    @Synchronized
    fun contains(normKey: String): Boolean = queue.containsKey(normKey)

    /**
     * 新扫描清单到达时：
     * - 保留仍在当前屏幕上的未译条目（保留其首次排队时刻，不被新清单顶掉）；
     * - 已在途（isInFlight）的重复请求在发生处精确计入单飞去重；
     * - 仅丢弃已滚出屏幕的旧任务；
     * - 清理超过 maxWaitMs 的陈旧等待项，防止永久占坑。
     */
    @Synchronized
    fun syncOnScreen(
        onScreenNormToRaw: Map<String, String>,
        nowMs: Long,
        isCached: (String) -> Boolean,
        isGiveUp: (String) -> Boolean,
        isInFlight: (String) -> Boolean
    ): QueueUpdateStats {
        var kept = 0
        var droppedOff = 0
        var droppedExp = 0
        var added = 0
        var suppressed = 0

        val next = LinkedHashMap<String, QueuedTask>()
        for ((k, task) in queue) {
            if (isCached(k) || isGiveUp(k)) continue
            if (nowMs - task.firstQueuedAtMs > maxWaitMs) {
                droppedExp++
                continue
            }
            if (k in onScreenNormToRaw) {
                if (isInFlight(k)) {
                    suppressed++
                    inFlightSuppressedTotal++
                }
                next[k] = task.copy(
                    rawText = onScreenNormToRaw[k] ?: task.rawText,
                    priority = QueuePriority.ON_SCREEN_UNTRANSLATED,
                    visible = true
                )
                kept++
            } else if (!isInFlight(k)) {
                droppedOff++
            }
        }

        for ((k, raw) in onScreenNormToRaw) {
            if (k in next || isCached(k) || isGiveUp(k)) continue
            if (isInFlight(k)) {
                suppressed++
                inFlightSuppressedTotal++
                continue
            }
            next[k] = QueuedTask(
                normKey = k,
                rawText = raw,
                priority = QueuePriority.ON_SCREEN_UNTRANSLATED,
                firstQueuedAtMs = nowMs,
                visible = true
            )
            added++
        }

        queue.clear()
        queue.putAll(next)
        return QueueUpdateStats(kept, droppedOff, droppedExp, added, suppressed)
    }

    @Synchronized
    fun enqueue(normKey: String, rawText: String, priority: QueuePriority, nowMs: Long) {
        val existing = queue[normKey]
        if (existing != null) {
            if (priority.rank < existing.priority.rank) {
                queue[normKey] = existing.copy(priority = priority, rawText = rawText, visible = priority == QueuePriority.ON_SCREEN_UNTRANSLATED)
            }
            return
        }
        queue[normKey] = QueuedTask(normKey, rawText, priority, nowMs, visible = priority == QueuePriority.ON_SCREEN_UNTRANSLATED)
    }

    @Synchronized
    fun takeBatch(maxCount: Int, nowMs: Long, inFlightKeys: Set<String>): List<QueuedTask> {
        val iter = queue.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (nowMs - e.value.firstQueuedAtMs > maxWaitMs) {
                iter.remove()
            }
        }
        var filteredInFlight = 0
        val ready = ArrayList<QueuedTask>(queue.size)
        for (t in queue.values) {
            if (t.normKey in inFlightKeys) {
                filteredInFlight++
            } else {
                ready.add(t)
            }
        }
        if (filteredInFlight > 0) inFlightSuppressedTotal += filteredInFlight
        return ready
            .sortedWith(compareBy<QueuedTask> { it.priority.rank }.thenBy { it.firstQueuedAtMs })
            .take(maxCount)
    }
}

/**
 * 严格精确无损 normKey + contextSig 单飞锁，带 generation 防迟到回调污染已清空/跨会话状态。
 * 模糊匹配严禁挂靠此锁。
 */
internal class SingleFlightGate {
    data class FlightKey(val contextSig: String, val normKey: String)

    private val inFlight = HashSet<FlightKey>()
    private var generation: Long = 1L
    var duplicateSuppressedCount: Int = 0
        private set

    @Synchronized
    fun currentGeneration(): Long = generation

    @Synchronized
    fun resetGeneration(): Long {
        generation++
        inFlight.clear()
        return generation
    }

    @Synchronized
    fun isInFlight(contextSig: String, normKey: String): Boolean =
        FlightKey(contextSig, normKey) in inFlight

    @Synchronized
    fun inFlightNormKeys(contextSig: String): Set<String> =
        inFlight.filter { it.contextSig == contextSig }.map { it.normKey }.toSet()

    @Synchronized
    fun tryAcquire(contextSig: String, normKey: String): Long? {
        val fk = FlightKey(contextSig, normKey)
        if (!inFlight.add(fk)) {
            duplicateSuppressedCount++
            return null
        }
        return generation
    }

    @Synchronized
    fun completeAndCheckCurrent(contextSig: String, normKey: String, acquiredGen: Long): Boolean {
        val isCurrent = (acquiredGen == generation)
        if (isCurrent) {
            inFlight.remove(FlightKey(contextSig, normKey))
        }
        return isCurrent
    }
}
