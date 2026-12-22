package app.qingyi

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.*
import android.content.res.Configuration
import android.os.*
import android.provider.MediaStore
import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        L.init(this)
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            L.crash(t, e)
            old?.uncaughtException(t, e)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val ori = if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE) "横屏" else "竖屏"
        val night = (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val fs = "%.2f".format(Locale.US, newConfig.fontScale)
        L.i("系统配置", "方向=$ori(${newConfig.orientation}) 窗口dp=${newConfig.screenWidthDp}x${newConfig.screenHeightDp}@${newConfig.densityDpi}dpi 字号缩放=$fs 深色=$night")
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        L.i("内存", "回收通知 level=$level(${L.trimName(level)})；${L.health()}")
    }

    override fun onLowMemory() {
        super.onLowMemory()
        L.i("内存", "系统低内存警告；${L.health()}")
    }
}

object L {
    private lateinit var app: Context
    private val io = Executors.newSingleThreadExecutor()
    private val flushTimer = Executors.newSingleThreadScheduledExecutor()
    private val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private var writer: BufferedWriter? = null
    private var bytes = 0L
    private var dirty = false
    @Volatile private var lastUrgentAt = 0L
    private var draws = 0; private var slowDraws = 0; private var sum = 0f; private var max = 0f
    private var costDraws = 0; private var slowCosts = 0; private var costSum = 0f; private var costMax = 0f
    @Volatile private var peakJava = 0L; @Volatile private var peakNative = 0L
    @Volatile private var peakPss = 0; @Volatile private var peakGfx = 0
    @Volatile private var peakTemp = 0; @Volatile private var peakThermal = 0
    @Volatile private var startPct = -1; @Volatile private var lastPct = -1
    val withText get() = app.getSharedPreferences("s", 0).getBoolean("logText", false)

    fun init(c: Context) {
        app = c.applicationContext
        val pi = c.packageManager.getPackageInfo(c.packageName, 0)
        val dm = c.resources.displayMetrics
        val fs = "%.2f".format(Locale.US, c.resources.configuration.fontScale)
        i("启动", "版本 ${pi.versionName}(${pi.longVersionCode}) ${Build.MANUFACTURER}/${Build.BRAND}/${Build.MODEL} Android ${Build.VERSION.RELEASE}(SDK ${Build.VERSION.SDK_INT}) ${Build.DISPLAY} 屏幕=${dm.widthPixels}x${dm.heightPixels}@${dm.densityDpi}dpi 系统字号=$fs")
        logLastExit(c)
        i("配置", configSummary())
        // 普通日志批量落盘：每秒把缓冲刷到磁盘一次，空闲时也不丢最后几行
        flushTimer.scheduleWithFixedDelay({ runCatching { synchronized(this) { if (dirty) { writer?.flush(); dirty = false } } } }, 1, 1, TimeUnit.SECONDS)
    }

    private fun logLastExit(c: Context) = runCatching {
        val exits = c.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(c.packageName, 0, 1)
        val x = exits.firstOrNull() ?: return@runCatching
        val ts = Instant.ofEpochMilli(x.timestamp).atZone(ZoneId.systemDefault()).format(fmt)
        i("上次退出", "时间=$ts 原因=${exitReason(x.reason)}(${x.reason}) 状态=${x.status} 重要性=${x.importance} PSS=${x.pss shr 10}MB RSS=${x.rss shr 10}MB 说明=${x.description ?: "无"}")
        val sp = c.getSharedPreferences("s", 0)
        if (x.timestamp != sp.getLong("lastExitTs", 0L)) {
            sp.edit().putLong("lastExitTs", x.timestamp).apply()
            if (x.reason == ApplicationExitInfo.REASON_ANR || x.reason == ApplicationExitInfo.REASON_CRASH_NATIVE || x.reason == ApplicationExitInfo.REASON_CRASH) {
                val trace = x.traceInputStream?.bufferedReader()?.use { it.readText().take(1200) }?.trim()
                if (!trace.isNullOrEmpty()) i("上次退出堆栈", trace)
            }
        }
    }

    fun configSummary(): String {
        val sp = app.getSharedPreferences("s", 0)
        val eng = sp.getString("engine", "edge") ?: "edge"
        val agree = sp.getBoolean("agree", false)
        val logText = sp.getBoolean("logText", false)
        val scale = sp.getInt("scale", 100)
        val a11y = OverlayService.instance != null
        if (eng != "ai") return "引擎=$eng 同意=$agree 记录原文=$logText 字号=${scale}% 无障碍=$a11y"
        val rawUrl = sp.getString("url", "") ?: ""
        val safeUrl = runCatching { val u = URI(rawUrl); "${u.scheme}://${u.host}${u.path}" }.getOrDefault(rawUrl.take(40))
        val model = sp.getString("model", "") ?: ""
        val k = (sp.getString("key", "") ?: "").filter { it.code in 33..126 }.removePrefix("Bearer")
        val keyInfo = if (k.isEmpty()) "未填" else "长${k.length}/点${k.count { it == '.' }}"
        val termsLen = (sp.getString("terms", "") ?: "").length
        return "引擎=$eng 接口=$safeUrl 模型=$model Key=$keyInfo 术语=${termsLen}字 同意=$agree 记录原文=$logText 字号=${scale}% 无障碍=$a11y"
    }

    /** 关闭记录原文时仅输出短哈希与字词数，兼顾隐私与问题排查。 */
    fun preview(s: String, limit: Int = 80): String {
        val h = (s.hashCode() and 0xFFFF).toString(16).padStart(4, '0')
        return if (withText) "#$h(${s.length}字) ${s.replace('\n', '↵').take(limit)}"
        else "#$h(${s.length}字,${s.split(Regex("\\s+")).count { it.isNotEmpty() }}词)"
    }

    fun i(tag: String, msg: String) { io.execute { write(tag, msg) } }
    fun e(tag: String, e: Throwable) = i(tag, "${e.javaClass.simpleName}: ${e.message}\n${Log.getStackTraceString(e).take(1500)}")
    fun e(tag: String, msg: String, e: Throwable) = i(tag, "$msg | ${e.javaClass.simpleName}: ${e.message}\n${Log.getStackTraceString(e).take(1500)}")

    fun crash(t: Thread, e: Throwable) {
        lastUrgentAt = SystemClock.uptimeMillis()
        flush(400)
        val h = runCatching { health() }.getOrDefault("状态未知")
        write("崩溃", "线程=${t.name}(id=${t.id})；$h\n${Log.getStackTraceString(e)}")
    }

    /** 等待已排队的日志写完，并强制刷盘（崩溃、会话结束、导出时调用）。 */
    fun flush(timeoutMs: Long = 500) {
        runCatching { io.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS) }
        synchronized(this) { runCatching { writer?.flush(); dirty = false } }
    }

    /** 会话结束等时机：在日志线程排队强制刷盘，不阻塞调用线程。 */
    fun flushAsync() { io.execute { synchronized(this) { runCatching { writer?.flush(); dirty = false } } } }

    /** 在日志后台线程采集 health()（内存/电池/热状态均为跨进程读取），不占用采集线程。 */
    fun perf(drawStats: String, extra: String = "") {
        io.execute { write("性能", drawStats + extra + "；" + runCatching { health() }.getOrDefault("状态未知")) }
    }

    @Synchronized fun write(tag: String, msg: String) {
        runCatching {
            val f = File(app.filesDir, "run.log")
            if (writer == null) {
                bytes = if (f.exists()) f.length() else 0L
                writer = FileOutputStream(f, true).bufferedWriter()
            }
            if (bytes > 2_000_000L) {
                runCatching { writer?.close() }
                writer = null
                val old = File(app.filesDir, "old.log")
                if (old.exists()) old.delete()
                f.renameTo(old)
                bytes = 0L
                writer = FileOutputStream(File(app.filesDir, "run.log"), true).bufferedWriter()
            }
            val line = "${LocalDateTime.now().format(fmt)} [$tag] $msg\n"
            writer!!.write(line)
            // 按 UTF-8 实际字节数统计，中文每字 3 字节，保证 2MB 轮转上限准确
            bytes += line.toByteArray(Charsets.UTF_8).size
            dirty = true
            // 普通日志交给每秒定时刷盘；崩溃前后 3 秒内的日志立即刷盘，避免丢失
            if (tag == "崩溃" || SystemClock.uptimeMillis() - lastUrgentAt < 3000) { writer!!.flush(); dirty = false }
        }.onFailure {
            runCatching { writer?.close() }
            writer = null
        }
    }

    @Synchronized fun draw(ms: Float) { draws++; if (ms > 32f) slowDraws++; sum += ms; max = maxOf(max, ms) }
    @Synchronized fun drawCost(ms: Float) { costDraws++; if (ms > 8f) slowCosts++; costSum += ms; costMax = maxOf(costMax, ms) }
    @Synchronized fun drawStats(): String {
        val avgLag = if (draws > 0) (sum / draws).toInt() else 0
        val avgCost = "%.1f".format(Locale.US, if (costDraws > 0) costSum / costDraws else 0f)
        val mxCost = "%.1f".format(Locale.US, costMax)
        val s = "绘制 $draws 次(慢帧 $slowDraws)，延迟均值 ${avgLag}ms 最大 ${max.toInt()}ms，onDraw均值 ${avgCost}ms 最大 ${mxCost}ms(超8ms:$slowCosts)"
        draws = 0; slowDraws = 0; sum = 0f; max = 0f
        costDraws = 0; slowCosts = 0; costSum = 0f; costMax = 0f
        return s
    }

    fun resetPeaks() {
        peakJava = 0L; peakNative = 0L; peakPss = 0; peakGfx = 0; peakTemp = 0; peakThermal = 0
        startPct = -1; lastPct = -1
        health()
    }

    fun peakSummary(): String {
        health()
        val batDelta = if (startPct >= 0 && lastPct >= 0) "${startPct}%->${lastPct}%" else "未知"
        return "峰值内存[Java=${peakJava}MB,Native=${peakNative}MB,PSS=${peakPss}MB,显存=${peakGfx}MB] 最高温=${peakTemp / 10f}°C 最高热状态=$peakThermal 电量=$batDelta"
    }

    fun health(): String {
        val rt = Runtime.getRuntime()
        val heap = (rt.totalMemory() - rt.freeMemory()) shr 20
        val maxHeap = rt.maxMemory() shr 20
        val nativeMb = Debug.getNativeHeapAllocatedSize() shr 20
        val mi = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
        val pssMb = mi.totalPss shr 10
        val gfxMb = (mi.getMemoryStat("summary.graphics")?.toIntOrNull() ?: 0) shr 10
        val bat = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val temp = bat?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val level = bat?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = bat?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.coerceAtLeast(1) ?: 100
        val pct = if (level >= 0) level * 100 / scale else -1
        val status = bat?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val chg = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val pm = app.getSystemService(PowerManager::class.java)
        val thermal = pm.currentThermalStatus
        peakJava = maxOf(peakJava, heap); peakNative = maxOf(peakNative, nativeMb)
        peakPss = maxOf(peakPss, pssMb); peakGfx = maxOf(peakGfx, gfxMb)
        peakTemp = maxOf(peakTemp, temp); peakThermal = maxOf(peakThermal, thermal)
        if (pct >= 0) { if (startPct < 0) startPct = pct; lastPct = pct }
        val batStr = if (pct >= 0) "电量 ${pct}%${if (chg) "(充)" else ""} ${temp / 10f}°C" else "电池 ${temp / 10f}°C"
        return "内存 Java ${heap}/${maxHeap}MB Native ${nativeMb}MB PSS ${pssMb}MB(显存 ${gfxMb}MB)，$batStr，热状态 $thermal${if (pm.isPowerSaveMode) "(省电)" else ""}"
    }

    fun export(): String {
        i("导出", "用户导出日志；${configSummary()}")
        val sys = logcatTail()
        flush(800)
        val name = "qingyi-log-${System.currentTimeMillis()}.txt"
        val v = ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, name); put(MediaStore.Downloads.MIME_TYPE, "text/plain") }
        val uri = app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)!!
        app.contentResolver.openOutputStream(uri)!!.use { out ->
            for (n in listOf("old.log", "run.log")) File(app.filesDir, n).let { if (it.exists()) out.write(it.readBytes()) }
            out.write(sys)
        }
        return name
    }

    /** 抓取本进程最近约 500 行系统日志（ML Kit 内部、MediaProjection、SurfaceFlinger、Binder 等告警只在这里）。最多等待约 1.5 秒，失败时写入说明。 */
    private fun logcatTail(): ByteArray {
        val head = "\n\n===== 本进程 logcat 尾部（pid=${Process.myPid()}）=====\n"
        var p: java.lang.Process? = null
        return try {
            p = ProcessBuilder("logcat", "-d", "-t", "500", "--pid=${Process.myPid()}", "-v", "threadtime").redirectErrorStream(true).start()
            val proc = p
            val buf = java.io.ByteArrayOutputStream()
            val reader = Thread { runCatching { proc.inputStream.use { it.copyTo(buf) } } }.apply { isDaemon = true; start() }
            reader.join(1500)
            if (reader.isAlive) {
                proc.destroy()
                reader.join(300)
                (head + buf.toString("UTF-8") + "\n（logcat 读取超时，以上为已读到的部分）\n").toByteArray()
            } else (head + buf.toString("UTF-8")).toByteArray()
        } catch (e: Exception) {
            (head + "（logcat 读取失败：${e.javaClass.simpleName}: ${e.message}）\n").toByteArray()
        } finally { runCatching { p?.destroy() } }
    }

    private fun exitReason(r: Int) = when (r) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "主动退出"
        ApplicationExitInfo.REASON_SIGNALED -> "信号终止"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "内存不足(LMK)"
        ApplicationExitInfo.REASON_CRASH -> "Java崩溃"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native崩溃"
        ApplicationExitInfo.REASON_ANR -> "无响应(ANR)"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "初始化失败"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "权限变更"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "资源超限"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "用户停止"
        ApplicationExitInfo.REASON_USER_STOPPED -> "用户强停"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "依赖进程死亡"
        ApplicationExitInfo.REASON_FREEZER -> "后台冻结终止"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "包状态变更"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "应用更新"
        else -> "其他"
    }

    fun trimName(level: Int) = when (level) {
        5 -> "运行中轻度"
        10 -> "运行中低内存"
        15 -> "运行中极度紧缺"
        ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> "界面隐藏"
        ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> "后台队列首部"
        60 -> "后台中度"
        80 -> "后台即将被杀"
        else -> "其他"
    }
}
