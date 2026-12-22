package com.toolbox.screentranslate

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.io.File

class MainActivity : Activity() {

    private lateinit var status: TextView
    private val reqProjection = 1001
    private val pipeline by lazy { TextPipeline(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Glossary.load(this)
        Bridge.start(this)
        // DEBUG 自检：am start --es stTestPng /sdcard/x.png 直接把一张图喂进管线，不依赖投屏
        intent?.getStringExtra("stTestPng")?.let { path ->
            Thread {
                val bmp = android.graphics.BitmapFactory.decodeFile(path)
                if (bmp == null) {
                    android.util.Log.e("stlx", "selfcheck decode fail $path")
                    return@Thread
                }
                val pl = TextPipeline(this)
                pl.prepare { ok, msg ->
                    android.util.Log.i("stlx", "selfcheck prepare ok=$ok $msg")
                    pl.process(bmp, 1f) { blocks, err ->
                        android.util.Log.i("stlx", "selfcheck blocks=${blocks.size} err=$err")
                        blocks.take(6).forEach { b ->
                            android.util.Log.i("stlx", "selfcheck ${b.source.take(50)} => ${b.translated.take(50)}")
                        }
                    }
                }
            }.start()
        }
        // 启动前先问一次 GitHub 有没有新版（失败静默，不影响主流程）
        UpdateChecker.checkOnStart(this, BuildConfig.VERSION_NAME)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(28))
        }

        root.addView(title("识屏翻译"))
        root.addView(sub("英 → 中，实时识屏 + 原位覆盖。全部在本机完成。"))

        status = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#334155"))
            setBackgroundColor(Color.parseColor("#F1F5F9"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        root.addView(status, matchWrap(dp(10)))

        root.addView(section("第一步：权限"))
        root.addView(button("授予「悬浮窗」权限") { requestOverlay() })
        root.addView(button("允许通知（Android 13+）") { requestNotifications() })

        root.addView(section("第二步：开始"))
        root.addView(button("开始识屏翻译", primary = true) { startCapture() })
        root.addView(button("停止") { stopCapture() })
        root.addView(sub("开始时会弹出一次系统投屏确认；Android 14 及以上每次都要确认，这是系统行为。"))

        root.addView(section("术语表"))
        root.addView(button("编辑术语表（${Glossary.count()} 条）") { editGlossary() })
        root.addView(sub("写法：原文 => 译法 | 常见错译 @@ 语境正则。与浏览器插件共用同一份格式。"))

        root.addView(section("版本"))
        root.addView(button("检查更新（当前 ${BuildConfig.VERSION_NAME}）") {
            UpdateChecker.checkOnStart(this, BuildConfig.VERSION_NAME)
            toast("正在检查更新…")
        })

        root.addView(section("翻译来源"))
        root.addView(button("本机 ML Kit 离线 / 自建服务") { editServer() })
        root.addView(button("试翻一句（验证模型）") { testTranslate() })

        root.addView(section("使用"))
        root.addView(sub("· 悬浮球：点=暂停/继续，长按=菜单\n· 长按菜单里可把当前这段加入术语表\n· 译文直接盖在原文位置；识别框过小会跳过"))

        setContentView(ScrollView(this).apply { addView(root) })
    }

    override fun onResume() {
        super.onResume()
        Foreground.visible = true
        refreshStatus()
    }

    override fun onPause() {
        Foreground.visible = false
        super.onPause()
    }

    private fun refreshStatus() {
        val overlay = if (Settings.canDrawOverlays(this)) "已授权" else "未授权"
        val run = if (CaptureService.running) "运行中" else "未运行"
        val src = when {
            ServerConfig.enabled(pipeline.prefs) -> "服务器 ${ServerConfig.url(pipeline.prefs)}"
            MtEngine.present(this) -> "本机离线 opus-mt int8"
            else -> "本机 ML Kit（需联网下载模型）"
        }
        status.text = "悬浮窗：$overlay　｜　识屏：$run\n翻译：$src　｜　术语：${Glossary.count()} 条"
    }

    private fun requestOverlay() {
        if (Settings.canDrawOverlays(this)) {
            toast("悬浮窗权限已授权")
            return
        }
        startActivity(
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName"),
            )
        )
    }

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 2)
        } else {
            toast("这个系统版本不需要单独授权")
        }
    }

    private fun startCapture() {
        if (!Settings.canDrawOverlays(this)) {
            toast("先授予悬浮窗权限，否则译文画不出来")
            requestOverlay()
            return
        }
        val mgr = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(mgr.createScreenCaptureIntent(), reqProjection)
    }

    private fun stopCapture() {
        startService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
        toast("已停止")
        status.postDelayed({ refreshStatus() }, 400)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != reqProjection) return
        if (resultCode != RESULT_OK || data == null) {
            toast("已取消投屏授权")
            return
        }
        val intent = Intent(this, CaptureService::class.java)
            .setAction(CaptureService.ACTION_START)
            .putExtra(CaptureService.EXTRA_CODE, resultCode)
            .putExtra(CaptureService.EXTRA_DATA, data)
        ContextCompat.startForegroundService(this, intent)
        toast("正在启动，切到要翻译的界面看看")
        status.postDelayed({ refreshStatus() }, 1200)
    }

    private fun editGlossary() {
        val file = Glossary.userFile(this)
        val edit = EditText(this).apply {
            setText(if (file.exists()) file.readText() else "")
            hint = "differential privacy => 差分隐私 | 差异隐私"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            gravity = Gravity.TOP
            minLines = 6
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("自定义术语（空着就只用内置 137 条）")
            .setView(edit)
            .setPositiveButton("保存") { _, _ ->
                file.writeText(edit.text.toString())
                Glossary.load(this)
                toast("已保存，共 ${Glossary.count()} 条")
            }
            .setNegativeButton("取消", null)
            .create()
        dlg.show()
    }

    private fun editServer() {
        val p = pipeline.prefs
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
        }
        val check = CheckBox(this).apply {
            text = "使用自建服务（离线模型下载失败时兜底）"
            isChecked = p.getBoolean("server_enabled", false)
        }
        val url = EditText(this).apply {
            hint = "http://192.168.1.10:5000"
            setText(ServerConfig.url(pipeline.prefs))
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val token = EditText(this).apply {
            hint = "X-Auth-Token（服务端设了就要填）"
            setText(ServerConfig.token(pipeline.prefs))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(check)
        box.addView(url)
        box.addView(token)
        box.addView(TextView(this).apply {
            text = "填 LibreTranslate 兼容地址；留空则只用本机 ML Kit。\n" +
                "安全策略：https 随便用；http 只放行 localhost / 10. / 172.16-31. / 192.168.（明文出公网一律拒绝）。\n" +
                "服务不可用时会静默回落本机离线模型，不打断识屏。"
            textSize = 12f
            setTextColor(Color.parseColor("#64748B"))
        })
        AlertDialog.Builder(this)
            .setTitle("翻译来源")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val u = url.text.toString().trim()
                if (check.isChecked) {
                    val err = ServerConfig.checkUrl(u)
                    if (err != null) {
                        toast(err)
                        return@setPositiveButton
                    }
                    if (token.text.isBlank() && !ServerConfig.isPrivateHost(
                            runCatching { java.net.URL(u).host ?: "" }.getOrDefault("")
                        )
                    ) {
                        toast("公网服务必须填 token")
                        return@setPositiveButton
                    }
                }
                p.edit()
                    .putBoolean("server_enabled", check.isChecked)
                    .putString("server_url", u)
                    .putString("server_token", token.text.toString().trim())
                    .apply()
                refreshStatus()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun testTranslate() {
        val sample = "The system is idempotent: retrying a failed request produces the same observable state."
        toast("正在翻译…")
        pipeline.prepare { ok, msg ->
            if (!ok) {
                runOnUiThread { toast(msg) }
                return@prepare
            }
            pipeline.translateText(sample) { out, hit, total ->
                runOnUiThread {
                    AlertDialog.Builder(this)
                        .setTitle("试译结果（术语 $hit/$total）")
                        .setMessage("原文：\n$sample\n\n译文：\n$out")
                        .setPositiveButton("好", null)
                        .show()
                }
            }
        }
    }

    /* ---------- 小工具 ---------- */

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun matchWrap(top: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(0, top, 0, 0) }

    private fun title(t: String) = TextView(this).apply {
        text = t
        textSize = 24f
        setTextColor(Color.parseColor("#0F172A"))
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun sub(t: String) = TextView(this).apply {
        text = t
        textSize = 12.5f
        setTextColor(Color.parseColor("#64748B"))
        setPadding(0, dp(6), 0, dp(6))
    }

    private fun section(t: String) = TextView(this).apply {
        text = t
        textSize = 13f
        setTextColor(Color.parseColor("#405B97"))
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, dp(18), 0, dp(6))
    }

    private fun button(label: String, primary: Boolean = false, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 15f
        setTextColor(if (primary) Color.WHITE else Color.parseColor("#1E293B"))
        setBackgroundColor(if (primary) Color.parseColor("#3B5BDB") else Color.parseColor("#E9EEF7"))
        layoutParams = matchWrap(dp(8))
        setOnClickListener { onClick() }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
