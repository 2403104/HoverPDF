package com.hoverpdf.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PageTextTest {
    /** Lays text out on a grid: 0.01 wide and 0.02 high characters, lines 0.03 apart (blank line = paragraph gap). */
    private fun page(marked: String): PageText {
        // '|' = the next character starts a new line although the PDF has no line-break character there.
        val s = marked.replace("|", "")
        val breaks = HashSet<Int>()
        marked.forEachIndexed { i, c -> if (c == '|') breaks += i - breaks.size }
        val box = FloatArray(4 * s.length)
        var x = 0
        var y = 0
        s.forEachIndexed { i, c ->
            if (i in breaks) { y++; x = 0 }
            if (c == '\n') { y++; x = 0; return@forEachIndexed }
            if (c == '\r') return@forEachIndexed
            if (c != ' ' && c != '\u0002') { box[4 * i] = x * .01f; box[4 * i + 1] = y * .03f; box[4 * i + 2] = x * .01f + .009f; box[4 * i + 3] = y * .03f + .02f }
            x++
        }
        return PageText(s.toCharArray(), box)
    }
    private fun PageText.wordAt(s: String) = text(word(String(chars).indexOf(s)))
    private fun PageText.sentence(s: String) = text(sentenceAt(String(chars).indexOf(s)))

    @Test fun words() {
        val p = page("The cat's state-of-the-art well (known) \u201Cidea\u201D, e.g. x-ray 3.5 end-")
        assertEquals("The", p.wordAt("The"))
        assertEquals("cat's", p.wordAt("t's"))
        assertEquals("state-of-the-art", p.wordAt("of-the"))
        assertEquals("known", p.wordAt("now"))
        assertEquals("idea", p.wordAt("dea"))
        assertEquals("end", p.wordAt("end"))
    }

    @Test fun hyphenatedAcrossLines() {
        for (nl in listOf("\r\n", "\n", "|")) for (h in listOf("-", "\u0002")) {
            val p = page("we trans${h}${nl}late the text and${nl}then stop")
            assertEquals("translate", p.wordAt("trans"))
            assertEquals("translate", p.wordAt("late"))
            assertEquals("and", p.wordAt("and"))
            assertEquals("then", p.wordAt("then"))
            assertEquals("we translate the text and then stop", p.sentence("text"))
        }
    }

    @Test fun sidewaysText() {
        val s = "arXiv paper"
        val box = FloatArray(4 * s.length)
        s.forEachIndexed { i, c -> if (c != ' ') { box[4 * i] = .02f; box[4 * i + 1] = .9f - i * .011f; box[4 * i + 2] = .04f; box[4 * i + 3] = .91f - i * .011f } }
        val p = PageText(s.toCharArray(), box)
        assertEquals("arXiv", p.wordAt("Xiv"))
        assertEquals("paper", p.wordAt("per"))
    }

    @Test fun lines() {
        val p = page("first line here\r\nsecond line here\r\nthird")
        assertEquals("second line here", p.text(p.lineAt(String(p.chars).indexOf("cond"))))
        assertEquals(12, p.rects(0..p.size - 1).size)
        assertEquals("third", p.text(p.lineAt(p.size - 1)))
    }

    @Test fun sentences() {
        val p = page("Dr. Smith met J. Doe, e.g. in Fig. 3 of it. He left at 3.5 pm! \"Why?\" Nobody\nknows.\n\n\nNew heading\n\n\nBody text")
        assertEquals("Dr. Smith met J. Doe, e.g. in Fig. 3 of it.", p.sentence("met"))
        assertEquals("He left at 3.5 pm!", p.sentence("left"))
        assertEquals("Nobody knows.", p.sentence("knows"))
        assertEquals("New heading", p.sentence("heading"))
        assertEquals("Body text", p.sentence("text"))
    }

    @Test fun hitTest() {
        val p = page("ab cd\nef gh")
        assertEquals(0, p.nearest(.005f, .01f, .02f, true))
        assertEquals(9, p.nearest(.032f, .04f, .02f, true))
        assertEquals(-1, p.nearest(.5f, .5f, .02f, true))
        assertEquals(4, p.nearest(.3f, .012f, .5f, false))     // right of the line: its last character
    }

    @Test fun emptyPage() {
        val p = PageText(CharArray(0), FloatArray(0))
        assertEquals(-1, p.nearest(0f, 0f, 1f, true))
        assertTrue(p.rects(IntRange.EMPTY).isEmpty())
    }
}
