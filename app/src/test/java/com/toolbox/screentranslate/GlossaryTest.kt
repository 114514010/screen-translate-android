package com.toolbox.screentranslate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlossaryTest {

    private val table = """
        # 注释
        differential privacy => 差分隐私 | 差异隐私, 不同隐私
        transformer => Transformer | 变压器 @@ self-attention|attention|neural
        weak scaling efficiency => 弱扩展效率 | 缩放效率 @@ weak scaling
        accuracy => 准确率 | 精度 @@ ^(?![\s\S]*\bprecision\b)[\s\S]*\baccuracy\b
    """.trimIndent()

    @Test
    fun parsesLines() {
        val terms = Glossary.parse(table)
        assertEquals(4, terms.size)
        assertEquals("差分隐私", terms[0].zh)
        assertEquals(listOf("差异隐私", "不同隐私"), terms[0].alt)
    }

    @Test
    fun matchesAndCorrects() {
        val terms = Glossary.parse(table)
        val src = "Differential privacy bounds any single record's influence."
        val matched = Glossary.matchIn(src, terms)
        assertEquals(1, matched.size)
        val out = Glossary.correct("差异隐私界定了任何单条记录的影响。", matched)
        assertEquals("差分隐私界定了任何单条记录的影响。", out.text)
        assertEquals(1, out.hit)
    }

    @Test
    fun respectsGuard() {
        val terms = Glossary.parse(table)
        // 电力语境里 transformer 不该被当成 Transformer
        val power = Glossary.matchIn("The transformer steps 220kV down to 110kV.", terms)
        assertTrue(power.none { it.en == "transformer" })
        // 神经网络语境要纠正
        val nn = Glossary.matchIn("The transformer's self-attention is quadratic.", terms)
        assertTrue(nn.any { it.en == "transformer" })
    }

    @Test
    fun chineseSubstringIsNotFalseHit() {
        val terms = Glossary.parse("quantum annealing => 量子退火 | 量子退火法")
        val matched = Glossary.matchIn("Quantum annealing may beat simulated annealing.", terms)
        val out = Glossary.correct("量子退火法可能更好。", matched)
        assertEquals("量子退火可能更好。", out.text)
        assertEquals(1, out.hit)
    }

    @Test
    fun accuracyGuardSkipsWhenPrecisionPresent() {
        val terms = Glossary.parse(table)
        val both = Glossary.matchIn("We trade accuracy for precision.", terms)
        assertTrue(both.isEmpty())
        val only = Glossary.matchIn("Comparable accuracy was observed.", terms)
        assertEquals("具有相当的准确率。", Glossary.correct("具有相当的精度。", only).text)
    }
}
