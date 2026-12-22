package com.toolbox.screentranslate

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.LruCache
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class OcrBlock(
    val source: String,
    val rect: Rect,
    var translated: String = "",
    var hit: Int = 0,
    var total: Int = 0,
)

/** 抓帧 → OCR → 术语匹配 → 翻译 → 校正 */
class TextPipeline(private val ctx: Context) {

    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }
    private val translator: Translator by lazy {
        Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.ENGLISH)
                .setTargetLanguage(TranslateLanguage.CHINESE)
                .build()
        )
    }
    /** 随包离线引擎；拿不到就回落 ML Kit */
    private val mt: MtEngine? by lazy { MtEngine.get(ctx) }
    private val mtLock = Any()
    private val mtThread = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "st-mt").apply { isDaemon = true }
    }

    private val cache = object : LruCache<String, Pair<String, IntArray>>(400) {
        override fun sizeOf(key: String, value: Pair<String, IntArray>): Int = value.first.length + 16
    }

    @Volatile
    var modelReady = false
        private set

    val prefs: SharedPreferences = ctx.getSharedPreferences("st", Context.MODE_PRIVATE)

    fun prepare(onDone: (Boolean, String) -> Unit) {
        val offline = mt
        if (offline != null) {
            modelReady = true
            // 真正跑一句，确认 ONNX 会话在真机上能出结果，而不是只把文件拷进去了
            mtThread.execute {
                val t0 = System.currentTimeMillis()
                val probe = runCatching { offline.translate("hello world") }.getOrDefault("")
                val ok = probe.isNotBlank()
                modelReady = ok
                onDone(
                    ok,
                    if (ok) "本机离线引擎就绪（opus-mt int8，${System.currentTimeMillis() - t0}ms）"
                    else "离线引擎自检失败，回落 ML Kit"
                )
            }
            return
        }
        if (ServerConfig.enabled(prefs)) {
            modelReady = true
            onDone(true, "使用服务器引擎：${ServerConfig.url(prefs)}")
            return
        }
        translator.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                modelReady = true
                onDone(true, "ML Kit 离线模型就绪（英→中）")
            }
            .addOnFailureListener { e ->
                modelReady = false
                onDone(false, "模型下载失败：${e.message}（可到设置里填服务器地址）")
            }
    }

    /** bitmap 已按 scale 缩小；rect 会在内部换算回屏幕坐标 */
    fun process(bitmap: Bitmap, scale: Float, onDone: (List<OcrBlock>, String?) -> Unit) {
        recognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnCompleteListener { task ->
                if (!task.isSuccessful) {
                    onDone(emptyList(), task.exception?.message ?: "OCR 失败")
                    return@addOnCompleteListener
                }
                val result = task.result
                if (BuildConfig.DEBUG) {
                    android.util.Log.i(
                        "stlx",
                        "ocr frame ${bitmap.width}x${bitmap.height} blocks=${result.textBlocks.size}"
                    )
                }
                val blocks = ArrayList<OcrBlock>()
                for (b in result.textBlocks) {
                    val box = b.boundingBox ?: continue
                    val src = b.lines.joinToString(" ") { it.text }
                        .replace(Regex("\\s+"), " ").trim()
                    if (src.length < 2 || src.none { it.isLetter() }) continue
                    if (looksChinese(src)) continue
                    val r = Rect(
                        (box.left / scale).toInt(),
                        (box.top / scale).toInt(),
                        (box.right / scale).toInt(),
                        (box.bottom / scale).toInt(),
                    )
                    blocks.add(OcrBlock(src, r))
                }
                // 大块优先，最多 24 块，避免一次翻整个长网页
                if (BuildConfig.DEBUG) {
                    android.util.Log.i("stlx", "ocr kept=${blocks.size} first=${blocks.firstOrNull()?.source?.take(30)}")
                }
                blocks.sortByDescending { it.rect.width().toLong() * it.rect.height() }
                val cap = if (mt != null) 10 else 24
                val picked = if (blocks.size > cap) ArrayList(blocks.subList(0, cap)) else blocks
                translateAll(picked, 0) { onDone(picked, null) }
            }
    }

    private fun translateAll(blocks: List<OcrBlock>, index: Int, done: () -> Unit) {
        if (index >= blocks.size) {
            done()
            return
        }
        val block = blocks[index]
        val cached = cache.get(block.source)
        if (cached != null) {
            block.translated = cached.first
            block.hit = cached.second[0]
            block.total = cached.second[1]
            translateAll(blocks, index + 1, done)
            return
        }
        val matched = Glossary.match(block.source)
        translateOne(block.source) { text ->
            val corrected = Glossary.correct(text, matched)
            block.translated = corrected.text
            block.hit = corrected.hit
            block.total = corrected.total
            // 只有真翻出来才进缓存；失败回落原文不进，下次还会重试
            if (corrected.text.isNotBlank() && corrected.text != block.source) {
                cache.put(block.source, Pair(corrected.text, intArrayOf(corrected.hit, corrected.total)))
            }
            translateAll(blocks, index + 1, done)
        }
    }

    private fun translateOne(text: String, cb: (String) -> Unit) {
        val offline = mt
        if (offline != null && !ServerConfig.enabled(prefs)) {
            mtThread.execute {
                val t0 = System.currentTimeMillis()
                val out = runCatching { offline.translate(text) }.getOrDefault("")
                android.util.Log.i(
                    "stlx",
                    "mt ${System.currentTimeMillis() - t0}ms ${text.take(40)} -> ${out.take(40)}"
                )
                cb(if (out.isBlank()) text else out)
            }
            return
        }
        if (ServerConfig.enabled(prefs)) {
            Thread {
                val t0 = System.currentTimeMillis()
                val host = runCatching { java.net.URL(ServerConfig.url(prefs)).host }.getOrNull()
                runCatching { ServerConfig.translate(prefs, text) }
                    .onSuccess { out ->
                        Audit.log(ctx, "engine_call", host, up = text.length, down = out.length,
                            ms = System.currentTimeMillis() - t0, ok = true,
                            note = if (ServerConfig.token(prefs).isEmpty()) "no-token" else null)
                        cb(out)
                    }
                    .onFailure { e ->
                        Audit.log(ctx, "engine_fail", host, ms = System.currentTimeMillis() - t0,
                            ok = false, note = e.message)
                        // 服务挂了就当没这回事：静默回落本机离线模型，不打断识屏
                        Audit.log(ctx, "engine_downgrade", host, ok = true, note = "fallback-mlkit")
                        translator.translate(text)
                            .addOnSuccessListener { cb(it) }
                            .addOnFailureListener { cb(text) }
                    }
            }.start()
            return
        }
        translator.translate(text)
            .addOnSuccessListener { cb(it) }
            .addOnFailureListener { cb(text) }
    }

    /**
     * 这一屏本来就是中文的块不要翻。
     *
     * 本产品只做英→中：中文界面（含本应用自己的设置页、微信、系统弹窗）混进来的
     * 汉字块若被当成英文送进 en→zh，ML Kit 会吐出一串无意义的中文/假名，画回去
     * 就是屏幕上一团乱码。汉字占字母数 ≥30% 直接判为「已经是目标语言」。
     */
    private fun looksChinese(s: String): Boolean {
        var cjk = 0
        var letters = 0
        for (ch in s) {
            if (ch.isLetter()) letters++
            val c = ch.code
            if (c in 0x4E00..0x9FFF || c in 0x3400..0x4DBF || c in 0xF900..0xFAFF) cjk++
        }
        return letters > 0 && cjk * 10 >= letters * 3
    }

    /** 不依赖屏幕的单句试译（设置页自检用） */
    fun translateText(text: String, cb: (String, Int, Int) -> Unit) {
        val matched = Glossary.match(text)
        translateOne(text) { out ->
            val c = Glossary.correct(out, matched)
            cb(c.text, c.hit, c.total)
        }
    }

    fun release() {
        runCatching { recognizer.close() }
        runCatching { translator.close() }
    }
}

/** 可选：把翻译交给局域网/自建服务（契约见 screen-translate-spec/schema/server-api.md） */
object ServerConfig {
    private const val MAX_TEXT = 2000
    private const val MAX_RESP = 64 * 1024

    fun enabled(p: SharedPreferences): Boolean =
        p.getBoolean("server_enabled", false) && url(p).isNotBlank()

    fun url(p: SharedPreferences): String =
        (p.getString("server_url", "") ?: "").trim().trimEnd('/')

    fun token(p: SharedPreferences): String = (p.getString("server_token", "") ?: "").trim()

    /**
     * 地址策略：https 随便用；http 只允许回环/私网。
     * 返回 null = 可用，否则返回给人看的原因。
     */
    fun checkUrl(raw: String): String? = UrlPolicy.check(raw)

    fun isPrivateHost(h: String): Boolean = UrlPolicy.isPrivateHost(h)

    fun translate(p: SharedPreferences, text: String): String {
        checkUrl(url(p))?.let { throw IllegalStateException(it) }
        val body = JSONObject()
            .put("q", org.json.JSONArray().put(text.take(MAX_TEXT)))
            .put("source", "en")
            .put("target", "zh")
            .put("format", "text")
            .toString()
        val conn = (URL("${url(p)}/translate").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 4000
            readTimeout = 15000
            doOutput = true
            instanceFollowRedirects = false
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            token(p).takeIf { it.isNotEmpty() }?.let { setRequestProperty("X-Auth-Token", it) }
        }
        try {
            OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write(body) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = stream?.bufferedReader()?.use { r ->
                val sb = StringBuilder()
                val buf = CharArray(4096)
                while (sb.length < MAX_RESP) {
                    val n = r.read(buf)
                    if (n <= 0) break
                    sb.append(buf, 0, n)
                }
                sb.toString()
            } ?: ""
            if (code == 401 || code == 403) throw IllegalStateException("鉴权失败：token 不对或没填")
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val o = JSONObject(resp)
            val arr = o.optJSONArray("translatedText")
            return if (arr != null) arr.optString(0, text) else o.optString("translatedText", text)
        } finally {
            conn.disconnect()
        }
    }
}
