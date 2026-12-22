package app.qingyi

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.provider.Settings
import android.widget.*

class MainActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 200, 48, 48) }
        box.addView(TextView(this).apply { text = "1. 开启无障碍服务\n2. 开始测试，选择“单个应用”（不要选整个屏幕）" })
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
        box.addView(CheckBox(this).apply { text = "日志包含原文和译文（排查翻译质量用）"; isChecked = sp.getBoolean("logText", false)
            setOnCheckedChangeListener { _, on -> sp.edit().putBoolean("logText", on).apply(); L.i("设置", "日志包含原文=$on") } })
        box.addView(Button(this).apply { text = "导出日志到下载目录"
            setOnClickListener {
                val btn = this
                btn.isEnabled = false
                // 导出含 logcat 抓取与刷盘等待，放到后台线程，避免卡住界面
                Thread {
                    val msg = runCatching { "已导出 " + L.export() }.getOrElse { L.e("导出失败", it); "导出失败：${it.message}" }
                    runOnUiThread {
                        btn.isEnabled = true
                        if (!isFinishing && !isDestroyed) Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }.start()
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
        box.addView(Button(this).apply { text = "开始测试"
            setOnClickListener {
                if (!sp.getBoolean("agree", false) && sp.getString("engine", "edge") != "mlkit") {
                    L.i("操作", "拦截开始测试：未勾选同意（引擎=${sp.getString("engine", "edge")}）")
                    Toast.makeText(context, "请先勾选同意并保存", Toast.LENGTH_SHORT).show()
                } else if (OverlayService.instance == null) {
                    L.i("操作", "拦截开始测试：无障碍服务未连接")
                    Toast.makeText(context, "请先开启无障碍服务", Toast.LENGTH_SHORT).show()
                } else {
                    L.i("操作", "请求屏幕共享授权；${L.configSummary()}")
                    startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(), 1)
                }
            } })
        setContentView(ScrollView(this).apply { addView(box) })
    }
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        if (res == RESULT_OK && data != null)
            startForegroundService(Intent(this, CaptureService::class.java).putExtra("code", res).putExtra("data", data))
        else L.i("采集", "屏幕共享未授权 req=$req res=$res data=${data != null}")
    }
}
