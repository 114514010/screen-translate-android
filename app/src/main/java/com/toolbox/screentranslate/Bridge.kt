package com.toolbox.screentranslate

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets

/**
 * 网页端联动：本机 127.0.0.1 上开一个极简 HTTP 服务。
 *
 * 术语表只存 App 私有目录 files/terms.txt，网页端每次读/写都打到这里，
 * 因此两边不存在第二份缓存，也没有合并逻辑。只监听回环地址，外部网络进不来。
 *
 *   GET  /ping                -> {"app","ver","terms"}
 *   GET  /terms               -> {"count","terms":[{"en","zh"}]}
 *   POST /term   {"en","zh"}  -> {"ok","count","duplicate"}
 *   POST /translate {"text"}  -> {"text","engine","ms"}
 */
object Bridge {

    private const val PORT = 8971
    private const val MAX_BODY = 64 * 1024
    private const val MAX_TEXT = 2000

    @Volatile
    private var server: ServerSocket? = null

    /** 幂等：多次调用只起一个监听 */
    fun start(ctx: Context) {
        if (server != null) return
        val app = ctx.applicationContext
        Thread({
            val ss = runCatching {
                ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"))
            }.getOrNull() ?: return@Thread
            server = ss
            while (!ss.isClosed) {
                val c = runCatching { ss.accept() }.getOrNull() ?: break
                runCatching { handle(app, c) }.also { runCatching { c.close() } }
            }
        }, "st-bridge").apply { isDaemon = true }.start()
    }

    private fun handle(ctx: Context, c: Socket) {
        val input = BufferedInputStream(c.getInputStream())
        val head = readHead(input) ?: return
        val lines = head.split("\r\n")
        val first = lines.firstOrNull()?.split(" ") ?: return
        if (first.size < 2) return
        val method = first[0]
        val path = first[1].substringBefore('?')
        val len = lines.drop(1)
            .firstOrNull { it.startsWith("Content-Length:", true) }
            ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
        val body = if (len in 1..MAX_BODY) String(readN(input, len), StandardCharsets.UTF_8) else ""

        val (code, payload) = when {
            method == "GET" && path == "/ping" -> 200 to JSONObject()
                .put("app", "screentranslate")
                .put("ver", BuildConfig.VERSION_NAME)
                .put("terms", Glossary.count())

            method == "GET" && path == "/terms" -> 200 to termsJson()

            method == "POST" && path == "/term" -> addTerm(ctx, body)

            method == "POST" && path == "/translate" -> translate(ctx, body)

            else -> 404 to JSONObject().put("error", "no route")
        }
        write(c.getOutputStream(), code, payload.toString())
    }

    private fun termsJson(): JSONObject {
        val arr = JSONArray()
        for (t in Glossary.all()) arr.put(JSONObject().put("en", t.en).put("zh", t.zh))
        return JSONObject().put("count", arr.length()).put("terms", arr)
    }

    private fun addTerm(ctx: Context, body: String): Pair<Int, JSONObject> {
        val o = runCatching { JSONObject(body) }.getOrNull()
            ?: return 400 to JSONObject().put("error", "bad json")
        val en = o.optString("en").trim()
        val zh = o.optString("zh").trim()
        if (en.isEmpty() || zh.isEmpty()) return 400 to JSONObject().put("error", "en/zh required")
        if (en.length > 120) return 400 to JSONObject().put("error", "en too long")

        synchronized(this) {
            val dup = Glossary.all().any { it.en.equals(en, true) }
            if (!dup) {
                // 沿用词表原生写法：原文 => 译法
                runCatching {
                    Glossary.userFile(ctx).appendText("$en => $zh\n")
                    Glossary.load(ctx)
                }.onFailure {
                    return 500 to JSONObject().put("error", it.message ?: "write failed")
                }
            }
            return 200 to JSONObject()
                .put("ok", true)
                .put("count", Glossary.count())
                .put("duplicate", dup)
        }
    }

    private fun translate(ctx: Context, body: String): Pair<Int, JSONObject> {
        val o = runCatching { JSONObject(body) }.getOrNull()
            ?: return 400 to JSONObject().put("error", "bad json")
        val text = o.optString("text").trim()
        if (text.isEmpty()) return 400 to JSONObject().put("error", "text required")
        if (text.length > MAX_TEXT) return 413 to JSONObject().put("error", "text too long")

        val engine = MtEngine.get(ctx)
            ?: return 503 to JSONObject().put("error", "offline engine unavailable")
        val t0 = System.currentTimeMillis()
        // ONNX 会话不保证并发安全，串行喂
        val out = synchronized(this) { runCatching { engine.translate(text) }.getOrDefault("") }
        if (out.isBlank()) return 500 to JSONObject().put("error", "translate failed")
        return 200 to JSONObject()
            .put("text", out)
            .put("engine", "opus-mt-int8")
            .put("ms", System.currentTimeMillis() - t0)
    }

    /** 读到空行为止；请求头很小，够用 */
    private fun readHead(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 8192) {
            val b = input.read()
            if (b < 0) return null
            sb.append(b.toChar())
            if (sb.endsWith("\r\n\r\n")) return sb.substring(0, sb.length - 4)
        }
        return null
    }

    private fun readN(input: BufferedInputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r <= 0) break
            off += r
        }
        return buf
    }

    private fun write(out: OutputStream, code: Int, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val head = "HTTP/1.1 $code ${if (code == 200) "OK" else "ERR"}\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(head.toByteArray(StandardCharsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }
}
