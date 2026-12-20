package com.toolbox.screentranslate

import android.content.Context
import java.io.File

/**
 * 术语表：与浏览器插件共用同一份写法。
 *   原文 => 译法 | 常见错译1, 错译2 @@ 语境正则
 */
data class Term(
    val en: String,
    val zh: String,
    val alt: List<String>,
    val guard: Regex?,
    val pattern: Regex,
)

data class CorrectResult(val text: String, val hit: Int, val total: Int)

object Glossary {

    // 防"恶意/失控词表"：限量读、限量解析，不让一条超长行把内存吃穿
    private const val MAX_BYTES = 512 * 1024
    private const val MAX_LINES = 4000
    private const val MAX_LINE = 400
    private const val MAX_TERM = 120

    @Volatile
    private var terms: List<Term> = emptyList()

    @Volatile
    var version: String = "0"
        private set

    fun load(ctx: Context) {
        val sb = StringBuilder()
        runCatching {
            ctx.assets.open("terms.txt").bufferedReader().use { sb.append(it.readBounded()) }
        }
        val user = File(ctx.filesDir, "terms.txt")
        if (user.exists()) {
            sb.append('\n')
            sb.append(runCatching { user.bufferedReader().use { it.readBounded() } }.getOrDefault(""))
        }
        val parsed = parse(sb.toString())
        terms = parsed
        version = "${parsed.size}-${sb.length}"
    }

    private fun java.io.Reader.readBounded(): String {
        val sb = StringBuilder()
        val buf = CharArray(8192)
        while (sb.length < MAX_BYTES) {
            val n = read(buf)
            if (n <= 0) break
            sb.append(buf, 0, n)
        }
        return sb.toString()
    }

    fun all(): List<Term> = terms

    fun count(): Int = terms.size

    fun userFile(ctx: Context): File = File(ctx.filesDir, "terms.txt")

    private val LINE = Regex("^(.+?)\\s*(?:=>|=|→)\\s*([^|@]+?)\\s*(?:\\|([^@]*))?(?:@@\\s*(.*))?$")

    fun parse(text: String): List<Term> {
        val out = ArrayList<Term>()
        val seen = HashMap<String, Int>()
        var n = 0
        for (raw in text.lineSequence()) {
            if (n >= MAX_LINES) break
            if (raw.length > MAX_LINE) continue
            n++
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val m = LINE.find(line) ?: continue
            val en = m.groupValues[1].trim()
            val zh = m.groupValues[2].trim()
            if (en.isEmpty() || zh.isEmpty()) continue
            if (en.length > MAX_TERM || zh.length > MAX_TERM) continue
            val alt = m.groupValues[3].split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val guardText = m.groupValues[4].trim()
            val term = Term(
                en = en,
                zh = zh,
                alt = alt,
                guard = if (guardText.isEmpty()) null else runCatching { Regex(guardText, RegexOption.IGNORE_CASE) }.getOrNull(),
                pattern = buildPattern(en),
            )
            // 同名条目后者覆盖前者
            val key = en.lowercase()
            val idx = seen[key]
            if (idx != null) out[idx] = term else { seen[key] = out.size; out.add(term) }
        }
        return out
    }

    private fun buildPattern(term: String): Regex {
        val escaped = term.trim()
            .replace(Regex("([.*+?^\${}()|\\[\\]\\\\])"), "\\\\$1")
            .replace(Regex("\\s+"), "\\\\s+")
        return runCatching {
            Regex("(?<![A-Za-z0-9])$escaped(?:e?s)?(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
        }.getOrElse { Regex(Regex.escape(term), RegexOption.IGNORE_CASE) }
    }

    /** 这段原文里真正出现的术语 */
    fun match(source: String): List<Term> = matchIn(source, terms)

    internal fun matchIn(source: String, list: List<Term>): List<Term> {
        if (source.isEmpty()) return emptyList()
        return list.filter { t ->
            t.pattern.containsMatchIn(source) && (t.guard == null || t.guard.containsMatchIn(source))
        }
    }

    /** 译后校正 + 命中统计 */
    fun correct(text: String, matched: List<Term>): CorrectResult {
        var out = text
        var hit = 0
        for (t in matched) {
            var replaced = false
            for (bad in t.alt) {
                if (bad.isNotEmpty() && out.contains(bad)) {
                    out = out.replace(bad, t.zh)
                    replaced = true
                }
            }
            if (replaced || out.contains(t.zh)) hit++
        }
        return CorrectResult(out, hit, matched.size)
    }
}
