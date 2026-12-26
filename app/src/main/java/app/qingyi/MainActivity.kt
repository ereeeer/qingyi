package app.qingyi

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.view.View
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.provider.Settings
import android.widget.*

class MainActivity : Activity() {
    private lateinit var startStopBtn: Button
    private lateinit var recordToggleBtn: Button
    private lateinit var bgWarnText: TextView
    private lateinit var bgWarnBtn: Button

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { refreshControlUi() }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(CaptureService.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(stateReceiver, filter)
        }
        refreshControlUi()
    }

    override fun onResume() {
        super.onResume()
        refreshControlUi()
        refreshBackgroundWarning()
    }

    override fun onStop() {
        super.onStop()
        runCatching { unregisterReceiver(stateReceiver) }
    }

    private fun refreshBackgroundWarning() {
        if (!::bgWarnText.isInitialized || !::bgWarnBtn.isInitialized) return
        val restricted = runCatching {
            getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true
        }.getOrDefault(false)
        val vis = if (restricted) View.VISIBLE else View.GONE
        bgWarnText.visibility = vis
        bgWarnBtn.visibility = vis
    }

    private fun refreshControlUi() {
        if (!::startStopBtn.isInitialized) return
        val isRunning = CaptureService.running
        val isRec = CaptureService.recording
        startStopBtn.text = if (isRunning) "停止测试" else "开始测试"
        recordToggleBtn.visibility = if (isRunning) View.VISIBLE else View.GONE
        recordToggleBtn.text = if (isRec) "停止录制" else "开始录制"
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            L.i("操作", "申请通知权限（通知栏控制按钮需要）")
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2001)
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 200, 48, 48) }
        box.addView(TextView(this).apply { text = "1. 开启无障碍服务\n2. 开始测试，选择“单个应用”（不要选整个屏幕）" })
        bgWarnText = TextView(this).apply {
            text = "系统正在限制轻译的后台运行，屏幕共享可能刚开始就停止，或无法启动。请点下面的按钮，到应用信息里允许后台运行，然后再重新开始测试。"
            setTextColor(0xFFB00020.toInt())
            visibility = View.GONE
        }
        box.addView(bgWarnText)
        bgWarnBtn = Button(this).apply {
            text = "去设置允许后台运行"
            visibility = View.GONE
            setOnClickListener {
                val opened = runCatching {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                }
                if (opened.isFailure) {
                    opened.exceptionOrNull()?.let { L.e("设置", "打开应用信息页失败", it) }
                    Toast.makeText(this@MainActivity, "无法打开应用设置，请手动到系统设置里允许轻译后台运行", Toast.LENGTH_LONG).show()
                }
            }
        }
        box.addView(bgWarnBtn)
        val sp = getSharedPreferences("s", MODE_PRIVATE)
        fun field(key: String, def: String, tip: String) = EditText(this).apply {
            hint = tip; setSingleLine(); setText(sp.getString(key, def)); box.addView(this) }
        box.addView(TextView(this).apply { text = "翻译引擎（点选即生效）" })
        val ids = listOf("edge" to "微软免费（在线，无需 Key）", "mlkit" to "ML Kit（离线）", "ai" to "AI 接口（用下面的设置）")
        box.addView(RadioGroup(this).apply {
            ids.forEachIndexed { i, e -> addView(RadioButton(context).apply { id = 100 + i; text = e.second }) }
            check(100 + maxOf(0, ids.indexOfFirst { it.first == sp.getString("engine", "edge") }))
            setOnCheckedChangeListener { _, id ->
                val prev = sp.getString("engine", "edge")
                val next = ids[id - 100].first
                sp.edit().putString("engine", next).apply()
                if (prev != next) L.i("设置", "切换引擎 $prev -> $next")
            }
        })
        val k = field("key", "", "智谱 API Key")
        k.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        val url = field("url", "https://open.bigmodel.cn/api/paas/v4/chat/completions", "接口地址")
        val model = field("model", "glm-4-flash", "模型名")
        val terms = EditText(this).apply { hint = "术语表或作品背景（仅 AI 接口，最多 500 字）\n例：Owen=欧文"; minLines = 2
            filters = arrayOf(android.text.InputFilter.LengthFilter(500)); setText(sp.getString("terms", "")); box.addView(this) }
        val agree = CheckBox(this).apply { text = "同意把屏幕上识别出的文字发送给上述翻译服务"; isChecked = sp.getBoolean("agree", false); box.addView(this) }
        box.addView(CheckBox(this).apply {
            text = "日志包含原文和译文（测试期可选，仅存本机，不上传 Sentry）"
            isChecked = sp.getBoolean("logText", false)
            setOnCheckedChangeListener { _, on -> sp.edit().putBoolean("logText", on).apply(); L.i("设置", "本机日志包含原文=$on") }
        })
        box.addView(Button(this).apply {
            text = "清空翻译缓存"
            setOnClickListener {
                val btn = this
                btn.isEnabled = false
                L.i("操作", "点击清空翻译缓存")
                Thread {
                    val cleared = runCatching {
                        val activeCleared = Translator.shown?.clearAllCaches() ?: 0
                        val diskCleared = TranslationCacheStore.getInstance(applicationContext).clearAll()
                        maxOf(activeCleared, diskCleared)
                    }
                    runOnUiThread {
                        btn.isEnabled = true
                        val msg = cleared.fold(
                            onSuccess = { "已清空本地翻译缓存（约 ${it} 条）" },
                            onFailure = { "清空缓存失败：${it.message?.take(60) ?: "未知错误"}" }
                        )
                        L.i("缓存", msg)
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                    }
                }.start()
            }
        })
        box.addView(Button(this).apply { text = "导出本次日志"
            setOnClickListener {
                val btn = this
                btn.isEnabled = false
                L.i("操作", "点击导出本次日志")
                Thread {
                    val msg = runCatching { "已导出 " + L.export() }
                        .getOrElse { L.e("导出失败", it); "导出失败：${it.message}" }
                    runOnUiThread {
                        btn.isEnabled = true
                        if (!isFinishing && !isDestroyed) Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }.start()
            } })
        box.addView(Button(this).apply { text = "导出日志（分次选择）"
            setOnClickListener {
                val btn = this
                val entries = L.listLogs()
                if (entries.isEmpty()) {
                    Toast.makeText(this@MainActivity, "暂无可导出的运行日志", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val titles = entries.map { it.title }.toTypedArray()
                android.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("选择要导出的运行记录（共 ${entries.size} 次）")
                    .setItems(titles) { _, which ->
                        val picked = entries[which]
                        btn.isEnabled = false
                        // 导出含 logcat 抓取与刷盘等待，放到后台线程，避免卡住界面
                        Thread {
                            val msg = runCatching { "已导出 " + L.exportFile(picked.file) }
                                .getOrElse { L.e("导出失败", it); "导出失败：${it.message}" }
                            runOnUiThread {
                                btn.isEnabled = true
                                if (!isFinishing && !isDestroyed) {
                                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                                }
                            }
                        }.start()
                    }
                    .setNeutralButton("清空历史") { _, _ ->
                        val n = L.clearOldLogs()
                        Toast.makeText(this@MainActivity, "已清理 $n 条历史日志", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            } })
        box.addView(Button(this).apply { text = "保存设置"
            setOnClickListener {
                sp.edit().putString("key", k.text.toString().trim()).putString("url", url.text.toString().trim())
                    .putString("model", model.text.toString().trim()).putString("terms", terms.text.toString().trim()).putBoolean("agree", agree.isChecked).apply()
                val bad = sp.getString("engine", "edge") == "ai" && url.text.contains("bigmodel") && !k.text.contains(".")
                L.i("设置", "保存设置：${L.configSummary()}" + if (bad) "（智谱 Key 未含点号）" else "")
                Toast.makeText(context, if (bad) "已保存，但智谱 Key 应含一个点，可能没复制全" else "已保存", Toast.LENGTH_LONG).show()
            } })
        box.addView(Button(this).apply { text = "测试连接（用已保存的设置）"
            setOnClickListener {
                if (!sp.getBoolean("agree", false) && sp.getString("engine", "edge") != "mlkit") {
                    L.i("测试", "拦截测试连接：未勾选同意（引擎=${sp.getString("engine", "edge")}）")
                    Toast.makeText(context, "请先勾选同意并保存", Toast.LENGTH_SHORT).show()
                } else Thread {
                    val t0 = System.currentTimeMillis()
                    val r = Translator(context) {}.test()
                    L.i("测试", "$r，耗时 ${System.currentTimeMillis() - t0}ms")
                    runOnUiThread { android.app.AlertDialog.Builder(this@MainActivity).setMessage(r).setPositiveButton("好", null).show() }
                }.start()
            } })
        val label = TextView(this)
        fun show(v: Int) { label.text = "译文字号 $v%" }
        show(sp.getInt("scale", 100)); box.addView(label)
        box.addView(SeekBar(this).apply { min = 80; max = 130; progress = sp.getInt("scale", 100)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, v: Int, user: Boolean) { show(v); sp.edit().putInt("scale", v).apply() }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) { L.i("设置", "调整译文字号=${s.progress}%") }
            }) })
        box.addView(Button(this).apply { text = "无障碍设置"
            setOnClickListener { L.i("操作", "打开系统无障碍设置"); startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } })
        startStopBtn = Button(this).apply { text = "开始测试"
            setOnClickListener {
                if (CaptureService.running) {
                    L.i("操作", "主页点击停止测试")
                    CaptureService.sendAction(this@MainActivity, CaptureService.ACTION_STOP, "主页")
                } else if (!sp.getBoolean("agree", false) && sp.getString("engine", "edge") != "mlkit") {
                    L.i("操作", "拦截开始测试：未勾选同意（引擎=${sp.getString("engine", "edge")}）")
                    Toast.makeText(context, "请先勾选同意并保存", Toast.LENGTH_SHORT).show()
                } else if (OverlayService.instance == null) {
                    L.i("操作", "拦截开始测试：无障碍服务未连接")
                    Toast.makeText(context, "请先开启无障碍服务", Toast.LENGTH_SHORT).show()
                } else {
                    ensureNotificationPermission()
                    L.i("操作", "请求屏幕共享授权；${L.configSummary()}")
                    startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(), 1)
                }
            } }
        box.addView(startStopBtn)
        recordToggleBtn = Button(this).apply {
            text = "开始录制"
            visibility = View.GONE
            setOnClickListener { CaptureService.sendAction(this@MainActivity, CaptureService.ACTION_TOGGLE_RECORD, "主页") }
        }
        box.addView(recordToggleBtn)
        setContentView(ScrollView(this).apply { addView(box) })
        refreshControlUi()
        refreshBackgroundWarning()
    }
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        if (req == 1 && res == RESULT_OK && data != null) {
            val launchId = SystemClock.elapsedRealtimeNanos().let { if (it > 0L) it else 1L }
            val launchAtMs = SystemClock.elapsedRealtime()
            try {
                startForegroundService(
                    Intent(this, CaptureService::class.java)
                        .putExtra("code", res)
                        .putExtra("data", data)
                        .putExtra("launchId", launchId)
                        .putExtra("launchAtMs", launchAtMs)
                        .putExtra("originPid", Process.myPid())
                )
            } catch (e: Exception) {
                L.e("采集", "启动屏幕采集服务失败 ${e.javaClass.simpleName}: ${e.message}", e)
                Toast.makeText(this, "无法启动屏幕采集服务，请确认系统允许轻译后台运行后，重新点击开始测试", Toast.LENGTH_LONG).show()
            }
        } else L.i("采集", "屏幕共享未授权 req=$req res=$res data=${data != null}")
    }
}
