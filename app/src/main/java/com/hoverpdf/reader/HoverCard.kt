package com.hoverpdf.reader

import android.content.Context
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.max
import kotlin.math.min

/** The popup next to a selection, like the hover box of a code editor. A plain view: showing it needs no new window. */
class HoverCard(context: Context) : LinearLayout(context) {
    private val d = resources.displayMetrics.density
    private val title = TextView(context)
    private val body = TextView(context)
    private val scroll = ScrollView(context)
    private val status = TextView(context)
    private val actions = LinearLayout(context)
    private val chips = ArrayList<TextView>()
    private var palette = Palette.LIGHT
    private var anchor = RectF()
    private var above = true

    var onLine: () -> Unit = {}
    var onSentence: () -> Unit = {}
    var onCopy: () -> Unit = {}

    init {
        orientation = VERTICAL
        elevation = 12 * d
        isClickable = true                         // touches do not fall through to the page
        visibility = GONE
        val p = (14 * d).toInt()
        title.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(p, (11 * d).toInt(), p, (2 * d).toInt())
        }
        body.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setLineSpacing(2 * d, 1f)
            setPadding(p, (2 * d).toInt(), p, (6 * d).toInt())
        }
        scroll.addView(body)
        scroll.isVerticalFadingEdgeEnabled = true
        addView(title, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, 1f))
        actions.gravity = Gravity.CENTER_VERTICAL
        actions.setPadding((8 * d).toInt(), 0, (12 * d).toInt(), 0)
        fun chip(label: Int, id: Int, run: () -> Unit) {
            val t = TextView(context)
            t.id = id
            t.setText(label)
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            t.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            t.gravity = Gravity.CENTER
            t.minHeight = (44 * d).toInt()
            t.setPadding((8 * d).toInt(), 0, (8 * d).toInt(), 0)
            t.setOnClickListener { run() }
            chips += t
            actions.addView(t)
        }
        chip(R.string.line, R.id.card_line) { onLine() }
        chip(R.string.sentence, R.id.card_sentence) { onSentence() }
        chip(R.string.copy, R.id.card_copy) { onCopy() }
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        status.gravity = Gravity.END
        status.maxLines = 2
        actions.addView(status, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(actions, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        body.id = R.id.card_body
        title.id = R.id.card_title
        status.id = R.id.card_status
        setPalette(palette)
    }

    fun setPalette(p: Palette) {
        palette = p
        background = GradientDrawable().apply {
            cornerRadius = 12 * d
            setColor(p.card)
            setStroke(max(1, d.toInt()), p.line)
        }
        title.setTextColor(p.dim)
        body.setTextColor(p.text)
        status.setTextColor(p.dim)
        chips.forEach { it.setTextColor(p.accent) }
    }

    fun hide() { if (visibility != GONE) visibility = GONE }

    fun showSenses(selection: RectF, name: String, senses: List<Sense>, mode: Mode, listing: Boolean, note: String) {
        val s = SpannableStringBuilder()
        senses.forEachIndexed { i, m ->
            if (i > 0) s.append('\n')
            if (listing) {
                span(s, m.head ?: "", StyleSpan(Typeface.BOLD))
                s.append(if (mode == Mode.HINDI) "  " else ": ").append(m.text)
            } else {
                if (m.head != null && (i == 0 || senses[i - 1].head != m.head)) { span(s, m.head, StyleSpan(Typeface.BOLD), ForegroundColorSpan(palette.accent)); s.append('\n') }
                if (mode == Mode.HINDI) {
                    span(s, m.text, AbsoluteSizeSpan(if (i == 0) 21 else 17, true))
                    val hint = listOf(m.pos, m.note).filter { it.isNotEmpty() }.joinToString(" · ")
                    if (hint.isNotEmpty()) { s.append('\n'); span(s, hint, AbsoluteSizeSpan(12, true), ForegroundColorSpan(palette.dim)) }
                } else {
                    if (m.pos.isNotEmpty()) { span(s, m.pos, AbsoluteSizeSpan(12, true), ForegroundColorSpan(palette.accent)); s.append("  ") }
                    s.append(m.text)
                    if (m.note.isNotEmpty()) { s.append('\n'); span(s, "\u201C${m.note}\u201D", AbsoluteSizeSpan(13, true), ForegroundColorSpan(palette.dim)) }
                }
            }
        }
        show(selection, name, s, note)
    }

    fun showText(selection: RectF, name: String, text: String, note: String) {
        val s = SpannableStringBuilder()
        span(s, text, AbsoluteSizeSpan(18, true))
        show(selection, name, s, note)
    }

    private fun show(selection: RectF, name: String, content: CharSequence, note: String) {
        title.text = name
        body.text = content
        status.text = note
        scroll.scrollTo(0, 0)
        place(selection, visibility == VISIBLE && anchor == selection)
        visibility = VISIBLE
    }

    fun setNote(note: String) { status.text = note }

    private fun span(s: SpannableStringBuilder, t: String, vararg spans: Any) {
        val a = s.length
        s.append(t)
        for (x in spans) s.setSpan(x, a, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    /** Above the selection if it fits, otherwise below; never on top of it unless the selection fills the screen. */
    private fun place(sel: RectF, keepSide: Boolean) {
        val host = parent as ViewGroup
        val m = 10 * d
        val w = min(host.width - 2 * m, 380 * d).toInt()
        val roomAbove = sel.top - 8 * d - m
        val roomBelow = host.height - sel.bottom - 24 * d - m
        val cap = min(host.height * 0.55f, max(max(roomAbove, roomBelow), 170 * d)).toInt()
        measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
        val h = measuredHeight
        if (!keepSide || (if (above) roomAbove else roomBelow) < h) above = roomAbove >= h || roomAbove >= roomBelow
        anchor.set(sel)
        val x = (sel.centerX() - w / 2f).coerceIn(m, max(m, host.width - w - m))
        val y = (if (above) sel.top - 8 * d - h else sel.bottom + 24 * d).coerceIn(m, max(m, host.height - h - m))
        val lp = layoutParams as FrameLayout.LayoutParams
        lp.width = w; lp.height = h; lp.gravity = Gravity.TOP or Gravity.START
        lp.leftMargin = x.toInt(); lp.topMargin = y.toInt()
        layoutParams = lp
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        importantForAccessibility = if (visibility == VISIBLE) IMPORTANT_FOR_ACCESSIBILITY_YES else IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }
}
