package com.hoverpdf.reader

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Continuous PDF pages with zoom and text selection.
 *
 * Tap = word, double tap = line, long press and drag = any range, drag the handles to adjust.
 * Page text is loaded together with the page image, so resolving a touch is only an array scan.
 */
class PdfView(context: Context, private val engine: PdfEngine) : View(context) {
    interface Listener {
        /** [bounds] is the selection in view coordinates. */
        fun onSelected(text: String, bounds: RectF)
        /** The card must go: the page moved, or the selection is being changed or was cleared. */
        fun onCardObsolete()
        fun onPageChanged(page: Int, count: Int)
    }

    var listener: Listener? = null
    var dark = false
        set(v) { field = v; invalidate() }

    private val density = resources.displayMetrics.density
    private val gap = 8 * density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    // ---- layout: page widths equal the view width at zoom 1 ----
    private var count = 0
    private var aspects = FloatArray(0)
    private var tops = FloatArray(1)              // tops[count] = total height
    private var zoom = 1f
    private var sx = 0f
    private var sy = 0f
    private var pendingPosition: Pair<Int, Float>? = null
    var currentPage = 0
        private set
    @Volatile private var firstVisible = 0
    @Volatile private var lastVisible = -1

    // ---- images ----
    private val base = object : LinkedHashMap<Int, Bitmap>(16, 0.75f, true) {}
    private var baseBytes = 0L
    private val basePending = HashSet<Int>()
    @Volatile private var baseWidth = 0
    private val broken = HashSet<Int>()           // pages Pdfium cannot draw; not tried again
    private class Tiles(val pageW: Int) { val map = LinkedHashMap<Long, Bitmap>(32, 0.75f, true); val pending = HashSet<Long>() }
    @Volatile private var tiles: Tiles? = null
    private var oldTiles: Tiles? = null
    private val texts = object : LinkedHashMap<Int, PageText>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Int, PageText>) = size > 24 && e.key != selPage
    }
    private val textPending = HashSet<Int>()
    private var waitingTouch: (() -> Unit)? = null
    private var waitingPage = -1

    // ---- selection ----
    private var selPage = -1
    private var sel = IntRange.EMPTY
    private var anchor = IntRange.EMPTY
    private var selRects = FloatArray(0)
    private var extending = false
    private var handle = 0                        // -1 start, 1 end, 0 none
    private var handleArmed = 0
    private var handleDx = 0f
    private var handleDy = 0f
    private var downX = 0f
    private var downY = 0f

    // ---- paints ----
    private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val darkPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = ColorMatrixColorFilter(darkMatrix()) }
    private val pagePaint = Paint()
    private val selPaint = Paint()
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dst = RectF()
    private val path = Path()

    private val scroller = OverScroller(context)
    private var flingAdjust = 0f
    private var thumbUntil = 0L
    private var draggingThumb = false

    // ================= document =================

    fun setDocument(pageCount: Int, page: Int, fraction: Float, startZoom: Float, firstAspect: Float) {
        clearDocument()
        count = pageCount
        aspects = FloatArray(pageCount) { firstAspect }
        zoom = startZoom.coerceIn(1f, MAX_ZOOM)
        tops = FloatArray(pageCount + 1)
        layoutPages()
        pendingPosition = page to fraction
        applyPendingPosition()
        measureFrom(0)
        invalidate()
    }

    fun clearDocument() {
        scroller.forceFinished(true)
        count = 0
        base.clear(); baseBytes = 0; basePending.clear(); broken.clear()
        tiles = null; oldTiles = null
        texts.clear(); textPending.clear(); waitingTouch = null
        firstVisible = 0; lastVisible = -1; currentPage = 0
        zoom = 1f; sx = 0f; sy = 0f
        clearSelection()
        invalidate()
    }

    /** Page at the top of the screen and how far it is scrolled (fraction of its height), for restoring later. */
    fun position(): Triple<Int, Float, Float> {
        pendingPosition?.let { return Triple(it.first, it.second, zoom) }
        if (count == 0 || width == 0) return Triple(0, 0f, 1f)
        val p = pageAt(sy)
        return Triple(p, ((sy / zoom - tops[p]) / (aspects[p] * width)).coerceIn(0f, 1f), zoom)
    }

    fun goToPage(p: Int) {
        if (count == 0) return
        scroller.forceFinished(true)
        moved()
        sy = tops[p.coerceIn(0, count - 1)] * zoom
        clamp()
        invalidate()
    }

    private fun measureFrom(from: Int) {
        if (from >= count) return
        val to = min(count, from + 16)
        engine.measure(from, to) { start, a ->
            var changed = false
            for (k in a.indices) if (abs(aspects[start + k] - a[k]) > 0.0005f) changed = true
            if (changed) relayout { a.copyInto(aspects, start) }
            measureFrom(to)
        }
    }

    private fun setAspect(i: Int, a: Float) {
        if (a > 0f && i < count && abs(aspects[i] - a) > 0.0005f) relayout { aspects[i] = a }
    }

    /** Changes page sizes while the content at the top of the screen stays where it is. */
    private inline fun relayout(change: () -> Unit) {
        val (p, f, _) = position()
        change()
        layoutPages()
        if (pendingPosition != null || width == 0) { applyPendingPosition(); return }
        val y = (tops[p] + f * aspects[p] * width) * zoom
        if (!scroller.isFinished) flingAdjust += y - sy
        sy = y
        clamp()
        invalidate()
    }

    private fun layoutPages() {
        var y = 0f
        for (i in 0 until count) { tops[i] = y; y += aspects[i] * width + gap }
        if (count > 0) tops[count] = y - gap
    }

    private fun applyPendingPosition() {
        val (p, f) = pendingPosition ?: return
        if (width == 0 || count == 0) return
        pendingPosition = null
        val i = p.coerceIn(0, count - 1)
        sy = (tops[i] + f * aspects[i] * width) * zoom
        clamp()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (w == 0) return
        if (w != oldw && count > 0) {
            if (oldw > 0 && pendingPosition == null) {
                // Rotation: keep the reading position. position() needs the old width.
                var p = 0
                while (p < count - 1 && tops[p + 1] * zoom <= sy) p++
                pendingPosition = p to ((sy / zoom - tops[p]) / (aspects[p] * oldw)).coerceIn(0f, 1f)
            }
            base.clear(); baseBytes = 0; basePending.clear(); tiles = null; oldTiles = null
            layoutPages()
            applyPendingPosition()
            listener?.onCardObsolete()
        }
        clamp()
    }

    /** Page that contains the content position [y] (zoomed pixels). */
    private fun pageAt(y: Float): Int {
        var lo = 0
        var hi = count - 1
        val d = y / zoom
        while (lo < hi) { val m = (lo + hi + 1) ushr 1; if (tops[m] <= d) lo = m else hi = m - 1 }
        return lo
    }

    private fun maxY() = max(0f, tops[count] * zoom - height)
    private fun clamp() {
        if (count == 0) return
        sx = sx.coerceIn(0f, max(0f, width * (zoom - 1)))
        sy = sy.coerceIn(0f, maxY())
    }

    // ================= drawing =================

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(if (dark) DARK_BG else LIGHT_BG)
        if (count == 0 || width == 0) return
        val first = pageAt(sy)
        var last = first
        while (last < count - 1 && tops[last + 1] * zoom - sy < height) last++
        firstVisible = first
        lastVisible = last
        if (baseWidth != width) baseWidth = width

        val paint = if (dark) darkPaint else imagePaint
        pagePaint.color = if (dark) DARK_PAGE else -1
        for (i in first..last) {
            val top = tops[i] * zoom - sy
            val w = width * zoom
            val h = aspects[i] * width * zoom
            dst.set(-sx, top, w - sx, top + h)
            val b = base[i]
            when {
                b == null -> canvas.drawRect(dst, pagePaint)
                // Unscaled: whole pixel positions keep the text sharp.
                zoom == 1f && b.width == width -> canvas.drawBitmap(b, 0f, top.roundToInt().toFloat(), paint)
                else -> canvas.drawBitmap(b, null, dst, paint)
            }
            if (zoom > 1.01f) {
                val cur = tiles
                oldTiles?.let { drawTiles(canvas, it, i, top, paint) }
                if (cur != null) {
                    drawTiles(canvas, cur, i, top, paint)
                }
            }
            if (i == selPage) drawSelection(canvas, top)
        }
        drawThumb(canvas)
        request(first, last)

        val c = pageAt(sy + height * 0.4f)
        if (c != currentPage || shownCount != count) {
            currentPage = c; shownCount = count
            post { listener?.onPageChanged(currentPage, count) }
        }
    }

    private var shownCount = -1

    private fun key(page: Int, row: Int, col: Int) = (page.toLong() shl 32) or (row.toLong() shl 16) or col.toLong()

    private fun drawTiles(canvas: Canvas, t: Tiles, page: Int, top: Float, paint: Paint) {
        val f = width * zoom / t.pageW            // tile pixels -> screen pixels
        forTiles(t.pageW, page, top) { row, col ->
            t.map[key(page, row, col)]?.let { b ->
                val l = col * TILE * f - sx
                val y = top + row * TILE * f
                // Same scale: snap to whole pixels, so text stays as sharp as it was rendered.
                if (abs(f - 1f) < 0.0001f) canvas.drawBitmap(b, l.roundToInt().toFloat(), y.roundToInt().toFloat(), paint)
                else { dst.set(l, y, l + b.width * f, y + b.height * f); canvas.drawBitmap(b, null, dst, paint) }
            }
        }
    }

    private inline fun forTiles(pageW: Int, page: Int, top: Float, action: (Int, Int) -> Unit) {
        val f = width * zoom / pageW
        val pageH = (pageW * aspects[page]).roundToInt()
        val c0 = floor(max(0f, sx) / f / TILE).toInt()
        val c1 = min(ceil((sx + width) / f / TILE).toInt(), (pageW + TILE - 1) / TILE) - 1
        val r0 = floor(max(0f, -top) / f / TILE).toInt()
        val r1 = min(ceil((height - top) / f / TILE).toInt(), (pageH + TILE - 1) / TILE) - 1
        for (r in r0..r1) for (c in c0..c1) action(r, c)
    }

    private fun drawSelection(canvas: Canvas, top: Float) {
        if (selRects.isEmpty()) return
        val s = width * zoom
        selPaint.color = if (dark) 0x665B9DFF else 0x553B82F6
        val pad = 1.5f * density
        for (k in selRects.indices step 4) {
            canvas.drawRect(selRects[k] * s - sx - pad, selRects[k + 1] * s + top - pad, selRects[k + 2] * s - sx + pad, selRects[k + 3] * s + top + pad, selPaint)
        }
        handlePaint.color = if (dark) 0xFF7DB0FF.toInt() else 0xFF2563EB.toInt()
        val r = HANDLE * density
        val n = selRects.size
        drawHandle(canvas, selRects[0] * s - sx - pad, selRects[3] * s + top + pad, r, true)
        drawHandle(canvas, selRects[n - 2] * s - sx + pad, selRects[n - 1] * s + top + pad, r, false)
    }

    private fun drawHandle(canvas: Canvas, x: Float, y: Float, r: Float, start: Boolean) {
        val cx = if (start) x - r else x + r
        path.rewind()
        path.addCircle(cx, y + r, r, Path.Direction.CW)
        path.addRect(min(x, cx), y, max(x, cx), y + r, Path.Direction.CW)
        canvas.drawPath(path, handlePaint)
    }

    private fun thumbY(): Float { val m = maxY(); return if (m <= 0) 0f else sy / m * (height - THUMB * density) }

    private fun drawThumb(canvas: Canvas) {
        if (maxY() < 2 * height) return
        val left = thumbUntil - System.currentTimeMillis()
        if (left <= 0 && !draggingThumb) return
        thumbPaint.color = if (dark) 0xFFAAB4C0.toInt() else 0xFF64748B.toInt()
        thumbPaint.alpha = if (draggingThumb) 255 else min(190L, left).toInt()
        val y = thumbY()
        val w = (if (draggingThumb) 8 else 5) * density
        dst.set(width - w - 3 * density, y, width - 3 * density, y + THUMB * density)
        canvas.drawRoundRect(dst, w / 2, w / 2, thumbPaint)
        if (!draggingThumb) postInvalidateDelayed(if (left > 190) left - 190 else 16)
    }

    // ================= loading =================

    private fun request(first: Int, last: Int) {
        for (i in first..last) requestBase(i, 0)
        for (i in first..last) requestText(i, 1)
        val t = tiles
        if (t != null && zoom > 1.01f && abs(t.pageW - width * zoom) < 1f) {
            var missing = false
            for (i in first..last) forTiles(t.pageW, i, tops[i] * zoom - sy) { r, c -> if (requestTile(t, i, r, c)) missing = true }
            if (!missing) oldTiles = null
        }
        // Neighbours, so that scrolling and tapping find everything ready.
        for (i in intArrayOf(last + 1, first - 1, last + 2)) if (i in 0 until count) { requestBase(i, 4); requestText(i, 5) }
    }

    private fun near(i: Int) = i >= firstVisible - 2 && i <= lastVisible + 3

    private fun requestBase(i: Int, priority: Int) {
        val w = width
        if (base[i] != null || i in broken || !basePending.add(i)) return
        engine.render(priority, i, w, 0, 0, w, 0, { near(i) && w == baseWidth }) { b, a ->
            basePending.remove(i)
            if (w != width) return@render
            setAspect(i, a)
            if (b == null && a < 0) broken += i
            if (b != null) {
                base.put(i, b)?.let { baseBytes -= it.byteCount }
                baseBytes += b.byteCount
                trimBase()
            }
            if (i in firstVisible..lastVisible) invalidate()
        }
    }

    private fun trimBase() {
        val budget = max(56L shl 20, 7L * width * height * 4)
        val it = base.entries.iterator()
        while (baseBytes > budget && it.hasNext()) {
            val e = it.next()
            if (e.key in firstVisible - 1..lastVisible + 1) continue
            baseBytes -= e.value.byteCount
            it.remove()
        }
    }

    private fun requestText(i: Int, priority: Int) {
        if (texts[i] != null || !textPending.add(i)) return
        engine.text(priority, i, { near(i) }) { t ->
            textPending.remove(i)
            if (t != null) texts[i] = t
            if (waitingPage == i) { val w = waitingTouch; waitingTouch = null; waitingPage = -1; if (t != null) w?.invoke() }
        }
    }

    /** Returns true while the tile is not there yet. */
    private fun requestTile(t: Tiles, page: Int, row: Int, col: Int): Boolean {
        val k = key(page, row, col)
        if (t.map[k] != null) return false
        if (page in broken) return false
        if (!t.pending.add(k)) return true
        val pageH = (t.pageW * aspects[page]).roundToInt()
        val l = col * TILE
        val y = row * TILE
        engine.render(2, page, t.pageW, l, y, min(TILE, t.pageW - l), min(TILE, pageH - y), { tiles === t && page in firstVisible..lastVisible }) { b, a ->
            t.pending.remove(k)
            if (b == null && a < 0) broken += page
            if (b != null) {
                t.map[k] = b
                val limit = max(24, 3 * (width / TILE + 2) * (height / TILE + 2))
                val it = t.map.entries.iterator()
                while (t.map.size > limit && it.hasNext()) { it.next(); it.remove() }
            }
            if (tiles === t) invalidate()
        }
        return true
    }

    private val settle = Runnable {
        if (count == 0) return@Runnable
        val w = (width * zoom).roundToInt()
        if (zoom <= 1.01f) { tiles = null; oldTiles = null }
        else if (tiles?.pageW != w) {
            zoom = w.toFloat() / width
            oldTiles = tiles?.takeIf { it.map.isNotEmpty() } ?: oldTiles
            tiles = Tiles(w)
        }
        invalidate()
    }

    private fun zoomTo(z: Float, fx: Float, fy: Float) {
        val n = z.coerceIn(1f, MAX_ZOOM)
        val f = n / zoom
        sx = (sx + fx) * f - fx
        sy = (sy + fy) * f - fy
        zoom = n
        clamp()
        removeCallbacks(settle)
        postDelayed(settle, 60)
        invalidate()
    }

    // ================= selection =================

    private fun pageX(x: Float) = (x + sx) / (width * zoom)
    private fun pageY(page: Int, y: Float) = (y + sy - tops[page] * zoom) / (width * zoom)

    private fun pageUnder(y: Float): Int {
        if (count == 0) return -1
        val p = pageAt(sy + y)
        return if (pageY(p, y) <= aspects[p] + gap / width) p else -1
    }

    /** Runs [action] now when the text of the page is loaded (the normal case), else as soon as it is. */
    private fun withText(x: Float, y: Float, action: (Int, PageText, Float, Float) -> Unit) {
        val p = pageUnder(y)
        if (p < 0) return
        val px = pageX(x)
        val py = pageY(p, y)
        val t = texts[p]
        if (t != null) { action(p, t, px, py); return }
        waitingPage = p
        waitingTouch = { texts[p]?.let { action(p, it, px, py) } }
        requestText(p, 0)
    }

    private fun tolerance(dp: Float) = dp * density / (width * zoom)

    private fun select(page: Int, t: PageText, range: IntRange, report: Boolean) {
        selPage = page
        sel = range
        selRects = t.rects(range)
        invalidate()
        if (report) report()
    }

    private fun report() {
        val t = texts[selPage] ?: return
        val b = selectionBounds() ?: return
        val s = t.text(sel)
        if (s.isNotEmpty()) listener?.onSelected(s, b)
    }

    private fun selectionBounds(): RectF? {
        if (selRects.isEmpty() || selPage !in 0 until count) return null
        val s = width * zoom
        val top = tops[selPage] * zoom - sy
        val r = RectF(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (k in selRects.indices step 4) {
            r.left = min(r.left, selRects[k] * s - sx); r.top = min(r.top, selRects[k + 1] * s + top)
            r.right = max(r.right, selRects[k + 2] * s - sx); r.bottom = max(r.bottom, selRects[k + 3] * s + top)
        }
        return r
    }

    fun clearSelection() {
        selPage = -1; sel = IntRange.EMPTY; selRects = FloatArray(0); extending = false; handle = 0
        listener?.onCardObsolete()
        invalidate()
    }

    fun hasSelection() = selPage >= 0

    enum class Span { LINE, SENTENCE }

    /** Grows the selection to its whole line or sentence. */
    fun expand(unit: Span) {
        val t = texts[selPage] ?: return
        val a = if (unit == Span.LINE) t.lineAt(sel.first) else t.sentenceAt(sel.first)
        val b = if (unit == Span.LINE) t.lineAt(sel.last) else t.sentenceAt(sel.last)
        select(selPage, t, min(a.first, b.first)..max(a.last, b.last), true)
    }

    /** Line and sentence around the selection, so their translations can be prepared in advance. */
    fun neighbours(): List<String> {
        val t = texts[selPage] ?: return emptyList()
        if (sel.isEmpty()) return emptyList()
        return listOf(t.text(t.lineAt(sel.first)), t.text(t.sentenceAt(sel.first)))
    }

    /** Selects from [anchor] to the word at the given point. Whole words only: half a word has no meaning to show. */
    private fun extendTo(x: Float, y: Float) {
        val t = texts[selPage] ?: return
        val i = t.nearest(pageX(x), pageY(selPage, y), 0.5f, false)
        if (i < 0) return
        val w = wordOrChar(t, i)
        val r = min(anchor.first, w.first)..max(anchor.last, w.last)
        if (r != sel) select(selPage, t, r, false)
    }

    private fun wordOrChar(t: PageText, i: Int) = if (PageText.isWordChar(t.chars[i])) t.word(i) else i..i

    /** Which handle is under the finger: -1 start, 1 end, 0 none. */
    private fun handleAt(x: Float, y: Float): Int {
        if (selRects.isEmpty() || selPage !in firstVisible..lastVisible) return 0
        val s = width * zoom
        val top = tops[selPage] * zoom - sy
        val r = HANDLE * density
        val n = selRects.size
        val x0 = selRects[0] * s - sx; val y0 = selRects[3] * s + top
        val x1 = selRects[n - 2] * s - sx; val y1 = selRects[n - 1] * s + top
        val d0 = hypot(x - (x0 - r), y - (y0 + r))
        val d1 = hypot(x - (x1 + r), y - (y1 + r))
        if (min(d0, d1) > 22 * density) return 0
        val which = if (d0 < d1) -1 else 1
        handleDx = (if (which < 0) x0 else x1) - x
        handleDy = (if (which < 0) (selRects[1] * s + top + y0) / 2 else (selRects[n - 3] * s + top + y1) / 2) - y
        return which
    }

    // ================= touch =================

    /** The page moved: the card no longer sits at its word. */
    private fun moved() {
        thumbUntil = System.currentTimeMillis() + 1500
        listener?.onCardObsolete()
    }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            // Not onSingleTapConfirmed: that waits 300 ms for a second tap.
            if (stoppedFling) return true
            withText(e.x, e.y) { p, t, x, y ->
                val i = t.nearest(x, y, tolerance(12f), true)
                if (i >= 0) select(p, t, t.word(i), true) else clearSelection()
            }
            performClick()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            withText(e.x, e.y) { p, t, x, y ->
                val i = t.nearest(x, y, tolerance(14f), true)
                if (i >= 0) select(p, t, t.lineAt(i), true)
                else { clearSelection(); zoomTo(if (zoom > 1.2f) 1f else 2.2f, e.x, e.y) }
            }
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (scaling) return
            withText(e.x, e.y) { p, t, x, y ->
                val i = t.nearest(x, y, tolerance(24f), true)
                if (i < 0) return@withText
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                listener?.onCardObsolete()
                anchor = t.word(i)
                extending = fingerDown
                select(p, t, anchor, !fingerDown)
            }
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            moved()
            sx += dx; sy += dy
            clamp()
            invalidate()
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            flingAdjust = 0f
            scroller.forceFinished(true)
            scroller.fling(sx.toInt(), sy.toInt(), -vx.toInt(), -vy.toInt(), 0, max(0f, width * (zoom - 1)).toInt(), Int.MIN_VALUE / 2, Int.MAX_VALUE / 2)
            postInvalidateOnAnimation()
            return true
        }
    }).apply { setIsLongpressEnabled(true) }

    private var scaling = false
    private var fingerDown = false
    private var stoppedFling = false

    private val scales = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        private var fx = 0f
        private var fy = 0f
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean { scaling = true; fx = d.focusX; fy = d.focusY; moved(); return true }
        override fun onScale(d: ScaleGestureDetector): Boolean {
            sx += fx - d.focusX; sy += fy - d.focusY
            fx = d.focusX; fy = d.focusY
            zoomTo(zoom * d.scaleFactor, fx, fy)
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    override fun computeScroll() {
        if (!scroller.computeScrollOffset()) return
        val y = scroller.currY + flingAdjust
        sx = scroller.currX.toFloat()
        sy = y
        clamp()
        if (sy != y) scroller.forceFinished(true)
        thumbUntil = System.currentTimeMillis() + 1500
        postInvalidateOnAnimation()
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (count == 0) return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                fingerDown = true; scaling = false; extending = false
                downX = e.x; downY = e.y
                stoppedFling = !scroller.isFinished
                scroller.forceFinished(true)
                val visible = thumbUntil > System.currentTimeMillis() && maxY() >= 2 * height
                val ty = thumbY()
                if (visible && e.x > width - 28 * density && e.y in ty - 12 * density..ty + (THUMB + 12) * density) {
                    draggingThumb = true
                    moved()
                    invalidate()
                    return true
                }
                handleArmed = handleAt(e.x, e.y)
            }
            MotionEvent.ACTION_POINTER_DOWN -> { handleArmed = 0; if (extending || handle != 0) finishSelecting() }
        }

        if (draggingThumb) {
            if (e.actionMasked == MotionEvent.ACTION_MOVE) {
                sy = ((e.y - THUMB * density / 2) / (height - THUMB * density)).coerceIn(0f, 1f) * maxY()
                invalidate()
            } else if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
                draggingThumb = false; fingerDown = false
                thumbUntil = System.currentTimeMillis() + 1500
                invalidate()
            }
            return true
        }

        // A handle is only grabbed once the finger moves, so a double tap on a short word still works.
        if (handleArmed != 0 && e.actionMasked == MotionEvent.ACTION_MOVE && hypot(e.x - downX, e.y - downY) > touchSlop / 2f) {
            handle = handleArmed
            handleArmed = 0
            // The other end stays where it is.
            texts[selPage]?.let { anchor = wordOrChar(it, if (handle < 0) sel.last else sel.first) }
            cancelGestures(e)
            listener?.onCardObsolete()
        }
        if (handle != 0 || extending) {
            when (e.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    if (handle != 0) extendTo(e.x + handleDx, e.y + handleDy) else extendTo(e.x, e.y)
                    autoScroll(e.y)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { fingerDown = false; finishSelecting(); cancelGestures(e) }
            }
            return true
        }

        scales.onTouchEvent(e)
        if (!scaling) gestures.onTouchEvent(e) else if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) cancelGestures(e)
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) { fingerDown = false; scaling = false; handleArmed = 0 }
        return true
    }

    private fun finishSelecting() {
        handle = 0
        extending = false
        report()
    }

    private fun cancelGestures(e: MotionEvent) {
        val c = MotionEvent.obtain(e)
        c.action = MotionEvent.ACTION_CANCEL
        gestures.onTouchEvent(c)
        c.recycle()
    }

    /** Dragging a selection to the edge moves the page. */
    private fun autoScroll(y: Float) {
        val edge = 40 * density
        val d = if (y < edge) y - edge else if (y > height - edge) y - height + edge else return
        sy += d * 0.25f
        clamp()
        invalidate()
    }

    private fun darkMatrix(): ColorMatrix {
        // Inverts lightness but keeps hues (blue stays blue), then maps white to DARK_PAGE and black to a soft white.
        val lo = 0x16.toFloat()
        val k = (0xE6 - lo) / 255f
        val hue = arrayOf(floatArrayOf(-0.574f, 1.430f, 0.144f), floatArrayOf(0.426f, 0.430f, 0.144f), floatArrayOf(0.426f, 1.430f, -0.856f))
        val m = FloatArray(20)
        for (r in 0..2) { for (c in 0..2) m[r * 5 + c] = -k * hue[r][c]; m[r * 5 + 4] = lo + k * 255f }
        m[18] = 1f
        return ColorMatrix(m)
    }

    private companion object {
        const val TILE = 512
        const val MAX_ZOOM = 6f
        const val HANDLE = 8f
        const val THUMB = 48f
        const val DARK_PAGE = 0xFF161616.toInt()
        const val DARK_BG = 0xFF0B0B0C.toInt()
        const val LIGHT_BG = 0xFFD9DCE1.toInt()
    }
}
