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
            setOnCheckedChangeListener { _, id -> sp.edit().putString("engine", ids[id - 100].first).apply() }
        })
        val k = field("key", "", "智谱 API Key")
        k.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        val url = field("url", "https://open.bigmodel.cn/api/paas/v4/chat/completions", "接口地址")
        val model = field("model", "glm-4-flash", "模型名")
        val agree = CheckBox(this).apply { text = "同意把屏幕上识别出的文字发送给上述翻译服务"; isChecked = sp.getBoolean("agree", false); box.addView(this) }
        box.addView(CheckBox(this).apply { text = "日志包含原文和译文（排查翻译质量用）"; isChecked = sp.getBoolean("logText", false)
            setOnCheckedChangeListener { _, on -> sp.edit().putBoolean("logText", on).apply() } })
        box.addView(Button(this).apply { text = "导出日志到下载目录"
            setOnClickListener { Toast.makeText(context, runCatching { "已导出 " + L.export() }.getOrElse { "导出失败：${it.message}" }, Toast.LENGTH_LONG).show() } })
        box.addView(Button(this).apply { text = "保存设置"
            setOnClickListener {
                sp.edit().putString("key", k.text.toString().trim()).putString("url", url.text.toString().trim())
                    .putString("model", model.text.toString().trim()).putBoolean("agree", agree.isChecked).apply()
                val bad = sp.getString("engine", "edge") == "ai" && url.text.contains("bigmodel") && !k.text.contains(".")
                Toast.makeText(context, if (bad) "已保存，但智谱 Key 应含一个点，可能没复制全" else "已保存", Toast.LENGTH_LONG).show()
            } })
        box.addView(Button(this).apply { text = "测试连接（用已保存的设置）"
            setOnClickListener {
                if (!sp.getBoolean("agree", false) && sp.getString("engine", "edge") != "mlkit") Toast.makeText(context, "请先勾选同意并保存", Toast.LENGTH_SHORT).show()
                else Thread { val r = Translator(context) {}.test(); L.i("测试", r)
                    runOnUiThread { android.app.AlertDialog.Builder(this@MainActivity).setMessage(r).setPositiveButton("好", null).show() } }.start()
            } })
        val label = TextView(this)
        fun show(v: Int) { label.text = "译文字号 $v%" }
        show(sp.getInt("scale", 100)); box.addView(label)
        box.addView(SeekBar(this).apply { min = 80; max = 130; progress = sp.getInt("scale", 100)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, v: Int, user: Boolean) { show(v); sp.edit().putInt("scale", v).apply() }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            }) })
        box.addView(Button(this).apply { text = "无障碍设置"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } })
        box.addView(Button(this).apply { text = "开始测试"
            setOnClickListener {
                if (!sp.getBoolean("agree", false) && sp.getString("engine", "edge") != "mlkit") Toast.makeText(context, "请先勾选同意并保存", Toast.LENGTH_SHORT).show()
                else if (OverlayService.instance == null) Toast.makeText(context, "请先开启无障碍服务", Toast.LENGTH_SHORT).show()
                else startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForUserChoice()), 1)
            } })
        setContentView(ScrollView(this).apply { addView(box) })
    }
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        if (res == RESULT_OK && data != null)
            startForegroundService(Intent(this, CaptureService::class.java).putExtra("code", res).putExtra("data", data))
    }
}
