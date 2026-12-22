package com.toolbox.screentranslate

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * 纯本地英→中翻译引擎：opus-mt-en-zh（Marian）int8 ONNX + Unigram 分词。
 *
 * 为什么不用 ML Kit 翻译：它的翻译模型不随包，运行时从 firebaseml.googleapis.com
 * 下载；没有海外网络就永远拿不到模型，表现为「翻不动 / 翻出来还是原文」。
 * 这个引擎的权重在 assets 里，第一次启动拷到 filesDir，之后全程离线。
 *
 * 不依赖 sentencepiece：分词用 tokenizer.json 导出的 vocab.tsv + Viterbi，
 * 与 sentencepiece 的结果逐词一致（仅极少数并列切分点不同）。
 */
class MtEngine private constructor(
    private val env: OrtEnvironment,
    private val enc: OrtSession,
    private val dec: OrtSession,
    private val id2p: Array<String>,
    private val p2id: HashMap<String, Int>,
    private val p2s: HashMap<String, Float>,
    private val unkId: Int,
    private val unkScore: Float,
) {
    companion object {
        private const val TAG = "MtEngine"
        private const val EOS = 0L
        private const val PAD = 65000L
        private const val UNK = 1L
        private const val MAX_PIECE = 16
        private const val SRC_LIMIT = 96

        @Volatile private var inst: MtEngine? = null
        @Volatile private var tried = false

        /** 载入失败（缺 assets / 机型不支持）返回 null，调用方回落 ML Kit */
        fun get(ctx: Context): MtEngine? {
            inst?.let { return it }
            if (tried) return inst
            synchronized(this) {
                if (tried) return inst
                tried = true
                inst = runCatching { load(ctx.applicationContext) }
                    .onFailure { Log.w(TAG, "offline engine unavailable: ${it.message}") }
                    .getOrNull()
                return inst
            }
        }

        fun available(ctx: Context): Boolean = get(ctx) != null

        /** 只查 assets 在不在，不触发加载（给状态栏用，避免主线程卡顿） */
        fun present(ctx: Context): Boolean =
            runCatching { ctx.assets.openFd("mt/encoder_model_quantized.onnx").close() }.isSuccess

        private fun load(ctx: Context): MtEngine {
            val dir = File(ctx.filesDir, "mt").apply { mkdirs() }
            val encF = File(dir, "encoder.onnx")
            val decF = File(dir, "decoder.onnx")
            copyAsset(ctx, "mt/encoder_model_quantized.onnx", encF)
            copyAsset(ctx, "mt/decoder_model_quantized.onnx", decF)

            val id2p = ArrayList<String>(65001)
            val p2id = HashMap<String, Int>(70000)
            val p2s = HashMap<String, Float>(70000)
            var minScore = 0f
            ctx.assets.open("mt/vocab.tsv").bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { line ->
                    val tab = line.indexOf('\t')
                    if (tab <= 0) return@forEach
                    val piece = line.substring(0, tab)
                    val score = line.substring(tab + 1).toFloatOrNull() ?: 0f
                    val id = id2p.size
                    id2p.add(piece)
                    p2id[piece] = id
                    p2s[piece] = score
                    if (score < minScore) minScore = score
                }
            }
            require(id2p.size > 1000) { "vocab.tsv 没读到（${id2p.size} 条）" }

            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            val env = OrtEnvironment.getEnvironment()
            return MtEngine(
                env,
                env.createSession(encF.absolutePath, opts),
                env.createSession(decF.absolutePath, opts),
                id2p.toTypedArray(), p2id, p2s,
                UNK.toInt(), minScore - 10f,
            )
        }

        private fun copyAsset(ctx: Context, asset: String, dst: File) {
            // 模型走 noCompress，可以用 openFd 直接拿长度，避免每次启动都读一遍
            val want = runCatching { ctx.assets.openFd(asset).use { it.length } }.getOrDefault(-1L)
            if (want > 0 && dst.exists() && dst.length() == want) return
            ctx.assets.open(asset).use { input ->
                dst.outputStream().use { out -> input.copyTo(out, 256 * 1024) }
            }
        }
    }

    /** 英→中；失败返回空串，由调用方回落 */
    fun translate(text: String, maxNew: Int = 40): String {
        val ids = encode(text)
        if (ids.size <= 1) return ""
        val n = ids.size
        val maskArr = LongArray(n) { 1L }
        val srcShape = longArrayOf(1, n.toLong())

        var hidden: FloatBuffer? = null
        var hiddenSize = 0
        try {
            OnnxTensor.createTensor(env, LongBuffer.wrap(ids), srcShape).use { idsT ->
                OnnxTensor.createTensor(env, LongBuffer.wrap(maskArr), srcShape).use { maskT ->
                    enc.run(mapOf("input_ids" to idsT, "attention_mask" to maskT)).use { out ->
                        val h = out.get(0) as OnnxTensor
                        hiddenSize = h.info.shape[2].toInt()
                        val buf = FloatBuffer.allocate(n * hiddenSize)
                        val fb = h.floatBuffer.duplicate()
                        fb.rewind()
                        buf.put(fb)
                        buf.rewind()
                        hidden = buf
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "encode failed: ${t.message}")
            return ""
        }

        val hBuf = hidden ?: return ""
        val outIds = ArrayList<Long>(maxNew + 1).apply { add(PAD) }
        try {
            OnnxTensor.createTensor(env, hBuf, longArrayOf(1, n.toLong(), hiddenSize.toLong())).use { hT ->
                OnnxTensor.createTensor(env, LongBuffer.wrap(maskArr), srcShape).use { maskT ->
                    var step = 0
                    while (step < maxNew) {
                        step++
                        val cur = LongArray(outIds.size) { outIds[it] }
                        var next = EOS
                        OnnxTensor.createTensor(
                            env, LongBuffer.wrap(cur), longArrayOf(1, cur.size.toLong())
                        ).use { curT ->
                            dec.run(
                                mapOf(
                                    "input_ids" to curT,
                                    "encoder_hidden_states" to hT,
                                    "encoder_attention_mask" to maskT,
                                )
                            ).use { res ->
                                val logits = (res.get(0) as OnnxTensor).floatBuffer
                                val vocab = logits.remaining() / cur.size
                                val off = (cur.size - 1) * vocab
                                var best = -Float.MAX_VALUE
                                var bestId = EOS.toInt()
                                for (i in 0 until vocab) {
                                    val v = logits.get(off + i)
                                    if (v > best) { best = v; bestId = i }
                                }
                                next = bestId.toLong()
                            }
                        }
                        if (next == EOS) break
                        outIds.add(next)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "decode failed: ${t.message}")
            return ""
        }
        return detok(outIds)
    }

    // ---- 分词（Unigram Viterbi）----

    fun encode(text: String): LongArray {
        val sb = StringBuilder(text.length + 8)
        for (w in text.trim().split(Regex("\\s+"))) if (w.isNotEmpty()) sb.append('▁').append(w)
        val s = sb.toString()
        val n = s.length
        if (n == 0) return longArrayOf(EOS)
        val best = FloatArray(n + 1) { Float.NEGATIVE_INFINITY }
        val back = IntArray(n + 1)
        best[0] = 0f
        for (i in 1..n) {
            val upto = minOf(MAX_PIECE, i)
            for (len in 1..upto) {
                val piece = s.substring(i - len, i)
                val sc = p2s[piece]
                val cand: Float
                if (sc == null) {
                    if (len != 1) continue
                    cand = best[i - 1] + unkScore
                } else {
                    cand = best[i - len] + sc
                }
                if (cand > best[i]) { best[i] = cand; back[i] = len }
            }
        }
        val ids = ArrayList<Long>(n)
        var i = n
        while (i > 0) {
            val len = if (back[i] == 0) 1 else back[i]
            ids.add((p2id[s.substring(i - len, i)] ?: unkId).toLong())
            i -= len
        }
        ids.reverse()
        if (ids.size > SRC_LIMIT) {
            val cut = ArrayList<Long>(SRC_LIMIT + 1)
            for (k in 0 until SRC_LIMIT) cut.add(ids[k])
            cut.add(EOS)
            return cut.toLongArray()
        }
        ids.add(EOS)
        return ids.toLongArray()
    }

    fun detok(ids: List<Long>): String {
        val sb = StringBuilder()
        for (id in ids) {
            if (id == EOS || id == PAD || id == UNK) continue
            sb.append(id2p.getOrNull(id.toInt()) ?: continue)
        }
        return sb.toString().replace('▁', ' ').trim()
    }
}
