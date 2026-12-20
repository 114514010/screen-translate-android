package com.toolbox.screentranslate

import android.content.Context
import org.json.JSONObject

/**
 * 本地审计日志：只记元数据（时间/事件/主机/字节数/耗时/错误码），
 * 绝不记录被翻译的原文或译文。格式见 screen-translate-spec/schema/audit.schema.json。
 * 单文件上限 256KB，超了滚成 audit.1.jsonl（只留一份）。
 */
object Audit {
    private const val MAX_BYTES = 256 * 1024
    private val lock = Any()

    fun log(
        ctx: Context,
        ev: String,
        peer: String? = null,
        up: Int = 0,
        down: Int = 0,
        ms: Long = 0,
        ok: Boolean = true,
        note: String? = null,
    ) = synchronized(lock) {
        runCatching {
            val o = JSONObject()
                .put("ts", System.currentTimeMillis())
                .put("end", "android")
                .put("ev", ev)
                .put("plugin", "translate")
                .put("ok", ok)
            peer?.take(64)?.let { o.put("peer", it) }
            if (up > 0) o.put("up", up)
            if (down > 0) o.put("down", down)
            if (ms > 0) o.put("ms", ms)
            note?.take(120)?.let { o.put("note", it) }

            val f = java.io.File(ctx.filesDir, "audit.jsonl")
            if (f.length() > MAX_BYTES) {
                val bak = java.io.File(ctx.filesDir, "audit.1.jsonl")
                bak.delete()
                f.renameTo(bak)
            }
            f.appendText(o.toString() + "\n")
        }
    }
}
