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
        return all.indices.first { i -> all[i] == null || used.none { it === all[i] } }
    }
    @Synchronized fun written(b: Bitmap) { latest = b }
    @Synchronized fun offer(f: Frame) { pending = f }
    @Synchronized fun take(): Frame? {
        val f = pending ?: return null
        pending = null
        if (f.bitmap !== shown) { previous = shown; shown = f.bitmap }
        return f
    }
}
