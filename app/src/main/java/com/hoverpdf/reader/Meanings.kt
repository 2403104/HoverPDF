package com.hoverpdf.reader

import java.text.Normalizer

enum class Mode { HINDI, ENGLISH }

/** One line of a dictionary answer. [text] is the meaning, [note] an English hint or an example. */
class Sense(val head: String?, val pos: String, val text: String, val note: String)

/**
 * What the card shows. [translate] is set when the text still needs the sentence translator;
 * [senses] then holds the word-by-word meanings to show until (or unless) it answers.
 * [listing] is true when [senses] explains several different words instead of the selection as a whole.
 */
class Meaning(val title: String, val senses: List<Sense>, val translate: String?, val listing: Boolean = false)

/** Offline lookups. Pure Kotlin and synchronous: a call costs microseconds, so it runs right in the touch handler. */
class Meanings(
    private val hi: Dictionary,
    private val en: Dictionary,
    private val lemma: Dictionary,
    private val easy: Set<String>,
) {
    fun lookup(selection: String, mode: Mode): Meaning {
        val text = selection.trim()
        val dict = if (mode == Mode.HINDI) hi else en
        val key = normalize(text)
        val words = key.split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return Meaning(text, emptyList(), null)
        if (words.size <= 5) {
            val found = if (words.size == 1) word(words[0], dict) else phrase(words, dict)
            if (found.isNotEmpty()) return Meaning(text, found, null)
        }
        if (words.size == 1 && words[0].none { it.isLetter() }) return Meaning(text, emptyList(), null)
        return Meaning(text, breakdown(words, dict, mode), if (mode == Mode.HINDI) text else null, true)
    }

    private fun word(w: String, dict: Dictionary): List<Sense> {
        val out = ArrayList<Sense>()
        dict[w]?.let { out += parse(it, null, if (bases(w).isEmpty()) 8 else 4) }
        for (b in bases(w)) {
            if (out.size >= 8) break
            dict[b]?.let { out += parse(it, b, 8 - out.size) }
        }
        if (out.isEmpty() && '-' in w) {
            for (v in listOf(w.replace("-", " "), w.replace("-", ""))) dict[v]?.let { return parse(it, v, 8) }
            // "power-hungry": explain the parts.
            for (p in w.split('-')) if (p.length > 1) out += word(p, dict).take(2).map { Sense(it.head ?: p, it.pos, it.text, it.note) }
        }
        return out
    }

    /** Fixed expressions such as "take off", also when the verb is inflected ("took off"). */
    private fun phrase(words: List<String>, dict: Dictionary): List<Sense> {
        dict[words.joinToString(" ")]?.let { return parse(it, null, 8) }
        val rest = words.drop(1).joinToString(" ")
        for (b in bases(words[0])) { val p = "$b $rest"; dict[p]?.let { return parse(it, p, 8) } }
        val start = words.dropLast(1).joinToString(" ")
        for (b in bases(words.last())) { val p = "$start $b"; dict[p]?.let { return parse(it, p, 8) } }
        return emptyList()
    }

    /** Short meaning of each word that matters in a longer selection. */
    private fun breakdown(words: List<String>, dict: Dictionary, mode: Mode): List<Sense> {
        val seen = HashSet<String>()
        val clean = words.filter { w -> w.any { it.isLetter() } && w.length > 1 && w !in STOP && seen.add(w) }
        val hard = clean.filter { w -> w !in easy && bases(w).none { it in easy } }
        val limit = if (mode == Mode.HINDI) 12 else 8
        // English: the hard words, plus the longest others if there are only a few.
        val keep = HashSet(hard)
        for (w in clean.sortedByDescending { it.length }) { if (keep.size >= 4) break; keep += w }
        val pick = if (mode == Mode.HINDI) clean else clean.filter { it in keep }
        val out = ArrayList<Sense>()
        for (w in pick) {
            if (out.size >= limit) break
            val s = word(w, dict).firstOrNull() ?: continue
            out += Sense(s.head ?: w, s.pos, if (mode == Mode.HINDI) s.text.split(", ").take(2).joinToString(", ") else s.text, "")
        }
        return out
    }

    private fun parse(value: String, head: String?, max: Int): List<Sense> =
        value.split('\n').take(max).map { l ->
            val f = l.split('\t')
            Sense(head, f[0], f.getOrElse(1) { "" }, f.getOrElse(2) { "" })
        }

    /** Base forms of an inflected word: listed ones first, then regular endings that exist in the dictionary. */
    internal fun bases(w: String): List<String> {
        lemma[w]?.let { return it.split(' ') }
        val out = LinkedHashSet<String>()
        fun add(b: String) { if (b.length > 1 && b != w && (en[b] != null || hi[b] != null)) out += b }
        if (w.endsWith("'s")) { add(w.dropLast(2)); bases(w.dropLast(2)).forEach { out += it } }
        if (w.endsWith("s'")) add(w.dropLast(2))
        if (w.length < 4 || out.isNotEmpty()) return out.toList()
        when {
            w.endsWith("ies") || w.endsWith("ied") -> first(out, w, w.dropLast(3) + "y", w.dropLast(1))
            w.endsWith("ss") || w.endsWith("us") || w.endsWith("is") -> Unit
            w.endsWith("es") -> first(out, w, w.dropLast(1), w.dropLast(2))
            w.endsWith("s") -> first(out, w, w.dropLast(1))
            w.endsWith("ing") -> first(out, w, *stems(w.dropLast(3)))
            w.endsWith("ed") -> first(out, w, *stems(w.dropLast(2)))
            // "number" and "forest" are words of their own, "faster" and "easily" lead to their base word.
            en[w] != null || hi[w] != null -> Unit
            w.endsWith("ier") -> first(out, w, w.dropLast(3) + "y")
            w.endsWith("iest") -> first(out, w, w.dropLast(4) + "y")
            w.endsWith("er") -> first(out, w, *stems(w.dropLast(2)))
            w.endsWith("est") -> first(out, w, *stems(w.dropLast(3)))
            w.endsWith("ily") -> first(out, w, w.dropLast(3) + "y")
            w.endsWith("ly") -> first(out, w, w.dropLast(2), w.dropLast(1) + "e")
        }
        return out.toList()
    }

    /** Adds the first candidate that is a dictionary word. */
    private fun first(out: MutableSet<String>, w: String, vararg candidates: String) {
        candidates.firstOrNull { it.length > 1 && it != w && (en[it] != null || hi[it] != null) }?.let { out += it }
    }

    /** Possible base forms after removing -ing/-ed/-er/-est, most likely first. */
    private fun stems(s: String): Array<String> = when {
        s.length < 2 -> emptyArray()
        s.length > 2 && s.last() == s[s.length - 2] -> arrayOf(s, s.dropLast(1))
        endsLikeSilentE(s) -> arrayOf(s + "e", s)
        else -> arrayOf(s, s + "e")
    }

    /** "hop" could come from "hope": consonant-vowel-consonant stems would have doubled the last letter. */
    private fun endsLikeSilentE(stem: String): Boolean {
        if (stem.length < 3 || stem.length > 5) return false
        val (a, b, c) = Triple(stem[stem.length - 3], stem[stem.length - 2], stem.last())
        return a !in "aeiou" && b in "aeiou" && c !in "aeiouwxy"
    }

    companion object {
        private val STOP = ("a an the of to in on at by for from with and or but if as is are was were be been being am it its " +
            "this that these those he she they we you i his her their our your my me him them us not no so than then there here " +
            "do does did have has had will would can could may might shall should must which who whom whose what when where").split(' ').toSet()
        private val SPACES = Regex("\\s+")

        /** Same normalisation as key() in tools/build_dictionaries.py, minus surrounding punctuation. */
        fun normalize(s: String): String {
            val n = Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase().replace('\u2019', '\'')
                .replace('\u2010', '-').replace('\u2011', '-')
            return n.split(SPACES).joinToString(" ") { w ->
                w.trim { !PageText.isWordChar(it) && it != '\'' }.trimStart('\'').let { if (it.endsWith("s'")) it else it.trimEnd('\'') }
            }.replace(SPACES, " ").trim()
        }
    }
}
