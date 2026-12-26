package com.hoverpdf.reader

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * All characters of one page with their boxes, held in plain arrays so that a tap is resolved to a word
 * without touching the PDF engine.
 *
 * Coordinates are fractions of the page *width* for both axes, origin top-left.
 * [box] holds left, top, right, bottom for each character; characters without ink have an empty box.
 */
class PageText(val chars: CharArray, val box: FloatArray) {
    val size get() = chars.size

    /** Visual line number of every character. */
    val line = IntArray(chars.size)

    init {
        require(box.size == chars.size * 4)
        var n = 0
        var top = 0f
        var bottom = 0f
        var right = 0f
        var open = false
        for (i in chars.indices) {
            if (chars[i] == '\n' || chars[i] == '\r') {
                line[i] = n
                if (open) { n++; open = false }
                continue
            }
            if (hasBox(i)) {
                val t = box[4 * i + 1]
                val b = box[4 * i + 3]
                if (open) {
                    val overlap = min(bottom, b) - max(top, t)
                    val smaller = min(bottom - top, b - t)
                    val jumpedBack = box[4 * i] < right - 3 * (bottom - top)
                    if (overlap < 0.4f * smaller || jumpedBack) { n++; open = false }
                }
                if (open) {
                    top = min(top, t); bottom = max(bottom, b); right = max(right, box[4 * i + 2])
                } else {
                    top = t; bottom = b; right = box[4 * i + 2]; open = true
                }
            }
            line[i] = n
        }
    }

    fun hasBox(i: Int) = box[4 * i + 2] > box[4 * i] && box[4 * i + 3] > box[4 * i + 1]

    /** Character closest to the point, or -1 if nothing lies within [tolerance]. */
    fun nearest(x: Float, y: Float, tolerance: Float, wordsOnly: Boolean): Int {
        var best = -1
        var bestD = tolerance * tolerance
        for (i in chars.indices) {
            val l = box[4 * i]
            val r = box[4 * i + 2]
            if (r <= l) continue
            val dx = if (x < l) l - x else if (x > r) x - r else 0f
            if (dx * dx > bestD) continue
            val t = box[4 * i + 1]
            val b = box[4 * i + 3]
            if (b <= t) continue
            // Vertical distance counts more, so a drag past the end of a line stays on that line.
            val dy = 2f * (if (y < t) t - y else if (y > b) y - b else 0f)
            val d = dx * dx + dy * dy
            if (d < bestD || (d == bestD && best < 0)) {
                if (chars[i].isWhitespace() || (wordsOnly && !isWordChar(chars[i]))) continue
                bestD = d
                best = i
                if (d == 0f) return i
            }
        }
        return best
    }

    /** Word around character [i] as [start, end). Crosses line-break hyphenation. */
    fun word(i: Int): IntRange {
        var s = i
        var e = i
        while (true) { val p = step(s, -1); if (p < 0) break; s = p }
        while (true) { val p = step(e, 1); if (p < 0) break; e = p }
        return s..e
    }

    /** Next character that belongs to the same word in direction [d], or -1. */
    private fun step(i: Int, d: Int): Int {
        var j = i + d
        if (j !in chars.indices) return -1
        if (isWordChar(chars[j])) return if (lineBreakBetween(i, j)) -1 else j
        var joiner = false
        var newline = false
        while (j in chars.indices) {
            val c = chars[j]
            when {
                isWordChar(c) -> {
                    if (!joiner) return -1
                    val after = if (d > 0) c else chars[i]
                    // "trans-\nlate" is one word, "1990-\nThe" is not.
                    if (newline && !after.isLowerCase()) return -1
                    return j
                }
                !joiner && !newline && (c == '\'' || c == '\u2019') -> joiner = true
                !joiner && isHyphen(c) -> joiner = true
                (c == '\r' || c == '\n') && (d < 0 || joiner) -> newline = true
                else -> return -1
            }
            j += d
        }
        return -1
    }

    /**
     * Neighbouring characters on different lines, in PDFs that carry no line-break characters. In sideways text every
     * character counts as its own line, but there the characters stay close together.
     */
    private fun lineBreakBetween(i: Int, j: Int): Boolean {
        if (line[i] == line[j] || !hasBox(i) || !hasBox(j)) return false
        val a = 4 * i
        val b = 4 * j
        val size = max(max(box[a + 3] - box[a + 1], box[b + 3] - box[b + 1]), max(box[a + 2] - box[a], box[b + 2] - box[b]))
        return abs(box[a] - box[b]) > 1.5f * size
    }

    /** The printed line that contains [i]. */
    fun lineAt(i: Int): IntRange {
        var s = i
        var e = i
        while (s > 0 && line[s - 1] == line[i]) s--
        while (e < chars.size - 1 && line[e + 1] == line[i]) e++
        return trim(s, e)
    }

    /** The sentence that contains [i]; also ends at paragraph gaps. */
    fun sentenceAt(i: Int): IntRange {
        var s = i
        while (s > 0 && i - s < MAX_SENTENCE && !endsBefore(s)) s--
        var e = i
        while (e < chars.size - 1 && e - i < MAX_SENTENCE && !endsBefore(e + 1)) e++
        return trim(s, e)
    }

    /** True if a sentence boundary lies between character i-1 and i. */
    private fun endsBefore(i: Int): Boolean {
        val c = chars[i]
        if (c == '\u2022' || c == '\u25CF' || c == '\u25AA') return true
        if (c.isWhitespace()) return false
        var j = i - 1
        var breaks = false
        while (j >= 0 && chars[j].isWhitespace()) { if (chars[j] == '\n' || chars[j] == '\r') breaks = true; j-- }
        if (j < 0) return true
        if (j == i - 1 && line[j] == line[i]) return false
        if ((breaks || line[j] != line[i]) && hasBox(i) && hasBox(j)) {
            val h = max(box[4 * i + 3] - box[4 * i + 1], box[4 * j + 3] - box[4 * j + 1])
            if (box[4 * i + 1] - box[4 * j + 3] > 1.6f * h) return true
        }
        while (j >= 0 && (chars[j] in "\"'\u201D\u2019)]")) j--
        if (j < 0 || chars[j] !in ".!?\u0964") return false
        if (chars[j] != '.') return true
        if (c.isLowerCase()) return false
        var w = j
        while (w > 0 && (chars[w - 1].isLetter() || chars[w - 1] == '.')) w--
        val prev = String(chars, w, j - w)
        return !(prev.length == 1 && prev[0].isUpperCase()) && prev.lowercase() !in ABBREVIATIONS
    }

    private fun trim(s0: Int, e0: Int): IntRange {
        var s = s0
        var e = e0
        while (s < e && chars[s].isWhitespace()) s++
        while (e > s && chars[e].isWhitespace()) e--
        return s..e
    }

    /** Plain text of a range: line breaks become spaces and broken words are joined again. */
    fun text(r: IntRange): String {
        val sb = StringBuilder(r.last - r.first + 1)
        var i = r.first
        var joined = -1                       // index that continues a word broken at a line end
        while (i <= r.last) {
            val c = chars[i]
            when {
                isHyphen(c) -> {
                    var j = i + 1
                    while (j <= r.last && (chars[j] == '\r' || chars[j] == '\n')) j++
                    val broken = j > i + 1 || c == '\u0002' || c == '\uFFFE' || c == '\u00AD' || (j <= r.last && lineBreakBetween(i, j))
                    if (broken && j <= r.last && chars[j].isLowerCase() && sb.isNotEmpty() && sb.last().isLetter()) {
                        i = j
                        joined = j
                        continue
                    }
                    sb.append('-')
                }
                c.isWhitespace() || c == '\u0000' -> if (sb.isNotEmpty() && sb.last() != ' ') sb.append(' ')
                else -> {
                    // Some PDFs move to the next line without any space character.
                    if (i != joined && i > r.first && lineBreakBetween(i - 1, i) && sb.isNotEmpty() && sb.last() != ' ' &&
                        !chars[i - 1].isWhitespace()) sb.append(' ')
                    sb.append(c)
                }
            }
            i++
        }
        return sb.toString().trim()
    }

    /** One highlight rectangle (l, t, r, b) per printed line of the range. */
    fun rects(r: IntRange): FloatArray {
        val out = ArrayList<Float>()
        var cur = -1
        var l = 0f; var t = 0f; var rr = 0f; var b = 0f
        fun flush() { if (cur >= 0) { out += l; out += t; out += rr; out += b } }
        for (i in r) {
            if (i !in chars.indices || !hasBox(i)) continue
            val o = 4 * i
            if (line[i] != cur) {
                flush()
                cur = line[i]; l = box[o]; t = box[o + 1]; rr = box[o + 2]; b = box[o + 3]
            } else {
                l = min(l, box[o]); t = min(t, box[o + 1]); rr = max(rr, box[o + 2]); b = max(b, box[o + 3])
            }
        }
        flush()
        return out.toFloatArray()
    }

    companion object {
        private const val MAX_SENTENCE = 700
        private val ABBREVIATIONS = setOf(
            "mr", "mrs", "ms", "dr", "prof", "vs", "etc", "e.g", "i.e", "fig", "figs", "eq", "eqs", "al", "no",
            "sec", "st", "jr", "sr", "inc", "ltd", "co", "cf", "vol", "pp", "ch", "ref", "refs", "approx", "dept", "u.s",
        )

        fun isHyphen(c: Char) = c == '-' || c == '\u2010' || c == '\u2011' || c == '\u00AD' || c == '\u0002' || c == '\uFFFE'

        fun isWordChar(c: Char): Boolean = c.isLetterOrDigit() || when (Character.getType(c).toByte()) {
            Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK -> true
            else -> false
        }
    }
}
