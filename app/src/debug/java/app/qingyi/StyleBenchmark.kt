package app.qingyi

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect

// adb push app/build/outputs/apk/debug/app-debug.apk /data/local/tmp/
// adb shell CLASSPATH=/data/local/tmp/app-debug.apk app_process / app.qingyi.StyleBenchmark
object StyleBenchmark {
    @JvmStatic fun main(args: Array<String>) {
        val w = 920; val h = 44
        val pixels = IntArray(w * h) { if (it % 10 < 3) Color.BLACK else Color.WHITE }
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
        val line = Rect(0, 0, w, h)
        repeat(200) { Style.sample(bitmap, line) }
        // 大框后取纯黑小框，不应采到上次剩下的白色像素。
        val patch = Style.sample(bitmap, Rect(0, 0, 3, 8))
        check(patch.paper == Color.BLACK && patch.ink == Color.WHITE && patch.lowContrast)
        val start = System.nanoTime()
        repeat(2000) {
            line.right = w - it % 400
            val st = Style.sample(bitmap, line)
            check(st.paper == Color.WHITE && st.ink == Color.BLACK && !st.bold && !st.lowContrast)
        }
        println("Style.sample: ${(System.nanoTime() - start) / 2000} ns/line")
    }
}
