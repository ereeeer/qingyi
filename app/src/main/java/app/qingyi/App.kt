package app.qingyi

import android.app.Application
import android.content.*
import android.os.*
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        L.init(this)
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            L.write("崩溃", "${t.name}\n${Log.getStackTraceString(e)}")
            old?.uncaughtException(t, e)
        }
    }
}

object L {
    private lateinit var app: Context
    private val io = Executors.newSingleThreadExecutor()
    private val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private var draws = 0; private var sum = 0f; private var max = 0f
    val withText get() = app.getSharedPreferences("s", 0).getBoolean("logText", false)

    fun init(c: Context) {
        app = c.applicationContext
        i("启动", "版本 ${c.packageManager.getPackageInfo(c.packageName, 0).versionName} ${Build.MODEL} Android ${Build.VERSION.RELEASE} ${Build.DISPLAY}")
    }
    fun i(tag: String, msg: String) { io.execute { write(tag, msg) } }
    fun e(tag: String, e: Throwable) = i(tag, Log.getStackTraceString(e).take(1500))
    @Synchronized fun write(tag: String, msg: String) {
        val f = File(app.filesDir, "run.log")
        if (f.length() > 1_500_000) f.renameTo(File(app.filesDir, "old.log"))
        f.appendText("${time.format(Date())} [$tag] $msg\n")
    }
    @Synchronized fun draw(ms: Float) { draws++; sum += ms; max = maxOf(max, ms) }
    @Synchronized fun drawStats(): String {
        val s = "绘制 $draws 次，延迟均值 ${if (draws > 0) (sum / draws).toInt() else 0}ms 最大 ${max.toInt()}ms"
        draws = 0; sum = 0f; max = 0f
        return s
    }
    fun health(): String {
        val heap = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) shr 20
        val temp = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.getIntExtra("temperature", 0) ?: 0
        return "内存 Java ${heap}MB Native ${Debug.getNativeHeapAllocatedSize() shr 20}MB，电池 ${temp / 10f}°C，热状态 ${app.getSystemService(PowerManager::class.java).currentThermalStatus}"
    }
    fun export(): String {
        val name = "qingyi-log-${System.currentTimeMillis()}.txt"
        val v = ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, name); put(MediaStore.Downloads.MIME_TYPE, "text/plain") }
        val uri = app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)!!
        app.contentResolver.openOutputStream(uri)!!.use { out ->
            for (n in listOf("old.log", "run.log")) File(app.filesDir, n).let { if (it.exists()) out.write(it.readBytes()) }
        }
        return name
    }
}
