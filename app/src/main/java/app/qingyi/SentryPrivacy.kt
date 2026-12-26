package app.qingyi

import io.sentry.Breadcrumb
import io.sentry.SentryEvent
import io.sentry.protocol.Message

/**
 * Sentry 严格白名单清洗：
 * - 仅允许安全的诊断计数、耗时、状态枚举、帧/滞后指标和异常类/堆栈通过；
 * - 剥离任何可能包含 OCR 原文、译文、用户输入、URL、HTTP Header、Cookie 或 PII 的字段；
 * - 诊断截图附件走 Hint 通道，不受事件字段清洗影响（按主人决定保持开启）。
 */
internal object SentryPrivacy {
    private val ALLOWED_TAG_KEYS = setOf(
        "stage", "phase", "track_state", "budget_exhausted",
        "window_switched", "build_type", "abi", "component", "reason"
    )

    private val ALLOWED_EXTRA_KEYS = setOf(
        "seq", "scan_id", "lag", "blocks", "used_samples", "budget_exhausted",
        "dx", "dy", "track_ms", "prep_ms", "ocr_ms", "lost_track", "lost_overlap",
        "predicted_count", "verified_count", "error_code", "frame_w", "frame_h",
        "session_id", "window_epoch"
    )

    private val ALLOWED_BREADCRUMB_CATEGORIES = setOf(
        "app.lifecycle", "navigation", "tracking", "ocr",
        "overlay", "memory", "perf", "sentry.session", "device.event"
    )

    private val ALLOWED_BREADCRUMB_DATA_KEYS = setOf(
        "state", "seq", "scan_id", "lag", "blocks", "dx", "dy",
        "budget_exhausted", "ms", "level", "orientation", "reason",
        "verified", "predicted", "lost"
    )

    private val SAFE_TOKEN_REGEX = Regex("^[A-Za-z0-9_.:/-]{1,48}$")
    private val URL_OR_HEADER_REGEX = Regex(
        """(?i)(https?://\S+|bearer\s+\S+|authorization\s*[:=]\s*\S+|cookie\s*[:=]\s*\S+|set-cookie\s*[:=]\s*\S+|x-api-key\s*[:=]\s*\S+|tskey-[A-Za-z0-9_-]+)"""
    )

    internal fun isSafeScalar(value: Any?): Boolean = when (value) {
        is Number, is Boolean -> true
        is String -> value.isNotEmpty() && SAFE_TOKEN_REGEX.matches(value) && !URL_OR_HEADER_REGEX.containsMatchIn(value)
        else -> false
    }

    internal fun sanitizeExceptionValue(raw: String?): String? {
        if (raw == null) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (URL_OR_HEADER_REGEX.containsMatchIn(trimmed)) return "[redacted]"
        // 仅保留短纯 ASCII 诊断码/数字/基础标点，避免异常 message 拼接原文、译文或 OCR 片段
        val hasNonAscii = trimmed.any { it.code > 127 }
        if (hasNonAscii || trimmed.length > 96) return "[redacted]"
        return trimmed
    }

    fun scrubEvent(event: SentryEvent): SentryEvent {
        // 剥离用户信息、网络请求（URL/Headers/Cookies）和主机名
        event.user = null
        event.request = null
        event.serverName = null

        // 清洗顶层 message：仅允许安全短枚举/诊断码，否则置空
        event.message?.let { msg ->
            val candidate = msg.formatted ?: msg.message
            if (candidate != null && isSafeScalar(candidate)) {
                event.message = Message().apply {
                    message = candidate
                    formatted = candidate
                }
            } else {
                event.message = Message().apply {
                    message = "[redacted]"
                    formatted = "[redacted]"
                }
            }
        }

        // 清洗异常 message（保留异常类型与堆栈）
        event.exceptions?.forEach { ex ->
            ex.value = sanitizeExceptionValue(ex.value)
        }

        // tags 白名单过滤
        val oldTags = event.tags?.toMap().orEmpty()
        oldTags.keys.forEach { event.removeTag(it) }
        for ((k, v) in oldTags) {
            if (k in ALLOWED_TAG_KEYS && isSafeScalar(v)) {
                event.setTag(k, v)
            }
        }

        // extras 白名单过滤
        val oldExtras = event.extras?.toMap().orEmpty()
        oldExtras.keys.forEach { event.removeExtra(it) }
        for ((k, v) in oldExtras) {
            if (k in ALLOWED_EXTRA_KEYS && isSafeScalar(v)) {
                event.setExtra(k, v)
            }
        }

        // contexts 仅保留标准设备/系统/运行时/应用元信息，移除自定义自由文本上下文
        val standardContexts = setOf("app", "device", "os", "runtime", "gpu", "trace")
        val ctxKeys = event.contexts.keys().toList()
        for (k in ctxKeys) {
            if (k !in standardContexts) {
                event.contexts.remove(k)
            }
        }

        // 同步清洗已附带的 breadcrumbs
        val cleanedBreadcrumbs = event.breadcrumbs?.mapNotNull { scrubBreadcrumb(it) }
        if (cleanedBreadcrumbs != null) {
            event.breadcrumbs = cleanedBreadcrumbs.toMutableList()
        }

        return event
    }

    fun scrubBreadcrumb(breadcrumb: Breadcrumb): Breadcrumb? {
        val cat = breadcrumb.category ?: return null
        if (cat !in ALLOWED_BREADCRUMB_CATEGORIES) return null

        val out = Breadcrumb().apply {
            category = cat
            type = breadcrumb.type?.takeIf { isSafeScalar(it) }
            level = breadcrumb.level
            val msg = breadcrumb.message
            message = if (msg != null && isSafeScalar(msg)) msg else null
        }

        for ((k, v) in breadcrumb.data) {
            if (k in ALLOWED_BREADCRUMB_DATA_KEYS && isSafeScalar(v)) {
                out.setData(k, v)
            }
        }
        return out
    }
}
