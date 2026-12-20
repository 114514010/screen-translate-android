package com.toolbox.screentranslate

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 跑 screen-translate-spec 里的同一份术语向量（vectors/glossary.vec.tsv），
 * 保证 Android 端与 Windows 端对同一句话的命中结果一致。
 *
 * 找 spec 的顺序：SPEC_DIR 环境变量 → 从工程目录往上 4 层找 spec/ 或 screen-translate-spec/。
 * 只有在真的找不到时才跳过；CI 里会把 spec 检出到仓库根目录的 ./spec。
 */
class GlossaryVectorTest {

    private fun specDir(): File? {
        val roots = ArrayList<File>()
        System.getenv("SPEC_DIR")?.takeIf { it.isNotBlank() }?.let { roots.add(File(it)) }
        var base: File? = File("").absoluteFile
        for (i in 0 until 4) {
            val cur = base ?: break
            roots.add(File(cur, "spec"))
            roots.add(File(cur, "screen-translate-spec"))
            base = cur.parentFile
        }
        return roots.firstOrNull { File(it, "vectors/glossary.vec.tsv").isFile }
    }

    @Test
    fun vectorsAgree() {
        val spec = specDir()
        assumeTrue("未找到 screen-translate-spec，跳过向量比对", spec != null)
        val terms = Glossary.parse(File("src/main/assets/terms.txt").readText())
        val lines = File(spec!!, "vectors/glossary.vec.tsv").readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
        assertTrue("向量文件是空的", lines.isNotEmpty())

        val failures = ArrayList<String>()
        for (line in lines) {
            val cols = line.split('\t')
            if (cols.size < 2) continue
            val id = cols[0]
            val src = cols[1]
            val hits = cols.getOrElse(2) { "" }
            val forbids = cols.getOrElse(3) { "" }

            val matched = Glossary.matchIn(src, terms)
            val byEn = matched.associateBy { it.en.lowercase() }

            for (pair in hits.split(';').map { it.trim() }.filter { it.isNotEmpty() }) {
                val (en, zh) = pair.split('=', limit = 2)
                val got = byEn[en.trim().lowercase()]
                if (got == null) failures.add("$id: 应命中「${en.trim()}」但没命中")
                else if (got.zh != zh.trim()) failures.add("$id: 「${en.trim()}」译法 ${got.zh} ≠ 期望 ${zh.trim()}")
            }
            for (bad in forbids.split(';').map { it.trim() }.filter { it.isNotEmpty() }) {
                if (byEn.containsKey(bad.lowercase())) failures.add("$id: 不该命中「$bad」却命中了")
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }
}
