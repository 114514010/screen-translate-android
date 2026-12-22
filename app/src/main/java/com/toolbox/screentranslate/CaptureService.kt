package com.toolbox.screentranslate

import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

class CaptureService : Service() {

    companion object {
        const val ACTION_START = "com.toolbox.screentranslate.START"
        const val ACTION_STOP = "com.toolbox.screentranslate.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL = "st_capture"
        private const val NOTIF_ID = 42

        @Volatile
        var running = false
            private set
    }

    private lateinit var pipeline: TextPipeline
    private lateinit var overlay: Overlay
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var thread: HandlerThread? = null
    private var bg: Handler? = null

    @Volatile private var busy = false
    @Volatile private var lastAt = 0L
    private val intervalMs = 320L
    @Volatile private var lastBlocks: List<OcrBlock> = emptyList()
    private var screenW = 1080
    private var screenH = 2400

    override fun onCreate() {
        super.onCreate()
        pipeline = TextPipeline(this)
        overlay = Overlay(this)
        Glossary.load(this)

        thread = HandlerThread("st-capture").also { it.start() }
        bg = Handler(thread!!.looper)

        overlay.onTap = {
            val paused = !overlay.paused
            overlay.pause(paused)
            toast(if (paused) "已暂停：点悬浮球继续" else "继续翻译")
        }
        overlay.onLongPress = { showMenu() }

        // 载入离线模型（拷 110MB + 建两个 ONNX 会话）要好几秒，绝不能占主线程：
        // 一旦超过 5s 就会 ANR，startForeground 也可能来不及调用而被系统判死。
        bg?.post {
            pipeline.prepare { ok, msg ->
                android.os.Handler(mainLooper).post {
                    toast(msg)
                    if (!ok) overlay.pause(true)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEverything()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
                @Suppress("DEPRECATION")
                val data = intent?.getParcelableExtra<Intent>(EXTRA_DATA)
                try {
                    startForegroundCompat()
                } catch (t: Throwable) {
                    toast("无法启动前台服务：${t.message}")
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (data != null) startProjection(code, data)
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "识屏翻译", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notif: Notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("识屏翻译运行中")
            .setContentText("点悬浮球暂停，长按弹出菜单")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun startProjection(code: Int, data: Intent) {
        if (projection != null) return
        if (!Settings.canDrawOverlays(this)) {
            toast("没有悬浮窗权限，译文画不出来")
            stopSelf()
            return
        }
        val mgr = getSystemService(MediaProjectionManager::class.java)
        val mp = runCatching { mgr.getMediaProjection(code, data) }.getOrNull()
        if (mp == null) {
            toast("投屏授权失败，请重新开始")
            stopSelf()
            return
        }
        projection = mp

        // Android 14 起必须在 createVirtualDisplay 之前注册回调
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopEverything()
                stopSelf()
            }
        }, bg)

        val dm = resources.displayMetrics
        screenW = dm.widthPixels
        screenH = dm.heightPixels
        val dpi = dm.densityDpi

        val ir = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2)
        reader = ir
        virtualDisplay = mp.createVirtualDisplay(
            "st-capture", screenW, screenH, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            ir.surface, null, bg,
        )

        ir.setOnImageAvailableListener({ r ->
            val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            val now = SystemClock.elapsedRealtime()
            if (busy || overlay.paused || Foreground.visible || now - lastAt < intervalMs) {
                image.close()
                // 这一回调跑在 st-capture 线程，动 View 必须回主线程
                if (Foreground.visible) android.os.Handler(mainLooper).post { overlay.clear() }
                return@setOnImageAvailableListener
            }
            busy = true
            lastAt = now
            handleFrame(image, now)
        }, bg)

        overlay.show()
        overlay.pause(false)
        running = true
        toast("已开始：英→中 实时识屏")
    }

    private fun handleFrame(image: Image, at: Long) {
        val bmp = try {
            imageToBitmap(image)
        } catch (e: Exception) {
            busy = false
            image.close()
            return
        }
        image.close()

        val scale = if (bmp.width > 900) 900f / bmp.width else 1f
        val small = if (scale < 1f) {
            Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true)
        } else bmp

        pipeline.process(small, scale) { blocks, err ->
            android.os.Handler(mainLooper).post {
                if (err == null && blocks.isNotEmpty()) {
                    lastBlocks = blocks
                    overlay.update(blocks)
                }
                busy = false
            }
        }
    }

    private fun imageToBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val raw = Bitmap.createBitmap(
            image.width + rowPadding / pixelStride,
            image.height,
            Bitmap.Config.ARGB_8888,
        )
        raw.copyPixelsFromBuffer(buffer)
        return if (rowPadding == 0) raw else Bitmap.createBitmap(raw, 0, 0, image.width, image.height)
    }

    private fun showMenu() {
        val items = arrayOf("暂停 / 继续", "立即重翻一屏", "把这段加入术语表", "清空译文")
        val dlg = AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert)
            .setTitle("识屏翻译")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        overlay.pause(!overlay.paused)
                        toast(if (overlay.paused) "已暂停" else "继续翻译")
                    }
                    1 -> {
                        overlay.pause(false)
                        lastAt = 0L
                        busy = false
                        toast("下一帧会重翻")
                    }
                    2 -> addTermDialog()
                    3 -> overlay.clear()
                }
            }
            .create()
        dlg.window?.setType(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else WindowManager.LayoutParams.TYPE_PHONE
        )
        dlg.show()
    }

    private fun addTermDialog() {
        val block = lastBlocks.maxByOrNull { it.rect.width() * it.rect.height() }
        val prefillSource = block?.source?.take(60) ?: ""
        val prefillTarget = block?.translated?.take(60) ?: ""

        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
        }
        val src = EditText(this).apply {
            hint = "原文术语（英文）"
            setText(prefillSource)
            inputType = InputType.TYPE_CLASS_TEXT
            layoutParams = lp
        }
        val dst = EditText(this).apply {
            hint = "标准译法（中文）"
            setText(prefillTarget)
            inputType = InputType.TYPE_CLASS_TEXT
            layoutParams = lp
        }
        box.addView(TextView(this).apply { text = "原文会被替换成这个译法，下次遇到同一术语自动生效" })
        box.addView(src)
        box.addView(dst)

        val dlg = AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert)
            .setTitle("加入术语表")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val en = src.text.toString().trim()
                val zh = dst.text.toString().trim()
                if (en.isEmpty() || zh.isEmpty()) {
                    toast("原文和译法都要填")
                    return@setPositiveButton
                }
                val f = Glossary.userFile(this)
                f.appendText("$en => $zh\n")
                Glossary.load(this)
                toast("已加入术语表（共 ${Glossary.count()} 条）")
            }
            .setNegativeButton("取消", null)
            .create()
        dlg.window?.setType(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else WindowManager.LayoutParams.TYPE_PHONE
        )
        dlg.show()
    }

    private fun stopEverything() {
        running = false
        runCatching { reader?.setOnImageAvailableListener(null, null) }
        runCatching { virtualDisplay?.release() }
        runCatching { reader?.close() }
        runCatching { projection?.stop() }
        virtualDisplay = null
        reader = null
        projection = null
        overlay.hide()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    override fun onDestroy() {
        stopEverything()
        runCatching { pipeline.release() }
        runCatching { thread?.quitSafely() }
        super.onDestroy()
    }

    private fun toast(msg: String) {
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
    }
}

private fun File.appendText(text: String) {
    appendBytes(text.toByteArray(Charsets.UTF_8))
}
