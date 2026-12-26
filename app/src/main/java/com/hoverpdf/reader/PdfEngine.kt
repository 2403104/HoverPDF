package com.hoverpdf.reader

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import io.legere.pdfiumandroid.PdfDocument
import io.legere.pdfiumandroid.PdfPage
import io.legere.pdfiumandroid.PdfiumCore
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Owns the Pdfium document. Pdfium is not thread-safe, so every call happens on one worker thread that always
 * takes the most urgent job first. Results are delivered on the main thread.
 */
class PdfEngine(context: Context) {
    private class Job(val priority: Int, val order: Long, val wanted: () -> Boolean, val run: () -> Unit) : Comparable<Job> {
        override fun compareTo(other: Job) =
            if (priority != other.priority) priority.compareTo(other.priority) else order.compareTo(other.order)
    }

    private val core = PdfiumCore(context.applicationContext)
    private val queue = PriorityBlockingQueue<Job>()
    private val order = AtomicLong()
    private val main = Handler(Looper.getMainLooper())
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    /** Changes with every opened document; results of an older one are dropped. Main thread writes only. */
    @Volatile private var generation = 0

    // Worker thread only.
    private var doc: PdfDocument? = null
    private val pages = object : LinkedHashMap<Int, PdfPage>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, PdfPage>): Boolean {
            if (size <= 8) return false
            eldest.value.close()
            return true
        }
    }

    init {
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
            while (true) {
                val job = queue.take()
                if (!job.wanted()) continue
                try {
                    job.run()
                } catch (e: OutOfMemoryError) {
                    Log.w(TAG, "Low memory, skipped a job", e)
                } catch (e: Exception) {
                    Log.w(TAG, "Job failed", e)
                }
            }
        }, "pdf-engine").apply { isDaemon = true }.start()
    }

    private fun submit(priority: Int, wanted: () -> Boolean = { true }, run: () -> Unit) {
        val g = generation
        queue.add(Job(priority, order.getAndIncrement(), { g == generation && wanted() }, run))
    }

    /** [g] is the generation the job was created for, so a late result never reaches a newer document. */
    private fun deliver(g: Int, block: () -> Unit) {
        main.post { if (g == generation) block() }
    }

    /**
     * Opens a document. [onOpen] gets the page count and the height/width ratio of [firstPage];
     * [onError] gets the exception, which is a PdfPasswordException when a password is needed.
     */
    fun open(fd: ParcelFileDescriptor, password: String?, firstPage: Int, onOpen: (Int, Int, Float) -> Unit, onError: (Throwable) -> Unit) {
        val g = ++generation
        queue.add(Job(-1, order.getAndIncrement(), { true }) {
            closeNow()
            if (g != generation) { fd.close(); return@Job }
            try {
                val d = core.newDocument(fd, password)
                doc = d
                val n = d.getPageCount()
                require(n > 0) { "The document has no pages" }
                val p = firstPage.coerceIn(0, n - 1)
                val a = aspect(page(p))
                deliver(g) { onOpen(n, p, a) }
            } catch (e: Throwable) {
                if (doc == null) runCatching { fd.close() }
                closeNow()
                deliver(g) { onError(e) }
            }
        })
    }

    fun close() {
        generation++
        queue.add(Job(-1, order.getAndIncrement(), { true }) { closeNow() })
    }

    private fun closeNow() {
        pages.values.forEach { runCatching { it.close() } }
        pages.clear()
        doc?.let { runCatching { it.close() } }
        doc = null
    }

    private fun page(i: Int): PdfPage = pages[i] ?: doc!!.openPage(i).also { pages[i] = it }

    private fun aspect(p: PdfPage): Float {
        val s = p.getPageSize(720)
        return if (s.width > 0 && s.height > 0) (s.height.toFloat() / s.width).coerceIn(0.05f, 20f) else 1.414f
    }

    /** Measures pages [from] until [to] when there is nothing better to do. */
    fun measure(from: Int, to: Int, done: (Int, FloatArray) -> Unit) {
        val g = generation
        submit(9) {
        val out = FloatArray(to - from) { k ->
            val i = from + k
            pages[i]?.let { aspect(it) } ?: doc!!.openPage(i).let { p -> try { aspect(p) } finally { p.close() } }
        }
        deliver(g) { done(from, out) }
        }
    }

    /**
     * Renders the part of page [i] starting at ([left], [top]) into a [w] x [h] bitmap, with the whole page being
     * [pageW] pixels wide. Pass h = 0 for the whole page, which comes back smaller if it is extremely tall.
     * [done] gets the bitmap and the page's height/width ratio; (null, 0) if it was no longer wanted, (null, -1) if it failed.
     */
    fun render(priority: Int, i: Int, pageW: Int, left: Int, top: Int, w: Int, h: Int, wanted: () -> Boolean, done: (Bitmap?, Float) -> Unit) {
        val g = generation
        submit(priority, { wanted().also { if (!it) main.post { if (g == generation) done(null, 0f) } } }) {
            var bmp: Bitmap? = null
            var a = -1f
            try {
                val p = page(i)
                a = aspect(p)
                val whole = h == 0
                val pw = if (whole) min(pageW, max(1, (MAX_BITMAP / a).toInt())) else pageW
                val pageH = max(1, (pw * a).roundToInt())
                val b = Bitmap.createBitmap(if (whole) pw else w, if (whole) pageH else h, Bitmap.Config.ARGB_8888)
                b.eraseColor(-1)
                p.renderPageBitmap(b, -left, -top, pw, pageH, renderAnnot = true, canvasColor = 0, pageBackgroundColor = -1)
                b.setHasAlpha(false)
                b.prepareToDraw()
                bmp = b
            } finally {
                deliver(g) { done(bmp, if (bmp == null) -1f else a) }
            }
        }
    }

    /** Reads all characters of page [i]. Pages without any text (scans) go through on-device text recognition. */
    fun text(priority: Int, i: Int, wanted: () -> Boolean, done: (PageText?) -> Unit) {
        val g = generation
        submit(priority, { wanted().also { if (!it) main.post { if (g == generation) done(null) } } }) {
            var t: PageText? = null
            var recognizing = false
            try {
                val p = page(i)
                t = extract(p)
                val found = t
                val letters = found.chars.count { it.isLetterOrDigit() }
                if (letters < 25) {       // a scan, perhaps with a stamp such as "Scanned with ..."
                    recognize(p) { r -> if (g == generation) done(if (r != null && r.size > letters) r else found) }
                    recognizing = true
                }
            } finally {
                if (!recognizing) deliver(g) { done(t ?: PageText(CharArray(0), FloatArray(0))) }
            }
        }
    }

    private fun extract(p: PdfPage): PageText = p.openTextPage().use { tp ->
        val n = max(0, tp.textPageCountChars())
        val chars = CharArray(n)
        val box = FloatArray(4 * n)
        // Page space -> fractions of the page width. Asking Pdfium handles crop boxes and page rotation.
        val w = 1_000_000
        val h = (w * aspect(p)).roundToInt()
        val o = p.mapPageCoordsToDevice(0, 0, w, h, 0, 0.0, 0.0)
        val x = p.mapPageCoordsToDevice(0, 0, w, h, 0, 1000.0, 0.0)
        val y = p.mapPageCoordsToDevice(0, 0, w, h, 0, 0.0, 1000.0)
        val u = 1f / w
        val m = floatArrayOf((x.x - o.x) * u / 1000, (y.x - o.x) * u / 1000, o.x * u, (x.y - o.y) * u / 1000, (y.y - o.y) * u / 1000, o.y * u)
        for (i in 0 until n) {
            chars[i] = tp.textPageGetUnicode(i)
            val r = tp.textPageGetCharBox(i) ?: continue
            if (r.right == r.left || r.top == r.bottom) continue
            val x1 = m[0] * r.left + m[1] * r.top + m[2]
            val y1 = m[3] * r.left + m[4] * r.top + m[5]
            val x2 = m[0] * r.right + m[1] * r.bottom + m[2]
            val y2 = m[3] * r.right + m[4] * r.bottom + m[5]
            box[4 * i] = minOf(x1, x2)
            box[4 * i + 1] = minOf(y1, y2)
            box[4 * i + 2] = maxOf(x1, x2)
            box[4 * i + 3] = maxOf(y1, y2)
        }
        PageText(chars, box)
    }

    private fun recognize(p: PdfPage, done: (PageText?) -> Unit) {
        val w = 1500
        val h = (w * aspect(p)).roundToInt().coerceIn(32, 4000)
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        b.eraseColor(-1)
        p.renderPageBitmap(b, 0, 0, w, h, renderAnnot = true, canvasColor = 0, pageBackgroundColor = -1)
        recognizer.process(InputImage.fromBitmap(b, 0)).addOnCompleteListener { task ->
            val result = if (task.isSuccessful) task.result else null
            if (result == null) { done(null); return@addOnCompleteListener }
            val chars = StringBuilder()
            val box = ArrayList<Float>()
            fun put(c: Char, l: Float, t: Float, r: Float, bt: Float) {
                chars.append(c); box += l / w; box += t / w; box += r / w; box += bt / w
            }
            for (block in result.textBlocks) for (line in block.lines) {
                line.elements.forEachIndexed { k, e ->
                    val eb = e.boundingBox ?: return@forEachIndexed
                    if (k > 0) put(' ', 0f, 0f, 0f, 0f)
                    val symbols = e.symbols
                    if (symbols.isNotEmpty() && symbols.all { it.boundingBox != null }) {
                        for (s in symbols) for (c in s.text) s.boundingBox!!.let { put(c, it.left.toFloat(), eb.top.toFloat(), it.right.toFloat(), eb.bottom.toFloat()) }
                    } else {
                        val cw = eb.width().toFloat() / max(1, e.text.length)
                        e.text.forEachIndexed { j, c -> put(c, eb.left + j * cw, eb.top.toFloat(), eb.left + (j + 1) * cw, eb.bottom.toFloat()) }
                    }
                }
                put('\n', 0f, 0f, 0f, 0f)
            }
            done(PageText(chars.toString().toCharArray(), box.toFloatArray()))
        }
    }

    private companion object { const val TAG = "PdfEngine"; const val MAX_BITMAP = 4096f }
}
