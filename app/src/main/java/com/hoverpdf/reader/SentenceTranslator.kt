package com.hoverpdf.reader

import android.os.Handler
import android.os.Looper
import android.util.LruCache
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import java.text.BreakIterator
import java.util.Locale

/**
 * English to Hindi for lines and sentences, computed on the phone by ML Kit.
 * The language pack is downloaded once; afterwards no network is needed. Main thread only.
 */
class SentenceTranslator(private val onState: (State) -> Unit) {
    enum class State { DOWNLOADING, READY, FAILED }

    var state = State.DOWNLOADING
        private set(v) { field = v; onState(v) }

    private val client = Translation.getClient(
        TranslatorOptions.Builder().setSourceLanguage(TranslateLanguage.ENGLISH).setTargetLanguage(TranslateLanguage.HINDI).build()
    )
    private val cache = LruCache<String, String>(600)
    private val main = Handler(Looper.getMainLooper())
    private var preparing = false
    private val retry = Runnable { prepare() }

    fun prepare() {
        if (preparing || state == State.READY) return
        preparing = true
        main.removeCallbacks(retry)
        if (state != State.DOWNLOADING) state = State.DOWNLOADING
        client.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                preparing = false
                state = State.READY
                // Loads the model into memory now, so that the first real selection is already fast.
                client.translate("Hello")
            }
            .addOnFailureListener {
                preparing = false
                state = State.FAILED
                main.postDelayed(retry, 15_000)
            }
    }

    fun cached(text: String): String? {
        val out = StringBuilder()
        for (s in sentences(text)) out.append(cache[s] ?: return null).append(' ')
        return out.toString().trim()
    }

    /** Calls [done] with the translation, or null if it failed. */
    fun translate(text: String, done: (String?) -> Unit) {
        val parts = sentences(text)
        val out = arrayOfNulls<String>(parts.size)
        var open = parts.size
        var failed = false
        if (open == 0) { done(null); return }
        fun finish() {
            if (--open == 0) done(if (failed) null else out.joinToString(" "))
        }
        parts.forEachIndexed { i, s ->
            val hit = cache[s]
            if (hit != null) { out[i] = hit; finish(); return@forEachIndexed }
            client.translate(s)
                .addOnSuccessListener { cache.put(s, it); out[i] = it; finish() }
                .addOnFailureListener { failed = true; finish() }
        }
    }

    fun close() { main.removeCallbacks(retry); client.close() }

    companion object {
        /** The model works sentence by sentence. Capitalised headings translate far better in normal case. */
        fun sentences(text: String): List<String> {
            val t = if (text.count { it.isUpperCase() } > 6 && text.none { it.isLowerCase() })
                text.lowercase(Locale.ENGLISH).replaceFirstChar { it.uppercase(Locale.ENGLISH) } else text
            val it = BreakIterator.getSentenceInstance(Locale.ENGLISH)
            it.setText(t)
            val out = ArrayList<String>()
            var s = it.first()
            var e = it.next()
            while (e != BreakIterator.DONE) {
                t.substring(s, e).trim().let { p -> if (p.isNotEmpty()) out += p }
                s = e
                e = it.next()
            }
            return out
        }
    }
}
