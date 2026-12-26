package com.hoverpdf.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer

/** Runs against the real bundled dictionaries. */
class MeaningsTest {
    private fun dict(n: String) = Dictionary(ByteBuffer.wrap(File("src/main/assets/$n.bin").readBytes()))
    private val m = Meanings(dict("hi"), dict("en"), dict("lemma"), File("src/main/assets/easy.txt").readLines().toHashSet())
    private fun hi(s: String) = m.lookup(s, Mode.HINDI)
    private fun en(s: String) = m.lookup(s, Mode.ENGLISH)

    @Test fun hindiWords() {
        for ((w, h) in listOf("book" to "किताब", "Water" to "पानी", "ephemeral" to "क्षणभंगुर", "children," to "बच्चा", "ran" to "दौड़", "\u201Cdictionary\u201D" to "शब्दकोश", "went" to "जाना")) {
            val r = hi(w)
            assertTrue("$w -> ${r.senses.map { it.text }}", r.senses.any { h in it.text })
            assertNull(w, r.translate)
        }
    }

    @Test fun englishWords() {
        assertTrue(en("ephemeral").senses[0].text.contains("temporary"))
        assertEquals("child", en("children").senses[0].head)
        assertTrue(en("took off").senses.isNotEmpty())
    }

    @Test fun baseForms() {
        for ((w, b) in listOf("running" to "run", "hoping" to "hope", "adding" to "add", "cities" to "city", "mitigated" to "mitigate",
            "opening" to "open", "wolves" to "wolf", "leaves" to "leaf", "digitizes" to "digitize", "boxes" to "box", "studies" to "study", "cat's" to "cat"))
            assertTrue("$w -> ${m.bases(w)}", b in m.bases(w))
        for (w in listOf("process", "analysis", "virus", "number", "forest")) assertTrue("$w -> ${m.bases(w)}", m.bases(w).isEmpty())
    }

    @Test fun longSelections() {
        val s = "The ubiquitous algorithm mitigates ephemeral failures in distributed systems."
        val h = hi(s)
        assertEquals(s, h.translate)
        assertTrue(h.senses.isNotEmpty())
        val e = en(s)
        assertNull(e.translate)
        assertTrue(e.senses.map { it.head }.toString(), e.senses.any { it.head == "ubiquitous" })
        assertTrue(e.senses.none { it.head == "the" })
    }

    @Test fun oddInput() {
        for (s in listOf("", "   ", "...", "123", "3.14", "-", "'", "\u0000", "हिंदी", "a", "\uFB01nd", "x".repeat(5000))) { hi(s); en(s) }
        assertTrue(hi("\uFB01nd").senses.isNotEmpty())           // "find" with an fi ligature
        assertNull(hi("123").translate)
        assertNotNull(hi("Zqxwv").translate)                       // unknown word: let the translator try
    }

    @Test fun speed() {
        val words = listOf("book", "running", "ephemeral", "took off", "zqxwv", "well-known", "mitigated")
        repeat(3000) { hi(words[it % words.size]); en(words[it % words.size]) }
        val t = System.nanoTime()
        repeat(7000) { hi(words[it % words.size]) }
        val us = (System.nanoTime() - t) / 7000 / 1000.0
        println("average lookup: $us microseconds")
        assertTrue("$us us", us < 1000)
    }
}
