package app.qingyi

import android.graphics.Bitmap

/** 缓冲区占用记录：正在显示、待显示、正在分析的帧都不允许覆盖。 */
object Frames {
    private var latest: Bitmap? = null
    private var pending: Frame? = null
    private var shown: Bitmap? = null
    private var previous: Bitmap? = null

    @Synchronized fun free(all: Array<Bitmap?>): Int {
        val used = listOf(latest, pending?.bitmap, shown, previous)
        return all.indices.firstOrNull { i -> all[i] == null || used.none { it === all[i] } } ?: -1
    }
    @Synchronized fun written(b: Bitmap) { latest = b }
    /** 新帧覆盖了尚未被主线程取走绘制的 pending 帧的次数（渲染消费不及导致的丢帧）。 */
    private var overwritten = 0
    @Synchronized fun offer(f: Frame) { if (pending != null) overwritten++; pending = f }
    @Synchronized fun takeOverwritten(): Int { val n = overwritten; overwritten = 0; return n }
    @Synchronized fun take(): Frame? {
        val f = pending ?: return null
        pending = null
        if (f.bitmap !== shown) { previous = shown; shown = f.bitmap }
        return f
    }
    /** 会话结束或后台低内存时清空所有帧引用，避免 4 张全屏位图常驻 Native/显存导致 LMK。 */
    @Synchronized fun clear() {
        latest = null
        pending = null
        shown = null
        previous = null
        overwritten = 0
    }
}
